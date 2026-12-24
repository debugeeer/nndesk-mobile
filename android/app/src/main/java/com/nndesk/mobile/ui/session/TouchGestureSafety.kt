// @author kongweiguang
package com.nndesk.mobile.ui.session

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.nndesk.mobile.bridge.RemoteMouseButton
import com.nndesk.mobile.bridge.RemoteSessionController
import com.nndesk.mobile.bridge.SessionInteractionMode
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 触控与外设引擎运行时状态容器及零卡键/急停清理守卫（`TouchGestureSafety.kt`）。
 *
 * 设计原因：把惯性滑行协程、左键拖拽态、外设按键门闩与双指手势会话集中托管到单一辅助文件，
 * 使 `.pointerInput` 的 `try/finally` 与 `DisposableEffect.onDispose` 共用同一份幂等清理逻辑，
 * 同时保证 [TouchGestureEngine] 单文件体积受控且职责清晰。
 */
internal class TouchGestureRuntimeRefs {
    val trackpadMachine = TrackpadSingleFingerMachine()
    val wheelAccumulator = WheelScrollAccumulator()
    val scrollVelocityTracker = ScrollVelocityTracker()
    val inertialEngine = InertialScrollEngine()
    val momentumBrake = MomentumBrakeState()
    val hardwareKeyLatch = HardwareKeyLatch()

    var directTouchDragging: Boolean = false
    var heldExternalMouseMask: Int = 0
    var momentumJob: Job? = null
    private var momentumGeneration: Long = 0L

    /** 首毫秒急停：立即取消正在运行的 60/120Hz 惯性协程并清空衰减器，返回调用前是否处于滑行态。 */
    fun brakeMomentum(): Boolean {
        momentumGeneration += 1L
        val wasJobActive = momentumJob?.isActive == true
        momentumJob?.cancel()
        momentumJob = null
        val wasEngineCoasting = inertialEngine.brake()
        return wasJobActive || wasEngineCoasting
    }

    /**
     * 启动帧率无关 `60/120Hz` VSync 驱动的滚轮惯性滑行协程。
     *
     * 约束：依赖 `withFrameNanos` 实测真实物理帧间隔 `dtSec`，经 [InertialScrollEngine] 按
     * `0.95^(dt * 60)` 指数衰减并经高精度微步累积器输出；通过单调代次守卫 `finally` 块，
     * 彻底避免被取消的旧协程退出时误刹刚启动的新一次连续惯性滑行。
     */
    fun launchMomentum(
        scope: CoroutineScope,
        velocity: ScrollMomentumVelocity,
        density: Float,
        canSend: () -> Boolean,
        onWheelStep: (Int, Int) -> Unit,
    ) {
        brakeMomentum()
        val myGen = ++momentumGeneration
        inertialEngine.start(velocity)
        if (!inertialEngine.isCoasting) return
        momentumJob = scope.launch {
            var lastNanos = 0L
            try {
                while (isActive && momentumGeneration == myGen && inertialEngine.isCoasting && canSend()) {
                    val nowNanos = withFrameNanos { it }
                    if (momentumGeneration != myGen) break
                    val dtSec = if (lastNanos == 0L) 1.0 / 60.0 else (nowNanos - lastNanos) / 1_000_000_000.0
                    lastNanos = nowNanos
                    inertialEngine.step(dtSec, density)?.let { (dx, dy) ->
                        if (momentumGeneration == myGen && canSend()) onWheelStep(dx, dy)
                    }
                }
            } finally {
                if (momentumGeneration == myGen) {
                    inertialEngine.brake()
                }
            }
        }
    }

    /** 离手时若采样速度达标且允许发送，启动惯性滚轮滑行。 */
    fun maybeLaunchWheelMomentum(
        scope: CoroutineScope,
        nowMs: Long,
        density: Float,
        canSend: () -> Boolean,
        onWheelStep: (Int, Int) -> Unit,
    ) {
        val vel = scrollVelocityTracker.computeLaunchVelocity(nowMs)
        scrollVelocityTracker.reset()
        if (vel != null && canSend()) {
            launchMomentum(scope, vel, density, canSend, onWheelStep)
        }
    }

