// @author kongweiguang
package com.nndesk.mobile.bridge

import com.nndesk.mobile.core.MobileAuthKind
import com.nndesk.mobile.core.MobileConnectRequest
import com.nndesk.mobile.core.MobileDeviceOs
import com.nndesk.mobile.core.MobileException
import com.nndesk.mobile.core.MobileHostCapabilities
import com.nndesk.mobile.core.MobileInteractionMode
import com.nndesk.mobile.core.MobileQualityPreset
import com.nndesk.mobile.core.MobileRemoteSessionInterface
import com.nndesk.mobile.core.MobileSessionPhase
import com.nndesk.mobile.core.MobileSessionSnapshot
import com.nndesk.mobile.core.MobileTelemetry
import com.nndesk.mobile.core.MobileTransportPath
import com.nndesk.mobile.service.AudioHardware
import com.nndesk.mobile.service.CaptureSource
import com.nndesk.mobile.service.PlaybackSink
import com.nndesk.mobile.service.SessionAudioPump
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Answers
import org.mockito.Mockito.mock

/**
 * 针对 [RustSessionControllerAdapter] 同账号会话接管状态机的 JVM 单元测试：
 * 1. 验证建链抛出 `SessionTakeoverConflict(takeoverAllowed = true)` 后写入 `takeoverConflict`；
 * 2. 验证 `reconnectWithTakeover()` 仅单次发送 `forceTakeover = true` 且连续调用只发起一次；
 * 3. 验证接管失败后调用普通 `reconnect()` 严格保持 `forceTakeover = false`；
 * 4. 验证 `takeoverAllowed = false` 或非 `FAILED` 态调用 `reconnectWithTakeover()` 为空操作。
 */
class RustSessionTakeoverTest {

    /** 验证允许接管冲突 -> 单飞显式接管失败 -> 普通重连自动还原 `forceTakeover = false`。 */
    @Test
    fun `takeover conflict exposes state coalesces reconnectWithTakeover and resets forceTakeover on plain reconnect`() {
        val requests = CopyOnWriteArrayList<MobileConnectRequest>()
        val attempt = AtomicInteger(0)
        val takeoverEntered = CountDownLatch(1)
        val takeoverRelease = CountDownLatch(1)
        val conflictReason = "当前会话正由 Office-PC 占用，确认后可接管"

        val adapter = createAdapter(
            connectSessionFn = { req, _ ->
                requests += req
                when (attempt.incrementAndGet()) {
                    1 -> throw MobileException.SessionTakeoverConflict(
                        holderName = "Office-PC",
                        takeoverAllowed = true,
                        reason = conflictReason,
                    )
                    2 -> {
                        takeoverEntered.countDown()
                        assertTrue(takeoverRelease.await(3, TimeUnit.SECONDS))
                        throw MobileException.Network("接管重连网络超时")
                    }
                    else -> mockStreamingSession(handle = 700L + attempt.get())
                }
            },
        )

        try {
            waitUntil { adapter.state.value.phase == SessionLifecyclePhase.FAILED }
            assertEquals(1, requests.size)
            assertFalse(requests[0].forceTakeover)
            assertEquals(
                SessionTakeoverConflictUi(
                    holderName = "Office-PC",
                    takeoverAllowed = true,
                    reason = conflictReason,
                ),
                adapter.state.value.takeoverConflict,
            )
            assertEquals(conflictReason, adapter.state.value.errorMessage)

            // 连续触发两次显式接管：首次调用同步切至 CONNECTING 并清空冲突态，第二次必须为空操作。
            adapter.reconnectWithTakeover()
            adapter.reconnectWithTakeover()
            assertTrue(takeoverEntered.await(3, TimeUnit.SECONDS))
            assertEquals(2, requests.size)
            assertTrue(requests[1].forceTakeover)
            assertNull(adapter.state.value.takeoverConflict)

            takeoverRelease.countDown()
            waitUntil {
                adapter.state.value.phase == SessionLifecyclePhase.FAILED &&
                    adapter.state.value.errorMessage == "接管重连网络超时"
            }
            assertNull(adapter.state.value.takeoverConflict)

            // 接管失败后用户点击普通「重新连接」，不得继承前一次的 forceTakeover = true。
            adapter.reconnect()
            waitUntil { adapter.state.value.phase == SessionLifecyclePhase.STREAMING }
            assertEquals(3, requests.size)
            assertFalse(requests[2].forceTakeover)
            assertNull(adapter.state.value.takeoverConflict)
        } finally {
            takeoverRelease.countDown()
            adapter.disconnect()
        }
    }

    /** 验证策略拒绝（`takeoverAllowed = false`）或非 `FAILED` 态下 `reconnectWithTakeover()` 不发起重连。 */
    @Test
    fun `reconnectWithTakeover is no-op when takeover disallowed or session not failed`() {
        val requests = CopyOnWriteArrayList<MobileConnectRequest>()
        val attempt = AtomicInteger(0)
        val deniedReason = "当前占用交互桌面的会话不属于同账号受信任设备，禁止抢占"

        val adapter = createAdapter(
            connectSessionFn = { req, _ ->
                requests += req
                if (attempt.incrementAndGet() == 1) {
                    throw MobileException.SessionTakeoverConflict(
                        holderName = "Guest-PC",
                        takeoverAllowed = false,
                        reason = deniedReason,
                    )
                }
                mockStreamingSession(handle = 800L + attempt.get())
            },
        )

        try {
            waitUntil { adapter.state.value.phase == SessionLifecyclePhase.FAILED }
            assertEquals(
                SessionTakeoverConflictUi(
                    holderName = "Guest-PC",
                    takeoverAllowed = false,
                    reason = deniedReason,
                ),
                adapter.state.value.takeoverConflict,
            )

            adapter.reconnectWithTakeover()
            assertEquals(1, requests.size)
            assertEquals(SessionLifecyclePhase.FAILED, adapter.state.value.phase)
            assertEquals(false, adapter.state.value.takeoverConflict?.takeoverAllowed)

            // 普通重连恢复 STREAMING 后调用 reconnectWithTakeover() 同样必须为空操作。
            adapter.reconnect()
            waitUntil { adapter.state.value.phase == SessionLifecyclePhase.STREAMING }
            assertEquals(2, requests.size)
            assertFalse(requests[1].forceTakeover)

            adapter.reconnectWithTakeover()
            assertEquals(2, requests.size)
            assertEquals(SessionLifecyclePhase.STREAMING, adapter.state.value.phase)
        } finally {
            adapter.disconnect()
        }
    }

