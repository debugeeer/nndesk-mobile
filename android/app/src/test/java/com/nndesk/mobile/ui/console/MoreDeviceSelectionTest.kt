// @author kongweiguang
package com.nndesk.mobile.ui.console

import com.nndesk.mobile.bridge.DeviceInfoItemUi
import com.nndesk.mobile.bridge.DeviceInfoKindUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** P1-08「更多」只读抽屉按端点标识响应式解析的回归测试。 */
class MoreDeviceSelectionTest {

    private fun info(
        endpointId: String,
        name: String,
        isLocal: Boolean = false,
        online: Boolean? = true,
    ) = DeviceInfoItemUi(
        endpointId = endpointId,
        name = name,
        kind = if (isLocal) DeviceInfoKindUi.LOCAL_CONTROLLER else DeviceInfoKindUi.DESKTOP_CONTROLLER,
        platform = if (isLocal) "android" else "windows",
        online = online,
        lastSeenEpochSecs = 1_733_500_000L,
        relayUrl = null,
        directAddrs = emptyList(),
        isLocal = isLocal,
    )

    @Test
    fun `selected endpoint resolves latest item reactively after update`() {
        val selectedEndpointId = "ep-remote-1"
        val other = info("ep-other", "另一台设备")
        val original = info(selectedEndpointId, "旧名称")
        val updated = info(selectedEndpointId, "改名后的设备", online = false)

        val resolved = resolveSelectedMoreDevice(selectedEndpointId, listOf(updated, other))
        assertNotNull(resolved)
        assertEquals(selectedEndpointId, resolved!!.endpointId)
        assertEquals("改名后的设备", resolved.name)
        assertFalse(resolved.online!!)
        assertEquals(selectedEndpointId, reconcileSelectedMoreEndpointId(selectedEndpointId, listOf(updated, other)))

        // 大小写不敏感匹配并返回列表中的规范端点标识。
        val canonical = resolveSelectedMoreDevice("EP-REMOTE-1", listOf(updated.copy(endpointId = "EP-REMOTE-1")))
        assertEquals("EP-REMOTE-1", canonical?.endpointId)
        assertEquals("EP-REMOTE-1", reconcileSelectedMoreEndpointId("ep-remote-1", listOf(updated.copy(endpointId = "EP-REMOTE-1"))))
    }

    @Test
    fun `removing selected item or logging out clears selection and closes sheet`() {
        val selectedEndpointId = "ep-remote-1"
        val local = info("ep-local", "本机手机", isLocal = true)
        val kept = info("ep-other", "保留设备")

        // 同步后条目消失：解析为空，reconcile 返回 null 供外层清空 selectedEndpointId 并关闭抽屉。
        assertNull(resolveSelectedMoreDevice(selectedEndpointId, listOf(local, kept)))
        assertNull(reconcileSelectedMoreEndpointId(selectedEndpointId, listOf(local, kept)))

        // 退出登录后「更多」只剩本机条目，原远端主控端选中态同样自动失效。
        assertNull(resolveSelectedMoreDevice(selectedEndpointId, listOf(local)))
        assertNull(reconcileSelectedMoreEndpointId(selectedEndpointId, listOf(local)))

        // 空列表、空白输入或未选中时均不展示抽屉。
        assertNull(resolveSelectedMoreDevice(selectedEndpointId, emptyList()))
        assertNull(resolveSelectedMoreDevice("   ", listOf(local)))
        assertNull(resolveSelectedMoreDevice(null, listOf(local)))
        assertNull(reconcileSelectedMoreEndpointId(null, listOf(local)))
        assertTrue(resolveSelectedMoreDevice("ep-local", listOf(local))?.isLocal == true)
    }
}