    /**
     * 幂等释放全部活跃拖拽左键、外接物理鼠标按键与实体键盘按键，并停止惯性滚轮。
     *
     * 约束：先清除本地状态再补发抬起，确保 `finally` 与 `onDispose` 连续调用时绝不重复补发。
     */
    fun releaseAllHeldInputs(
        controller: RemoteSessionController,
        displayId: Int,
        cursorU: Float,
        cursorV: Float,
    ) {
        brakeMomentum()
        momentumBrake.reset()
        wheelAccumulator.reset()
        scrollVelocityTracker.reset()

        for (act in trackpadMachine.cancel()) {
            if (act is TrackpadAction.SetLeftButtonPressed && !act.pressed) {
                controller.sendMouseButtonUnit(RemoteMouseButton.LEFT, false, displayId, cursorU, cursorV)
            }
        }
        if (directTouchDragging) {
            directTouchDragging = false
            controller.sendMouseButtonUnit(RemoteMouseButton.LEFT, false, displayId, cursorU, cursorV)
        }
        val mouseMask = heldExternalMouseMask
        if (mouseMask != 0) {
            heldExternalMouseMask = 0
            val (ups, _) = reconcileMouseButtons(mouseMask, currentMask = 0, canSend = false)
            for ((btn, pressed) in ups) {
                controller.sendMouseButtonUnit(btn, pressed, displayId, cursorU, cursorV)
            }
        }
        for (hid in hardwareKeyLatch.drainHeld()) {
            controller.sendKeyHid(hidUsage = hid, pressed = false, modifiersMask = 0)
        }
    }
}

/**
 * 在多指触控列表里优先按已锁定的 `(pointerId0, pointerId1)` 保持双指身份与顺序；
 * 仅在任一锁定指已离屏时退回前两指，交由 [TwoFingerGestureTracker] 平滑重锚。
 */
internal fun <T> selectTwoFingerPair(
    items: List<T>,
    active: Boolean,
    pointerId0: Long,
    pointerId1: Long,
    idOf: (T) -> Long,
): Pair<T, T> {
    if (active) {
        val locked0 = items.firstOrNull { idOf(it) == pointerId0 }
        val locked1 = items.firstOrNull { idOf(it) == pointerId1 }
        if (locked0 != null && locked1 != null) {
            return locked0 to locked1
        }
    }
    return items[0] to items[1]
}

/**
 * 双指手势会话追踪器（缩放/平移 vs 双指惯性滚轮 vs 双指轻点右键）。
 *
 * 设计原因：显式绑定 `(pointerId0, pointerId1)` 并在触点替换时重锚清零滚轮余量与速度采样，
 * 避免第三指加入或换指引起突发跳变；同时记录整个周期内的最大质心位移与最大指距变化，
 * 防止双指短滑出再滑回原点时误触发右键点击。
 */
internal class TwoFingerGestureTracker {
    var active: Boolean = false
    var pointerId0: Long = -1L
    var pointerId1: Long = -1L
    var downTimeMs: Long = 0L
    var initialX0: Float = 0f
    var initialY0: Float = 0f
    var initialX1: Float = 0f
    var initialY1: Float = 0f
    var initialSpanPx: Float = 0f
    var prevSpanPx: Float = 0f
    var initialCentroidX: Float = 0f
    var initialCentroidY: Float = 0f
    var prevCentroidX: Float = 0f
    var prevCentroidY: Float = 0f
    var maxCentroidTravelDp: Float = 0f
    var maxSpanDeltaDp: Float = 0f
    private var replacedPointerDuringGesture: Boolean = false
    private var remoteInputWasSuppressed: Boolean = false
    var intent: TwoFingerIntent = TwoFingerIntent.Undecided

