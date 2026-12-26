// @author kongweiguang
package com.nndesk.mobile.service

import java.net.URI
import java.net.URL
import java.util.Locale
import org.json.JSONObject

/**
 * GitHub Releases 解析出的可安装 Android 版本元数据。
 */
data class AppReleaseInfo(
    val tagName: String,
    val version: String,
    val releaseNotes: String,
    val htmlUrl: String,
    val apkName: String,
    val apkDownloadUrl: String,
    val apkSizeBytes: Long,
    val sha256SumsUrl: String?,
)

/**
 * Release 资产原始条目（纯数据模型，便于 JVM 单元测试）。
 */
data class ReleaseAssetCandidate(
    val name: String,
    val downloadUrl: String,
    val sizeBytes: Long,
)

/**
 * Android 应用内更新纯逻辑校验器：
 * 1. 语义化版本对比（支持 `v0.1.24` 与预发布后缀 `-beta.1`）；
 * 2. 按设备 `Build.SUPPORTED_ABIS` 优先匹配 `arm64-v8a` / `x86_64`，兜底 `universal`（绝不误选不兼容 ABI）；
 * 3. 解析 `SHA256SUMS.txt` 并严格校验 64 位十六进制摘要；
 * 4. 校验所有下载与重定向目标均属于可信 GitHub HTTPS 域名（拒绝 `userInfo`、非 443 端口与 `URI`/`URL` 解析分歧）。
 */
object AppUpdateChecker {
    const val RELEASES_API_URL =
        "https://api.github.com/repos/kongweiguang/nndesk-mobile/releases/latest"
    const val RELEASES_PAGE_URL =
        "https://github.com/kongweiguang/nndesk-mobile/releases/latest"

    private val TRUSTED_HOSTS = setOf(
        "github.com",
        "api.github.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com",
        "github-releases.githubusercontent.com",
    )

    private val KNOWN_ABI_TOKENS = listOf(
        "arm64-v8a",
        "armeabi-v7a",
        "armeabi",
        "x86_64",
        "x86",
        "riscv64",
        "mips64",
        "mips",
    )

    private val SHA256_LINE_REGEX = Regex("""^([0-9a-fA-F]{64})\s+\*?(.+)$""")
    private val VERSION_PART_REGEX = Regex("""^(\d+)""")

    /**
     * 校验 URL 必须为标准 443 端口的 `https` 且主机属于可信 GitHub 发布域名：
     * - 拒绝包含 `userInfo`（`@`）的 URL；
     * - 拒绝显式非 443 端口；
     * - 同时使用 `URI` 与 `URL` 解析并要求协议/主机完全一致，阻断解析器分歧。
     */
    fun isTrustedReleaseUrl(rawUrl: String): Boolean {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return false
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return false
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        if (uri.userInfo != null || uri.rawUserInfo != null) return false
        if (uri.port != -1 && uri.port != 443) return false
        val uriHost = uri.host?.lowercase(Locale.ROOT) ?: return false
        if (uriHost !in TRUSTED_HOSTS) return false

        val parsedUrl = runCatching { URL(trimmed) }.getOrNull() ?: return false
        if (!parsedUrl.protocol.equals("https", ignoreCase = true)) return false
        if (parsedUrl.userInfo != null) return false
        if (parsedUrl.port != -1 && parsedUrl.port != 443) return false
        return parsedUrl.host.equals(uriHost, ignoreCase = true)
    }

    /**
     * 比较两个语义化版本号：`> 0` 表示 [candidate] 更新，`0` 表示相同，`< 0` 表示更旧。
     */
    fun compareVersions(candidate: String, current: String): Int {
        val a = parseVersion(candidate)
        val b = parseVersion(current)
        val coreLen = maxOf(a.core.size, b.core.size)
        for (i in 0 until coreLen) {
            val av = a.core.getOrElse(i) { 0 }
            val bv = b.core.getOrElse(i) { 0 }
            if (av != bv) return av.compareTo(bv)
        }
        return when {
            a.preRelease.isEmpty() && b.preRelease.isEmpty() -> 0
            a.preRelease.isEmpty() -> 1
            b.preRelease.isEmpty() -> -1
            else -> comparePreRelease(a.preRelease, b.preRelease)
        }
    }

    /**
     * 判断远端版本是否严格高于当前已安装版本。
     */
    fun isNewerVersion(remoteVersion: String, currentVersion: String): Boolean =
        compareVersions(remoteVersion, currentVersion) > 0

    /**
     * 按设备支持的 ABI 顺序挑选最适配的 Android APK 资产：
     * 1. 优先精确匹配设备 `supportedAbis`；
     * 2. 次选 `universal` 包；
     * 3. 再次选未标注特定 ABI 的通用包，绝不误选明确属于其他不兼容 ABI 的安装包。
     */
    fun selectBestApkAsset(
        assets: List<ReleaseAssetCandidate>,
        supportedAbis: List<String>,
    ): ReleaseAssetCandidate? {
        val apkAssets = assets.filter {
            it.name.endsWith(".apk", ignoreCase = true) && isTrustedReleaseUrl(it.downloadUrl)
        }
        if (apkAssets.isEmpty()) return null

        for (abi in supportedAbis) {
            val normalizedAbi = abi.trim().lowercase(Locale.ROOT)
            if (normalizedAbi.isEmpty()) continue
            val exact = apkAssets.firstOrNull { asset ->
                matchesAbiToken(asset.name.lowercase(Locale.ROOT), normalizedAbi)
            }
            if (exact != null) return exact
        }

        apkAssets.firstOrNull { it.name.lowercase(Locale.ROOT).contains("universal") }?.let { return it }

        return apkAssets.firstOrNull { asset ->
            val lower = asset.name.lowercase(Locale.ROOT)
            KNOWN_ABI_TOKENS.none { abiToken -> matchesAbiToken(lower, abiToken) }
        }
    }

