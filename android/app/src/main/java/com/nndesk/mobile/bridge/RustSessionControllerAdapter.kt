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
import com.nndesk.mobile.core.MobileSessionPhase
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
    private var terminalFailed: Boolean = false

    /** 仅用于快速短路；真正写入状态必须经 [updateIfLive] 在锁内原子复检。 */
    fun isLive(gen: Long): Boolean = synchronized(lock) { !closed && gen == generation }

    /** 返回当前是否已关闭。 */
    fun isClosed(): Boolean = synchronized(lock) { closed }

    /** 返回当前代次编号（仅供跨线程观察，状态提交仍须走 [updateIfLive]）。 */
    fun currentGeneration(): Long = synchronized(lock) { generation }

    /** 若未关闭则原子递增代次并提交新代次重置状态；已关闭返回 `null`。 */
    fun beginNewGeneration(resetTransform: (RemoteSessionUiState) -> RemoteSessionUiState): Long? =
        beginNewGenerationWithReset(onLocked = {}, resetTransform = resetTransform)?.first

    /**
     * 若未关闭则在同一临界区内原子递增代次、执行纯内存换代动作 [onLocked]（如摘除旧 `connectJob` 与旧句柄）
     * 并提交新代次重置状态；锁序固定为 `stateGate.lock -> surfaceSlot.lock`，严禁锁内调用 JNI 或挂起函数。
     */
    fun <R> beginNewGenerationWithReset(
        onLocked: () -> R,
        resetTransform: (RemoteSessionUiState) -> RemoteSessionUiState,
    ): Pair<Long, R>? = synchronized(lock) {
        if (closed) return null
        generation += 1L
        val captured = onLocked()
        mutableState.update(resetTransform)
        terminalFailed = false
        generation to captured
    }

    /** 幂等关闭会话：同一临界区内原子置位 `closed`、递增代次、执行纯内存清理并提交关闭状态。 */
    fun close(
        onClosedLocked: () -> Unit = {},
        closeTransform: (RemoteSessionUiState) -> RemoteSessionUiState,
    ): Boolean = synchronized(lock) {
        if (closed) return false
        closed = true
        generation += 1L
        onClosedLocked()
        mutableState.update(closeTransform)
        true
    }

    /** 串行提交与代次无关的本地状态更新（如关闭横幅、横竖屏锁、结束重试标记）。 */
    fun updateLocal(transform: (RemoteSessionUiState) -> RemoteSessionUiState) {
        synchronized(lock) {
            mutableState.update(transform)
            if (mutableState.value.phase == SessionLifecyclePhase.FAILED) terminalFailed = true
        }
    }

    /**
     * 在同一临界区内原子核验 `gen` 仍为当前活跃代次并提交状态转换；
     * 若期间已换代或关闭则返回 `false` 且不写入任何状态。
     */
    fun updateIfLive(
        gen: Long,
        transform: (RemoteSessionUiState) -> RemoteSessionUiState,
    ): Boolean = commitIfLiveAndRun(gen = gen, transform = transform, onCommittedLocked = {})

    /** 完整快照专用入口：当前代次进入 FAILED 后拒绝任何迟到的完整快照覆盖，局部状态更新不受影响。 */
    fun updateSnapshotIfLive(
        gen: Long,
        transform: (RemoteSessionUiState) -> RemoteSessionUiState,
    ): Boolean = commitIfLiveAndRun(
        gen = gen,
        transform = transform,
        onCommittedLocked = {},
        isSnapshot = true,
    )

    /**
     * 在同一临界区内原子核验 `gen` 存活、提交状态并执行纯内存绑定动作 [onCommittedLocked]
     * （例如安装 `surfaceSlot` 会话句柄与监听器句柄引用），消除状态已提交但句柄被旧代次覆盖的窗口。
     */
    fun commitIfLiveAndRun(
        gen: Long,
        transform: (RemoteSessionUiState) -> RemoteSessionUiState,
        onCommittedLocked: () -> Unit,
        isSnapshot: Boolean = false,
    ): Boolean = synchronized(lock) {
        if (closed || gen != generation || (isSnapshot && terminalFailed)) return false
        mutableState.update(transform)
        if (mutableState.value.phase == SessionLifecyclePhase.FAILED) terminalFailed = true
        onCommittedLocked()
        true
    }

    /** 仅在 `gen` 仍为当前活跃代次时执行纯内存动作（如登记当前 `connectJob`）。 */
    fun runIfLiveLocked(gen: Long, action: () -> Unit): Boolean = synchronized(lock) {
        if (closed || gen != generation) return false
        action()
        true
    }

    /** 仅执行纯内存动作；与安装/摘除共用状态锁，锁序固定为 `stateGate.lock -> surfaceSlot.lock`。 */
    fun runLocked(action: () -> Unit) = synchronized(lock) { action() }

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
    private val listenerRegistry = AtomicReference<GenerationListener?>(null)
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
                    // 完整快照还需通过终态守卫，避免控制失败回读覆盖已经进入 FAILED 的同代次状态。
                    if (!applySessionSnapshot(gen, session) { cur ->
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
     * 换代并以给定参数全新建连，同时在同一临界区内完成代次递增、摘除旧 `connectJob` / 旧句柄与状态重置。
     *
     * 设计原因：锁序固定为 `stateGate.lock -> surfaceSlot.lock` 且锁内仅操作内存字段，
     * 防止并发 `startConnection()` 误取消新任务或旧代次在状态提交后覆盖新代次句柄。
     */
    private fun startConnection(request: MobileConnectRequest) {
        val started = stateGate.beginNewGenerationWithReset(
            onLocked = {
                val previousJob = connectJob
                connectJob = null
                val previousSession = surfaceSlot.takeSessionWithAttachment()
                // 持久化的重连参数始终清零 forceTakeover，确保普通重连绝不隐式抢占其他设备会话。
                lastConnectRequest = request.copy(forceTakeover = false)
                previousJob to previousSession
            },
            resetTransform = { current ->
                current.copy(
                    phase = SessionLifecyclePhase.CONNECTING_TRANSPORT,
                    bannerMessage = null,
                    errorMessage = null,
                    takeoverConflict = null,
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
            },
        ) ?: return
        val (gen, previous) = started
        val (previousJob, previousSession) = previous
        previousJob?.cancel()
        elevation.reset()
        previousSession?.let {
            retireSession(
                session = it.session,
                reason = "superseded_by_new_connect",
                ownerGen = it.sessionGeneration,
                attachedHandle = it.attachedHandle,
                attachedGeneration = it.attachedGeneration,
            )
        }

        val newJob = scope.launch {
            val listener = GenerationListener(gen)
            // 注册也受代次闸门约束，迟到的旧协程或已关闭适配器不得覆盖当前监听器。
            stateGate.runIfLiveLocked(gen) { listenerRegistry.set(listener) }
            runCatching {
                connectSessionFn(request, listener)
            }.onSuccess { session ->
                if (!stateGate.isLive(gen)) {
                    retireSession(session, "cancelled_during_handshake", shutdownMedia = false, ownerGen = gen)
                    onStaleResultDropped()
                    return@onSuccess
                }
                // Rust 可能在 connectSessionFn 返回前已经推送 FAILED；退役监听器不得安装返回的失败句柄。
                if (listener.isRetired()) {
                    onTerminalFailure(gen, session, listener)
                    return@onSuccess
                }
                val snap = session.snapshot()
                // 安装与摘除共用 stateGate.lock；已终态或已退役时不得用晚到的成功快照覆盖 FAILED。
                val committed = applySessionSnapshot(
                    gen = gen,
                    session = session,
                    listener = listener,
                    onCommittedLocked = {
                        if (!listener.isRetired()) {
                            surfaceSlot.setSession(session, gen)
                            listener.sessionRef.set(session)
                        }
                    },
                ) { current ->
                    if (listener.isRetired() || current.phase == SessionLifecyclePhase.FAILED) {
                        current
                    } else {
                        snap.mergeIntoUiState(current)
                    }
                }
                if (listener.isRetired()) {
                    // 临界区后再次检查：已安装则按实例身份摘除，未安装则直接回收，二者仅执行一次。
                    onTerminalFailure(gen, session, listener)
                    return@onSuccess
                }
                if (!committed) {
                    retireSession(session, "superseded_during_snapshot", shutdownMedia = false, ownerGen = gen)
                    onStaleResultDropped()
                    return@onSuccess
                }
                rememberConfirmedAuth(gen, snap)
                if (stateGate.stateIfLive(gen)?.phase == SessionLifecyclePhase.FAILED) {
                    onTerminalFailure(gen, session, listener)
                    return@onSuccess
                }
                val handle = runCatching { session.nativeHandle() }.getOrDefault(0L)
                if (stateGate.isLive(gen) && surfaceSlot.bindPendingIfPresent(session, gen, handle)) requestIdr()
                syncAudioAndForegroundService(handle, gen)
                if (stateGate.isLive(gen)) {
                    pendingInitialLaunchApp.getAndSet(null)?.let { launchAppOn(session, gen, it, "已为您拉起「${it.name}」") }
                    startElapsedTimer()
                }
            }.onFailure { err ->
                val conflict = (err as? com.nndesk.mobile.core.MobileException.SessionTakeoverConflict)
                    ?: (err.cause as? com.nndesk.mobile.core.MobileException.SessionTakeoverConflict)
                val conflictUi = conflict?.let {
                    SessionTakeoverConflictUi(
                        holderName = it.holderName,
                        takeoverAllowed = it.takeoverAllowed,
                        reason = it.reason,
                    )
                }
                val committed = stateGate.updateIfLive(gen) {
                    it.copy(
                        phase = SessionLifecyclePhase.FAILED,
                        errorMessage = readableError(err),
                        takeoverConflict = conflictUi,
                    )
                }
                if (committed) {
                    onConnectionFailure(err)
                    onForegroundStateChanged(false, null, false)
                } else {
                    onStaleResultDropped()
                }
            }
        }
        if (!stateGate.runIfLiveLocked(gen) { connectJob = newJob }) {
            newJob.cancel()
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

    /**
     * 回收一个不再使用的会话句柄：仅当该句柄曾挂载到当前音视频槽位（`shutdownMedia = true`）时
     * 才按 `(handle, ownerGen)` 精准停音频；Surface 解绑严格要求 `attachedHandle != 0L && attachedGeneration > 0L`，
     * 避免传 `0L` 触发 Rust 侧无条件解绑（`expected_generation = None`）误拆句柄复用后的新代次 Surface。
     * `ownerGen` 无默认值，强制所有调用方显式传入该句柄真实所属代次（`>= 1L`）。
     */
    private fun retireSession(
        session: MobileRemoteSessionInterface,
        reason: String,
        ownerGen: Long,
        shutdownMedia: Boolean = true,
        attachedHandle: Long = 0L,
        attachedGeneration: Long = 0L,
    ) {
        if (shutdownMedia) {
            val handle = attachedHandle.takeIf { it != 0L }
                ?: runCatching { session.nativeHandle() }.getOrDefault(0L)
            if (handle != 0L) {
                audioPump.shutdownForHandle(handle, maxGeneration = ownerGen)
            }
            if (attachedHandle != 0L && attachedGeneration > 0L) {
                runCatching { detachVideoSurfaceFn(attachedHandle, attachedGeneration) }
            }
        }
        CoroutineScope(Dispatchers.IO).launch {
            runCatching { session.releaseAllModifiers() }
            runCatching { session.disconnect(reason) }
            runCatching { (session as? AutoCloseable)?.close() }
        }
    }

    /** 按代次取得当前监听器；控制操作没有监听器参数时复用同一注册项，避免终态回收缺入口。 */
    private fun listenerFor(gen: Long): GenerationListener? =
        listenerRegistry.get()?.takeIf { it.generation == gen }

    /**
     * 统一完整快照提交入口：提交后若阶段为 FAILED 立即执行幂等终态回收，
     * 避免控制失败回读先落终态、后续监听器又因终态守卫被拒而泄漏句柄。
     */
    private fun applySessionSnapshot(
        gen: Long,
        session: MobileRemoteSessionInterface?,
        listener: GenerationListener? = null,
        onCommittedLocked: () -> Unit = {},
        transform: (RemoteSessionUiState) -> RemoteSessionUiState,
    ): Boolean {
        val committed = stateGate.commitIfLiveAndRun(
            gen = gen,
            transform = transform,
            onCommittedLocked = onCommittedLocked,
            isSnapshot = true,
        )
        if (committed && stateGate.stateIfLive(gen)?.phase == SessionLifecyclePhase.FAILED) {
            onTerminalFailure(gen, session, listener)
        }
        return committed
    }

    /**
     * 会话进入 `FAILED` 终态：仅当槽位仍持有 [failedSession] 时才原子摘除并销毁，
     * 防止校验通过后恰逢换代而误摘或误关新代次刚挂载的会话与前台服务。
     */
    private fun onTerminalFailure(
        gen: Long,
        failedSession: MobileRemoteSessionInterface?,
        listener: GenerationListener?,
    ) {
        val terminalListener = listener ?: listenerFor(gen) ?: return
        // 监听器退役只控制回调和终态通知；句柄回理由下面的实例级标记独立完成，避免 early FAILED 泄漏。
        val firstTerminal = terminalListener.markRetired()
        if (firstTerminal) {
            val current = stateGate.stateIfLive(gen)
            current?.errorMessage?.let { onConnectionFailure(IllegalStateException(it)) }
            // 定时器与提权清理必须在同一代次锁内确认，迟到的旧终态不得清理新连接。
            stateGate.runIfLiveLocked(gen) {
                timerJob?.cancel()
                elevation.reset()
            }
        }
        var sessionToRetire: MobileRemoteSessionInterface? = null
        var detached: DetachedSession? = null
        var wasInstalled = false
        stateGate.runLocked {
            // 必须在锁内重新解析实际句柄：回调入参求值时的 null 不代表安装完成后的真实状态。
            val candidate = failedSession ?: terminalListener.sessionRef.get()
            if (candidate != null && terminalListener.markSessionCleanup(candidate)) {
                sessionToRetire = candidate
                wasInstalled = terminalListener.sessionRef.get() === candidate
                detached = surfaceSlot.takeSessionIfSameWithAttachment(candidate)
                terminalListener.sessionRef.compareAndSet(candidate, null)
            }
        }
        val retiredDetached = detached
        val candidateToRetire = sessionToRetire
        if (retiredDetached != null) {
            // JNI 与音视频硬件回收一律放到状态锁外，避免长时间持锁和重入死锁。
            retireSession(
                session = retiredDetached.session,
                reason = "terminal_failed",
                ownerGen = retiredDetached.sessionGeneration,
                attachedHandle = retiredDetached.attachedHandle,
                attachedGeneration = retiredDetached.attachedGeneration,
            )
        } else if (candidateToRetire != null && !wasInstalled) {
            // connect 返回前的 FAILED 尚未安装；直接回收，且不触碰音频/Surface。
            retireSession(
                session = candidateToRetire,
                reason = "terminal_failed",
                ownerGen = gen,
                shutdownMedia = false,
            )
        }
        if (firstTerminal && stateGate.isLive(gen)) {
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
    override fun setPhoneAspectVirtualDisplay(
        enabled: Boolean,
        widthPx: Int,
        heightPx: Int,
        refreshHz: Int,
        exclusive: Boolean,
    ) = launchMutation {
        it.setAdaptiveMobileDisplayMode(enabled, exclusive, widthPx, heightPx, refreshHz)
    }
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
                    if (!applySessionSnapshot(gen, session) { cur ->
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

    /** 将内核确认的获胜模式写回当前活跃代次的重连请求；在 `stateGate.lock` 内防旧代次覆盖，锁外通知缓存。 */
    private fun rememberConfirmedAuth(gen: Long, snapshot: MobileSessionSnapshot) {
        var shouldNotify = false
        stateGate.runIfLiveLocked(gen) {
            if (lastConnectRequest.authKind == snapshot.authKind && !lastConnectRequest.allowUnattendedFallback) return@runIfLiveLocked
            lastConnectRequest = lastConnectRequest.copy(
                authKind = snapshot.authKind,
                allowUnattendedFallback = false,
            )
            shouldNotify = true
        }
        if (shouldNotify) onAuthKindConfirmed(snapshot.authKind)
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
            startConnection(lastConnectRequest.copy(forceTakeover = false))
            return
        }
        val gen = stateGate.currentGeneration()
        scope.launch {
            runCatching { existing.reconnect() }
                .onSuccess { snap ->
                    if (!applySessionSnapshot(gen, existing) { snap.mergeIntoUiState(it) }) {
                        onStaleResultDropped()
                        return@onSuccess
                    }
                    rememberConfirmedAuth(gen, snap)
                    if (stateGate.stateIfLive(gen)?.phase == SessionLifecyclePhase.FAILED) {
                        startConnection(lastConnectRequest.copy(forceTakeover = false))
                    }
                }
                .onFailure {
                    if (stateGate.isLive(gen)) startConnection(lastConnectRequest.copy(forceTakeover = false))
                }
        }
    }

    /** 仅在当前处于允许接管的冲突终态时，以单次 `forceTakeover = true` 重新建连。 */
    override fun reconnectWithTakeover() {
        if (stateGate.isClosed()) return
        val current = _state.value
        if (current.phase != SessionLifecyclePhase.FAILED || current.takeoverConflict?.takeoverAllowed != true) {
            return
        }
        resetCursorForNewGeneration()
        releaseAllModifiers()
        startConnection(lastConnectRequest.copy(forceTakeover = true))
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

    /** 原子关闭会话、递增代次、摘除旧任务与句柄并永久关闭槽位与音频泵，锁外同步按正代次解绑 Surface。 */
    override fun disconnect() {
        var oldConnectJob: Job? = null
        var detached: DetachedSession? = null
        val closedNow = stateGate.close(
            onClosedLocked = {
                oldConnectJob = connectJob
                connectJob = null
                detached = surfaceSlot.closeAndTakeSession()
            },
            closeTransform = {
                it.copy(
                    phase = SessionLifecyclePhase.CLOSED,
                    pendingAdjustmentReasons = emptyList(),
                    takeoverConflict = null,
                )
            },
        )
        if (!closedNow) return
        listenerRegistry.set(null)
        oldConnectJob?.cancel()
        timerJob?.cancel()
        controlQueue.close()
        audioPump.shutdownPermanently()
        val captured = detached
        if (captured != null && captured.attachedHandle != 0L && captured.attachedGeneration > 0L) {
            runCatching { detachVideoSurfaceFn(captured.attachedHandle, captured.attachedGeneration) }
        }
        onForegroundStateChanged(false, null, false)
        onSessionClosed(this)

        CoroutineScope(Dispatchers.IO).launch {
            runCatching { captured?.session?.releaseAllModifiers() }
            runCatching { captured?.session?.disconnect("user_exit") }
            runCatching { (captured?.session as? AutoCloseable)?.close() }
            scope.cancel()
        }.also(SessionCloseFlush::track)
    }

    /**
     * 绑定单一代次的内核回调监听器：所有状态写入均经 [GenerationStateGate.updateIfLive] 原子守卫，
     * 杜绝校验通过后换代或关闭导致的旧快照/错误污染新代次。
     */
    private inner class GenerationListener(private val gen: Long) : MobileSessionListener {
        val sessionRef = AtomicReference<MobileRemoteSessionInterface?>(null)
        val generation: Long get() = gen
        private val retired = AtomicBoolean(false)
        private val cleanupSession = AtomicReference<MobileRemoteSessionInterface?>(null)

        /** 返回是否首次进入终态，仅用于终态通知去重；后续快照/错误/媒体回调全部拦截。 */
        fun markRetired(): Boolean = retired.compareAndSet(false, true)

        /** 供安装临界区检查；与句柄回收标记分离，避免把“不再接受回调”误当成“已经回收”。 */
        fun isRetired(): Boolean = retired.get()

        /** 同一监听器所属的会话实例只允许进入一次终态回收，early FAILED 的空句柄不占用该标记。 */
        fun markSessionCleanup(session: MobileRemoteSessionInterface): Boolean =
            cleanupSession.compareAndSet(null, session)

        override fun onSessionSnapshotChanged(snapshot: MobileSessionSnapshot) {
            if (retired.get()) return
            val committed = applySessionSnapshot(gen, sessionRef.get(), this) {
                snapshot.mergeIntoUiState(it)
            }
            if (!committed) {
                val current = stateGate.stateIfLive(gen)
                if (stateGate.isLive(gen) &&
                    snapshot.phase == MobileSessionPhase.FAILED &&
                    current?.phase == SessionLifecyclePhase.FAILED
                ) {
                    // 已有终态但尚未回收时补一次幂等清理；迟到的 STREAMING/CLOSED 仍继续拒绝。
                    onTerminalFailure(gen, sessionRef.get(), this)
                } else {
                    onStaleResultDropped()
                }
                return
            }
            rememberConfirmedAuth(gen, snapshot)
            if (stateGate.stateIfLive(gen)?.phase == SessionLifecyclePhase.FAILED) return
            if (!stateGate.isLive(gen)) return
            val handle = sessionRef.get()?.let { runCatching { it.nativeHandle() }.getOrDefault(0L) } ?: 0L
            if (handle != 0L) syncAudioAndForegroundService(handle, gen)
        }

        override fun onVideoSizeChanged(displayId: Int, width: Int, height: Int) {
            if (retired.get()) return
            if (width <= 0 || height <= 0) return
            stateGate.updateIfLive(gen) {
                it.copy(
                    activeDisplayId = displayId, videoWidth = width, videoHeight = height,
                    telemetry = it.telemetry.copy(width = width, height = height),
                )
            }
        }

        override fun onCursorUpdated(cursor: MobileCursorSnapshot) {
            if (retired.get()) return
            stateGate.updateIfLive(gen) { it.copy(cursor = cursor.mergeIntoCursor(it.cursor)) }
        }

        override fun onRemoteClipboardText(text: String) {
            if (retired.get()) return
            if (stateGate.isLive(gen) && text.isNotEmpty()) clipboardBridge?.applyRemoteClipboardText(text)
        }

        override fun onSystemControlAck(action: String, accepted: Boolean, detail: String?) {
            if (retired.get()) return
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
            if (retired.get()) return
            if (message.isBlank()) return
            val uipi = SessionElevationPolicy.looksLikeUipiBlock(message)
            val committed = stateGate.updateIfLive(gen) {
                it.copy(bannerMessage = message, inputElevationRequired = it.inputElevationRequired || uipi)
            }
            if (committed) onConnectionFailure(IllegalStateException(message))
        }
    }

    /** 按代次读取状态并经 `(expectedGen, handle)` 原子更新音频泵与前台服务，禁止旧代次覆盖或误关新代次运行态。 */
    private fun syncAudioAndForegroundService(handle: Long, expectedGen: Long) {
        val cur = stateGate.stateIfLive(expectedGen) ?: return
        val isStreaming = cur.phase == SessionLifecyclePhase.STREAMING || cur.phase == SessionLifecyclePhase.RECONNECTING
        audioPump.updateForGeneration(
            gen = expectedGen,
            sessionHandle = handle,
            playbackActive = isStreaming && !cur.localAudioMuted,
            micActive = isStreaming && cur.micPassthroughEnabled,
        )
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
                if (!applySessionSnapshot(gen, session) { cur ->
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