    /** 当前双指周期内未发生换指且未超过短滑与微捏合门槛时，才允许抬手判为双指轻点右键。 */
    fun isEligibleForTwoFingerTap(): Boolean =
        !replacedPointerDuringGesture &&
            maxCentroidTravelDp < TWO_FINGER_TAP_MAX_TRAVEL_DP &&
            maxSpanDeltaDp < TWO_FINGER_TAP_MAX_SPAN_DELTA_DP

    /** 兼容无 `PointerId` 参数的调用方，委托 [onFrameWithIds] 使用默认双指编号。 */
    fun onFrame(
        x0: Float,
        y0: Float,
        x1: Float,
        y1: Float,
        nowMs: Long,
        mode: SessionInteractionMode,
        geo: SessionViewportGeometry,
        density: Float,
        allowRemote: Boolean,
        dispId: Int,
        ctrl: RemoteSessionController,
        refs: TouchGestureRuntimeRefs,
        onCursorMoved: (Float, Float) -> Unit,
        onTransformChanged: (ViewportTransform) -> Unit,
    ) = onFrameWithIds(
        id0 = 0L,
        x0 = x0,
        y0 = y0,
        id1 = 1L,
        x1 = x1,
        y1 = y1,
        nowMs = nowMs,
        mode = mode,
        geo = geo,
        density = density,
        allowRemote = allowRemote,
        dispId = dispId,
        ctrl = ctrl,
        refs = refs,
        onCursorMoved = onCursorMoved,
        onTransformChanged = onTransformChanged,
    )