    /**
     * 解析 GitHub `/releases/latest` JSON 响应，忽略草稿版并匹配最佳 APK 与 `SHA256SUMS.txt`。
     */
    fun parseGitHubRelease(
        rawJson: String,
        supportedAbis: List<String>,
    ): AppReleaseInfo? {
        val root = runCatching { JSONObject(rawJson) }.getOrNull() ?: return null
        if (root.optBoolean("draft", false)) return null

        val tagName = root.optString("tag_name", "").trim()
        if (tagName.isEmpty()) return null
        val normalizedVersion = tagName.removePrefix("v").removePrefix("V").trim()
        if (normalizedVersion.isEmpty()) return null

        val htmlUrl = root.optString("html_url", RELEASES_PAGE_URL)
            .trim()
            .takeIf { isTrustedReleaseUrl(it) }
            ?: RELEASES_PAGE_URL
        val body = root.optString("body", "").trim()

        val assetsJson = root.optJSONArray("assets") ?: return null
        val candidates = buildList {
            for (i in 0 until assetsJson.length()) {
                val item = assetsJson.optJSONObject(i) ?: continue
                val name = item.optString("name", "").trim()
                val url = item.optString("browser_download_url", "").trim()
                val size = item.optLong("size", -1L)
                if (name.isNotEmpty() && url.isNotEmpty()) {
                    add(ReleaseAssetCandidate(name = name, downloadUrl = url, sizeBytes = size))
                }
            }
        }

        val apk = selectBestApkAsset(candidates, supportedAbis) ?: return null
        val shaUrl = candidates.firstOrNull {
            it.name.equals("SHA256SUMS.txt", ignoreCase = true) && isTrustedReleaseUrl(it.downloadUrl)
        }?.downloadUrl

        return AppReleaseInfo(
            tagName = tagName,
            version = normalizedVersion,
            releaseNotes = body,
            htmlUrl = htmlUrl,
            apkName = apk.name,
            apkDownloadUrl = apk.downloadUrl,
            apkSizeBytes = apk.sizeBytes,
            sha256SumsUrl = shaUrl,
        )
    }

    /**
     * 从标准 `SHA256SUMS.txt` 文本中提取目标文件名的 64 位小写 SHA-256 摘要。
     */
    fun parseSha256Sums(content: String, targetFileName: String): String? {
        val expectedBase = targetFileName.substringAfterLast('/').substringAfterLast('\\')
        if (expectedBase.isEmpty()) return null
        for (rawLine in content.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val match = SHA256_LINE_REGEX.matchEntire(line) ?: continue
            val hash = match.groupValues[1].lowercase(Locale.ROOT)
            val entryName = match.groupValues[2]
                .trim()
                .removePrefix("./")
                .substringAfterLast('/')
                .substringAfterLast('\\')
            if (entryName.equals(expectedBase, ignoreCase = true)) {
                return hash
            }
        }
        return null
    }

    /**
     * 将远端资产文件名净化为仅含安全字符的本地缓存文件名，阻断路径穿越并始终保留 `.apk` 后缀。
     */
    fun sanitizeApkFileName(rawName: String): String {
        val base = rawName.substringAfterLast('/').substringAfterLast('\\')
        val cleaned = base.replace(Regex("""[^A-Za-z0-9._-]"""), "_")
        val rawStem = if (cleaned.endsWith(".apk", ignoreCase = true)) {
            cleaned.dropLast(4)
        } else {
            cleaned
        }
        val safeStem = rawStem.trim('.').take(MAX_APK_STEM_LENGTH).ifBlank { "nndesk-update" }
        return "$safeStem.apk"
    }

    private fun matchesAbiToken(lowerFileName: String, abiToken: String): Boolean =
        lowerFileName.contains("android-$abiToken.apk") ||
            lowerFileName.contains("-$abiToken-") ||
            lowerFileName.endsWith("-$abiToken.apk") ||
            lowerFileName.contains("_${abiToken}.") ||
            lowerFileName.contains("_${abiToken}_")

    private data class ParsedVersion(
        val core: List<Int>,
        val preRelease: List<String>,
    )

    private fun parseVersion(raw: String): ParsedVersion {
        val cleaned = raw.trim().removePrefix("v").removePrefix("V").substringBefore('+')
        val coreStr = cleaned.substringBefore('-')
        val preStr = cleaned.substringAfter('-', "")
        val core = coreStr.split('.').map { part ->
            VERSION_PART_REGEX.find(part.trim())?.groupValues?.get(1)?.toIntOrNull() ?: 0
        }
        val pre = if (preStr.isEmpty()) emptyList() else preStr.split('.').filter { it.isNotEmpty() }
        return ParsedVersion(core = core, preRelease = pre)
    }

    private fun comparePreRelease(a: List<String>, b: List<String>): Int {
        val len = maxOf(a.size, b.size)
        for (i in 0 until len) {
            val ap = a.getOrNull(i) ?: return -1
            val bp = b.getOrNull(i) ?: return 1
            val an = ap.toIntOrNull()
            val bn = bp.toIntOrNull()
            val cmp = when {
                an != null && bn != null -> an.compareTo(bn)
                an != null -> -1
                bn != null -> 1
                else -> ap.compareTo(bp, ignoreCase = true)
            }
            if (cmp != 0) return cmp
        }
        return 0
    }

    private const val MAX_APK_STEM_LENGTH = 116
}
