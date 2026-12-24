// @author kongweiguang
package com.nndesk.mobile.ui.console

import com.nndesk.mobile.bridge.DeviceInfoItemUi

/**
 * 按端点标识从当前「更多」列表实时解析选中项。
 *
 * 设计原因：列表选中态只保存 `endpointId`，避免持有会被同步/改名刷新的旧快照对象；
 * 条目名称或状态更新后抽屉自动显示最新数据，条目消失时返回 null 触发自动关闭。
 */
internal fun resolveSelectedMoreDevice(
    selectedEndpointId: String?,
    moreDevices: List<DeviceInfoItemUi>,
): DeviceInfoItemUi? {
    val target = selectedEndpointId?.trim().orEmpty()
    if (target.isEmpty()) return null
    return moreDevices.firstOrNull { it.endpointId.equals(target, ignoreCase = true) }
}

/**
 * 计算下一帧应保留的选中端点标识：条目被移除或列表清空时返回 null，让外层清空选中态并关闭抽屉。
 */
internal fun reconcileSelectedMoreEndpointId(
    selectedEndpointId: String?,
    moreDevices: List<DeviceInfoItemUi>,
): String? = resolveSelectedMoreDevice(selectedEndpointId, moreDevices)?.endpointId
