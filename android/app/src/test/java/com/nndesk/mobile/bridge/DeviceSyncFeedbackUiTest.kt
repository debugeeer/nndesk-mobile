// @author kongweiguang
package com.nndesk.mobile.bridge

import com.nndesk.mobile.bridge.RustCoreMappers.toUiInfo
import com.nndesk.mobile.core.MobileDeviceInfoItem
import com.nndesk.mobile.core.MobileDeviceInfoKind
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wave 3 Android 设备同步反馈回归测试：
 * 1. `isSameAccountTrusted` 严格解耦于 `ACCOUNT_SYNC` 来源；
 * 2. 「更多」只读设备映射保留平台/类型/本机标记且不携带 `deviceId` 或变更入口；
 * 3. 0 台远端主机时仍保留本机手机只读条目，退出登录立即清除旧账号主控端；
 * 4. 服务端拒绝写操作时返回可读错误并保留旧状态，绝不乐观翻转成功。
 */
class DeviceSyncFeedbackUiTest {

    @Test
    fun `account sync provenance alone never grants passwordless trust`() {
        val accountSyncedUntrusted = DeviceCardUi(
            deviceId = "dev-1",
            endpointId = "ep-1",
            name = "Legacy Synced Host",
            reachability = DeviceReachability.ONLINE,
            discoverySource = DiscoverySourceUi.ACCOUNT_SYNC,
            sameAccountTrusted = false,
        )
        assertFalse(accountSyncedUntrusted.isSameAccountTrusted)
        assertTrue(
            requiresCredentialForQuickLaunch(
                device = accountSyncedUntrusted,
                cachedCredential = null,
                hasActiveSession = false,
            ),
        )

        val explicitlyTrusted = accountSyncedUntrusted.copy(sameAccountTrusted = true)
        assertTrue(explicitlyTrusted.isSameAccountTrusted)
        assertFalse(
            requiresCredentialForQuickLaunch(
                device = explicitlyTrusted,
                cachedCredential = null,
                hasActiveSession = false,
            ),
        )
    }

    @Test
    fun `maps read only more device info preserving platform kind and local flag`() {
        val core = MobileDeviceInfoItem(
            endpointId = "local-endpoint-1",
            name = "Pixel 9 Pro",
            kind = MobileDeviceInfoKind.LOCAL_CONTROLLER,
            platform = "android",
            online = true,
            lastSeenUnixSecs = 1_733_500_000L,
            relayUrl = "  https://relay.example.com  ",
            directAddrs = listOf(" 192.168.31.42:11204 ", "", "   "),
            isLocal = true,
        )
        val ui = core.toUiInfo()
        assertEquals("local-endpoint-1", ui.endpointId)
        assertEquals("Pixel 9 Pro", ui.name)
        assertEquals(DeviceInfoKindUi.LOCAL_CONTROLLER, ui.kind)
        assertEquals("android", ui.platform)
        assertEquals(true, ui.online)
        assertEquals(1_733_500_000L, ui.lastSeenEpochSecs)
        assertEquals("https://relay.example.com", ui.relayUrl)
        assertEquals(listOf("192.168.31.42:11204"), ui.directAddrs)
        assertTrue(ui.isLocal)
        assertEquals("本机 · 手机", ui.kindLabel())
        assertEquals("Android", ui.platformLabel())

        val controller = core.copy(
            kind = MobileDeviceInfoKind.BROWSER_CONTROLLER,
            platform = "windows",
            relayUrl = "   ",
            isLocal = false,
        ).toUiInfo()
        assertEquals(DeviceInfoKindUi.BROWSER_CONTROLLER, controller.kind)
        assertEquals("浏览器主控端", controller.kindLabel())
        assertEquals("Windows", controller.platformLabel())
        assertEquals(null, controller.relayUrl)
        assertFalse(controller.isLocal)

        assertEquals("iOS", controller.copy(platform = "ios").platformLabel())
        assertEquals("macOS", controller.copy(platform = "macos").platformLabel())
        assertEquals("Linux", controller.copy(platform = "linux").platformLabel())
        assertEquals("未知", controller.copy(platform = "plan9").platformLabel())
        assertEquals("桌面主控端", controller.copy(kind = DeviceInfoKindUi.DESKTOP_CONTROLLER).kindLabel())
        assertEquals("手机主控端", controller.copy(kind = DeviceInfoKindUi.MOBILE_CONTROLLER).kindLabel())
        assertEquals("主控端", controller.copy(kind = DeviceInfoKindUi.UNKNOWN_CONTROLLER).kindLabel())
    }

