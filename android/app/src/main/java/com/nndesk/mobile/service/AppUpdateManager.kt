// @author kongweiguang
package com.nndesk.mobile.service

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.nndesk.mobile.BuildConfig
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Android 应用内更新状态机（单向数据流驱动设置页更新卡片）。
 */
sealed interface AppUpdateUiState {
    data object Idle : AppUpdateUiState
    data object Checking : AppUpdateUiState
    data class UpToDate(val currentVersion: String) : AppUpdateUiState
    data class Available(val release: AppReleaseInfo) : AppUpdateUiState
    data class Downloading(
        val release: AppReleaseInfo,
        val downloadedBytes: Long,
        val totalBytes: Long,
    ) : AppUpdateUiState

    data class Verifying(val release: AppReleaseInfo) : AppUpdateUiState
    data class ReadyToInstall(
        val release: AppReleaseInfo,
        val apkPath: String,
        val sha256Verified: Boolean,
        val needsUnknownSourcesPermission: Boolean = false,
    ) : AppUpdateUiState

    data class Error(
        val message: String,
        val releasePageUrl: String = AppUpdateChecker.RELEASES_PAGE_URL,
    ) : AppUpdateUiState
}

/**
 * 可测试的网络连接打开器抽象，生产环境默认执行严格 HTTPS 白名单 + 手动重定向校验。
 */
internal fun interface UpdateHttpConnectionOpener {
    @Throws(IOException::class)
    fun open(url: String, acceptHeader: String): HttpURLConnection
}

/**
 * Android 应用内检查更新、流式下载、SHA-256 完整性校验与系统安装器拉起管理器（应用级单例）。
 *
 * 安全与稳定性约束：
 * - 所有网络请求及重定向跳点强制校验 `https://`、标准 443 端口与可信 GitHub 域名白名单；
 * - 流式下载设置 256 MiB 硬上限并校验 `Content-Length`，防异常或截断响应；
 * - 强制要求 `SHA256SUMS.txt` 存在且摘要一致（Fail-Closed），缺失或不匹配立即删除临时文件并阻断安装；
 * - 单飞操作由 `operationLock` + 单调 `activeOpId` 保护，取消时立刻 `disconnect()` 中断阻塞 I/O；
 * - 通过已配置的 `${packageName}.fileprovider` 生成 `content://` URI 调起系统安装器覆盖升级。
 */
