// @author kongweiguang
package com.nndesk.mobile.ui.console

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import com.nndesk.mobile.bridge.DeviceCardUi
import com.nndesk.mobile.theme.NnDeskTheme

/**
 * 离线设备点击受限操作时显示的非破坏提示行。
 */
@Composable
internal fun OfflineActionHintRow(hint: String, onDismiss: () -> Unit) {
    val colors = NnDeskTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(NnDeskTheme.shapes.ctrl)
            .background(colors.surface)
            .border(1.dp, colors.border, NnDeskTheme.shapes.ctrl)
            .clickable(onClick = onDismiss)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = hint,
            style = NnDeskTheme.typography.sm,
            color = colors.muted,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = "知道了",
            style = NnDeskTheme.typography.xs,
            color = colors.accent,
        )
    }
}

/**
 * Wake-on-LAN 网卡物理地址配置弹框。
 */
@Composable
internal fun WolConfigurationDialog(
    device: DeviceCardUi,
    submitting: Boolean = false,
    errorMessage: String? = null,
    onSave: (mac: String, broadcast: String) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = NnDeskTheme.colors
    var mac by rememberSaveable(device.deviceId) { mutableStateOf(device.macAddress.orEmpty()) }
    var broadcast by rememberSaveable(device.deviceId) {
        mutableStateOf(device.broadcastAddr ?: "255.255.255.255")
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.surface,
        shape = NnDeskTheme.shapes.card,
        title = {
            Text("配置远程开机 (WoL)", style = NnDeskTheme.typography.heading, color = colors.foreground)
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "填写「${device.name}」有线网卡物理地址，用于同局域网发送魔术包开机。",
                    style = NnDeskTheme.typography.xs,
                    color = colors.muted,
                )
                OutlinedTextField(
                    value = mac,
                    onValueChange = { mac = it },
                    singleLine = true,
                    label = { Text("网卡 MAC 地址") },
                    placeholder = { Text("AA:BB:CC:DD:EE:FF") },
                    textStyle = NnDeskTheme.typography.monoSm.copy(color = colors.foreground),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = broadcast,
                    onValueChange = { broadcast = it },
                    singleLine = true,
                    label = { Text("广播地址") },
                    placeholder = { Text("255.255.255.255") },
                    textStyle = NnDeskTheme.typography.monoSm.copy(color = colors.foreground),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (!errorMessage.isNullOrBlank()) {
                    Text(
                        text = errorMessage,
                        style = NnDeskTheme.typography.xs,
                        color = colors.danger,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !submitting,
                onClick = { onSave(mac, broadcast) },
            ) {
                Text(
                    text = if (submitting) "保存中…" else "保存",
                    style = NnDeskTheme.typography.bodyMedium,
                    color = if (submitting) colors.subtle else colors.accent,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消", style = NnDeskTheme.typography.bodyMedium, color = colors.muted)
            }
        },
    )
}

/**
 * 格式化离线最后可见相对时间。
 */
internal fun formatOfflineRelative(lastSeenEpochSecs: Long?): String? {
    val seen = lastSeenEpochSecs ?: return null
    val nowSecs = System.currentTimeMillis() / 1000L
    val delta = (nowSecs - seen).coerceAtLeast(0L)
    return when {
        delta < 60L -> "刚刚"
        delta < 3600L -> "${delta / 60L}m前"
        delta < 86_400L -> "${delta / 3600L}h前"
        else -> "${delta / 86_400L}d前"
    }
}
