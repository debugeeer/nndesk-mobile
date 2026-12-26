// @author kongweiguang
package com.nndesk.mobile.ui.console

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nndesk.mobile.BuildConfig
import com.nndesk.mobile.NnDeskApplication
import com.nndesk.mobile.service.AppUpdateUiState
import com.nndesk.mobile.theme.NnDeskTheme
import com.nndesk.mobile.ui.components.OutlineActionButton
import com.nndesk.mobile.ui.components.PrimaryActionButton
import java.util.Locale

/**
 * Tab 3「我的」应用内版本更新卡片：
 * 支持检查 GitHub Releases 最新版、按架构下载 APK、SHA-256 校验并调起系统安装器覆盖升级。
 */
@Composable
fun AppUpdateCard(
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val updateManager = remember(context) {
        (context.applicationContext as? NnDeskApplication)?.appUpdateManager
    } ?: return
    val updateState by updateManager.state.collectAsStateWithLifecycle()

    LifecycleResumeEffect(updateManager) {
        updateManager.refreshInstallPermissionStatus()
        onPauseOrDispose { }
    }

    val colors = NnDeskTheme.colors
    val shapes = NnDeskTheme.shapes

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shapes.card)
            .background(colors.surface)
            .border(1.dp, colors.border, shapes.card)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "版本与在线更新",
                    style = NnDeskTheme.typography.heading,
                    color = colors.foreground,
                )
                Text(
                    text = "当前版本 v${BuildConfig.VERSION_NAME}",
                    style = NnDeskTheme.typography.xs,
                    color = colors.subtle,
                )
            }
            if (updateState is AppUpdateUiState.Idle ||
                updateState is AppUpdateUiState.UpToDate ||
                updateState is AppUpdateUiState.Error
            ) {
                OutlineActionButton(
                    text = "检查更新",
                    onClick = updateManager::checkForUpdate,
                )
            }
        }

        when (val state = updateState) {
            AppUpdateUiState.Idle -> {
                Text(
                    text = "可在线检查 GitHub Release 新版本并校验 SHA-256 后直接覆盖升级。",
                    style = NnDeskTheme.typography.xs,
                    color = colors.muted,
                )
            }

            AppUpdateUiState.Checking -> {
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth(),
                    color = colors.accent,
                    trackColor = colors.surfaceSubtle,
                )
                Text(
                    text = "正在检查最新版本…",
                    style = NnDeskTheme.typography.xs,
                    color = colors.muted,
                )
            }

            is AppUpdateUiState.UpToDate -> {
                Text(
                    text = "当前已是最新版本（v${state.currentVersion}）",
                    style = NnDeskTheme.typography.xs,
                    color = colors.success,
                )
            }

            is AppUpdateUiState.Available -> {
                val release = state.release
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(shapes.ctrl)
                        .background(colors.surfaceSubtle)
                        .border(1.dp, colors.border, shapes.ctrl)
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = "发现新版本 ${release.tagName}",
                        style = NnDeskTheme.typography.bodyMedium,
                        color = colors.accent,
                    )
                    val sizeText = if (release.apkSizeBytes > 0L) {
                        " · ${formatApkSize(release.apkSizeBytes)}"
                    } else {
                        ""
                    }
                    Text(
                        text = "${release.apkName}$sizeText",
                        style = NnDeskTheme.typography.monoXs,
                        color = colors.subtle,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (release.releaseNotes.isNotBlank()) {
                        Text(
                            text = release.releaseNotes,
                            style = NnDeskTheme.typography.xs,
                            color = colors.muted,
                            maxLines = 6,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    PrimaryActionButton(
                        text = "立即下载更新",
                        onClick = { updateManager.downloadUpdate(release) },
                        modifier = Modifier.weight(1f),
                    )
                    OutlineActionButton(
                        text = "浏览器打开",
                        onClick = { updateManager.openReleasePage(context, release.htmlUrl) },
                    )
                }
            }

            is AppUpdateUiState.Downloading -> {
                val progress = if (state.totalBytes > 0L) {
                    (state.downloadedBytes.toFloat() / state.totalBytes.toFloat()).coerceIn(0f, 1f)
                } else {
                    null
                }
                if (progress != null) {
                    LinearProgressIndicator(
                        progress = { progress },
                        modifier = Modifier.fillMaxWidth(),
                        color = colors.accent,
                        trackColor = colors.surfaceSubtle,
                    )
                } else {
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth(),
                        color = colors.accent,
                        trackColor = colors.surfaceSubtle,
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    val progressLabel = if (state.totalBytes > 0L) {
                        "正在下载 ${state.release.tagName}：${formatApkSize(state.downloadedBytes)} / ${formatApkSize(state.totalBytes)}"
                    } else {
                        "正在下载 ${state.release.tagName}：${formatApkSize(state.downloadedBytes)}"
                    }
                    Text(
                        text = progressLabel,
                        style = NnDeskTheme.typography.xs,
                        color = colors.muted,
                        modifier = Modifier.weight(1f),
                    )
                    OutlineActionButton(
                        text = "取消",
                        onClick = updateManager::cancelDownload,
                    )
                }
            }

            is AppUpdateUiState.Verifying -> {
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth(),
                    color = colors.accent,
                    trackColor = colors.surfaceSubtle,
                )
                Text(
                    text = "正在校验安装包 SHA-256 完整性…",
                    style = NnDeskTheme.typography.xs,
                    color = colors.muted,
                )
            }

            is AppUpdateUiState.ReadyToInstall -> {
                Text(
                    text = if (state.sha256Verified) {
                        "${state.release.tagName} 已下载完成并通过 SHA-256 校验"
                    } else {
                        "${state.release.tagName} 已下载完成，可立即覆盖安装"
                    },
                    style = NnDeskTheme.typography.xs,
                    color = colors.success,
                )
                if (state.needsUnknownSourcesPermission) {
                    Text(
                        text = "请在系统设置中开启「允许安装未知应用」后返回，再点击下方「立即安装」。",
                        style = NnDeskTheme.typography.xs,
                        color = colors.warning,
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    PrimaryActionButton(
                        text = if (state.needsUnknownSourcesPermission) "前往授权并安装" else "立即安装",
                        onClick = { updateManager.installDownloadedApk(context) },
                        modifier = Modifier.weight(1f),
                    )
                    OutlineActionButton(
                        text = "重新检查",
                        onClick = updateManager::checkForUpdate,
                    )
                }
            }

            is AppUpdateUiState.Error -> {
                Text(
                    text = state.message,
                    style = NnDeskTheme.typography.xs,
                    color = colors.danger,
                )
                OutlineActionButton(
                    text = "浏览器打开 Release 页",
                    onClick = { updateManager.openReleasePage(context, state.releasePageUrl) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

private fun formatApkSize(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
    val mb = kb / 1024.0
    return String.format(Locale.US, "%.1f MB", mb)
}
