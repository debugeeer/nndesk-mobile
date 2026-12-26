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
 * 可测试的原始单跳网络连接打开器抽象，所有调用仍必须经过生产环境的 HTTPS 白名单与手动重定向循环。
 */
internal fun interface UpdateHttpConnectionOpener {
    @Throws(IOException::class)
    fun open(url: String): HttpURLConnection
}

/**
 * 安装拉起时在 `operationLock` 内捕获的校验快照，用于在锁外调用系统界面失败后安全判定是否仍可回写错误态。
 */
private data class InstallLaunchContext(
    val opId: Long,
    val expectedState: AppUpdateUiState.ReadyToInstall,
    val apkFile: File,
    val needsPermission: Boolean,
)

/**
 * Android 应用内检查更新、流式下载、SHA-256 完整性校验与系统安装器拉起管理器（应用级单例）。
 *
 * 安全与稳定性约束：
 * - 所有网络请求及重定向跳点强制校验 `https://`、标准 443 端口与可信 GitHub 域名白名单；
 * - 流式下载设置 256 MiB 硬上限并校验 `Content-Length`，防异常或截断响应；
 * - 先拉取并校验 `SHA256SUMS.txt` 合法摘要再下载 APK（Fail-Closed & Fail-Fast），摘要不匹配立即删除临时文件并阻断安装；
 * - 单飞操作与 `activeConnection` 归属均由 `operationLock` + 单调 `activeOpId` 严格保护，取消时在锁外安全 `disconnect()` 中断阻塞 I/O；
 * - 通过已配置的 `${packageName}.fileprovider` 生成 `content://` URI 调起系统安装器覆盖升级。
 */