    /**
     * 按显式触点身份处理一帧双指坐标更新，完成换指重锚、位移证据采集、意图仲裁与事件派发。
     *
     * 约束：
     * - 任意坐标为非有限值时直接丢弃该帧，避免污染锚点、`maxCentroidTravelDp`/`maxSpanDeltaDp` 或方向余弦；
     * - 换指重锚时标记 `replacedPointerDuringGesture = true`、保留手势起始 `downTimeMs` 与历史最大位移，
     *   并清空 `wheelAccumulator` 与 `scrollVelocityTracker`，既防突发滚轮/缩放跳变，也防 `2 -> 1 -> 2` 换指误触右键。
     */
    fun onFrameWithIds(
        id0: Long,
        x0: Float,
        y0: Float,
        id1: Long,
        x1: Float,
        y1: Float,
        nowMs: Long,
        mode: SessionInteractionMode,
        geo: SessionViewportGeometry,
        density: Float,
        allowRemote: Boolean,
        dispId: Int,
        ctrl: RemoteSessionController,
        refs: TouchGestureRuntimeRefs,
        onCursorMoved: (Float, Float) -> Unit,
        onTransformChanged: (ViewportTransform) -> Unit,
    ) {
        if (!x0.isFinite() || !y0.isFinite() || !x1.isFinite() || !y1.isFinite()) return
        val safeDensity = if (density.isFinite() && density > 0f) density else 2.75f
        val span = hypot(x1 - x0, y1 - y0)
        val cx = (x0 + x1) * 0.5f
        val cy = (y0 + y1) * 0.5f
        if (!span.isFinite() || !cx.isFinite() || !cy.isFinite()) return
        val replacingPointers = active && (id0 != pointerId0 || id1 != pointerId1)
        if (!active || replacingPointers) {
            if (!active) {
                downTimeMs = nowMs
                replacedPointerDuringGesture = false
                maxCentroidTravelDp = 0f
                maxSpanDeltaDp = 0f
            } else {
                replacedPointerDuringGesture = true
            }
            active = true
            pointerId0 = id0
            pointerId1 = id1
            initialX0 = x0
            initialY0 = y0
            initialX1 = x1
            initialY1 = y1
            initialSpanPx = span
            prevSpanPx = span
            initialCentroidX = cx
            initialCentroidY = cy
            prevCentroidX = cx
            prevCentroidY = cy
            intent = TwoFingerIntent.Undecided
            remoteInputWasSuppressed = mode != SessionInteractionMode.VIEW_ONLY && !allowRemote
            refs.wheelAccumulator.reset()
            refs.scrollVelocityTracker.reset()
            return
        }
        val travel = hypot(cx - initialCentroidX, cy - initialCentroidY)
        val spanDeltaPx = abs(span - initialSpanPx)
        if (travel.isFinite()) {
            maxCentroidTravelDp = max(maxCentroidTravelDp, travel / safeDensity)
        }
        if (spanDeltaPx.isFinite()) {
            maxSpanDeltaDp = max(maxSpanDeltaDp, spanDeltaPx / safeDensity)
        }
        if (mode != SessionInteractionMode.VIEW_ONLY && !allowRemote) {
            refs.wheelAccumulator.reset()
            refs.scrollVelocityTracker.reset()
            remoteInputWasSuppressed = true
            return
        }
        if (remoteInputWasSuppressed) {
            remoteInputWasSuppressed = false
            refs.wheelAccumulator.reset()
            refs.scrollVelocityTracker.reset()
            if (intent == TwoFingerIntent.Undecided) {
                initialX0 = x0
                initialY0 = y0
                initialX1 = x1
                initialY1 = y1
                initialSpanPx = span
                initialCentroidX = cx
                initialCentroidY = cy
            }
            // 保留 downTimeMs 与历史最大位移防右键误触；重锚当前帧后直接返回，绝不补发禁用期位移。
            prevSpanPx = span
            prevCentroidX = cx
            prevCentroidY = cy
            return
        }
        val wasUndecided = intent == TwoFingerIntent.Undecided
        if (wasUndecided) {
            val v0x = x0 - initialX0
            val v0y = y0 - initialY0
            val v1x = x1 - initialX1
            val v1y = y1 - initialY1
            val v0LenPx = hypot(v0x, v0y)
            val v1LenPx = hypot(v1x, v1y)
            val l0Dp = if (v0LenPx.isFinite()) v0LenPx / safeDensity else 0f
            val l1Dp = if (v1LenPx.isFinite()) v1LenPx / safeDensity else 0f
            val dirCos = if (l0Dp > 1e-4f && l1Dp > 1e-4f && v0LenPx.isFinite() && v1LenPx.isFinite()) {
                val rawCos = (v0x * v1x + v0y * v1y) / (v0LenPx * v1LenPx)
                if (rawCos.isFinite()) rawCos.coerceIn(-1f, 1f) else 0f
            } else {
                0f
            }
            intent = TwoFingerGestureArbiter.resolve(
                mode = mode.toPureMode(),
                initialSpanPx = initialSpanPx,
                currentSpanPx = span,
                centroidTravelPx = travel,
                density = safeDensity,
                currentZoom = geo.transform.zoom,
                motionEvidence = TwoFingerMotionEvidence(
                    finger0TravelDp = l0Dp,
                    finger1TravelDp = l1Dp,
                    directionCos = dirCos,
                ),
            )
        }
        val justLocked = wasUndecided && intent != TwoFingerIntent.Undecided
        val frameDx = cx - prevCentroidX
        val frameDy = cy - prevCentroidY
        val outputDx = if (justLocked) cx - initialCentroidX else frameDx
        val outputDy = if (justLocked) cy - initialCentroidY else frameDy
        val referenceSpan = if (justLocked) initialSpanPx else prevSpanPx
        when (intent) {
            TwoFingerIntent.Undecided -> {
                if (allowRemote && mode != SessionInteractionMode.VIEW_ONLY) {
                    refs.scrollVelocityTracker.addSample(nowMs, frameDx, frameDy, safeDensity)
                } else {
                    refs.wheelAccumulator.reset()
                    refs.scrollVelocityTracker.reset()
                }
            }
            TwoFingerIntent.CanvasZoomPan -> {
                if (justLocked) {
                    refs.wheelAccumulator.reset()
                    refs.scrollVelocityTracker.reset()
                }
                val zoomMul = if (referenceSpan > 4f && span > 4f) span / referenceSpan else 1f
                onTransformChanged(geo.applyPinchAndPan(cx, cy, zoomMul, outputDx, outputDy))
            }
            TwoFingerIntent.WheelScroll -> if (allowRemote) {
                if (mode == SessionInteractionMode.TOUCH || mode == SessionInteractionMode.SCROLL) {
                    geo.containerToUnit(cx, cy, true)?.let { (u, v) ->
                        onCursorMoved(u, v)
                        val norm = SessionNormalizedCoord.fromUnit(u, v)
                        ctrl.sendMouseMove(dispId, norm.x, norm.y)
                    }
                }
                // 速度采样始终只接收真实逐帧增量，防止锁定瞬间回放累计首段位移导致慢滑飞滚
                refs.scrollVelocityTracker.addSample(nowMs, frameDx, frameDy, safeDensity)
                refs.wheelAccumulator.consumePanDelta(outputDx, outputDy, safeDensity)?.let { (wx, wy) ->
                    ctrl.sendMouseWheel(wx, wy, highRes = true)
                }
            } else {
                refs.wheelAccumulator.reset()
                refs.scrollVelocityTracker.reset()
            }
        }
        prevSpanPx = span
        prevCentroidX = cx
        prevCentroidY = cy
    }

