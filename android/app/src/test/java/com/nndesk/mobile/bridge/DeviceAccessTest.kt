// @author kongweiguang
package com.nndesk.mobile.bridge

import com.nndesk.mobile.core.MobileAuthKind
import com.nndesk.mobile.core.MobileCoreRuntime
import com.nndesk.mobile.core.MobileException
import com.nndesk.mobile.core.MobileRemoteSession
import com.nndesk.mobile.core.MobileSessionSnapshot
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.mockito.Answers
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`

class DeviceAccessTest {
    private val device = DeviceCardUi(deviceId = "desk", endpointId = "Node", name = "Studio")

    /** 离线发现记录允许匹配会话读取目录，另一台设备的连接不能打开门禁。 */
    @Test fun staleHeartbeatUsesOnlyMatchingSession() {
        val state = MutableStateFlow(ConsoleUiState(activeSessionEndpointId = "node"))
        var calls = 0
        fun refresh() = refreshDeviceCatalog(CoroutineScope(Dispatchers.Unconfined), state, device, { calls++; emptyList() }, { throw it })
        refresh()
        assertTrue(state.value.deviceApps.getValue("node").hasLoadedOnce)
        state.value = state.value.copy(activeSessionEndpointId = "other")
        refresh()
        assertEquals(1, calls)
        assertNotNull(state.value.deviceApps.getValue("node").errorMessage)
    }

    /** 已确认的 6 位密码模式随凭据保存，新手工输入才清除旧模式。 */
    @Test fun confirmedSixDigitPasswordKindSurvivesUntilCredentialChanges() {
        val cache = DeviceCredentialCache()
        cache.remember(device, "123456")
        assertNull(cache.authKind(device.deviceId, device.endpointId))
        cache.confirmed(device, "123456", MobileAuthKind.UNATTENDED_PASSWORD)
        assertEquals(
            MobileAuthKind.UNATTENDED_PASSWORD,
            cache.authKind(device.deviceId, device.endpointId),
        )
        cache.remember(device, "654321")
        assertNull(cache.authKind(device.deviceId, device.endpointId))
    }

    /** 一次性电源指令仅在成功后记录快照中的获胜模式，失败不会污染后续智能协商。 */
    @Test fun oneShotPowerCachesWinningAuthKindOnlyAfterSuccess() = runTest {
        val failPower = AtomicBoolean(false)
        val snapshot = mock(MobileSessionSnapshot::class.java)
        `when`(snapshot.authKind).thenReturn(MobileAuthKind.UNATTENDED_PASSWORD)
        val session = mock(MobileRemoteSession::class.java) { invocation ->
            when (invocation.method.name) {
                "snapshot" -> snapshot
                "sendPowerAction" -> {
                    if (failPower.get()) throw IllegalStateException("denied")
                    null
                }
                else -> Answers.RETURNS_DEFAULTS.answer(invocation)
            }
        }
        val runtime = mock(MobileCoreRuntime::class.java) { invocation ->
            if (invocation.method.name == "connectSession") {
                session
            } else {
                Answers.RETURNS_DEFAULTS.answer(invocation)
            }
        }

        val cache = DeviceCredentialCache()
        cache.remember(device, "123456")
        assertNull(cache.authKind(device.deviceId, device.endpointId))
        RustSystemHelpers.executeOneShotPower(runtime, device, RemotePowerCommand.LOCK_SCREEN, "123456", cache)
        assertEquals(
            MobileAuthKind.UNATTENDED_PASSWORD,
            cache.authKind(device.deviceId, device.endpointId),
        )

        val failedCache = DeviceCredentialCache()
        failedCache.remember(device, "123456")
        failPower.set(true)
        try {
            RustSystemHelpers.executeOneShotPower(runtime, device, RemotePowerCommand.LOCK_SCREEN, "123456", failedCache)
            fail("电源指令失败应向调用方传播")
        } catch (_: IllegalStateException) {
            // 预期失败路径；下面的空模式断言证明没有把未确认结果写入缓存。
        }
        assertNull(failedCache.authKind(device.deviceId, device.endpointId))
    }

    /** 分类在连接边界处理，目录失败停止自动刷新且只要求失败设备重新授权。 */
    @Test fun rejectedCatalogRequestEvictsOnlySubmittedCredential() {
        val cache = DeviceCredentialCache()
        val other = device.copy(deviceId = "other")
        cache.remember(device, "old")
        cache.remember(other, "old")
        cache.rejected("desk", "node", "old", IllegalStateException("network timeout"))
        assertEquals(2, cache.credentials.value.size)
        cache.remember(device, "new")
        cache.rejected("desk", "node", "old", IllegalStateException("验证码错误"))
        assertEquals("new", cache.credentials.value["desk" to "node"])
        val state = MutableStateFlow(ConsoleUiState(activeSessionEndpointId = "node"))
        refreshDeviceCatalog(CoroutineScope(Dispatchers.Unconfined), state, device,
            fetch = { throw MobileException.AuthFailed("denied") },
            onFailure = { cache.rejected("desk", "NODE", "new", it) })
        assertEquals(mapOf(("other" to "node") to "old"), cache.credentials.value)
        assertFalse(state.value.deviceApps.getValue("node").needsAutomaticRefresh(false))
        assertTrue(isDeviceAuthenticationError(IllegalArgumentException("验证码已过期")))
        cache.retain(listOf(other.copy(endpointId = "replaced")))
        assertTrue(cache.credentials.value.isEmpty())
    }

    /** 同账号接管冲突及真实策略拒绝文案不属于凭据认证失败，不得清除已缓存凭据与模式。 */
    @Test fun takeoverConflictPolicyReasonsDoNotEvictCachedCredentials() {
        val cache = DeviceCredentialCache()
        cache.remember(device, "123456", MobileAuthKind.UNATTENDED_PASSWORD)

        val policyErrors = listOf(
            MobileException.SessionTakeoverConflict(
                holderName = "Office-PC",
                takeoverAllowed = true,
                reason = "SessionConflict { active_kind: Desktop }",
            ),
            MobileException.SessionTakeoverConflict(
                holderName = "Office-PC",
                takeoverAllowed = false,
                reason = "被控端未开启同账号接管或当前设备非同账号受信任设备，禁止接管",
            ),
            MobileException.SessionTakeoverConflict(
                holderName = "Guest-PC",
                takeoverAllowed = false,
                reason = "当前占用交互桌面的会话不属于同账号受信任设备，禁止抢占",
            ),
        )

        for (err in policyErrors) {
            assertFalse(
                "SessionTakeoverConflict 不应误判为认证错误: ${err.reason}",
                isDeviceAuthenticationError(err),
            )
            cache.rejected(device.deviceId, device.endpointId, "123456", err)
            assertEquals("123456", cache.credentials.value[device.deviceId to "node"])
            assertEquals(
                MobileAuthKind.UNATTENDED_PASSWORD,
                cache.authKind(device.deviceId, device.endpointId),
            )
        }
    }
}
