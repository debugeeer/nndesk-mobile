// @author kongweiguang
package com.nndesk.mobile.bridge

import android.view.Surface
import com.nndesk.mobile.bridge.RustCoreMappers.mergeIntoCursor
import com.nndesk.mobile.bridge.RustCoreMappers.mergeIntoUiState
import com.nndesk.mobile.bridge.RustCoreMappers.readableError
import com.nndesk.mobile.bridge.RustCoreMappers.toCoreApp
import com.nndesk.mobile.bridge.RustCoreMappers.toCoreButton
import com.nndesk.mobile.bridge.RustCoreMappers.toCoreMode
import com.nndesk.mobile.bridge.RustCoreMappers.toCorePower
import com.nndesk.mobile.bridge.RustCoreMappers.toCorePreset
import com.nndesk.mobile.core.MobileAuthKind
import com.nndesk.mobile.core.MobileConnectRequest
import com.nndesk.mobile.core.MobileCoreRuntime
import com.nndesk.mobile.core.MobileCursorSnapshot
import com.nndesk.mobile.core.MobileRemoteSessionInterface
import com.nndesk.mobile.core.MobileSessionListener
import com.nndesk.mobile.core.MobileSessionSnapshot
import com.nndesk.mobile.core.NnDeskNativeBridge
import com.nndesk.mobile.service.ClipboardBridge
import com.nndesk.mobile.service.SessionAudioPump
import com.nndesk.mobile.service.SessionCloseFlush
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 将连接代次、关闭标记与 `MutableStateFlow` 写入绑定在同一临界区内的状态闸门。
 *
 * 设计原因：若先在锁外读取 `closed` / `connectGeneration` 再调用 `_state.update`，
 * 校验与写入之间（含 CAS 重试）仍可能跨越换代或关闭边界，导致旧快照污染新代次。
 * 约束：持有 `lock` 期间严禁调用挂起函数、Rust JNI、回调通知或任何外部重入逻辑，防止死锁。
 */
internal class GenerationStateGate(
    private val mutableState: MutableStateFlow<RemoteSessionUiState>,
) {
    private val lock = Any()
    private var closed: Boolean = false
    private var generation: Long = 0L

    /** 仅用于快速短路；真正写入状态必须经 [updateIfLive] 在锁内原子复检。 */
    fun isLive(gen: Long): Boolean = synchronized(lock) { !closed && gen == generation }

    /** 返回当前是否已关闭。 */
    fun isClosed(): Boolean = synchronized(lock) { closed }

    /** 返回当前代次编号（仅供跨线程观察，状态提交仍须走 [updateIfLive]）。 */
    fun currentGeneration(): Long = synchronized(lock) { generation }

    /** 若未关闭则原子递增代次并提交新代次重置状态；已关闭返回 `null`。 */
    fun beginNewGeneration(resetTransform: (RemoteSessionUiState) -> RemoteSessionUiState): Long? =
        synchronized(lock) {
            if (closed) return null
            generation += 1L
            mutableState.update(resetTransform)
            generation
        }

    /** 幂等关闭会话：同一临界区内原子置位 `closed`、递增代次并提交关闭状态。 */
    fun close(closeTransform: (RemoteSessionUiState) -> RemoteSessionUiState): Boolean =
        synchronized(lock) {
            if (closed) return false
            closed = true
            generation += 1L
            mutableState.update(closeTransform)
            true
        }

    /** 串行提交与代次无关的本地状态更新（如关闭横幅、横竖屏锁、结束重试标记）。 */
    fun updateLocal(transform: (RemoteSessionUiState) -> RemoteSessionUiState) {
        synchronized(lock) {
            mutableState.update(transform)
        }
    }

    /**
     * 在同一临界区内原子核验 `gen` 仍为当前活跃代次并提交状态转换；
     * 若期间已换代或关闭则返回 `false` 且不写入任何状态。
     */
    fun updateIfLive(
        gen: Long,
        transform: (RemoteSessionUiState) -> RemoteSessionUiState,
    ): Boolean = synchronized(lock) {
        if (closed || gen != generation) return false
        mutableState.update(transform)
        true
    }

    /** 若 `gen` 仍为当前活跃代次则返回此刻状态快照，否则返回 `null`。 */
    fun stateIfLive(gen: Long): RemoteSessionUiState? = synchronized(lock) {
        if (closed || gen != generation) null else mutableState.value
    }
}

