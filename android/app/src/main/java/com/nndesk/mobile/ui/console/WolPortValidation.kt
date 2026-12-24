// @author kongweiguang
package com.nndesk.mobile.ui.console

/** Wake-on-LAN 默认 UDP 端口。 */
internal const val WOL_DEFAULT_PORT = 9
internal const val WOL_PORT_RANGE_ERROR = "端口需为 1–65535 之间的整数"

/** 为已保存设备生成端口草稿；缺失或历史脏值一律回退默认 `9`。 */
internal fun defaultWolPortDraft(port: Int?): String =
    port?.takeIf { it in 1..65535 }?.toString() ?: WOL_DEFAULT_PORT.toString()

/** 解析 UDP 端口草稿：留空沿用产品默认 9，其他内容必须为 `1..65535` 的十进制整数。 */
internal fun parseWolPortDraft(raw: String): Int? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return WOL_DEFAULT_PORT
    return trimmed.toIntOrNull()?.takeIf { it in 1..65535 }
}
