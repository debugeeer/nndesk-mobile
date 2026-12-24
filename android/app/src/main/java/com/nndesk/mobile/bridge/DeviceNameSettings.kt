// @author kongweiguang
package com.nndesk.mobile.bridge

/**
 * 保存普通偏好时解析应写回内核的本机设备名称。
 *
 * 设计原因：`saveSettings` 会整体覆盖 `settings.device_name`，必须优先沿用内核已持久化的权威名称，
 * 绝不能用 `Build.MANUFACTURER`/`Build.MODEL` 拼接值把用户改名结果冲掉；仅两者皆空时回退内核同款默认名。
 */
internal fun resolveSettingsDeviceName(coreDeviceName: String, stateDeviceName: String): String =
    coreDeviceName.trim()
        .ifEmpty { stateDeviceName.trim() }
        .ifEmpty { "nnDesk Android" }