    @Test
    fun `device info model stays strictly read only without deviceId or action capabilities`() {
        // Compose @Immutable 会生成 `$stable` 合成字段，过滤后只核对业务字段集合。
        val fieldNames = DeviceInfoItemUi::class.java.declaredFields
            .map { it.name }
            .filterNot { it == "\$stable" }
            .toSet()
        assertFalse(fieldNames.any { it.equals("deviceId", ignoreCase = true) })
        assertEquals(
            setOf(
                "endpointId",
                "name",
                "kind",
                "platform",
                "online",
                "lastSeenEpochSecs",
                "relayUrl",
                "directAddrs",
                "isLocal",
            ),
            fieldNames,
        )
        val forbiddenTokens = listOf(
            "connect",
            "viewOnly",
            "file",
            "terminal",
            "portForward",
            "wol",
            "favorite",
            "rename",
            "delete",
            "openSession",
        )
        val declaredMethodNames = DeviceInfoItemUi::class.java.declaredMethods.map { it.name }
        for (methodName in declaredMethodNames) {
            for (token in forbiddenTokens) {
                assertFalse(
                    "DeviceInfoItemUi 不应暴露能力入口：$methodName",
                    methodName.contains(token, ignoreCase = true),
                )
            }
        }
    }

    @Test
    fun `more devices keeps local phone even with zero remote hosts and logout drops stale controllers`() = runTest {
        val localPhone = DeviceInfoItemUi(
            endpointId = "local-phone",
            name = "Pixel 9 Pro",
            kind = DeviceInfoKindUi.LOCAL_CONTROLLER,
            platform = "android",
            online = true,
            lastSeenEpochSecs = 1_733_500_000L,
            relayUrl = null,
            directAddrs = emptyList(),
            isLocal = true,
        )
        val emptyHostBridge = FakeConsoleBridge(
            ConsoleUiState(devices = emptyList(), moreDevices = listOf(localPhone)),
        )
        assertTrue(emptyHostBridge.state.value.devices.isEmpty())
        assertEquals(listOf(localPhone), emptyHostBridge.state.value.moreDevices)
        assertTrue(emptyHostBridge.state.value.moreDevices.any { it.isLocal })

        val previewBridge = FakeConsoleBridge()
        assertTrue(previewBridge.state.value.moreDevices.any { it.isLocal })
        assertTrue(previewBridge.state.value.moreDevices.any { !it.isLocal })

        previewBridge.logoutAccount()
        assertTrue(previewBridge.state.value.moreDevices.isNotEmpty())
        assertTrue(previewBridge.state.value.moreDevices.all { it.isLocal })
    }

    @Test
    fun `server mutation failure returns readable error and preserves previous device state`() = runTest {
        val bridge = FakeConsoleBridge()
        val previousDevices = bridge.state.value.devices
        val target = previousDevices.first()
        val rejection = "服务端拒绝：设备名称已存在"

        bridge.forcedMutationError = rejection
        val renameResult = bridge.renameDevice(target.deviceId, "被拒绝的新名称")
        assertTrue(renameResult is DeviceMutationResultUi.Failure)
        assertEquals(rejection, (renameResult as DeviceMutationResultUi.Failure).message)
        assertEquals(previousDevices, bridge.state.value.devices)
        assertTrue(bridge.state.value.bannerIsError)
        assertEquals(rejection, bridge.state.value.bannerMessage)

        val favoriteResult = bridge.setDeviceFavorite(target.deviceId, !target.favorite)
        assertTrue(favoriteResult is DeviceMutationResultUi.Failure)
        assertEquals(previousDevices, bridge.state.value.devices)

        val wolResult = bridge.configureDeviceWol(target.deviceId, "AA:BB:CC:DD:EE:FF", "255.255.255.255", 9)
        assertTrue(wolResult is DeviceMutationResultUi.Failure)
        assertEquals(previousDevices, bridge.state.value.devices)

        val deleteResult = bridge.deleteDevice(target.deviceId)
        assertTrue(deleteResult is DeviceMutationResultUi.Failure)
        assertTrue(bridge.state.value.devices.any { it.deviceId == target.deviceId })
        assertEquals(previousDevices, bridge.state.value.devices)

        bridge.forcedMutationError = null
        val success = bridge.renameDevice(target.deviceId, "恢复成功名称")
        assertEquals(DeviceMutationResultUi.Success, success)
        assertEquals(
            "恢复成功名称",
            bridge.state.value.devices.first { it.deviceId == target.deviceId }.name,
        )
        assertFalse(bridge.state.value.bannerIsError)
    }
}