class AppUpdateManager internal constructor(
    private val cacheDirProvider: () -> File,
    private val currentVersionProvider: () -> String,
    private val supportedAbisProvider: () -> List<String>,
    private val canRequestPackageInstallsProvider: () -> Boolean,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val connectionOpener: UpdateHttpConnectionOpener = DEFAULT_CONNECTION_OPENER,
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
    // 所有读写必须持有 operationLock，从类型层面消除绕过锁覆写或误清活动连接的风险。
    private var activeConnection: HttpURLConnection? = null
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
        var displacedConn: HttpURLConnection? = null
        val opId = synchronized(operationLock) {
            val current = _state.value
            if (current is AppUpdateUiState.Checking ||
                current is AppUpdateUiState.Downloading ||
                current is AppUpdateUiState.Verifying
            ) {
                return
            }
            displacedConn = cancelActiveOperationLocked()
            val nextId = activeOpId.incrementAndGet()
            _state.value = AppUpdateUiState.Checking
            nextId
        }
        displacedConn?.let(::disconnectQuietly)

        val job = scope.launch {
            try {
                val json = fetchTextWithTrustedRedirects(
                    opId = opId,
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
     * 下载指定 Release 的 APK 到缓存目录并强制校验 SHA-256（Fail-Closed）。
     * 先拉取并确认 `SHA256SUMS.txt` 含有目标 APK 的合法 64 位摘要，避免缺失校验信息时仍耗费流量下载安装包。
     */
    fun downloadUpdate(release: AppReleaseInfo) {
        var displacedConn: HttpURLConnection? = null
        val opId = synchronized(operationLock) {
            val current = _state.value
            if (current is AppUpdateUiState.Checking ||
                current is AppUpdateUiState.Downloading ||
                current is AppUpdateUiState.Verifying
            ) {
                return
            }
            displacedConn = cancelActiveOperationLocked()
            val nextId = activeOpId.incrementAndGet()
            _state.value = AppUpdateUiState.Downloading(
                release = release,
                downloadedBytes = 0L,
                totalBytes = release.apkSizeBytes.coerceAtLeast(0L),
            )
            nextId
        }
        displacedConn?.let(::disconnectQuietly)

        val job = scope.launch {
            // 等待冷启动清理完成并在同锁下安全准备目标目录，杜绝清理竞态误删在途文件。
            initCleanupJob.join()
            currentCoroutineContext().ensureActive()

            val updatesDir = File(cacheDirProvider(), UPDATES_DIR_NAME)
            val safeName = AppUpdateChecker.sanitizeApkFileName(release.apkName)
            val partFile = File(updatesDir, "$safeName.op$opId.part")
            val finalFile = File(updatesDir, safeName)

            try {
                if (release.sha256SumsUrl.isNullOrBlank()) {
                    throw IOException("该版本缺少 SHA256SUMS.txt 校验文件，已中止应用内安装，请使用浏览器前往 Release 页核验下载")
                }

                // 在创建目录或发起 APK 流式下载前先完成 SHA256SUMS.txt 拉取与条目校验，确保失败时不留存任何临时文件。
                val sumsText = fetchTextWithTrustedRedirects(
                    opId = opId,
                    url = release.sha256SumsUrl,
                    acceptHeader = "text/plain, */*;q=0.8",
                    maxBytes = MAX_METADATA_BYTES,
                )
                currentCoroutineContext().ensureActive()

                val expected = AppUpdateChecker.parseSha256Sums(sumsText, release.apkName)
                    ?: throw IOException("SHA256SUMS.txt 中未找到 ${release.apkName} 的校验摘要，已中止安装")

                synchronized(operationLock) {
                    if (activeOpId.get() != opId) return@launch
                    updatesDir.mkdirs()
                    cleanupStaleUpdateFilesLocked(excludeNames = setOf(partFile.name))
                }

                val actualSha256 = downloadApkAndComputeSha256(
                    opId = opId,
                    release = release,
                    partFile = partFile,
                )

                publishIfActive(opId, AppUpdateUiState.Verifying(release))
                currentCoroutineContext().ensureActive()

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
        var displacedConn: HttpURLConnection? = null
        synchronized(operationLock) {
            val current = _state.value
            val release = when (current) {
                is AppUpdateUiState.Downloading -> current.release
                is AppUpdateUiState.Verifying -> current.release
                else -> return
            }
            activeOpId.incrementAndGet()
            displacedConn = cancelActiveOperationLocked()
            _state.value = AppUpdateUiState.Available(release)
        }
        displacedConn?.let(::disconnectQuietly)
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
     * 状态校验与切换在 `operationLock` 内原子完成，调用 `startActivity` 前释放锁避免死锁，异常回写前复核快照防止覆盖并发操作状态。
     */
    fun installDownloadedApk(context: Context): Boolean {
        val launch = synchronized(operationLock) {
            val opId = activeOpId.get()
            val ready = _state.value as? AppUpdateUiState.ReadyToInstall ?: return false
            val apkFile = File(ready.apkPath)
            if (!apkFile.isFile) {
                _state.value = AppUpdateUiState.Error(
                    message = "安装包缓存已被系统清理，请重新下载",
                    releasePageUrl = ready.release.htmlUrl,
                )
                return false
            }

            val needsPerm = !canRequestPackageInstallsProvider()
            val nextState = ready.copy(needsUnknownSourcesPermission = needsPerm)
            _state.value = nextState
            InstallLaunchContext(
                opId = opId,
                expectedState = nextState,
                apkFile = apkFile,
                needsPermission = needsPerm,
            )
        }

        if (launch.needsPermission) {
            val permIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}"),
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(permIntent) }.onFailure { err ->
                publishInstallFailureIfEligible(
                    launch = launch,
                    message = "无法打开系统「允许安装未知应用」设置页：${err.message ?: "请手动前往系统设置开启或用浏览器安装"}",
                )
            }
            return false
        }

        return runCatching {
            val contentUri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                launch.apkFile,
            )
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(contentUri, APK_MIME_TYPE)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(installIntent)
            true
        }.onFailure { err ->
            publishInstallFailureIfEligible(
                launch = launch,
                message = "无法调起系统安装器：${err.message ?: "请用浏览器下载安装"}",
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

    /**
     * 取消并摘除当前活动任务与连接句柄，返回待断开的连接供调用方在锁外释放，避免阻塞取消入口。
     */
    private fun cancelActiveOperationLocked(): HttpURLConnection? {
        activeJob?.cancel()
        activeJob = null
        val displaced = activeConnection
        activeConnection = null
        return displaced
    }

    /**
     * 在 `operationLock` 下原子登记活动连接；若 `opId` 已过期则立刻在锁外断开并抛出取消异常，绝不覆写新操作句柄。
     */
    private fun claimActiveConnection(opId: Long, conn: HttpURLConnection) {
        val stale = synchronized(operationLock) {
            if (activeOpId.get() == opId) {
                activeConnection = conn
                false
            } else {
                true
            }
        }
        if (stale) {
            disconnectQuietly(conn)
            throw CancellationException("更新操作已取消或被新请求替代")
        }
    }

    /**
     * 仅在活动句柄仍指向 [conn] 时清空 `activeConnection`，防止过期任务收尾误清后续新操作的连接。
     */
    private fun releaseActiveConnection(conn: HttpURLConnection) {
        synchronized(operationLock) {
            if (activeConnection === conn) {
                activeConnection = null
            }
        }
        disconnectQuietly(conn)
    }

    private fun isOpActive(opId: Long): Boolean = synchronized(operationLock) {
        activeOpId.get() == opId
    }

    private fun ensureOpActive(opId: Long) {
        if (!isOpActive(opId)) {
            throw CancellationException("更新操作已取消或被新请求替代")
        }
    }

    private fun disconnectQuietly(conn: HttpURLConnection) {
        runCatching { conn.disconnect() }
    }

    private fun publishInstallFailureIfEligible(
        launch: InstallLaunchContext,
        message: String,
    ) {
        synchronized(operationLock) {
            if (activeOpId.get() == launch.opId && _state.value == launch.expectedState) {
                _state.value = AppUpdateUiState.Error(
                    message = message,
                    releasePageUrl = launch.expectedState.release.htmlUrl,
                )
            }
        }
    }

    private fun publishIfActive(opId: Long, nextState: AppUpdateUiState) {
        synchronized(operationLock) {
            if (activeOpId.get() == opId) {
                _state.value = nextState
            }
        }
    }

    /**
     * 显式发送 `Accept-Encoding: identity`，保证 `Content-Length`、下载进度与校验字节数均对应原始 APK 数据。
     */
    private suspend fun downloadApkAndComputeSha256(
        opId: Long,
        release: AppReleaseInfo,
        partFile: File,
    ): String {
        val conn = openTrustedConnection(
            opId = opId,
            initialUrl = release.apkDownloadUrl,
            acceptHeader = "application/octet-stream",
            extraHeaders = mapOf("Accept-Encoding" to "identity"),
        )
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
            releaseActiveConnection(conn)
        }
    }

    private suspend fun fetchTextWithTrustedRedirects(
        opId: Long,
        url: String,
        acceptHeader: String,
        maxBytes: Int,
    ): String {
        val conn = openTrustedConnection(
            opId = opId,
            initialUrl = url,
            acceptHeader = acceptHeader,
        )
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
            releaseActiveConnection(conn)
        }
    }

    /**
     * 手动处理 HTTPS 重定向（最多 5 跳），每一跳均强制校验可信 GitHub 域名、禁止降级为 HTTP，并通过 `claimActiveConnection` 保证取消可中断在途跳点。
     */
    internal suspend fun openTrustedConnection(
        opId: Long,
        initialUrl: String,
        acceptHeader: String,
        extraHeaders: Map<String, String> = emptyMap(),
    ): HttpURLConnection {
        var currentUrl = initialUrl
        repeat(MAX_REDIRECTS + 1) {
            currentCoroutineContext().ensureActive()
            ensureOpActive(opId)
            if (!AppUpdateChecker.isTrustedReleaseUrl(currentUrl)) {
                throw IOException("拒绝访问非受信任的更新地址")
            }
            val rawConn = connectionOpener.open(currentUrl)
            val conn = try {
                rawConn.apply {
                    instanceFollowRedirects = false
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    requestMethod = "GET"
                    setRequestProperty("Accept", acceptHeader)
                    setRequestProperty("User-Agent", "nnDesk-Mobile/${currentVersionProvider()} (Android)")
                    extraHeaders.forEach { (key, value) -> setRequestProperty(key, value) }
                }
            } catch (e: Exception) {
                disconnectQuietly(rawConn)
                throw e
            }
            claimActiveConnection(opId, conn)
            val code = try {
                conn.responseCode
            } catch (e: Exception) {
                releaseActiveConnection(conn)
                throw e
            }
            if (code in REDIRECT_STATUS_CODES) {
                val location = conn.getHeaderField("Location")?.trim().orEmpty()
                releaseActiveConnection(conn)
                ensureOpActive(opId)
                if (location.isEmpty()) {
                    throw IOException("更新服务返回了空的重定向地址")
                }
                currentUrl = runCatching { URL(URL(currentUrl), location).toString() }
                    .getOrElse { throw IOException("更新服务返回了无效的重定向地址") }
            } else if (code in 200..299) {
                if (!isOpActive(opId)) {
                    releaseActiveConnection(conn)
                    throw CancellationException("更新操作已取消或被新请求替代")
                }
                return conn
            } else {
                val rateRemaining = conn.getHeaderField("X-RateLimit-Remaining")
                releaseActiveConnection(conn)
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
        private val DEFAULT_CONNECTION_OPENER = UpdateHttpConnectionOpener { url ->
            URL(url).openConnection() as HttpURLConnection
        }
    }
}