/**
 * 直连 Rust `MobileRemoteSession` + JNI `NnDeskNativeBridge` 的生产级远程桌面会话控制器。
 *
 * 关键保证：
 * 1. 支持 `SurfaceView` 先于 QUIC 握手就绪时缓存 `Surface`，握手完成后 0ms 自动挂载硬解；
 * 2. `detachSurface()` 在调用线程同步立即调用 `nativeDetachVideoSurface` 释放 `AMediaCodec` 与 `ANativeWindow`；
 * 3. 连接建立后自动联动低延迟双声道 `AudioTrack` 与麦克风 `AudioRecord` PCM16 零分配泵；
 * 4. 退出或取消连接时幂等释放远端修饰键、拔除自适应虚拟屏并通知前台服务下线；
 * 5. **`connectGeneration` 代次守卫**（对齐 iOS `RemoteSessionStore`）：每次全新建连换代，旧句柄迟到的回调一律丢弃；
 *    会话进入 `FAILED` 终态立即回收已关闭的死句柄，「重新连接」用上次参数全新建连，绝不对死句柄空调 `reconnect()`。
 */
internal class RustSessionControllerAdapter(
    private val runtime: MobileCoreRuntime?,
    connectRequest: MobileConnectRequest,
    initialDisplayName: String,
    initialDeviceId: String?,
    defaultLandscape: Boolean,
    initialLaunchApp: RemoteAppItemUi? = null,
    private val clipboardBridge: ClipboardBridge?,
    private val onForegroundStateChanged: (active: Boolean, peerName: String?, micActive: Boolean) -> Unit,
    private val onConnectionFailure: (Throwable) -> Unit = {},
    private val onSessionClosed: (RustSessionControllerAdapter) -> Unit,
    private val onAuthKindConfirmed: (MobileAuthKind) -> Unit = {},
    private val connectSessionFn: suspend (MobileConnectRequest, MobileSessionListener) -> MobileRemoteSessionInterface =
        { req, listener -> requireNotNull(runtime).connectSession(req, listener) },
    private val attachVideoSurfaceFn: (Long, Surface, Int, Int) -> Long = NnDeskNativeBridge::nativeAttachVideoSurface,
    private val detachVideoSurfaceFn: (Long, Long) -> Unit = NnDeskNativeBridge::nativeDetachVideoSurface,
    private val captureSurfaceReleaseWatermarkFn: (Long, Long) -> Long =
        NnDeskNativeBridge::nativeCaptureSurfaceReleaseWatermark,
    private val commitSurfacePresentationFn: (Long, Long, Long) -> Boolean =
        NnDeskNativeBridge::nativeCommitSurfacePresentation,
    private val audioPump: SessionAudioPump = SessionAudioPump(
        pullPlaybackPcm16 = NnDeskNativeBridge::nativePullPlaybackPcm16,
        pushMicPcm16 = NnDeskNativeBridge::nativePushMicPcm16,
    ),
    private val onStaleResultDropped: () -> Unit = {},
) : RemoteSessionController {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // 独立单通道 FIFO 队列：严格按用户操作顺序串行送达控制指令，避免并发乱序且不阻塞建连与诊断
    private val controlQueue = Channel<Pair<Long, suspend (MobileRemoteSessionInterface, Long) -> Unit>>(Channel.UNLIMITED)
    private val surfaceSlot = SessionSurfaceSlot(
        attachVideoSurfaceFn,
        detachVideoSurfaceFn,
        captureSurfaceReleaseWatermarkFn,
        commitSurfacePresentationFn,
    )
    private val videoRecoveryRetryInFlight = AtomicBoolean(false)
    private val pendingInitialLaunchApp = AtomicReference(initialLaunchApp)

    @Volatile
    private var lastConnectRequest: MobileConnectRequest = connectRequest

    private val rustSession: MobileRemoteSessionInterface? get() = surfaceSlot.session

    private var connectJob: Job? = null
    private var timerJob: Job? = null

    private val _state = MutableStateFlow(
        RemoteSessionUiState(
            deviceId = initialDeviceId,
            endpointId = connectRequest.ticketOrEndpoint,
            peerName = initialDisplayName,
            phase = SessionLifecyclePhase.RESOLVING_PEER,
            interactionMode = with(RustCoreMappers) { connectRequest.initialInteractionMode.toUiMode() },
            qualityTier = with(RustCoreMappers) { connectRequest.qualityPreset.toUiTier() },
            targetFps = connectRequest.targetFps,
            localAudioMuted = !connectRequest.audioEnabled,
            landscapeLocked = defaultLandscape,
        ),
    )
    private val stateGate = GenerationStateGate(_state)
    override val state: StateFlow<RemoteSessionUiState> = _state.asStateFlow()

    private val elevation = SessionElevationCoordinator(scope, _state, stateGate::currentGeneration)

    init {
        scope.launch(Dispatchers.IO.limitedParallelism(1)) {
            for ((gen, block) in controlQueue) {
                if (!stateGate.isLive(gen)) continue
                val session = rustSession ?: continue
                runCatching { block(session, gen) }.onFailure { err ->
                    if (!stateGate.isLive(gen)) {
                        onStaleResultDropped()
                        return@onFailure
                    }
                    val fresh = runCatching { session.snapshot() }.getOrNull()
                    val msg = readableError(err)
                    // 原子校验代次并提交，避免 snapshot() 返回后与换代/关闭并发交错污染新代次。
                    if (!stateGate.updateIfLive(gen) { cur ->
                            fresh?.mergeIntoUiState(cur, priorityBanner = msg) ?: cur.copy(bannerMessage = msg)
                        }
                    ) {
                        onStaleResultDropped()
                        return@onFailure
                    }
                    if (stateGate.isLive(gen)) {
                        val handle = runCatching { session.nativeHandle() }.getOrDefault(0L)
                        if (handle != 0L) syncAudioAndForegroundService(handle, gen)
                    }
                }
            }
        }
        startConnection(connectRequest)
    }

    /** 返回当前活跃 Rust 会话底层整数句柄（供会话内打开终端/文件传输直接零握手复用连接）。 */
    fun activeNativeHandleOrNull(): Long? = rustSession?.nativeHandle()

    /** 在当前已连接远控会话内直接拉起指定远端桌面应用。 */
    fun launchRemoteApp(app: RemoteAppItemUi) {
        val current = rustSession
        if (current != null) {
            val gen = stateGate.currentGeneration()
            scope.launch { launchAppOn(current, gen, app, "正在远端启动「${app.name}」") }
        } else {
            pendingInitialLaunchApp.set(app)
        }
    }

    /**
     * 换代并以给定参数全新建连，同时在同一临界区内清空上一代次的横幅提示、光标形状与协商原因去重历史。
     *
     * 设计原因：代次递增与状态重置原子绑定，确保旧会话迟到的快照或失败回读无法在换代窗口内混入新代次；
     * 旧句柄（含已 `cancelled` 的 FAILED 句柄）在换代后经 [retireSession] 回收。
     */
    private fun startConnection(request: MobileConnectRequest) {
        val gen = stateGate.beginNewGeneration { current ->
            current.copy(
                phase = SessionLifecyclePhase.CONNECTING_TRANSPORT,
                bannerMessage = null,
                errorMessage = null,
                reconnectAttempt = 0,
                seenAdjustmentReasons = emptySet(),
                pendingAdjustmentReasons = emptyList(),
                cursor = current.cursor.copy(
                    shapeId = 0L,
                    visible = false,
                    width = 0,
                    height = 0,
                    hotspotX = 0,
                    hotspotY = 0,
                    rgbaBytes = ByteArray(0),
                ),
            )
        } ?: return
        connectJob?.cancel()
        lastConnectRequest = request
        elevation.reset()
        detachCurrentSession()?.let { retireSession(it, "superseded_by_new_connect") }
        connectJob = scope.launch {
            val listener = GenerationListener(gen)
            runCatching {
                connectSessionFn(request, listener)
            }.onSuccess { session ->
                if (!stateGate.isLive(gen)) {
                    retireSession(session, "cancelled_during_handshake", shutdownMedia = false)
                    onStaleResultDropped()
                    return@onSuccess
                }
                val snap = session.snapshot()
                // snapshot() 可能跨越换代或关闭边界；尚未安装进 surfaceSlot 前回收不干扰新代次音视频。
                if (!stateGate.updateIfLive(gen) { snap.mergeIntoUiState(it) }) {
                    retireSession(session, "superseded_during_snapshot", shutdownMedia = false)
                    onStaleResultDropped()
                    return@onSuccess
                }
                surfaceSlot.setSession(session)
                listener.sessionRef.set(session)
                if (!stateGate.isLive(gen)) {
                    if (surfaceSlot.takeSessionIfSame(session)) {
                        retireSession(session, "superseded_after_snapshot")
                    }
                    onStaleResultDropped()
                    return@onSuccess
                }
                rememberConfirmedAuth(snap)
                if (stateGate.stateIfLive(gen)?.phase == SessionLifecyclePhase.FAILED) {
                    onTerminalFailure(gen, session)
                    return@onSuccess
                }
                val handle = runCatching { session.nativeHandle() }.getOrDefault(0L)
                if (stateGate.isLive(gen) && surfaceSlot.bindPendingIfPresent(handle)) requestIdr()
                syncAudioAndForegroundService(handle, gen)
                if (stateGate.isLive(gen)) {
                    pendingInitialLaunchApp.getAndSet(null)?.let { launchAppOn(session, gen, it, "已为您拉起「${it.name}」") }
                    startElapsedTimer()
                }
            }.onFailure { err ->
                val committed = stateGate.updateIfLive(gen) {
                    it.copy(phase = SessionLifecyclePhase.FAILED, errorMessage = readableError(err))
                }
                if (committed) {
                    onConnectionFailure(err)
                    onForegroundStateChanged(false, null, false)
                } else {
                    onStaleResultDropped()
                }
            }
        }
    }

    private suspend fun launchAppOn(
        session: MobileRemoteSessionInterface,
        gen: Long,
        app: RemoteAppItemUi,
        okBanner: String,
    ) {
        runCatching { session.launchRemoteApp(app.toCoreApp()) }
            .onSuccess { stateGate.updateIfLive(gen) { it.copy(bannerMessage = okBanner) } }
            .onFailure { err -> stateGate.updateIfLive(gen) { it.copy(bannerMessage = "启动应用失败：${readableError(err)}") } }
    }

    private fun detachCurrentSession(): MobileRemoteSessionInterface? = surfaceSlot.takeSession()

    /**
     * 回收一个不再使用的会话句柄：仅当该句柄曾挂载到当前音视频槽位（`shutdownMedia = true`）时
     * 才同步停音频泵并解绑 Surface，避免被取代的未挂载握手误关新代次音视频；最后异步断开并 `close()`。
     */
    private fun retireSession(
        session: MobileRemoteSessionInterface,
        reason: String,
        shutdownMedia: Boolean = true,
    ) {
        if (shutdownMedia) {
            audioPump.shutdown()
            val handle = runCatching { session.nativeHandle() }.getOrDefault(0L)
            if (handle != 0L) runCatching { detachVideoSurfaceFn(handle, 0L) }
        }
        CoroutineScope(Dispatchers.IO).launch {
            runCatching { session.releaseAllModifiers() }
            runCatching { session.disconnect(reason) }
            runCatching { (session as? AutoCloseable)?.close() }
        }
    }

    /**
     * 会话进入 `FAILED` 终态：仅当槽位仍持有 [failedSession] 时才原子摘除并销毁，
     * 防止校验通过后恰逢换代而误摘或误关新代次刚挂载的会话与前台服务。
     */
    private fun onTerminalFailure(gen: Long, failedSession: MobileRemoteSessionInterface?) {
        val current = stateGate.stateIfLive(gen) ?: return
        current.errorMessage?.let { onConnectionFailure(IllegalStateException(it)) }
        timerJob?.cancel()
        elevation.reset()
        if (failedSession != null && surfaceSlot.takeSessionIfSame(failedSession)) {
            retireSession(failedSession, "terminal_failed")
        }
        if (stateGate.isLive(gen)) {
            onForegroundStateChanged(false, null, false)
        }
    }
    override fun attachSurface(surface: Surface, width: Int, height: Int) {
        if (!stateGate.isClosed() && surfaceSlot.attach(surface, width, height)) requestIdr()
    }
    override fun detachSurface() = surfaceSlot.detach()
    override fun detachSurface(destroyedSurface: Surface) = surfaceSlot.detach(destroyedSurface)

    /** doFrame 同步采样水位；release 输出缓冲不会调用这里。 */
    override fun captureSurfacePresentationCutoff(): SurfacePresentationCutoff? =
        surfaceSlot.capturePresentationCutoff()

    /** 只允许 UI 携带 doFrame 凭据进入；release 输出缓冲不会调用这里。 */
    override fun commitSurfacePresentation(cutoff: SurfacePresentationCutoff): Boolean =
        surfaceSlot.commitPresentation(cutoff)

    override fun sendMouseMove(displayId: Int, xNorm: Int, yNorm: Int) {
        val ux = (xNorm.coerceIn(0, 65535) / 65535f).coerceIn(0f, 1f)
        val uy = (yNorm.coerceIn(0, 65535) / 65535f).coerceIn(0f, 1f)
        stateGate.updateLocal { it.copy(cursor = it.cursor.copy(xUnit = ux, yUnit = uy)) }
        rustSession?.sendMouseMoveNorm(displayId, xNorm, yNorm)
    }

    override fun sendMouseMoveUnit(displayId: Int, xUnit: Float, yUnit: Float) {
        val ux = xUnit.coerceIn(0f, 1f); val uy = yUnit.coerceIn(0f, 1f)
        stateGate.updateLocal { it.copy(cursor = it.cursor.copy(xUnit = ux, yUnit = uy)) }
        rustSession?.sendMouseMoveUnit(displayId, ux, uy)
    }

    override fun sendMouseRelative(dx: Int, dy: Int) {
        stateGate.updateLocal { cur ->
            val nx = (cur.cursor.xUnit + dx.toFloat() / cur.videoWidth.coerceAtLeast(1)).coerceIn(0f, 1f)
            val ny = (cur.cursor.yUnit + dy.toFloat() / cur.videoHeight.coerceAtLeast(1)).coerceIn(0f, 1f)
            cur.copy(cursor = cur.cursor.copy(xUnit = nx, yUnit = ny))
        }
        rustSession?.sendMouseRelative(dx, dy)
    }

    override fun sendMouseButton(button: RemoteMouseButton, pressed: Boolean, displayId: Int, xNorm: Int?, yNorm: Int?) =
        sendMouseButtonUnit(
            button, pressed, displayId,
            xNorm?.let { (it.coerceIn(0, 65535) / 65535f).coerceIn(0f, 1f) },
            yNorm?.let { (it.coerceIn(0, 65535) / 65535f).coerceIn(0f, 1f) },
        )

    override fun sendMouseButtonUnit(button: RemoteMouseButton, pressed: Boolean, displayId: Int, xUnit: Float?, yUnit: Float?) {
        if (xUnit != null && yUnit != null) {
            stateGate.updateLocal { it.copy(cursor = it.cursor.copy(xUnit = xUnit.coerceIn(0f, 1f), yUnit = yUnit.coerceIn(0f, 1f))) }
        }
        rustSession?.sendMouseButton(button.toCoreButton(), pressed, displayId, xUnit, yUnit)
    }

    override fun sendMouseWheel(deltaX: Int, deltaY: Int, highRes: Boolean) { rustSession?.sendMouseWheel(deltaX, deltaY, highRes) }
    override fun sendKeyHid(hidUsage: Int, pressed: Boolean, modifiersMask: Int) { rustSession?.sendHidKey(hidUsage, pressed, modifiersMask) }
    override fun sendKeyCombo(hidUsages: List<Int>) { rustSession?.sendKeyCombo(hidUsages) }
    override fun sendText(text: String) { rustSession?.sendText(text) }
    override fun releaseAllModifiers() { rustSession?.releaseAllModifiers() }

    /**
     * 切换本地操控模式：只读授权会话强制锁定为 `VIEW_ONLY` 并给出明确提示，杜绝假解锁画假光标空转。
     */
    override fun setInteractionMode(mode: SessionInteractionMode) {
        if (!_state.value.grantedFullControl && mode != SessionInteractionMode.VIEW_ONLY) {
            stateGate.updateLocal {
                it.copy(interactionMode = SessionInteractionMode.VIEW_ONLY, bannerMessage = "当前会话为只读观看授权，无法切换操控模式")
            }
            return
        }
        stateGate.updateLocal { it.copy(interactionMode = mode) }
        rustSession?.setControlInteractionMode(mode.toCoreMode())
    }

    override fun switchDisplay(displayId: Int) = launchControl { it.switchDisplay(displayId) }
    override fun attachVirtualDisplay(width: Int, height: Int, refreshHz: Int) = launchMutation { it.createVirtualDisplay(width, height, refreshHz) }
    override fun detachVirtualDisplay(displayId: Int) = launchMutation { it.removeVirtualDisplay(displayId) }
    override fun setPhoneAspectVirtualDisplay(enabled: Boolean, widthPx: Int, heightPx: Int, refreshHz: Int) =
        launchMutation { it.setAdaptiveMobileDisplay(enabled, widthPx, heightPx, refreshHz) }
    override fun setDisplayDpiScale(displayId: Int, scalePercent: Int) = launchMutation { it.setDisplayDpiScale(displayId, scalePercent) }
    override fun setStreamQuality(tier: StreamQualityTier, targetFps: Int) = launchControl { it.setStreamQuality(tier.toCorePreset(), targetFps) }
    override fun setForceRelay(enabled: Boolean) = launchControl { it.setForceRelay(enabled) }

    override fun setLocalAudioMuted(muted: Boolean) {
        stateGate.updateLocal { it.copy(localAudioMuted = muted) }
        launchControlWithGen { session, gen ->
            session.setLocalAudioMuted(muted)
            syncAudioAndForegroundService(session.nativeHandle(), gen)
        }
    }

    override fun setMicPassthrough(enabled: Boolean) {
        stateGate.updateLocal { it.copy(micPassthroughEnabled = enabled) }
        launchControlWithGen { session, gen ->
            session.setMicPassthrough(enabled)
            syncAudioAndForegroundService(session.nativeHandle(), gen)
        }
    }

    override fun setHostMuted(muted: Boolean) = launchHostMute(muted)
    override fun setPrivacyScreen(enabled: Boolean) = launchMutation { it.setPrivacyCurtain(enabled) }
    override fun setLockOnDisconnect(enabled: Boolean) = launchMutation { it.setAutoLockOnDisconnect(enabled) }
    override fun setLandscapeLocked(landscape: Boolean) { stateGate.updateLocal { it.copy(landscapeLocked = landscape) } }
    override fun sendCtrlAltDel() = sendPowerCommand(RemotePowerCommand.SEND_CTRL_ALT_DEL)
    override fun sendPowerCommand(command: RemotePowerCommand) = launchMutation { it.sendPowerAction(command.toCorePower()) }

    override fun syncClipboardToRemote(textOverride: String?) {
        if (!_state.value.canMutateRemote) return
        val text = textOverride ?: clipboardBridge?.readPrimaryText()
        if (text.isNullOrEmpty()) {
            stateGate.updateLocal { it.copy(bannerMessage = "手机剪贴板当前没有可发送的文本") }
            return
        }
        launchControlWithGen { session, gen ->
            session.sendClipboardText(text)
            stateGate.updateIfLive(gen) { it.copy(bannerMessage = "已同步剪贴板至远端电脑") }
        }
    }

    override fun requestIdr() = launchControl { it.requestIdr() }
    /** 发起单飞视频兼容模式重试；失败回读快照后经代次闸门原子提交，并通过 `priorityBanner` 避免吞掉新到的调整原因。 */
    override fun retryVideoCompatibility() {
        if (stateGate.isClosed() || !videoRecoveryRetryInFlight.compareAndSet(false, true)) return
        val gen = stateGate.currentGeneration()
        stateGate.updateIfLive(gen) { it.copy(isRetryingVideoRecovery = true) }
        scope.launch(Dispatchers.IO) {
            try {
                val session = rustSession ?: return@launch
                if (!stateGate.isLive(gen)) return@launch
                runCatching { session.retryVideoCompatibility() }.onFailure { err ->
                    if (!stateGate.isLive(gen)) {
                        onStaleResultDropped()
                        return@onFailure
                    }
                    val fresh = runCatching { session.snapshot() }.getOrNull()
                    val msg = readableError(err)
                    if (!stateGate.updateIfLive(gen) { cur ->
                            fresh?.mergeIntoUiState(cur, priorityBanner = msg) ?: cur.copy(bannerMessage = msg)
                        }
                    ) {
                        onStaleResultDropped()
                    }
                }
            } finally {
                // 先更新 UI 再释放原子守卫，避免旧任务清掉新一次重试的状态。
                stateGate.updateLocal { it.copy(isRetryingVideoRecovery = false) }
                videoRecoveryRetryInFlight.set(false)
            }
        }
    }

    override fun requestInputElevation() {
        val session = rustSession ?: return
        elevation.request { session.requestInputElevation() }
    }

    override fun dismissInputElevationBanner() {
        stateGate.updateLocal { it.copy(inputElevationRequired = false) }
    }

    override fun setMobileWindowFit(enabled: Boolean, canvasWidthPt: Int, canvasHeightPt: Int, devicePixelRatioX100: Int, isTablet: Boolean) {
        if (!_state.value.canMutateRemote) return
        if (!_state.value.capabilities.supportsMobileViewportFit) {
            stateGate.updateLocal { it.copy(bannerMessage = "远端电脑版本暂不支持单窗就地自适应，请升级至新版") }
            return
        }
        stateGate.updateLocal { it.copy(mobileWindowFitEnabled = enabled) }
        launchControl { it.setMobileWindowFit(enabled, canvasWidthPt, canvasHeightPt, devicePixelRatioX100, isTablet) }
    }

    override fun adjustRemoteFontZoom(delta: Int) {
        if (_state.value.canMutateRemote && _state.value.capabilities.supportsMobileViewportFit) {
            launchControl { it.adjustRemoteFontZoom(delta) }
        }
    }

    override fun restoreAllRemoteWindows() {
        if (!_state.value.canMutateRemote || !_state.value.capabilities.supportsMobileViewportFit) return
        launchControlWithGen { session, gen ->
            session.restoreAllRemoteWindows()
            stateGate.updateIfLive(gen) { cur -> cur.copy(bannerMessage = "已请求还原被控端全部窗口几何与字号") }
        }
    }

    override fun runLinkDiagnosis() {
        val session = rustSession ?: return
        if (_state.value.linkDiagnosing) return
        val gen = stateGate.currentGeneration()
        if (!stateGate.updateIfLive(gen) { it.copy(linkDiagnosing = true) }) return
        scope.launch {
            runCatching { session.diagnoseSessionLink().toUiDiagnosis() }
                .onSuccess { d -> stateGate.updateIfLive(gen) { it.copy(linkDiagnosis = d, linkDiagnosing = false) } }
                .onFailure { e -> stateGate.updateIfLive(gen) { it.copy(linkDiagnosing = false, bannerMessage = "链路诊断失败：${readableError(e)}") } }
        }
    }

    override fun copyTextToClipboard(label: String, text: String) {
        if (text.isBlank()) return
        clipboardBridge?.writeLocalText(label, text)
        stateGate.updateLocal { it.copy(bannerMessage = "已复制$label") }
    }

    /** 仅关闭当前顶部提示横幅并按需弹出暂存的调整原因，保留失败终态的 `errorMessage`。 */
    override fun dismissBanner() {
        stateGate.updateLocal { RustCoreMappers.dismissBannerState(it) }
    }

    /** 将内核确认的获胜模式写回重连请求；仅在变化时通知缓存，避免重复副作用。 */
    private fun rememberConfirmedAuth(snapshot: MobileSessionSnapshot) {
        if (lastConnectRequest.authKind == snapshot.authKind && !lastConnectRequest.allowUnattendedFallback) return
        lastConnectRequest = lastConnectRequest.copy(
            authKind = snapshot.authKind,
            allowUnattendedFallback = false,
        )
        onAuthKindConfirmed(snapshot.authKind)
    }

    /**
     * 手动重连：FAILED 终态或句柄已回收时用上次参数全新建连；活跃句柄则走内核快速重连，
     * 快速重连失败（句柄已 `cancelled`）同样降级为全新建连，避免对死句柄空转。
     */
    override fun reconnect() {
        if (stateGate.isClosed()) return
        resetCursorForNewGeneration()
        releaseAllModifiers()
        val existing = rustSession
        if (existing == null || _state.value.phase == SessionLifecyclePhase.FAILED) {
            startConnection(lastConnectRequest)
            return
        }
        val gen = stateGate.currentGeneration()
        scope.launch {
            runCatching { existing.reconnect() }
                .onSuccess { snap ->
                    if (!stateGate.updateIfLive(gen) { snap.mergeIntoUiState(it) }) {
                        onStaleResultDropped()
                        return@onSuccess
                    }
                    rememberConfirmedAuth(snap)
                    if (stateGate.stateIfLive(gen)?.phase == SessionLifecyclePhase.FAILED) startConnection(lastConnectRequest)
                }
                .onFailure {
                    if (stateGate.isLive(gen)) startConnection(lastConnectRequest)
                }
        }
    }

    /** 清除上一代形状与可见性，保留本地归一化坐标；触点涟漪由 View 独立持有，不受影响。 */
    private fun resetCursorForNewGeneration() {
        stateGate.updateLocal { current ->
            current.copy(
                cursor = current.cursor.copy(
                    shapeId = 0L,
                    visible = false,
                    width = 0,
                    height = 0,
                    hotspotX = 0,
                    hotspotY = 0,
                    rgbaBytes = ByteArray(0),
                ),
            )
        }
    }

    /** 原子关闭会话、递增代次并清空暂存的调整原因，确保退出后不会再弹出延迟横幅或混入旧快照。 */
    override fun disconnect() {
        if (!stateGate.close { it.copy(phase = SessionLifecyclePhase.CLOSED, pendingAdjustmentReasons = emptyList()) }) return
        connectJob?.cancel()
        timerJob?.cancel()
        controlQueue.close()
        audioPump.shutdown()
        detachSurface()
        val session = detachCurrentSession()
        onForegroundStateChanged(false, null, false)
        onSessionClosed(this)

        CoroutineScope(Dispatchers.IO).launch {
            runCatching { session?.releaseAllModifiers() }
            runCatching { session?.disconnect("user_exit") }
            runCatching { (session as? AutoCloseable)?.close() }
            scope.cancel()
        }.also(SessionCloseFlush::track)
    }

    /**
     * 绑定单一代次的内核回调监听器：所有状态写入均经 [GenerationStateGate.updateIfLive] 原子守卫，
     * 杜绝校验通过后换代或关闭导致的旧快照/错误污染新代次。
     */
    private inner class GenerationListener(private val gen: Long) : MobileSessionListener {
        val sessionRef = AtomicReference<MobileRemoteSessionInterface?>(null)

        override fun onSessionSnapshotChanged(snapshot: MobileSessionSnapshot) {
            if (!stateGate.updateIfLive(gen) { snapshot.mergeIntoUiState(it) }) {
                onStaleResultDropped()
                return
            }
            rememberConfirmedAuth(snapshot)
            if (stateGate.stateIfLive(gen)?.phase == SessionLifecyclePhase.FAILED) {
                onTerminalFailure(gen, sessionRef.get())
                return
            }
            if (!stateGate.isLive(gen)) return
            val handle = sessionRef.get()?.let { runCatching { it.nativeHandle() }.getOrDefault(0L) } ?: 0L
            if (handle != 0L) syncAudioAndForegroundService(handle, gen)
        }

        override fun onVideoSizeChanged(displayId: Int, width: Int, height: Int) {
            if (width <= 0 || height <= 0) return
            stateGate.updateIfLive(gen) {
                it.copy(
                    activeDisplayId = displayId, videoWidth = width, videoHeight = height,
                    telemetry = it.telemetry.copy(width = width, height = height),
                )
            }
        }

        override fun onCursorUpdated(cursor: MobileCursorSnapshot) {
            stateGate.updateIfLive(gen) { it.copy(cursor = cursor.mergeIntoCursor(it.cursor)) }
        }

        override fun onRemoteClipboardText(text: String) {
            if (stateGate.isLive(gen) && text.isNotEmpty()) clipboardBridge?.applyRemoteClipboardText(text)
        }

        override fun onSystemControlAck(action: String, accepted: Boolean, detail: String?) {
            var handled = false
            val committed = stateGate.updateIfLive(gen) { cur ->
                val reduced = SessionElevationPolicy.reduceAck(cur, action, accepted, detail)
                if (reduced != null) {
                    handled = true
                    reduced
                } else if (!accepted && !detail.isNullOrBlank()) {
                    cur.copy(bannerMessage = detail)
                } else {
                    cur
                }
            }
            if (committed && handled) elevation.cancelTimeoutIfIdle()
        }

        override fun onSessionError(message: String) {
            if (message.isBlank()) return
            val uipi = SessionElevationPolicy.looksLikeUipiBlock(message)
            val committed = stateGate.updateIfLive(gen) {
                it.copy(bannerMessage = message, inputElevationRequired = it.inputElevationRequired || uipi)
            }
            if (committed) onConnectionFailure(IllegalStateException(message))
        }
    }

    /** 按代次读取状态并联动音频泵与前台服务，禁止旧代次句柄覆盖新代次运行态。 */
    private fun syncAudioAndForegroundService(handle: Long, expectedGen: Long) {
        val cur = stateGate.stateIfLive(expectedGen) ?: return
        val isStreaming = cur.phase == SessionLifecyclePhase.STREAMING || cur.phase == SessionLifecyclePhase.RECONNECTING
        audioPump.setPlaybackActive(handle, isStreaming && !cur.localAudioMuted)
        audioPump.setMicCaptureActive(handle, isStreaming && cur.micPassthroughEnabled)
        if (stateGate.isLive(expectedGen)) onForegroundStateChanged(isStreaming, cur.peerName, cur.micPassthroughEnabled)
    }

    private fun startElapsedTimer() {
        timerJob?.cancel()
        val gen = stateGate.currentGeneration()
        timerJob = scope.launch {
            while (isActive && stateGate.isLive(gen)) {
                delay(1_000L)
                stateGate.updateIfLive(gen) { cur ->
                    if (cur.phase == SessionLifecyclePhase.STREAMING) {
                        cur.copy(connectedElapsedSecs = cur.connectedElapsedSecs + 1L)
                    } else {
                        cur
                    }
                }
            }
        }
    }

    /** 被控端静音不进入单线程 controlQueue：快速点击立即进入 Rust 单飞 tracker，失败回读后经代次闸门原子提交。 */
    private fun launchHostMute(muted: Boolean) {
        if (!_state.value.canMutateRemote) return
        val gen = stateGate.currentGeneration()
        scope.launch(Dispatchers.IO) {
            val session = rustSession ?: return@launch
            if (!stateGate.isLive(gen)) return@launch
            runCatching { session.setHostAudioMuted(muted) }.onFailure { err ->
                if (!stateGate.isLive(gen)) {
                    onStaleResultDropped()
                    return@onFailure
                }
                val fresh = runCatching { session.snapshot() }.getOrNull()
                val msg = readableError(err)
                if (!stateGate.updateIfLive(gen) { cur ->
                        fresh?.mergeIntoUiState(cur, priorityBanner = msg) ?: cur.copy(bannerMessage = msg)
                    }
                ) {
                    onStaleResultDropped()
                    return@onFailure
                }
                if (stateGate.isLive(gen)) {
                    val handle = runCatching { session.nativeHandle() }.getOrDefault(0L)
                    if (handle != 0L) syncAudioAndForegroundService(handle, gen)
                }
            }
        }
    }

    private fun launchMutation(block: suspend (MobileRemoteSessionInterface) -> Unit) {
        if (_state.value.canMutateRemote) launchControl(block)
    }

    private fun launchControl(block: suspend (MobileRemoteSessionInterface) -> Unit) =
        launchControlWithGen { session, _ -> block(session) }

    private fun launchControlWithGen(block: suspend (MobileRemoteSessionInterface, Long) -> Unit) {
        if (rustSession == null || stateGate.isClosed()) return
        controlQueue.trySend(stateGate.currentGeneration() to block)
    }
}