class AppUpdateManager internal constructor(
    private val cacheDirProvider: () -> File,
    private val currentVersionProvider: () -> String,
    private val supportedAbisProvider: () -> List<String>,
    private val canRequestPackageInstallsProvider: () -> Boolean,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val connectionOpener: UpdateHttpConnectionOpener? = null,
) {
    constructor(appContext: Context) : this(
        cacheDirProvider = { appContext.cacheDir },
        currentVersionProvider = { BuildConfig.VERSION_NAME },
        supportedAbisProvider = { Build.SUPPORTED_ABIS.toList() },
        canRequestPackageInstallsProvider = { appContext.packageManager.canRequestPackageInstalls() },
    )

    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val _state = MutableStateFlow<AppUpdateUiState>(AppUpdateUiState.Idle)
    val state: StateFlow<AppUpdateUiState> = _state.asStateFlow()

    private val operationLock = Any()
    private val activeOpId = AtomicLong(0L)
    private val activeConnection = AtomicReference<HttpURLConnection?>(null)
    private var activeJob: Job? = null

    private val initCleanupJob: Job = scope.launch {
        runCatching {
            synchronized(operationLock) {
                if (activeOpId.get() == 0L) {
                    cleanupStaleUpdateFilesLocked()
                }
            }
        }
    }

    /**
     * 检查 GitHub Releases 最新稳定版（单飞防重入）。
     */
    fun checkForUpdate() {
        val opId = synchronized(operationLock) {
            val current = _state.value
            if (current is AppUpdateUiState.Checking ||
                current is AppUpdateUiState.Downloading ||
                current is AppUpdateUiState.Verifying
            ) {
                return
            }
            cancelActiveOperationLocked()
            val nextId = activeOpId.incrementAndGet()
            _state.value = AppUpdateUiState.Checking
            nextId
        }

        val job = scope.launch {
            try {
                val json = fetchTextWithTrustedRedirects(
                    url = AppUpdateChecker.RELEASES_API_URL,
                    acceptHeader = "application/vnd.github+json",
                    maxBytes = MAX_METADATA_BYTES,
                )
                currentCoroutineContext().ensureActive()
                val release = AppUpdateChecker.parseGitHubRelease(
                    rawJson = json,
                    supportedAbis = supportedAbisProvider(),
                )
                if (release == null) {
                    publishIfActive(opId, AppUpdateUiState.Error("未在最新 Release 中找到适配当前设备的 Android APK"))
                    return@launch
                }
                val currentVersion = currentVersionProvider()
                if (AppUpdateChecker.isNewerVersion(release.version, currentVersion)) {
                    publishIfActive(opId, AppUpdateUiState.Available(release))
                } else {
                    publishIfActive(opId, AppUpdateUiState.UpToDate(currentVersion))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                publishIfActive(
                    opId,
                    AppUpdateUiState.Error(
                        message = "检查更新失败：${e.message ?: "请检查网络或稍后重试"}",
                    ),
                )
            }
        }
        registerActiveJob(opId, job)
    }

    /**
     * 下载指定 Release 的 APK 到缓存目录并强制校验 SHA-256（Fail-Closed），校验通过后进入可安装态。
     */
    fun downloadUpdate(release: AppReleaseInfo) {
        val opId = synchronized(operationLock) {
            val current = _state.value
            if (current is AppUpdateUiState.Checking ||
                current is AppUpdateUiState.Downloading ||
                current is AppUpdateUiState.Verifying
            ) {
                return
            }
            cancelActiveOperationLocked()
            val nextId = activeOpId.incrementAndGet()
            _state.value = AppUpdateUiState.Downloading(
                release = release,
                downloadedBytes = 0L,
                totalBytes = release.apkSizeBytes.coerceAtLeast(0L),
            )
            nextId
        }

        val job = scope.launch {
            // 等待冷启动清理完成并在同锁下安全准备目标目录，杜绝清理竞态误删在途文件。
            initCleanupJob.join()
            currentCoroutineContext().ensureActive()

            val updatesDir = File(cacheDirProvider(), UPDATES_DIR_NAME).apply { mkdirs() }
            val safeName = AppUpdateChecker.sanitizeApkFileName(release.apkName)
            val partFile = File(updatesDir, "$safeName.op$opId.part")
            val finalFile = File(updatesDir, safeName)

            try {
                if (release.sha256SumsUrl.isNullOrBlank()) {
                    throw IOException("该版本缺少 SHA256SUMS.txt 校验文件，已中止应用内安装，请使用浏览器前往 Release 页核验下载")
                }

                synchronized(operationLock) {
                    if (activeOpId.get() != opId) return@launch
                    cleanupStaleUpdateFilesLocked(excludeNames = setOf(partFile.name))
                }

                val actualSha256 = downloadApkAndComputeSha256(
                    opId = opId,
                    release = release,
                    partFile = partFile,
                )

                publishIfActive(opId, AppUpdateUiState.Verifying(release))
                currentCoroutineContext().ensureActive()

                val sumsText = fetchTextWithTrustedRedirects(
                    url = release.sha256SumsUrl,
                    acceptHeader = "text/plain",
                    maxBytes = MAX_METADATA_BYTES,
                )
                currentCoroutineContext().ensureActive()

                val expected = AppUpdateChecker.parseSha256Sums(sumsText, release.apkName)
                    ?: throw IOException("SHA256SUMS.txt 中未找到 ${release.apkName} 的校验摘要，已中止安装")
                if (!expected.equals(actualSha256, ignoreCase = true)) {
                    throw IOException("安装包 SHA-256 校验不匹配，已中止安装以保障安全")
                }

                synchronized(operationLock) {
                    if (activeOpId.get() != opId) {
                        partFile.delete()
                        return@launch
                    }
                    if (finalFile.exists()) {
                        finalFile.delete()
                    }
                    if (!partFile.renameTo(finalFile)) {
                        throw IOException("保存安装包文件失败")
                    }
                    val needsPerm = !canRequestPackageInstallsProvider()
                    _state.value = AppUpdateUiState.ReadyToInstall(
                        release = release,
                        apkPath = finalFile.absolutePath,
                        sha256Verified = true,
                        needsUnknownSourcesPermission = needsPerm,
                    )
                }
            } catch (e: CancellationException) {
                partFile.delete()
                publishIfActive(opId, AppUpdateUiState.Available(release))
                throw e
            } catch (e: Exception) {
                partFile.delete()
                publishIfActive(
                    opId,
                    AppUpdateUiState.Error(
                        message = "下载更新失败：${e.message ?: "请稍后重试或用浏览器下载"}",
                        releasePageUrl = release.htmlUrl,
                    ),
                )
            }
        }
        registerActiveJob(opId, job)
    }

    /**
     * 取消进行中的下载或校验，立即中断底层网络连接并回到可下载状态。
     */
    fun cancelDownload() {
        synchronized(operationLock) {
            val current = _state.value
            val release = when (current) {
                is AppUpdateUiState.Downloading -> current.release
                is AppUpdateUiState.Verifying -> current.release
                else -> return
            }
            activeOpId.incrementAndGet()
            cancelActiveOperationLocked()
            _state.value = AppUpdateUiState.Available(release)
        }
    }

    /**
     * 页面回到前台（ON_RESUME）时刷新「允许安装未知应用」权限状态，消除授权返回后的陈旧提示。
     */
    fun refreshInstallPermissionStatus() {
        synchronized(operationLock) {
            val ready = _state.value as? AppUpdateUiState.ReadyToInstall ?: return
            val needsPerm = !canRequestPackageInstallsProvider()
            if (ready.needsUnknownSourcesPermission != needsPerm) {
                _state.value = ready.copy(needsUnknownSourcesPermission = needsPerm)
            }
        }
    }

    /**
     * 调起系统安装器安装已校验通过的 APK；若尚未授予「允许安装未知应用」权限，先引导跳转系统授权页。
     */
    fun installDownloadedApk(context: Context): Boolean {
        val ready = _state.value as? AppUpdateUiState.ReadyToInstall ?: return false
        val apkFile = File(ready.apkPath)
        if (!apkFile.isFile) {
            _state.value = AppUpdateUiState.Error(
                message = "安装包缓存已被系统清理，请重新下载",
                releasePageUrl = ready.release.htmlUrl,
            )
            return false
        }

        if (!context.packageManager.canRequestPackageInstalls()) {
            _state.value = ready.copy(needsUnknownSourcesPermission = true)
            val permIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}"),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(permIntent) }.onFailure { err ->
                _state.value = AppUpdateUiState.Error(
                    message = "无法打开系统「允许安装未知应用」设置页：${err.message ?: "请手动前往系统设置开启或用浏览器安装"}",
                    releasePageUrl = ready.release.htmlUrl,
                )
            }
            return false
        }

        _state.value = ready.copy(needsUnknownSourcesPermission = false)
        return runCatching {
            val contentUri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile,
            )
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(contentUri, APK_MIME_TYPE)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(installIntent)
            true
        }.onFailure { err ->
            _state.value = AppUpdateUiState.Error(
                message = "无法调起系统安装器：${err.message ?: "请用浏览器下载安装"}",
                releasePageUrl = ready.release.htmlUrl,
            )
        }.getOrDefault(false)
    }

    /**
     * 使用系统浏览器打开 Release 页面（作为国内网络受限或安装异常时的兜底入口）。
     */
    fun openReleasePage(context: Context, url: String = AppUpdateChecker.RELEASES_PAGE_URL) {
        val safeUrl = url.takeIf { AppUpdateChecker.isTrustedReleaseUrl(it) }
            ?: AppUpdateChecker.RELEASES_PAGE_URL
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(safeUrl))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
    }

    private fun registerActiveJob(opId: Long, job: Job) {
        synchronized(operationLock) {
            if (activeOpId.get() == opId) {
                activeJob = job
            } else {
                job.cancel()
            }
        }
    }

    private fun cancelActiveOperationLocked() {
        activeJob?.cancel()
        activeJob = null
        runCatching { activeConnection.getAndSet(null)?.disconnect() }
    }

    private fun publishIfActive(opId: Long, nextState: AppUpdateUiState) {
        synchronized(operationLock) {
            if (activeOpId.get() == opId) {
                _state.value = nextState
            }
        }
    }

    private suspend fun downloadApkAndComputeSha256(
        opId: Long,
        release: AppReleaseInfo,
        partFile: File,
    ): String {
        val conn = openTrustedConnection(
            initialUrl = release.apkDownloadUrl,
            acceptHeader = "application/octet-stream",
        )
        activeConnection.set(conn)
        try {
            val responseLength = conn.contentLengthLong
            val contentLength = responseLength.takeIf { it > 0L }
                ?: release.apkSizeBytes.coerceAtLeast(0L)
            if (contentLength > MAX_APK_BYTES) {
                throw IOException("安装包体积超过安全上限（256 MB）")
            }

            val digest = MessageDigest.getInstance("SHA-256")
            var downloaded = 0L
            var lastEmitAt = 0L
            val buf = ByteArray(32 * 1024)

            conn.inputStream.use { input ->
                FileOutputStream(partFile).use { output ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buf)
                        if (read < 0) break
                        if (read == 0) continue
                        downloaded += read
                        if (downloaded > MAX_APK_BYTES) {
                            throw IOException("安装包下载体积超过安全上限（256 MB）")
                        }
                        output.write(buf, 0, read)
                        digest.update(buf, 0, read)

                        val now = System.currentTimeMillis()
                        if (now - lastEmitAt >= PROGRESS_THROTTLE_MS || downloaded == contentLength) {
                            lastEmitAt = now
                            publishIfActive(
                                opId,
                                AppUpdateUiState.Downloading(
                                    release = release,
                                    downloadedBytes = downloaded,
                                    totalBytes = contentLength,
                                ),
                            )
                        }
                    }
                    output.fd.sync()
                }
            }

            if (downloaded <= 0L) {
                throw IOException("下载到的安装包为空")
            }
            if (responseLength > 0L && downloaded != responseLength) {
                throw IOException("安装包下载不完整（已下载 $downloaded / 预期 $responseLength 字节）")
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        } finally {
            activeConnection.compareAndSet(conn, null)
            conn.disconnect()
        }
    }

    private suspend fun fetchTextWithTrustedRedirects(
        url: String,
        acceptHeader: String,
        maxBytes: Int,
    ): String {
        val conn = openTrustedConnection(initialUrl = url, acceptHeader = acceptHeader)
        activeConnection.set(conn)
        try {
            val buf = ByteArray(8 * 1024)
            val out = ByteArrayOutputStream()
            conn.inputStream.use { input ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val read = input.read(buf)
                    if (read < 0) break
                    if (out.size() + read > maxBytes) {
                        throw IOException("响应内容超过安全大小上限")
                    }
                    out.write(buf, 0, read)
                }
            }
            return out.toString(Charsets.UTF_8.name())
        } finally {
            activeConnection.compareAndSet(conn, null)
            conn.disconnect()
        }
    }

    /**
     * 手动处理 HTTPS 重定向（最多 5 跳），每一跳均强制校验可信 GitHub 域名并禁止降级为 HTTP。
     */
    private suspend fun openTrustedConnection(
        initialUrl: String,
        acceptHeader: String,
    ): HttpURLConnection {
        val customOpener = connectionOpener
        if (customOpener != null) {
            currentCoroutineContext().ensureActive()
            val conn = customOpener.open(initialUrl, acceptHeader)
            activeConnection.set(conn)
            val code = try {
                conn.responseCode
            } catch (e: Exception) {
                activeConnection.compareAndSet(conn, null)
                conn.disconnect()
                throw e
            }
            if (code in 200..299) {
                return conn
            }
            val rateRemaining = conn.getHeaderField("X-RateLimit-Remaining")
            activeConnection.compareAndSet(conn, null)
            conn.disconnect()
            throw IOException(formatHttpStatusError(code, rateRemaining))
        }

        var currentUrl = initialUrl
        repeat(MAX_REDIRECTS + 1) {
            currentCoroutineContext().ensureActive()
            if (!AppUpdateChecker.isTrustedReleaseUrl(currentUrl)) {
                throw IOException("拒绝访问非受信任的更新地址")
            }
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                requestMethod = "GET"
                setRequestProperty("Accept", acceptHeader)
                setRequestProperty("User-Agent", "nnDesk-Mobile/${currentVersionProvider()} (Android)")
            }
            activeConnection.set(conn)
            val code = try {
                conn.responseCode
            } catch (e: Exception) {
                activeConnection.compareAndSet(conn, null)
                conn.disconnect()
                throw e
            }
            if (code in REDIRECT_STATUS_CODES) {
                val location = conn.getHeaderField("Location")?.trim().orEmpty()
                activeConnection.compareAndSet(conn, null)
                conn.disconnect()
                if (location.isEmpty()) {
                    throw IOException("更新服务返回了空的重定向地址")
                }
                currentUrl = URL(URL(currentUrl), location).toString()
            } else if (code in 200..299) {
                return conn
            } else {
                val rateRemaining = conn.getHeaderField("X-RateLimit-Remaining")
                activeConnection.compareAndSet(conn, null)
                conn.disconnect()
                throw IOException(formatHttpStatusError(code, rateRemaining))
            }
        }
        throw IOException("更新下载重定向次数过多")
    }

    private fun formatHttpStatusError(code: Int, rateLimitRemaining: String?): String = when {
        code == 403 && rateLimitRemaining == "0" ->
            "GitHub API 访问频率受限（HTTP 403），请稍后重试或点击下方浏览器打开发布页"
        code == 403 || code == 429 ->
            "更新服务暂时限流（HTTP $code），请稍后重试或使用浏览器下载"
        code == 404 ->
            "暂未找到已发布的版本记录（HTTP 404），请前往 Release 页查看"
        else ->
            "更新服务返回 HTTP $code"
    }

    private fun cleanupStaleUpdateFilesLocked(excludeNames: Set<String> = emptySet()) {
        val dir = File(cacheDirProvider(), UPDATES_DIR_NAME)
        if (!dir.isDirectory) return
        dir.listFiles()?.forEach { file ->
            if (file.isFile &&
                file.name !in excludeNames &&
                (file.name.endsWith(".apk") || file.name.endsWith(".part"))
            ) {
                file.delete()
            }
        }
    }

    companion object {
        private const val UPDATES_DIR_NAME = "updates"
        private const val APK_MIME_TYPE = "application/vnd.android.package-archive"
        private const val CONNECT_TIMEOUT_MS = 12_000
        private const val READ_TIMEOUT_MS = 30_000
        private const val MAX_REDIRECTS = 5
        private const val MAX_METADATA_BYTES = 1024 * 1024 // 1 MiB
        private const val MAX_APK_BYTES = 256L * 1024L * 1024L // 256 MiB
        private const val PROGRESS_THROTTLE_MS = 120L
        private val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)
    }
}