    /** 清空双指手势身份、起点坐标、最大位移统计与当前意图。 */
    fun reset() {
        active = false
        pointerId0 = -1L
        pointerId1 = -1L
        initialX0 = 0f
        initialY0 = 0f
        initialX1 = 0f
        initialY1 = 0f
        initialSpanPx = 0f
        prevSpanPx = 0f
        initialCentroidX = 0f
        initialCentroidY = 0f
        prevCentroidX = 0f
        prevCentroidY = 0f
        maxCentroidTravelDp = 0f
        maxSpanDeltaDp = 0f
        replacedPointerDuringGesture = false
        remoteInputWasSuppressed = false
        intent = TwoFingerIntent.Undecided
    }

    companion object {
        private const val TWO_FINGER_TAP_MAX_TRAVEL_DP: Float = 6f
        private const val TWO_FINGER_TAP_MAX_SPAN_DELTA_DP: Float = 6f
    }
}

/**
 * 判断单指 `SCROLL` 判定期（尚未超过 `8dp` 门槛）是否应继续采集速度与维护滚轮锚点。
 *
 * 设计原因：`SCROLL` 模式下超过 `8dp` 时滚动优先于键盘遮挡平移，
 * 因此判定期不得因 `keyboardOccluding == true` 提前失效锚点而吞掉首段滚轮位移。
 */
internal fun shouldCollectSingleTouchScrollPreMove(
    mode: SessionInteractionMode,
    allowRemote: Boolean,
    longPressDragArmed: Boolean,
): Boolean = mode == SessionInteractionMode.SCROLL && allowRemote && !longPressDragArmed

/**
 * 单指 `SCROLL` 模式的判定期速度采集与首段位移回放器。
 *
 * 设计原因：把首段位移回放与逐帧速度隔离逻辑从 `TouchGestureEngine` Compose 协程循环抽离，
 * 避免单文件膨胀并支持纯 JVM 单元测试直接覆盖慢滑防飞滚、首段补发及切入拖拽/平移时清零。
 */
internal class SingleTouchScrollTracker {
    private var downX: Float = 0f
    private var downY: Float = 0f
    private var prevX: Float = 0f
    private var prevY: Float = 0f
    private var anchorValid: Boolean = false

    /** 当前是否持有可用于定位光标与首段回放的有效滚动锚点。 */
    fun hasValidAnchor(): Boolean = anchorValid

    /** 单指按下时记录锚点并重置滚轮余量与速度采样；若远端输入被禁用则标记锚点待重锚。 */
    fun onDown(x: Float, y: Float, refs: TouchGestureRuntimeRefs, allowRemote: Boolean = true) {
        if (!x.isFinite() || !y.isFinite() || !allowRemote) {
            invalidateAnchorAndBuffers(refs)
            return
        }
        downX = x
        downY = y
        prevX = x
        prevY = y
        anchorValid = true
        resetBuffers(refs)
    }

