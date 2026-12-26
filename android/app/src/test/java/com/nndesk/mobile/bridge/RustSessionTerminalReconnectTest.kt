// @author kongweiguang
package com.nndesk.mobile.bridge

import android.os.Handler
import android.view.Choreographer
import android.view.Surface
import com.nndesk.mobile.core.MobileAuthKind
import com.nndesk.mobile.core.MobileConnectRequest
import com.nndesk.mobile.core.MobileDeviceOs
import com.nndesk.mobile.core.MobileDiagHealthLevel
import com.nndesk.mobile.core.MobileHostCapabilities
import com.nndesk.mobile.core.MobileInteractionMode
import com.nndesk.mobile.core.MobileLinkDiagnosis
import com.nndesk.mobile.core.MobileLinkPathMode
import com.nndesk.mobile.core.MobileLinkQualityVerdict
import com.nndesk.mobile.core.MobileLinkRootCause
import com.nndesk.mobile.core.MobileMouseButton
import com.nndesk.mobile.core.MobileNatTopologyKind
import com.nndesk.mobile.core.MobilePeerNetEnv
import com.nndesk.mobile.core.MobilePowerAction
import com.nndesk.mobile.core.MobileQualityPreset
import com.nndesk.mobile.core.MobileRemoteAppItem
import com.nndesk.mobile.core.MobileRemoteSessionInterface
import com.nndesk.mobile.core.MobileSessionListener
import com.nndesk.mobile.core.MobileSessionPhase
import com.nndesk.mobile.core.MobileSessionSnapshot
import com.nndesk.mobile.core.MobileTelemetry
import com.nndesk.mobile.core.MobileTransportPath
import com.nndesk.mobile.core.MobileVideoFrameSink
import com.nndesk.mobile.service.AudioHardware
import com.nndesk.mobile.service.CaptureSource
import com.nndesk.mobile.service.PlaybackSink
import com.nndesk.mobile.service.SessionAudioPump
import com.nndesk.mobile.ui.session.PostCompositionFramePump
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`

/**
 * 针对真实 [RustSessionControllerAdapter] 的终态死句柄重连与代次守卫 JVM 单元测试：
 * 1. 会话进入 `FAILED` 终态时立即销毁死句柄（`disconnect` + `close`）并清零 `activeNativeHandleOrNull()`；
 * 2. 点击失败卡「重新连接」用上次 [MobileConnectRequest] 走全新建连，绝不对已关闭死句柄空调 `reconnect()`；
 * 3. 旧代次监听器的迟到 `FAILED` 快照被代次守卫静默丢弃，不会污染新代次活跃会话；
 * 4. 活跃句柄调用 `reconnect()` 抛出取消异常时同样自动降级走全新建连。
 */
class RustSessionTerminalReconnectTest {

    @Test
    fun `terminal failed phase retires dead handle and reconnect opens fresh session with generation guard`() {
        val sessions = CopyOnWriteArrayList<FakeCoreSession>()
        val listeners = CopyOnWriteArrayList<MobileSessionListener>()
        val connectRequests = CopyOnWriteArrayList<MobileConnectRequest>()
        val detachedHandles = CopyOnWriteArrayList<Long>()
        val fgStates = CopyOnWriteArrayList<Boolean>()

        val request = sampleConnectRequest().copy(
            authKind = MobileAuthKind.TEMPORARY_PIN,
            credential = "123456",
            allowUnattendedFallback = true,
        )
        val adapter = RustSessionControllerAdapter(
            runtime = null,
            connectRequest = request,
            initialDisplayName = "Work-PC",
            initialDeviceId = "dev-1",
            defaultLandscape = true,
            clipboardBridge = null,
            onForegroundStateChanged = { active, _, _ -> fgStates += active },
            onSessionClosed = {},
            connectSessionFn = { req, listener ->
                connectRequests += req
                listeners += listener
                FakeCoreSession(
                    handle = 100L + sessions.size + 1,
                    authKind = MobileAuthKind.UNATTENDED_PASSWORD,
                ).apply {
                    sessionListener = listener
                    sessions += this
                }
            },
            attachVideoSurfaceFn = { _, _, _, _ -> 1L },
            detachVideoSurfaceFn = { handle, _ -> detachedHandles += handle },
            audioPump = SessionAudioPump(
                pullPlaybackPcm16 = { _, _, _ -> 0 },
                pushMicPcm16 = { _, _, _ -> false },
                hardware = NoOpHardware,
            ),
        )

        try {
            waitUntil { adapter.state.value.phase == SessionLifecyclePhase.STREAMING }
            assertEquals(1, sessions.size)
            val firstSession = sessions[0]
            val firstListener = listeners[0]
            assertEquals(101L, adapter.activeNativeHandleOrNull())
            val surface = mock(Surface::class.java)
            `when`(surface.isValid).thenReturn(true)
            adapter.attachSurface(surface, 1920, 1080)

            // 1. 推送 FAILED 终态快照 -> 立即按已挂载代次解绑 Surface、销毁死句柄，activeNativeHandle 归零，前台服务下线
            firstListener.onSessionSnapshotChanged(
                sampleSnapshot(MobileSessionPhase.FAILED, lastError = "远端失败：连接已拒绝")
                    .copy(authKind = MobileAuthKind.UNATTENDED_PASSWORD),
            )
            waitUntil { firstSession.closedCount.get() == 1 && firstSession.disconnectReasons.contains("terminal_failed") }
            assertEquals(SessionLifecyclePhase.FAILED, adapter.state.value.phase)
            assertEquals("远端失败：连接已拒绝", adapter.state.value.errorMessage)
            firstListener.onSessionError("retire cleanup must not replace the failure")
            assertEquals("远端失败：连接已拒绝", adapter.state.value.errorMessage)
            assertNull(adapter.state.value.bannerMessage)
            assertNull(adapter.activeNativeHandleOrNull())
            assertTrue(detachedHandles.contains(101L))
            assertEquals(false, fgStates.last())

            // 2. 点击失败卡片「重新连接」-> 用上次参数走全新建连，绝不对死句柄调 reconnect()
            adapter.reconnect()
            waitUntil { sessions.size == 2 && adapter.state.value.phase == SessionLifecyclePhase.STREAMING }
            assertEquals("死句柄绝不可被空调 reconnect()", 0, firstSession.reconnectCalls.get())
            assertEquals(2, connectRequests.size)
            assertEquals(
                request.copy(
                    authKind = MobileAuthKind.UNATTENDED_PASSWORD,
                    allowUnattendedFallback = false,
                ),
                connectRequests[1],
            )
            assertEquals(102L, adapter.activeNativeHandleOrNull())

            // 3. 旧代次监听器的迟到 FAILED 回调必须被 connectGeneration 守卫丢弃
            firstListener.onSessionSnapshotChanged(sampleSnapshot(MobileSessionPhase.FAILED))
            firstListener.onSessionError("stale error from dead session")
            assertEquals(SessionLifecyclePhase.STREAMING, adapter.state.value.phase)
            assertEquals(102L, adapter.activeNativeHandleOrNull())
            assertNull(adapter.state.value.bannerMessage)

            // 4. 活跃句柄调用 reconnect() 抛异常（模拟底层 cancelled）-> 自动回退为全新建连
            sessions[1].failReconnect = true
            adapter.reconnect()
            waitUntil { sessions.size == 3 && adapter.state.value.phase == SessionLifecyclePhase.STREAMING }
            assertEquals(1, sessions[1].reconnectCalls.get())
            assertEquals(103L, adapter.activeNativeHandleOrNull())

            // 5. 主动提权请求透传与 HostServiceTakeover 回执闭环
            listeners[2].onSystemControlAck("InputElevationRequired", accepted = false, detail = null)
            assertTrue(adapter.state.value.inputElevationRequired)
            adapter.requestInputElevation()
            waitUntil { sessions[2].elevationCalls.get() == 1 }
            assertTrue(adapter.state.value.inputElevationPending)
            listeners[2].onSystemControlAck("HostServiceTakeover", accepted = true, detail = null)
            assertFalse(adapter.state.value.inputElevationRequired)
            assertFalse(adapter.state.value.inputElevationPending)

            // 6. 先验证旧版主机（supportsMobileViewportFit = false）严格拦截零发包，再升格 v3 主机验证 FIFO 保序与链路诊断
            listeners[2].onSessionSnapshotChanged(sampleSnapshot(MobileSessionPhase.STREAMING, supportsWindowFit = false))
            assertFalse(adapter.state.value.capabilities.supportsMobileViewportFit)
            adapter.setMobileWindowFit(true, 412, 915, 275, false)
            adapter.adjustRemoteFontZoom(1)
            assertFalse(adapter.state.value.mobileWindowFitEnabled)
            assertEquals(0, sessions[2].windowFitCalls.get())
            assertTrue(sessions[2].fontZoomDeltas.isEmpty())

            listeners[2].onSessionSnapshotChanged(sampleSnapshot(MobileSessionPhase.STREAMING, supportsWindowFit = true))
            assertTrue(adapter.state.value.capabilities.supportsMobileViewportFit)
            adapter.setMobileWindowFit(true, 412, 915, 275, false)
            val expectedOrder = listOf(1, 1, -1, 0, 1, 0, -1, 0)
            expectedOrder.forEach { adapter.adjustRemoteFontZoom(it) }
            adapter.restoreAllRemoteWindows()
            adapter.runLinkDiagnosis()
            waitUntil {
                sessions[2].windowFitCalls.get() == 1 &&
                    sessions[2].fontZoomDeltas == expectedOrder &&
                    sessions[2].restoreAllCalls.get() == 1 &&
                    adapter.state.value.linkDiagnosis?.headline == "直连顺畅"
            }
        } finally {
            adapter.disconnect()
        }
    }

    /** connect 返回前主动推送 FAILED，验证失败句柄不安装、只回收一次，且 UI 与重试入口仍保留。 */
    @Test
    fun `failed callback before connect returns retires session without installing it`() {
        val sessions = CopyOnWriteArrayList<FakeCoreSession>()
        val connectionCounts = AtomicInteger(0)
        val snapshotCalls = AtomicInteger(0)
        val adapter = RustSessionControllerAdapter(
            runtime = null,
            connectRequest = sampleConnectRequest(),
            initialDisplayName = "Work-PC",
            initialDeviceId = "dev-early-failed",
            defaultLandscape = true,
            clipboardBridge = null,
            onForegroundStateChanged = { _, _, _ -> },
            onSessionClosed = {},
            connectSessionFn = { _, listener ->
                val session = FakeCoreSession(handle = 900L + sessions.size + 1).apply {
                    sessionListener = listener
                    snapshotProvider = {
                        snapshotCalls.incrementAndGet()
                        sampleSnapshot(MobileSessionPhase.STREAMING)
                    }
                    sessions += this
                }
                if (connectionCounts.incrementAndGet() == 1) {
                    listener.onSessionSnapshotChanged(
                        sampleSnapshot(MobileSessionPhase.FAILED, lastError = "early terminal failure"),
                    )
                }
                session
            },
            attachVideoSurfaceFn = { _, _, _, _ -> 1L },
            detachVideoSurfaceFn = { _, _ -> },
            audioPump = SessionAudioPump(
                pullPlaybackPcm16 = { _, _, _ -> 0 },
                pushMicPcm16 = { _, _, _ -> false },
                hardware = NoOpHardware,
            ),
        )

        try {
            waitUntil {
                sessions.size == 1 &&
                    sessions[0].closedCount.get() == 1 &&
                    sessions[0].disconnectReasons.contains("terminal_failed")
            }
            assertEquals(1, sessions[0].disconnectReasons.count { it == "terminal_failed" })
            assertEquals("retired listener must not install or snapshot the returned session", 0, snapshotCalls.get())
            assertNull(adapter.activeNativeHandleOrNull())
            assertEquals(SessionLifecyclePhase.FAILED, adapter.state.value.phase)
            assertEquals("early terminal failure", adapter.state.value.errorMessage)

            adapter.reconnect()
            waitUntil { sessions.size == 2 && adapter.state.value.phase == SessionLifecyclePhase.STREAMING }
            assertEquals(902L, adapter.activeNativeHandleOrNull())
        } finally {
            adapter.disconnect()
        }
    }

    /** 失败回读率先提交 FAILED 时立即回收，后续监听器 FAILED 不得重复回收，重连入口仍可用。 */
    @Test
    fun `failure readback committing failed retires session once and preserves retry`() {
        val sessions = CopyOnWriteArrayList<FakeCoreSession>()
        val listeners = CopyOnWriteArrayList<MobileSessionListener>()
        val adapter = RustSessionControllerAdapter(
            runtime = null,
            connectRequest = sampleConnectRequest(),
            initialDisplayName = "Work-PC",
            initialDeviceId = "dev-readback-failed",
            defaultLandscape = true,
            clipboardBridge = null,
            onForegroundStateChanged = { _, _, _ -> },
            onSessionClosed = {},
            connectSessionFn = { _, listener ->
                listeners += listener
                FakeCoreSession(handle = 950L + sessions.size + 1).apply {
                    sessionListener = listener
                    sessions += this
                }
            },
            attachVideoSurfaceFn = { _, _, _, _ -> 1L },
            detachVideoSurfaceFn = { _, _ -> },
            audioPump = SessionAudioPump(
                pullPlaybackPcm16 = { _, _, _ -> 0 },
                pushMicPcm16 = { _, _, _ -> false },
                hardware = NoOpHardware,
            ),
        )

        try {
            waitUntil { sessions.size == 1 && adapter.state.value.phase == SessionLifecyclePhase.STREAMING }
            val firstSession = sessions[0]
            firstSession.failRetryVideo = true
            firstSession.snapshotProvider = {
                sampleSnapshot(MobileSessionPhase.FAILED, lastError = "retry terminal failure")
            }

            adapter.retryVideoCompatibility()
            waitUntil {
                firstSession.closedCount.get() == 1 &&
                    firstSession.disconnectReasons.contains("terminal_failed")
            }
            listeners[0].onSessionSnapshotChanged(
                sampleSnapshot(MobileSessionPhase.FAILED, lastError = "retry terminal failure"),
            )

            assertEquals(1, firstSession.disconnectReasons.count { it == "terminal_failed" })
            assertEquals(1, firstSession.closedCount.get())
            assertNull(adapter.activeNativeHandleOrNull())
            assertEquals(SessionLifecyclePhase.FAILED, adapter.state.value.phase)
            assertEquals("retry terminal failure", adapter.state.value.errorMessage)

            adapter.reconnect()
            waitUntil { sessions.size == 2 && adapter.state.value.phase == SessionLifecyclePhase.STREAMING }
            assertEquals(952L, adapter.activeNativeHandleOrNull())
        } finally {
            adapter.disconnect()
        }
    }

    /** 模拟回调入参已捕获 null、但会话随后安装完成，验证锁内重新解析并只回收一次。 */
    @Test
    fun `null failure candidate still retires installed session exactly once`() {
        val sessions = CopyOnWriteArrayList<FakeCoreSession>()
        val listeners = CopyOnWriteArrayList<MobileSessionListener>()
        val adapter = RustSessionControllerAdapter(
            runtime = null,
            connectRequest = sampleConnectRequest(),
            initialDisplayName = "Work-PC",
            initialDeviceId = "dev-null-candidate",
            defaultLandscape = true,
            clipboardBridge = null,
            onForegroundStateChanged = { _, _, _ -> },
            onSessionClosed = {},
            connectSessionFn = { _, listener ->
                listeners += listener
                FakeCoreSession(handle = 970L).apply {
                    sessionListener = listener
                    sessions += this
                }
            },
            attachVideoSurfaceFn = { _, _, _, _ -> 1L },
            detachVideoSurfaceFn = { _, _ -> },
            audioPump = SessionAudioPump(
                pullPlaybackPcm16 = { _, _, _ -> 0 },
                pushMicPcm16 = { _, _, _ -> false },
                hardware = NoOpHardware,
            ),
        )

        try {
            waitUntil { sessions.size == 1 && adapter.state.value.phase == SessionLifecyclePhase.STREAMING }
            val stateField = RustSessionControllerAdapter::class.java.getDeclaredField("_state")
            stateField.isAccessible = true
            @Suppress("UNCHECKED_CAST")
            val mutableState = stateField.get(adapter) as MutableStateFlow<RemoteSessionUiState>
            mutableState.update {
                it.copy(
                    phase = SessionLifecyclePhase.FAILED,
                    errorMessage = "installed terminal failure",
                )
            }
            val terminalMethod = RustSessionControllerAdapter::class.java.declaredMethods.single {
                it.name == "onTerminalFailure"
            }
            terminalMethod.isAccessible = true

            // failedSession=null 模拟监听器在安装前求值；实际清理时 sessionRef 已安装。
            terminalMethod.invoke(adapter, 1L, null, listeners[0])
            waitUntil {
                sessions[0].closedCount.get() == 1 &&
                    sessions[0].disconnectReasons.contains("terminal_failed")
            }
            terminalMethod.invoke(adapter, 1L, null, listeners[0])

            assertEquals(1, sessions[0].disconnectReasons.count { it == "terminal_failed" })
            assertEquals(1, sessions[0].closedCount.get())
            assertNull(adapter.activeNativeHandleOrNull())
            assertEquals(SessionLifecyclePhase.FAILED, adapter.state.value.phase)
            assertEquals("installed terminal failure", adapter.state.value.errorMessage)
        } finally {
            adapter.disconnect()
        }
    }

    /** 验证只读观看授权（`grantedFullControl=false`）与本地 `VIEW_ONLY` 严格拦截模式解锁与远端变更，且 FFI 失败回刷真实快照。 */
    @Test
    fun `enforces view only mutation gate and rolls back optimistic toggles on ffi failure`() {
        val listeners = CopyOnWriteArrayList<MobileSessionListener>()
        val session = FakeCoreSession(handle = 201L)
        val adapter = RustSessionControllerAdapter(
            runtime = null,
            connectRequest = sampleConnectRequest(),
            initialDisplayName = "Work-PC",
            initialDeviceId = "dev-2",
            defaultLandscape = true,
            clipboardBridge = null,
            onForegroundStateChanged = { _, _, _ -> },
            onSessionClosed = {},
            connectSessionFn = { _, listener ->
                listeners += listener
                session
            },
            attachVideoSurfaceFn = { _, _, _, _ -> 1L },
            detachVideoSurfaceFn = { _, _ -> },
            audioPump = SessionAudioPump({ _, _, _ -> 0 }, { _, _, _ -> false }, hardware = NoOpHardware),
        )
        try {
            waitUntil { adapter.state.value.phase == SessionLifecyclePhase.STREAMING }

            // 1. 只读授权：强制锁定 VIEW_ONLY，拦截切回操控并提示，拦截单窗自适应与虚拟屏变更
            listeners[0].onSessionSnapshotChanged(
                sampleSnapshot(MobileSessionPhase.STREAMING, grantedFullControl = false),
            )
            assertFalse(adapter.state.value.grantedFullControl)
            assertEquals(SessionInteractionMode.VIEW_ONLY, adapter.state.value.interactionMode)
            assertFalse(adapter.state.value.canMutateRemote)
            adapter.setInteractionMode(SessionInteractionMode.POINTER)
            assertEquals(SessionInteractionMode.VIEW_ONLY, adapter.state.value.interactionMode)
            assertTrue(adapter.state.value.bannerMessage.orEmpty().contains("只读观看"))
            adapter.setMobileWindowFit(true, 412, 915, 275, false)
            adapter.attachVirtualDisplay(1920, 1080, 60)
            assertEquals(0, session.windowFitCalls.get())
            assertEquals(0, session.virtualDisplayCalls.get())

            // 2. 恢复完整授权但本地切为 VIEW_ONLY：仍拦截单窗自适应，切回 POINTER 后放行
            listeners[0].onSessionSnapshotChanged(
                sampleSnapshot(MobileSessionPhase.STREAMING, grantedFullControl = true),
            )
            adapter.setInteractionMode(SessionInteractionMode.VIEW_ONLY)
            assertFalse(adapter.state.value.canMutateRemote)
            adapter.setMobileWindowFit(true, 412, 915, 275, false)
            assertEquals(0, session.windowFitCalls.get())

            // 3. FFI 失败回刷真实快照：乐观开启单窗自适应与麦克风失败后自动回滚开关并保留错误提示
            adapter.setInteractionMode(SessionInteractionMode.POINTER)
            session.failWindowFit = true
            session.failMic = true
            adapter.setMobileWindowFit(true, 412, 915, 275, false)
            waitUntil {
                !adapter.state.value.mobileWindowFitEnabled &&
                    adapter.state.value.bannerMessage == "窗口适配发送失败"
            }
            adapter.setMicPassthrough(true)
            waitUntil {
                !adapter.state.value.micPassthroughEnabled &&
                    adapter.state.value.bannerMessage == "麦克风开启失败"
            }
        } finally {
            adapter.disconnect()
        }
    }

    /** 验证恢复按钮的原子单飞守卫会忽略连点，并在完成/失败后允许下一次重试。 */
    @Test
    fun `video recovery retry coalesces rapid taps and rearms after completion`() {
        val session = FakeCoreSession(handle = 301L)
        session.retryDelayMs = 100L
        val adapter = RustSessionControllerAdapter(
            runtime = null,
            connectRequest = sampleConnectRequest(),
            initialDisplayName = "Work-PC",
            initialDeviceId = "dev-retry",
            defaultLandscape = true,
            clipboardBridge = null,
            onForegroundStateChanged = { _, _, _ -> },
            onSessionClosed = {},
            connectSessionFn = { _, _ -> session },
            attachVideoSurfaceFn = { _, _, _, _ -> 1L },
            detachVideoSurfaceFn = { _, _ -> },
            audioPump = SessionAudioPump({ _, _, _ -> 0 }, { _, _, _ -> false }, hardware = NoOpHardware),
        )
        try {
            waitUntil { adapter.state.value.phase == SessionLifecyclePhase.STREAMING }
            adapter.retryVideoCompatibility()
            waitUntil { session.retryCalls.get() == 1 && adapter.state.value.isRetryingVideoRecovery }
            adapter.retryVideoCompatibility()
            adapter.retryVideoCompatibility()
            waitUntil { !adapter.state.value.isRetryingVideoRecovery }
            assertEquals(1, session.retryCalls.get())

            adapter.retryVideoCompatibility()
            waitUntil { session.retryCalls.get() == 2 && !adapter.state.value.isRetryingVideoRecovery }
            assertEquals(2, session.retryCalls.get())
        } finally {
            adapter.disconnect()
        }
    }

    /** doFrame 采样后即使新帧 release，旧 cutoff 仍只提交旧水位；detach 使凭据失效。 */
    @Test
    fun `surface slot preserves captured release cutoff and clears on detach`() {
        val surface = mock(Surface::class.java)
        `when`(surface.isValid).thenReturn(true)
        val session = mock(MobileRemoteSessionInterface::class.java)
        `when`(session.nativeHandle()).thenReturn(99L)
        val commits = CopyOnWriteArrayList<Triple<Long, Long, Long>>()
        var releaseWatermark = 1L
        val slot = SessionSurfaceSlot(
            attachVideoSurfaceFn = { _, _, _, _ -> 41L },
            detachVideoSurfaceFn = { _, _ -> },
            captureSurfaceReleaseWatermarkFn = { _, _ -> releaseWatermark },
            commitSurfacePresentationFn = { handle, generation, cutoff ->
                commits += Triple(handle, generation, cutoff)
                true
            },
        )
        slot.setSession(session)

        assertTrue(slot.attach(surface, 1920, 1080))
        val firstCutoff = requireNotNull(slot.capturePresentationCutoff())
        assertEquals(1L, firstCutoff.releaseWatermark)
        releaseWatermark = 2L
        val secondCutoff = requireNotNull(slot.capturePresentationCutoff())
        assertEquals(2L, secondCutoff.releaseWatermark)
        assertTrue(commits.isEmpty())

        assertTrue(slot.commitPresentation(firstCutoff))
        assertTrue(slot.commitPresentation(secondCutoff))
        assertEquals(
            listOf(Triple(99L, 41L, 1L), Triple(99L, 41L, 2L)),
            commits,
        )

        slot.detach()
        assertFalse(slot.commitPresentation(secondCutoff))
        assertEquals(2, commits.size)
    }

    @Test
    fun `stale surface destroyed cannot detach the newly attached generation`() {
        val first = mock(Surface::class.java)
        val second = mock(Surface::class.java)
        `when`(first.isValid).thenReturn(true)
        `when`(second.isValid).thenReturn(true)
        val session = mock(MobileRemoteSessionInterface::class.java)
        `when`(session.nativeHandle()).thenReturn(99L)
        val detachCalls = CopyOnWriteArrayList<Pair<Long, Long>>()
        var nextGeneration = 0L
        var capturedGeneration = 0L
        val slot = SessionSurfaceSlot(
            attachVideoSurfaceFn = { _, _, _, _ -> ++nextGeneration },
            detachVideoSurfaceFn = { handle, generation -> detachCalls += handle to generation },
            captureSurfaceReleaseWatermarkFn = { _, generation ->
                capturedGeneration = generation
                1L
            },
            commitSurfacePresentationFn = { _, _, _ -> true },
        )
        slot.setSession(session)
        assertTrue(slot.attach(first, 1920, 1080))
        assertTrue(slot.attach(second, 1920, 1080))
        assertEquals(2L, nextGeneration)

        slot.detach(first)
        assertTrue(detachCalls.isEmpty())
        requireNotNull(slot.capturePresentationCutoff())
        assertEquals(2L, capturedGeneration)

        slot.detach(second)
        assertEquals(listOf(99L to 2L), detachCalls)
        assertNull(slot.capturePresentationCutoff())
    }

    /** doFrame 采样后新 release 不得被已经投入主队列的 commitAction 提前排空。 */
    @Test
    fun `choreographer cutoff keeps release after doFrame pending`() {
        val choreographer = mock(Choreographer::class.java)
        val handler = mock(Handler::class.java)
        val frameCallbacks = CopyOnWriteArrayList<Choreographer.FrameCallback>()
        val commitActions = CopyOnWriteArrayList<Runnable>()
        doAnswer { invocation ->
            frameCallbacks += invocation.getArgument<Choreographer.FrameCallback>(0)
            null
        }.`when`(choreographer).postFrameCallback(any(Choreographer.FrameCallback::class.java))
        doAnswer { invocation ->
            commitActions += invocation.getArgument<Runnable>(0)
            true
        }.`when`(handler).post(any(Runnable::class.java))

        var releaseWatermark = 1L
        val pendingReleases = CopyOnWriteArrayList<Long>().apply { add(1L) }
        val committed = CopyOnWriteArrayList<Long>()
        val pump = PostCompositionFramePump(
            choreographer = choreographer,
            handler = handler,
            captureCutoff = { SurfacePresentationCutoff(99L, 41L, releaseWatermark) },
            onCommit = { cutoff ->
                val eligible = pendingReleases.filter { it <= cutoff.releaseWatermark }
                pendingReleases.removeAll(eligible)
                committed.addAll(eligible)
            },
        )

        pump.start()
        assertEquals(1, frameCallbacks.size)
        frameCallbacks.last().doFrame(0L)
        assertEquals(1, commitActions.size)

        // N+1 在 doFrame 与 commitAction之间 release，旧 action只能提交 N。
        releaseWatermark = 2L
        pendingReleases += 2L
        commitActions.removeAt(0).run()
        assertEquals(listOf(1L), committed)
        assertEquals(listOf(2L), pendingReleases)

        frameCallbacks.last().doFrame(0L)
        assertEquals(1, commitActions.size)
        commitActions.removeAt(0).run()
        assertEquals(listOf(1L, 2L), committed)
        assertTrue(pendingReleases.isEmpty())
        pump.stop()
    }

    /** 验证初始回调与首份快照去重、同句柄快速重连保留已读历史、终态失败后关闭横幅不抹除错误且新建连重置去重。 */
    @Test
    fun `deduplicates initial adjustment reason preserves across reconnect and resets on fresh connect`() {
        val sessions = CopyOnWriteArrayList<FakeCoreSession>()
        val listeners = CopyOnWriteArrayList<MobileSessionListener>()
        val adapter = RustSessionControllerAdapter(
            runtime = null,
            connectRequest = sampleConnectRequest(),
            initialDisplayName = "Work-PC",
            initialDeviceId = "dev-banner",
            defaultLandscape = true,
            clipboardBridge = null,
            onForegroundStateChanged = { _, _, _ -> },
            onSessionClosed = {},
            connectSessionFn = { _, listener ->
                listeners += listener
                val index = sessions.size
                val snap = sampleSnapshot(
                    MobileSessionPhase.STREAMING,
                    adjustmentReasons = listOf("已切换为中继路径"),
                )
                val session = FakeCoreSession(handle = 400L + index + 1).apply {
                    snapshotProvider = { snap }
                    reconnectSnapshotProvider = { snap }
                }
                sessions += session
                if (index == 0) {
                    // 模拟建连返回前底层已回调同一份初始快照
                    listener.onSessionSnapshotChanged(snap)
                }
                session
            },
            attachVideoSurfaceFn = { _, _, _, _ -> 1L },
            detachVideoSurfaceFn = { _, _ -> },
            audioPump = SessionAudioPump({ _, _, _ -> 0 }, { _, _, _ -> false }, hardware = NoOpHardware),
        )
        try {
            waitUntil { adapter.state.value.phase == SessionLifecyclePhase.STREAMING }
            assertEquals("已切换为中继路径", adapter.state.value.bannerMessage)
            assertEquals(setOf("已切换为中继路径"), adapter.state.value.seenAdjustmentReasons)

            adapter.dismissBanner()
            assertNull(adapter.state.value.bannerMessage)

            // 同句柄快速重连必须保留去重历史，不重复提示同一原因
            adapter.reconnect()
            waitUntil { sessions[0].reconnectCalls.get() == 1 }
            assertNull(adapter.state.value.bannerMessage)
            assertEquals(setOf("已切换为中继路径"), adapter.state.value.seenAdjustmentReasons)

            // 异步控制失败回读快照携带新调整原因时，错误优先占用且原因不丢失，关闭后立即展示
            sessions[0].snapshotProvider = {
                sampleSnapshot(MobileSessionPhase.STREAMING, adjustmentReasons = listOf("已降级为软解"))
            }
            sessions[0].failWindowFit = true
            adapter.setMobileWindowFit(true, 412, 915, 275, false)
            waitUntil { adapter.state.value.bannerMessage == "窗口适配发送失败" }
            assertEquals(listOf("已降级为软解"), adapter.state.value.pendingAdjustmentReasons)
            adapter.dismissBanner()
            assertEquals("已降级为软解", adapter.state.value.bannerMessage)
            assertEquals(setOf("已切换为中继路径", "已降级为软解"), adapter.state.value.seenAdjustmentReasons)

            // 模拟 STREAMING 前收到 onSessionError 占用横幅，随后进入 STREAMING 携带新调整原因：保留错误并暂存原因，关闭后弹出
            adapter.dismissBanner()
            assertNull(adapter.state.value.bannerMessage)
            listeners[0].onSessionSnapshotChanged(sampleSnapshot(MobileSessionPhase.CONNECTING))
            waitUntil { adapter.state.value.phase == SessionLifecyclePhase.CONNECTING_TRANSPORT }
            listeners[0].onSessionError("握手抖动警告")
            assertEquals("握手抖动警告", adapter.state.value.bannerMessage)
            listeners[0].onSessionSnapshotChanged(
                sampleSnapshot(MobileSessionPhase.STREAMING, adjustmentReasons = listOf("已启用弱网缓冲")),
            )
            waitUntil { adapter.state.value.phase == SessionLifecyclePhase.STREAMING }
            assertEquals("握手抖动警告", adapter.state.value.bannerMessage)
            assertEquals(listOf("已启用弱网缓冲"), adapter.state.value.pendingAdjustmentReasons)
            adapter.dismissBanner()
            assertEquals("已启用弱网缓冲", adapter.state.value.bannerMessage)
            assertTrue(adapter.state.value.pendingAdjustmentReasons.isEmpty())

            // FAILED 终态后 dismissBanner() 不得抹除失败卡片 errorMessage
            listeners[0].onSessionSnapshotChanged(
                sampleSnapshot(MobileSessionPhase.FAILED, lastError = "远端已拒绝连接"),
            )
            waitUntil { adapter.state.value.phase == SessionLifecyclePhase.FAILED }
            assertEquals("远端已拒绝连接", adapter.state.value.errorMessage)
            adapter.dismissBanner()
            assertNull(adapter.state.value.bannerMessage)
            assertEquals("远端已拒绝连接", adapter.state.value.errorMessage)

            // 全新建连清空去重历史，同一调整原因允许重新提示，且旧 errorMessage 已清除
            adapter.reconnect()
            waitUntil { sessions.size == 2 && adapter.state.value.phase == SessionLifecyclePhase.STREAMING }
            assertEquals("已切换为中继路径", adapter.state.value.bannerMessage)
            assertNull(adapter.state.value.errorMessage)
        } finally {
            adapter.disconnect()
        }
    }

    /** 验证旧代次迟到快照与三个异步失败回读入口跨代返回时，通过确定性丢弃信号确认不污染新代次。 */
    @Test
    fun `stale generation snapshot and async failure readbacks do not pollute new generation`() {
        val scenarios = listOf("controlQueue", "retryVideoCompatibility", "launchHostMute")
        for (scenario in scenarios) {
            val sessions = CopyOnWriteArrayList<FakeCoreSession>()
            val listeners = CopyOnWriteArrayList<MobileSessionListener>()
            val snapshotEntered = CountDownLatch(1)
            val snapshotRelease = CountDownLatch(1)
            val staleDropped = CountDownLatch(1)
            val droppedCount = AtomicInteger(0)

            val adapter = RustSessionControllerAdapter(
                runtime = null,
                connectRequest = sampleConnectRequest(),
                initialDisplayName = "Work-PC",
                initialDeviceId = "dev-stale-$scenario",
                defaultLandscape = true,
                clipboardBridge = null,
                onForegroundStateChanged = { _, _, _ -> },
                onSessionClosed = {},
                connectSessionFn = { _, listener ->
                    listeners += listener
                    val index = sessions.size
                    val session = FakeCoreSession(handle = 500L + index + 1).also { sessions += it }
                    session
                },
                attachVideoSurfaceFn = { _, _, _, _ -> 1L },
                detachVideoSurfaceFn = { _, _ -> },
                audioPump = SessionAudioPump({ _, _, _ -> 0 }, { _, _, _ -> false }, hardware = NoOpHardware),
                onStaleResultDropped = {
                    if (droppedCount.incrementAndGet() >= 2) {
                        staleDropped.countDown()
                    }
                },
            )
            try {
                waitUntil { adapter.state.value.phase == SessionLifecyclePhase.STREAMING }
                val firstSession = sessions[0]
                val firstListener = listeners[0]
                firstSession.snapshotProvider = {
                    snapshotEntered.countDown()
                    snapshotRelease.await(2, TimeUnit.SECONDS)
                    sampleSnapshot(
                        MobileSessionPhase.FAILED,
                        adjustmentReasons = listOf("旧代次调整原因-$scenario"),
                        lastError = "旧代次失败-$scenario",
                    )
                }
                when (scenario) {
                    "controlQueue" -> {
                        firstSession.failWindowFit = true
                        adapter.setMobileWindowFit(true, 412, 915, 275, false)
                    }
                    "retryVideoCompatibility" -> {
                        firstSession.failRetryVideo = true
                        adapter.retryVideoCompatibility()
                    }
                    "launchHostMute" -> {
                        firstSession.failHostMute = true
                        adapter.setHostMuted(true)
                    }
                }
                assertTrue("等待 $scenario 进入 snapshot() 超时", snapshotEntered.await(2, TimeUnit.SECONDS))

                // 换代进入新会话（gen 2）
                firstSession.failReconnect = true
                adapter.reconnect()
                waitUntil { sessions.size == 2 && adapter.state.value.phase == SessionLifecyclePhase.STREAMING }

                // 旧代次迟到回调与阻塞中的失败快照回读先后返回，均必须被代次闸门原子丢弃
                firstListener.onSessionSnapshotChanged(
                    sampleSnapshot(
                        MobileSessionPhase.STREAMING,
                        adjustmentReasons = listOf("旧代次迟到回调-$scenario"),
                    ),
                )
                snapshotRelease.countDown()
                assertTrue("等待 $scenario 丢弃过期回读超时", staleDropped.await(2, TimeUnit.SECONDS))
                when (scenario) {
                    "controlQueue" -> {
                        adapter.requestIdr()
                        waitUntil { sessions[1].idrCalls.get() == 1 }
                    }
                    "retryVideoCompatibility" -> waitUntil { !adapter.state.value.isRetryingVideoRecovery }
                    "launchHostMute" -> Unit
                }

                val cur = adapter.state.value
                assertEquals(scenario, SessionLifecyclePhase.STREAMING, cur.phase)
                assertNull(scenario, cur.bannerMessage)
                assertNull(scenario, cur.errorMessage)
                assertTrue(scenario, cur.seenAdjustmentReasons.isEmpty())
                assertTrue(scenario, cur.pendingAdjustmentReasons.isEmpty())
            } finally {
                snapshotRelease.countDown()
                adapter.disconnect()
            }
        }
    }

    /** 验证 `startConnection()` 在 `session.snapshot()` 返回前换代时，旧句柄被回收且绝不污染新代次或抢占 Surface。 */
    @Test
    fun `startConnection discards stale snapshot when superseded before commit`() {
        val sessions = CopyOnWriteArrayList<FakeCoreSession>()
        val firstSnapshotEntered = CountDownLatch(1)
        val firstSnapshotRelease = CountDownLatch(1)
        val staleDropped = CountDownLatch(1)
        val fgStates = CopyOnWriteArrayList<Boolean>()

        val adapter = RustSessionControllerAdapter(
            runtime = null,
            connectRequest = sampleConnectRequest(),
            initialDisplayName = "Work-PC",
            initialDeviceId = "dev-start-race",
            defaultLandscape = true,
            clipboardBridge = null,
            onForegroundStateChanged = { active, _, _ -> fgStates += active },
            onSessionClosed = {},
            connectSessionFn = { _, _ ->
                val index = sessions.size
                FakeCoreSession(handle = 600L + index + 1).apply {
                    if (index == 0) {
                        snapshotProvider = {
                            firstSnapshotEntered.countDown()
                            firstSnapshotRelease.await(2, TimeUnit.SECONDS)
                            sampleSnapshot(
                                MobileSessionPhase.FAILED,
                                adjustmentReasons = listOf("首代次过期提示"),
                                lastError = "首代次过期错误",
                            )
                        }
                    }
                }.also { sessions += it }
            },
            attachVideoSurfaceFn = { _, _, _, _ -> 1L },
            detachVideoSurfaceFn = { _, _ -> },
            audioPump = SessionAudioPump({ _, _, _ -> 0 }, { _, _, _ -> false }, hardware = NoOpHardware),
            onStaleResultDropped = { staleDropped.countDown() },
        )
        try {
            assertTrue(firstSnapshotEntered.await(2, TimeUnit.SECONDS))
            sessions[0].failReconnect = true
            adapter.reconnect()
            waitUntil { sessions.size == 2 && adapter.state.value.phase == SessionLifecyclePhase.STREAMING }
            assertEquals(602L, adapter.activeNativeHandleOrNull())

            firstSnapshotRelease.countDown()
            assertTrue(staleDropped.await(2, TimeUnit.SECONDS))
            waitUntil { sessions[0].closedCount.get() == 1 }
            assertEquals(SessionLifecyclePhase.STREAMING, adapter.state.value.phase)
            assertEquals(602L, adapter.activeNativeHandleOrNull())
            assertNull(adapter.state.value.bannerMessage)
            assertNull(adapter.state.value.errorMessage)
            assertTrue(adapter.state.value.seenAdjustmentReasons.isEmpty())
            assertTrue(adapter.state.value.pendingAdjustmentReasons.isEmpty())
            assertEquals(true, fgStates.last())
        } finally {
            firstSnapshotRelease.countDown()
            adapter.disconnect()
        }
    }

    /** 验证 [GenerationStateGate] 在并发换代、句柄原子绑定与关闭下严格拒绝过期代次提交。 */
    @Test
    fun `generation state gate atomically rejects stale commits under concurrent rollover`() {
        val state = MutableStateFlow(RemoteSessionUiState(phase = SessionLifecyclePhase.IDLE))
        val gate = GenerationStateGate(state)
        val staleWrites = AtomicInteger(0)
        val acceptedAfterRollover = AtomicBoolean(false)

        val gen1 = requireNotNull(
            gate.beginNewGeneration { it.copy(phase = SessionLifecyclePhase.STREAMING, bannerMessage = null) },
        )
        assertTrue(gate.updateIfLive(gen1) { it.copy(bannerMessage = "gen1-initial") })
        staleWrites.incrementAndGet()

        val rolledOver = AtomicBoolean(false)
        val workersReady = CountDownLatch(4)
        val startRace = CountDownLatch(1)
        val workersDone = CountDownLatch(4)
        repeat(4) {
            Thread {
                workersReady.countDown()
                startRace.await(2, TimeUnit.SECONDS)
                repeat(200) {
                    if (gate.updateIfLive(gen1) { cur ->
                            // lambda 在 gate.lock 内执行；若此时已换代，则说明原子守卫失效
                            if (rolledOver.get()) acceptedAfterRollover.set(true)
                            cur.copy(bannerMessage = "stale")
                        }
                    ) {
                        staleWrites.incrementAndGet()
                    }
                }
                workersDone.countDown()
            }.start()
        }
        assertTrue(workersReady.await(2, TimeUnit.SECONDS))
        startRace.countDown()
        var boundHandle = "none"
        val rollover = requireNotNull(
            gate.beginNewGenerationWithReset(
                onLocked = {
                    rolledOver.set(true)
                    val prev = boundHandle
                    boundHandle = "gen2-handle"
                    prev
                },
                resetTransform = {
                    it.copy(
                        phase = SessionLifecyclePhase.STREAMING,
                        bannerMessage = null,
                        errorMessage = null,
                        seenAdjustmentReasons = emptySet(),
                        pendingAdjustmentReasons = emptyList(),
                    )
                },
            ),
        )
        val gen2 = rollover.first
        assertEquals("none", rollover.second)
        assertTrue(workersDone.await(2, TimeUnit.SECONDS))
        assertTrue(gen2 > gen1)
        assertTrue("至少存在一次换代前的合法写入", staleWrites.get() >= 1)
        assertFalse("换代后绝不得接受旧代次提交", acceptedAfterRollover.get())
        assertNull("换代后绝不得被旧代次写入 stale 横幅", state.value.bannerMessage)

        // 验证 commitIfLiveAndRun 在 G1 被 G2 超越后，绝不执行绑定回调覆盖 G2 句柄
        var gen1CallbackRan = false
        assertFalse(
            gate.commitIfLiveAndRun(
                gen = gen1,
                transform = { it.copy(bannerMessage = "gen1-late") },
                onCommittedLocked = {
                    gen1CallbackRan = true
                    boundHandle = "gen1-handle"
                },
            ),
        )
        assertFalse(gen1CallbackRan)
        assertEquals("gen2-handle", boundHandle)
        assertNull(state.value.bannerMessage)

        assertTrue(gate.close { it.copy(phase = SessionLifecyclePhase.CLOSED, pendingAdjustmentReasons = emptyList()) })
        assertFalse(gate.updateIfLive(gen2) { it.copy(bannerMessage = "after-close") })
        assertFalse(gate.runIfLiveLocked(gen2) { boundHandle = "after-close" })
        assertEquals("gen2-handle", boundHandle)
        assertNull(gate.beginNewGeneration { it })
        assertEquals(SessionLifecyclePhase.CLOSED, state.value.phase)
        assertNull(state.value.bannerMessage)
    }

    /** 验证 `takeSessionWithAttachment` 与 `disconnect()` 同步按精确 `(attachedHandle, attachedGeneration)` 解绑 Surface 并全局停音频。 */
    @Test
    fun `disconnect synchronously detaches bound surface generation and stops audio pump`() {
        val surface = mock(Surface::class.java)
        `when`(surface.isValid).thenReturn(true)
        val slotSession = mock(MobileRemoteSessionInterface::class.java)
        `when`(slotSession.nativeHandle()).thenReturn(99L)
        val slot = SessionSurfaceSlot(
            attachVideoSurfaceFn = { _, _, _, _ -> 41L },
            detachVideoSurfaceFn = { _, _ -> },
            captureSurfaceReleaseWatermarkFn = { _, _ -> 1L },
            commitSurfacePresentationFn = { _, _, _ -> true },
        )
        slot.setSession(slotSession, generation = 7L)
        assertTrue(slot.attach(surface, 1920, 1080))
        val detached = requireNotNull(slot.takeSessionWithAttachment())
        assertEquals(slotSession, detached.session)
        assertEquals(7L, detached.sessionGeneration)
        assertEquals(99L, detached.attachedHandle)
        assertEquals(41L, detached.attachedGeneration)
        assertNull(slot.takeSessionWithAttachment())

        // 无活跃会话时预先缓存 Surface，永久关闭槽位（closeAndTakeSession）后不得再缓存或绑定新 Surface（N2）。
        slot.attach(surface, 1920, 1080)
        assertNull(slot.closeAndTakeSession())
        assertFalse(slot.attach(surface, 1920, 1080))
        slot.setSession(slotSession, generation = 8L)
        assertFalse(slot.bindPendingIfPresent(slotSession, 8L, 888L))

        // 未挂载任何 Surface 的会话在换代回收与 disconnect() 时不得传 surface_generation=0 触发无条件解绑。
        val noSurfaceDetaches = CopyOnWriteArrayList<Pair<Long, Long>>()
        val noSurfaceSessions = CopyOnWriteArrayList<FakeCoreSession>()
        val noSurfaceAdapter = RustSessionControllerAdapter(
            runtime = null,
            connectRequest = sampleConnectRequest(),
            initialDisplayName = "Work-PC",
            initialDeviceId = "dev-no-surface",
            defaultLandscape = true,
            clipboardBridge = null,
            onForegroundStateChanged = { _, _, _ -> },
            onSessionClosed = {},
            connectSessionFn = { _, _ ->
                FakeCoreSession(handle = 800L + noSurfaceSessions.size + 1).apply {
                    failReconnect = true
                }.also { noSurfaceSessions += it }
            },
            attachVideoSurfaceFn = { _, _, _, _ -> 1L },
            detachVideoSurfaceFn = { handle, gen -> noSurfaceDetaches += handle to gen },
            audioPump = SessionAudioPump({ _, _, _ -> 0 }, { _, _, _ -> false }, hardware = NoOpHardware),
        )
        try {
            waitUntil { noSurfaceAdapter.state.value.phase == SessionLifecyclePhase.STREAMING }
            noSurfaceAdapter.reconnect()
            waitUntil { noSurfaceSessions.size == 2 && noSurfaceAdapter.state.value.phase == SessionLifecyclePhase.STREAMING }
            noSurfaceAdapter.disconnect()
            assertTrue("未挂载 Surface 时不得调用无代次 detach(handle, 0)，实际=$noSurfaceDetaches", noSurfaceDetaches.isEmpty())
        } finally {
            noSurfaceAdapter.disconnect()
        }

        val detachCalls = CopyOnWriteArrayList<Pair<Long, Long>>()
        val pump = SessionAudioPump(
            pullPlaybackPcm16 = { _, _, _ -> 0 },
            pushMicPcm16 = { _, _, _ -> false },
            hardware = BlockingFakeHardware,
        )
        val adapter = RustSessionControllerAdapter(
            runtime = null,
            connectRequest = sampleConnectRequest().copy(audioEnabled = true),
            initialDisplayName = "Work-PC",
            initialDeviceId = "dev-disconnect-detach",
            defaultLandscape = true,
            clipboardBridge = null,
            onForegroundStateChanged = { _, _, _ -> },
            onSessionClosed = {},
            connectSessionFn = { _, _ ->
                FakeCoreSession(handle = 701L).apply {
                    snapshotProvider = { sampleSnapshot(MobileSessionPhase.STREAMING).copy(localAudioMuted = false) }
                }
            },
            attachVideoSurfaceFn = { _, _, _, _ -> 55L },
            detachVideoSurfaceFn = { handle, gen -> detachCalls += handle to gen },
            audioPump = pump,
        )
        try {
            waitUntil { adapter.state.value.phase == SessionLifecyclePhase.STREAMING }
            adapter.attachSurface(surface, 1920, 1080)
            waitUntil { pump.playbackHandle == 701L }
            detachCalls.clear()
            adapter.disconnect()
            // disconnect() 返回时必须已完成同步 JNI 解绑与全局音频停机，不依赖异步协程。
            assertTrue("应同步解绑 (701, 55)，实际=$detachCalls", detachCalls.contains(701L to 55L))
            assertEquals(0L, pump.playbackHandle)
            assertEquals(0L, pump.micHandle)
        } finally {
            adapter.disconnect()
            pump.shutdown()
        }
    }

    /** 验证 [SessionAudioPump] 按 `(handle, generation)` 隔离：旧代次迟到停机与同步均不得误停新代次（含句柄复用）。 */
    @Test
    fun `audio pump ignores stale generation shutdown and update even when handle is reused`() {
        val pump = SessionAudioPump(
            pullPlaybackPcm16 = { _, _, _ -> 0 },
            pushMicPcm16 = { _, _, _ -> false },
            hardware = BlockingFakeHardware,
        )
        try {
            // 1. G1(1001, gen=1) -> G3(3003, gen=3) -> G1 迟到 shutdownForHandle(1001, maxGeneration=1) 不影响 G3
            pump.updateForGeneration(gen = 1L, sessionHandle = 1001L, playbackActive = true, micActive = true)
            assertEquals(1001L, pump.playbackHandle)
            assertEquals(1001L, pump.micHandle)
            pump.updateForGeneration(gen = 3L, sessionHandle = 3003L, playbackActive = true, micActive = true)
            assertEquals(3003L, pump.playbackHandle)
            assertEquals(3003L, pump.micHandle)
            pump.shutdownForHandle(sessionHandle = 1001L, maxGeneration = 1L)
            assertEquals(3003L, pump.playbackHandle)
            assertEquals(3003L, pump.micHandle)

            // 2. 极端句柄整数值复用：G1(1001, gen=1) -> G3(1001, gen=3) -> G1 迟到停机与状态更新均被拒绝
            pump.shutdown()
            assertEquals(0L, pump.playbackHandle)
            assertEquals(0L, pump.micHandle)
            val freshPump = SessionAudioPump(
                pullPlaybackPcm16 = { _, _, _ -> 0 },
                pushMicPcm16 = { _, _, _ -> false },
                hardware = BlockingFakeHardware,
            )
            try {
                freshPump.updateForGeneration(gen = 1L, sessionHandle = 1001L, playbackActive = true, micActive = true)
                freshPump.updateForGeneration(gen = 3L, sessionHandle = 1001L, playbackActive = true, micActive = true)
                freshPump.shutdownForHandle(sessionHandle = 1001L, maxGeneration = 1L)
                freshPump.updateForGeneration(gen = 1L, sessionHandle = 1001L, playbackActive = false, micActive = false)
                assertEquals(1001L, freshPump.playbackHandle)
                assertEquals(1001L, freshPump.micHandle)
                freshPump.shutdown()
                assertEquals(0L, freshPump.playbackHandle)
                assertEquals(0L, freshPump.micHandle)
            } finally {
                freshPump.shutdown()
            }
            // 3. 迟到 updateForGeneration 竞态：G1(gen=1) 尚未进入泵前被 G3 触发 shutdownForHandle(maxGeneration=1)，随后 G1 恢复不得拉起音频而 G3 正常通行
            val racePump = SessionAudioPump(
                pullPlaybackPcm16 = { _, _, _ -> 0 },
                pushMicPcm16 = { _, _, _ -> false },
                hardware = BlockingFakeHardware,
            )
            try {
                racePump.shutdownForHandle(sessionHandle = 1001L, maxGeneration = 1L)
                racePump.updateForGeneration(gen = 1L, sessionHandle = 1001L, playbackActive = true, micActive = true)
                assertEquals(0L, racePump.playbackHandle)
                assertEquals(0L, racePump.micHandle)
                racePump.updateForGeneration(gen = 3L, sessionHandle = 3003L, playbackActive = true, micActive = true)
                assertEquals(3003L, racePump.playbackHandle)
                assertEquals(3003L, racePump.micHandle)
            } finally {
                racePump.shutdown()
            }

            // 4. 永久关闭（R4-1）：已启动与未启动过的泵在 shutdownPermanently() 后均拒绝任何迟到或更高代次重启
            val closedAfterStart = SessionAudioPump(
                pullPlaybackPcm16 = { _, _, _ -> 0 },
                pushMicPcm16 = { _, _, _ -> false },
                hardware = BlockingFakeHardware,
            )
            closedAfterStart.updateForGeneration(gen = 1L, sessionHandle = 1001L, playbackActive = true, micActive = true)
            closedAfterStart.shutdownPermanently()
            closedAfterStart.updateForGeneration(gen = 1L, sessionHandle = 1001L, playbackActive = true, micActive = true)
            closedAfterStart.updateForGeneration(gen = 9L, sessionHandle = 9009L, playbackActive = true, micActive = true)
            closedAfterStart.setPlaybackActive(9009L, true)
            closedAfterStart.setMicCaptureActive(9009L, true)
            assertEquals(0L, closedAfterStart.playbackHandle)
            assertEquals(0L, closedAfterStart.micHandle)

            val closedBeforeStart = SessionAudioPump(
                pullPlaybackPcm16 = { _, _, _ -> 0 },
                pushMicPcm16 = { _, _, _ -> false },
                hardware = BlockingFakeHardware,
            )
            closedBeforeStart.shutdownPermanently()
            closedBeforeStart.updateForGeneration(gen = 1L, sessionHandle = 1001L, playbackActive = true, micActive = true)
            assertEquals(0L, closedBeforeStart.playbackHandle)
            assertEquals(0L, closedBeforeStart.micHandle)
        } finally {
            pump.shutdown()
        }
    }

    /** 验证迟到 `bindPendingIfPresent` 不得覆盖新代次绑定记录（R4-2），且未挂载时 `detach()` 零 JNI 调用（N1）。 */
    @Test
    fun `surface slot rejects stale pending bind and ignores detach without attached generation`() {
        val surface = mock(Surface::class.java)
        `when`(surface.isValid).thenReturn(true)
        val g1 = mock(MobileRemoteSessionInterface::class.java)
        val g2 = mock(MobileRemoteSessionInterface::class.java)
        `when`(g1.nativeHandle()).thenReturn(1001L)
        `when`(g2.nativeHandle()).thenReturn(2002L)
        val attachCalls = CopyOnWriteArrayList<Long>()
        val detachCalls = CopyOnWriteArrayList<Pair<Long, Long>>()
        var nextGen = 60L
        val slot = SessionSurfaceSlot(
            attachVideoSurfaceFn = { handle, _, _, _ ->
                attachCalls += handle
                ++nextGen
            },
            detachVideoSurfaceFn = { handle, gen -> detachCalls += handle to gen },
            captureSurfaceReleaseWatermarkFn = { _, _ -> 1L },
            commitSurfacePresentationFn = { _, _, _ -> true },
        )

        // N1：会话存在但未挂载任何 Surface 时，无参 detach() 不得回退调用 detach(handle, 0L)
        slot.setSession(g1, generation = 1L)
        slot.detach()
        assertTrue(detachCalls.isEmpty())

        // R4-2：G1 预挂载后被 G2 接管并完成挂载，G1 迟到 bindPendingIfPresent 必须被拒且不破坏 G2 记录
        assertTrue(slot.attach(surface, 1920, 1080))
        assertNotNull(slot.takeSessionWithAttachment())
        slot.setSession(g2, generation = 2L)
        assertTrue(slot.bindPendingIfPresent(g2, 2L, 2002L))
        val g2AttachCount = attachCalls.size
        assertFalse(slot.bindPendingIfPresent(g1, 1L, 1001L))
        assertEquals(g2AttachCount, attachCalls.size)
        assertFalse(attachCalls.drop(1).contains(1001L))
        val detachedG2 = requireNotNull(slot.takeSessionWithAttachment())
        assertEquals(g2, detachedG2.session)
        assertEquals(2L, detachedG2.sessionGeneration)
        assertEquals(2002L, detachedG2.attachedHandle)
        assertEquals(62L, detachedG2.attachedGeneration)
    }

    /** 保持音频工作线程存活直至收到释放/中断的可控假硬件，用于确定性校验音频泵归属隔离。 */
    private object BlockingFakeHardware : AudioHardware {
        override fun openTrack(sampleRate: Int, framesPer10ms: Int): PlaybackSink = object : PlaybackSink {
            override fun play() = Unit
            override fun isPlaying(): Boolean = true
            override fun write(buffer: ShortArray, offset: Int, samples: Int): Int = samples
            override fun pauseAndFlush() = Unit
            override fun release() = Unit
        }

        override fun openRecord(sampleRate: Int, framesPer10ms: Int): CaptureSource = object : CaptureSource {
            private val closed = AtomicInteger(0)
            override fun start() = Unit
            override fun read(buffer: ShortArray, samples: Int): Int {
                if (closed.get() != 0) return -1
                return try {
                    Thread.sleep(20L)
                    0
                } catch (_: InterruptedException) {
                    -1
                }
            }
            override fun release() {
                closed.set(1)
            }
        }
    }

    private fun waitUntil(timeoutMs: Long = 2_000L, predicate: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (predicate()) return
            Thread.sleep(10L)
        }
        assertTrue("等待异步条件超时", predicate())
    }

    private fun sampleConnectRequest() = MobileConnectRequest(
        ticketOrEndpoint = "ep-test-1",
        deviceId = "dev-1",
        directAddrs = listOf("192.168.1.10:19190", "203.0.113.5:19190"),
        relayUrl = "https://relay.example.com/",
        authKind = MobileAuthKind.TRUSTED_PEER,
        credential = "",
        initialInteractionMode = MobileInteractionMode.MOUSE_POINTER,
        qualityPreset = MobileQualityPreset.AUTO,
        targetFps = 60,
        audioEnabled = false,
        maxScreenFps = 120,
    )

    private fun sampleSnapshot(
        phase: MobileSessionPhase,
        supportsWindowFit: Boolean = true,
        grantedFullControl: Boolean = true,
        adjustmentReasons: List<String> = emptyList(),
        lastError: String? = null,
    ) = MobileSessionSnapshot(
        sessionId = "sid-1",
        phase = phase,
        reconnectAttempt = 0,
        targetEndpoint = "ep-test-1",
        remoteHostName = "Work-PC",
        remoteOs = MobileDeviceOs.WINDOWS,
        grantedFullControl = grantedFullControl,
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
            supportsMobileViewportFit = supportsWindowFit,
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
        adjustmentReasons = adjustmentReasons,
        lastError = lastError,
        authKind = MobileAuthKind.TRUSTED_PEER,
    )

    private object NoOpHardware : AudioHardware {
        override fun openTrack(sampleRate: Int, framesPer10ms: Int): PlaybackSink? = null
        override fun openRecord(sampleRate: Int, framesPer10ms: Int): CaptureSource? = null
    }

    private inner class FakeCoreSession(
        private val handle: Long,
        private val authKind: MobileAuthKind = MobileAuthKind.TRUSTED_PEER,
    ) : MobileRemoteSessionInterface, AutoCloseable {
        val reconnectCalls = AtomicInteger(0)
        val elevationCalls = AtomicInteger(0)
        val closedCount = AtomicInteger(0)
        val windowFitCalls = AtomicInteger(0)
        val virtualDisplayCalls = AtomicInteger(0)
        val fontZoomDeltas = CopyOnWriteArrayList<Int>()
        val restoreAllCalls = AtomicInteger(0)
        val diagnoseCalls = AtomicInteger(0)
        val retryCalls = AtomicInteger(0)
        val idrCalls = AtomicInteger(0)
        @Volatile var retryDelayMs = 0L
        val disconnectReasons = CopyOnWriteArrayList<String>()
        @Volatile var failReconnect = false
        @Volatile var failWindowFit = false
        @Volatile var failMic = false
        @Volatile var failRetryVideo = false
        @Volatile var failHostMute = false
        @Volatile var sessionListener: MobileSessionListener? = null
        @Volatile var snapshotProvider: (() -> MobileSessionSnapshot)? = null
        @Volatile var reconnectSnapshotProvider: (() -> MobileSessionSnapshot)? = null

        override fun nativeHandle(): Long = handle
        override fun sessionMediaHandle(): ULong = handle.toULong()
        override fun snapshot(): MobileSessionSnapshot =
            snapshotProvider?.invoke() ?: sampleSnapshot(MobileSessionPhase.STREAMING).copy(authKind = authKind)
        override suspend fun reconnect(): MobileSessionSnapshot {
            reconnectCalls.incrementAndGet()
            if (failReconnect) throw IllegalStateException("cancelled")
            return reconnectSnapshotProvider?.invoke()
                ?: sampleSnapshot(MobileSessionPhase.STREAMING).copy(authKind = authKind)
        }
        override suspend fun disconnect(reason: String) {
            disconnectReasons += reason
            // 模拟 Rust disconnect 同步推送 CLOSED，验证终态回收监听器已退役。
            sessionListener?.onSessionSnapshotChanged(sampleSnapshot(MobileSessionPhase.CLOSED))
        }
        override fun close() { closedCount.incrementAndGet() }
        override suspend fun requestInputElevation() { elevationCalls.incrementAndGet() }
        override suspend fun setMobileWindowFit(enabled: Boolean, canvasWidthPt: Int, canvasHeightPt: Int, devicePixelRatioX100: Int, isTablet: Boolean) {
            windowFitCalls.incrementAndGet()
            if (failWindowFit) throw IllegalStateException("窗口适配发送失败")
        }
        override suspend fun setAdaptiveMobileDisplayMode(enabled: Boolean, exclusive: Boolean, phoneWidthPx: Int, phoneHeightPx: Int, refreshHz: Int) = Unit
        override suspend fun adjustRemoteFontZoom(delta: Int) { fontZoomDeltas += delta }
        override suspend fun restoreAllRemoteWindows() { restoreAllCalls.incrementAndGet() }
        override suspend fun listRemoteAppsV2(): List<MobileRemoteAppItem> = emptyList()
        override suspend fun diagnoseSessionLink(): MobileLinkDiagnosis {
            diagnoseCalls.incrementAndGet()
            val env = MobilePeerNetEnv(
                natKind = MobileNatTopologyKind.CONE,
                natLabelZh = "锥型 NAT",
                hasGlobalIpv6 = true,
                tunInterface = null,
                proxyDetected = false,
                hwEncode = true,
                captureBackend = "dxgi",
                missingPermissions = emptyList(),
            )
            return MobileLinkDiagnosis(
                cause = MobileLinkRootCause.DIRECT_HEALTHY,
                level = MobileDiagHealthLevel.GOOD,
                qualityVerdict = MobileLinkQualityVerdict.GOOD,
                headline = "直连顺畅",
                detail = "局域网直连正常",
                suggestGuides = false,
                pathMode = MobileLinkPathMode.LAN,
                remoteAddr = "192.168.1.10:19190",
                localAddr = "192.168.1.20:54321",
                rttAvgMs = 6,
                rttMinMs = 5,
                rttMaxMs = 9,
                jitterMs = 1,
                uplinkMbps = 95f,
                downlinkMbps = 140f,
                lossPercent = 0f,
                sameLanMdnsMissed = false,
                localEnv = env,
                remoteEnv = env,
                clashMihomoRules = "  - PROCESS-NAME,nndesk-desktop.exe,DIRECT",
                clashFakeIpFilter = "  - '*.nndesk.local'",
                surgeRules = "PROCESS-NAME,nndesk-desktop,DIRECT",
                singBoxRules = "{}",
                aiAgentPrompt = "agent prompt",
                aiChatPrompt = "chat prompt",
            )
        }
        override fun attachVideoSink(sink: MobileVideoFrameSink) = Unit
        override fun detachSurface() = Unit
        override fun detachVideoSink() = Unit
        override fun notifyVideoFrameRendered(displayId: Int, frameSeq: ULong, connectionGeneration: ULong) = Unit
        override suspend fun createVirtualDisplay(width: Int, height: Int, refreshHz: Int) {
            virtualDisplayCalls.incrementAndGet()
        }
        override suspend fun launchRemoteApp(app: MobileRemoteAppItem) = Unit
        override suspend fun listRemoteApps(): List<MobileRemoteAppItem> = emptyList()
        override fun releaseAllModifiers() = Unit
        override suspend fun removeVirtualDisplay(displayId: Int) = Unit
        override suspend fun requestIdr() {
            idrCalls.incrementAndGet()
        }
        override suspend fun retryVideoCompatibility() {
            retryCalls.incrementAndGet()
            if (retryDelayMs > 0L) kotlinx.coroutines.delay(retryDelayMs)
            if (failRetryVideo) throw IllegalStateException("兼容模式重试失败")
        }
        override suspend fun sendClipboardText(text: String) = Unit
        override fun sendHidKey(hidUsage: Int, pressed: Boolean, modifiersMask: Int) = Unit
        override fun sendKeyCombo(hidUsages: List<Int>) = Unit
        override fun sendMouseButton(button: MobileMouseButton, pressed: Boolean, displayId: Int, xUnit: Float?, yUnit: Float?) = Unit
        override fun sendMouseMoveNorm(displayId: Int, xNorm: Int, yNorm: Int) = Unit
        override fun sendMouseMoveUnit(displayId: Int, xUnit: Float, yUnit: Float) = Unit
        override fun sendMouseRelative(dx: Int, dy: Int) = Unit
        override fun sendMouseWheel(deltaX: Int, deltaY: Int, highResolution: Boolean) = Unit
        override suspend fun sendPowerAction(action: MobilePowerAction) = Unit
        override fun sendText(text: String) = Unit
        override suspend fun setAdaptiveMobileDisplay(enabled: Boolean, phoneWidthPx: Int, phoneHeightPx: Int, refreshHz: Int) = Unit
        override suspend fun setAutoLockOnDisconnect(enabled: Boolean) = Unit
        override fun setControlInteractionMode(mode: MobileInteractionMode) = Unit
        override suspend fun setDisplayDpiScale(displayId: Int, scalePercent: Int) = Unit
        override suspend fun setForceRelay(enabled: Boolean) = Unit
        override suspend fun setHostAudioMuted(muted: Boolean) {
            if (failHostMute) throw IllegalStateException("远端静音失败")
        }
        override suspend fun setLocalAudioMuted(muted: Boolean) = Unit
        override suspend fun setMicPassthrough(enabled: Boolean) {
            if (failMic) throw IllegalStateException("麦克风开启失败")
        }
        override suspend fun setPrivacyCurtain(enabled: Boolean) = Unit
        override suspend fun setStreamQuality(preset: MobileQualityPreset, targetFps: Int) = Unit
        override suspend fun switchDisplay(displayId: Int) = Unit
    }
}