    /** 构造隔离的适配器测试实例，关闭硬件音频并注入脚本化建链回调。 */
    private fun createAdapter(
        connectSessionFn: suspend (MobileConnectRequest, com.nndesk.mobile.core.MobileSessionListener) -> MobileRemoteSessionInterface,
    ): RustSessionControllerAdapter =
        RustSessionControllerAdapter(
            runtime = null,
            connectRequest = MobileConnectRequest(
                ticketOrEndpoint = "ep-takeover-test",
                deviceId = "dev-takeover",
                directAddrs = emptyList(),
                relayUrl = null,
                authKind = MobileAuthKind.TRUSTED_PEER,
                credential = "",
                initialInteractionMode = MobileInteractionMode.MOUSE_POINTER,
                qualityPreset = MobileQualityPreset.AUTO,
                targetFps = 60,
                audioEnabled = false,
                maxScreenFps = 60,
                allowUnattendedFallback = false,
                forceTakeover = false,
            ),
            initialDisplayName = "Studio-PC",
            initialDeviceId = "dev-takeover",
            defaultLandscape = true,
            clipboardBridge = null,
            onForegroundStateChanged = { _, _, _ -> },
            onSessionClosed = {},
            connectSessionFn = connectSessionFn,
            attachVideoSurfaceFn = { _, _, _, _ -> 1L },
            detachVideoSurfaceFn = { _, _ -> },
            audioPump = SessionAudioPump(
                pullPlaybackPcm16 = { _, _, _ -> 0 },
                pushMicPcm16 = { _, _, _ -> false },
                hardware = NoOpAudioHardware,
            ),
        )

    /** 创建返回 `STREAMING` 快照的最小会话替身，避免依赖完整 JNI 运行时。 */
    private fun mockStreamingSession(handle: Long): MobileRemoteSessionInterface {
        val snap = MobileSessionSnapshot(
            sessionId = "sid-$handle",
            phase = MobileSessionPhase.STREAMING,
            reconnectAttempt = 0,
            targetEndpoint = "ep-takeover-test",
            remoteHostName = "Studio-PC",
            remoteOs = MobileDeviceOs.WINDOWS,
            grantedFullControl = true,
            interactionMode = MobileInteractionMode.MOUSE_POINTER,
            qualityPreset = MobileQualityPreset.AUTO,
            targetFps = 60,
            videoWidth = 1920,
            videoHeight = 1080,
            activeDisplayId = 0,
            displays = emptyList(),
            adaptiveDisplayEnabled = false,
            adaptiveVirtualDisplayId = null,
            forceRelay = false,
            localAudioMuted = true,
            micPassthroughEnabled = false,
            hostAudioMuted = false,
            privacyCurtainEnabled = false,
            autoLockOnDisconnect = false,
            capabilities = MobileHostCapabilities(
                supportsPrivacyScreen = true,
                supportsHostMute = true,
                supportsVirtualDisplay = true,
                supportsCtrlAltDel = true,
                supportsSystemAudio = true,
                supportsClipboard = true,
                supportsMicPassthrough = true,
                supportsDisplayScaleSwitch = true,
                supportsRemoteTerminal = true,
                supportsMobileViewportFit = true,
                missingPermissions = emptyList(),
            ),
            telemetry = MobileTelemetry(
                pathKind = MobileTransportPath.DIRECT_LAN,
                rttMs = 6,
                fps = 60f,
                bitrateKbps = 4500,
                encodeMs = 2f,
                decodeMs = 2f,
                frameDelayMs = 8f,
                packetLossPct = 0f,
                codecName = "HEVC",
                hwAccelerated = true,
            ),
            adjustmentReasons = emptyList(),
            lastError = null,
            authKind = MobileAuthKind.TRUSTED_PEER,
        )
        return mock(MobileRemoteSessionInterface::class.java) { invocation ->
            when (invocation.method.name) {
                "nativeHandle" -> handle
                "sessionMediaHandle" -> handle.toULong()
                "snapshot" -> snap
                else -> Answers.RETURNS_DEFAULTS.answer(invocation)
            }
        }
    }

    /** 有界等待异步状态流收敛，超时直接失败以便精准定位阻塞点。 */
    private fun waitUntil(timeoutMs: Long = 3_000L, predicate: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            if (predicate()) return
            Thread.sleep(10L)
        }
        assertTrue("条件未在 ${timeoutMs}ms 内满足", predicate())
    }

    private object NoOpAudioHardware : AudioHardware {
        override fun openTrack(sampleRate: Int, framesPer10ms: Int): PlaybackSink? = null
        override fun openRecord(sampleRate: Int, framesPer10ms: Int): CaptureSource? = null
    }
}