    /** 判定期内以真实逐帧增量写入速度采样；若禁用远端或改入拖拽/平移则失效锚点并清零防恢复补发。 */
    fun onPreScrollMove(
        x: Float,
        y: Float,
        nowMs: Long,
        density: Float,
        canCollectScroll: Boolean,
        refs: TouchGestureRuntimeRefs,
    ) {
        if (!x.isFinite() || !y.isFinite()) return
        if (!canCollectScroll) {
            invalidateAnchorAndBuffers(refs)
            return
        }
        if (!anchorValid) {
            downX = x
            downY = y
            prevX = x
            prevY = y
            anchorValid = true
            return
        }
        val frameDx = x - prevX
        val frameDy = y - prevY
        prevX = x
        prevY = y
        refs.scrollVelocityTracker.addSample(nowMs, frameDx, frameDy, density)
    }

    /**
     * 滚动期输出滚轮与速度采样：
     * - `!allowRemote` 时失效锚点并清零缓冲；
     * - 恢复首帧（`!anchorValid`）仅重锚并跳过本帧发射与采样，避免补发禁用期位移；
     * - 正常解锁首帧（[justEntered]）保留判定期样本并回放累计位移，速度始终只接收真实逐帧增量。
     */
    fun onScrollMove(
        x: Float,
        y: Float,
        nowMs: Long,
        density: Float,
        justEntered: Boolean,
        allowRemote: Boolean,
        refs: TouchGestureRuntimeRefs,
        onWheelStep: (Int, Int) -> Unit,
    ) {
        if (!x.isFinite() || !y.isFinite()) return
        if (!allowRemote) {
            invalidateAnchorAndBuffers(refs)
            return
        }
        if (!anchorValid) {
            downX = x
            downY = y
            prevX = x
            prevY = y
            anchorValid = true
            return
        }
        val frameDx = x - prevX
        val frameDy = y - prevY
        prevX = x
        prevY = y
        val outputDx = if (justEntered) x - downX else frameDx
        val outputDy = if (justEntered) y - downY else frameDy
        refs.scrollVelocityTracker.addSample(nowMs, frameDx, frameDy, density)
        refs.wheelAccumulator.consumePanDelta(outputDx, outputDy, density)?.let { (wx, wy) ->
            onWheelStep(wx, wy)
        }
    }

    /** 改入长按拖拽、直接拖拽、键盘遮挡平移、禁用远端或抬手未进入滚动时失效锚点并清零缓冲。 */
    fun invalidateAnchorAndBuffers(refs: TouchGestureRuntimeRefs) {
        anchorValid = false
        resetBuffers(refs)
    }

    /** 仅清零速度采样器与滚轮累积器缓冲。 */
    fun resetBuffers(refs: TouchGestureRuntimeRefs) {
        refs.wheelAccumulator.reset()
        refs.scrollVelocityTracker.reset()
    }
}

/**
 * 触控惯性与长按拖拽全生命周期刹停守卫：
 * 在打开抽屉/弹出键盘（[suspendTouchInput]）、发送权失效、切入观看模式、屏幕旋转尺寸变化、
 * Activity `ON_PAUSE/ON_STOP/ON_DESTROY` 或组件销毁瞬间立即刹停惯性协程并释放全部拖拽左键与外设按键，
 * 根治退后台后重回前台 `withFrameNanos` 僵尸惯性复活继续滚屏。
 */
@Composable
internal fun TouchGestureLifecycleBrakeEffect(
    refs: TouchGestureRuntimeRefs,
    controller: RemoteSessionController,
    interactionMode: SessionInteractionMode,
    canSendRemoteInput: Boolean,
    suspendTouchInput: Boolean,
    containerWidthPx: Float,
    containerHeightPx: Float,
    getDisplayId: () -> Int,
    getCursorU: () -> Float,
    getCursorV: () -> Float,
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val widthKey = containerWidthPx.roundToInt()
    val heightKey = containerHeightPx.roundToInt()

    fun brakeAndRelease() {
        refs.releaseAllHeldInputs(controller, getDisplayId(), getCursorU(), getCursorV())
    }

    DisposableEffect(lifecycleOwner, controller, interactionMode, canSendRemoteInput) {
        if (!canSendRemoteInput || interactionMode == SessionInteractionMode.VIEW_ONLY) {
            brakeAndRelease()
        }
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE ||
                event == Lifecycle.Event.ON_STOP ||
                event == Lifecycle.Event.ON_DESTROY
            ) {
                brakeAndRelease()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            brakeAndRelease()
        }
    }

    LaunchedEffect(suspendTouchInput, widthKey, heightKey) {
        if (suspendTouchInput) {
            brakeAndRelease()
        } else {
            refs.brakeMomentum()
        }
    }
}

/**
 * 将 [TrackpadSingleFingerMachine] 输出的确定性动作批量派发至远端会话、本地光标与震动反馈。
 */
internal fun dispatchTrackpadActions(
    actions: List<TrackpadAction>,
    ctrl: RemoteSessionController,
    dispId: Int,
    allowRemote: Boolean,
    geo: SessionViewportGeometry,
    cursorU: Float,
    cursorV: Float,
    haptics: HapticFeedback,
    onCursorMoved: (Float, Float) -> Unit,
    onTransformChanged: (ViewportTransform) -> Unit,
    onRemoteClickCompleted: () -> Unit,
) {
    if (actions.isEmpty()) return
    for (act in actions) {
        when (act) {
            is TrackpadAction.MoveCursor -> {
                onCursorMoved(act.u, act.v)
                if (geo.canPanViewport) {
                    val nextTf = geo.followCursorInVisibleViewport(act.u, act.v)
                    if (nextTf != geo.transform) onTransformChanged(nextTf)
                }
                if (allowRemote) ctrl.sendMouseMoveUnit(dispId, act.u, act.v)
            }
            is TrackpadAction.ClickButton -> if (allowRemote) {
                val remoteBtn = act.button.toBridgeButton()
                repeat(act.count) {
                    ctrl.sendMouseButtonUnit(remoteBtn, true, dispId, cursorU, cursorV)
                    ctrl.sendMouseButtonUnit(remoteBtn, false, dispId, cursorU, cursorV)
                }
                onRemoteClickCompleted()
            }
            is TrackpadAction.SetLeftButtonPressed -> if (allowRemote || !act.pressed) {
                ctrl.sendMouseButtonUnit(RemoteMouseButton.LEFT, act.pressed, dispId, cursorU, cursorV)
                if (!act.pressed && allowRemote) onRemoteClickCompleted()
            }
            TrackpadAction.TriggerLongPressHaptic -> {
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
            }
        }
    }
}

/** 将容器点坐标反算为归一化远端坐标并发送一次鼠标按键点击（用于触屏/滚屏单指点击与长按右键）。 */
internal fun dispatchContainerClick(
    geo: SessionViewportGeometry,
    x: Float,
    y: Float,
    clampToBounds: Boolean,
    button: RemoteMouseButton,
    dispId: Int,
    ctrl: RemoteSessionController,
    onCursorMoved: ((Float, Float) -> Unit)? = null,
    onTapRipple: ((Float, Float) -> Unit)? = null,
    onClickCompleted: () -> Unit,
) {
    val (u, v) = geo.containerToUnit(x, y, clampToBounds) ?: return
    val norm = SessionNormalizedCoord.fromUnit(u, v)
    onCursorMoved?.invoke(u, v)
    onTapRipple?.invoke(x, y)
    ctrl.sendMouseMove(dispId, norm.x, norm.y)
    ctrl.sendMouseButton(button, true, dispId, norm.x, norm.y)
    ctrl.sendMouseButton(button, false, dispId, norm.x, norm.y)
    onClickCompleted()
}
