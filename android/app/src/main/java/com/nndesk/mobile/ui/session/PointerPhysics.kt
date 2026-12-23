// @author kongweiguang
package com.nndesk.mobile.ui.session

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * 远控会话四大触控操控模式：
 * - [Trackpad]：默认推荐鼠标指针模式（任意位置相对滑动 + 加速度曲线 + 0ms 本地光标 + 0ms 首击 + 双击按住拖拽）；
 * - [DirectTouch]：触屏直点模式（落点归一化直达 + 单指拖拽 + 长按右键 + 双指缩放/滚轮）；
 * - [SnugScroll]：单指滚屏模式（单指惯性滚远端内容 + 轻点直达 + 放大后双指平移本地视口）；
 * - [ViewOnly]：观看模式防误触锁（阻断一切远端键鼠事件，仅开放画布缩放与平移）。
 */
enum class SessionControlMode {
    Trackpad,
    DirectTouch,
    SnugScroll,
    ViewOnly,
}

/**
 * 协议对齐的鼠标按键类型（覆盖标准左/右/中键及外接五键鼠标前/后侧键）。
 */
enum class SessionMouseButton {
    Left,
    Right,
    Middle,
    Back,
    Forward,
}

/**
 * 鼠标指针模式（Trackpad）的速度感知加速度曲线与亚像素累积器：
 * - 低速精细区（`< 38 dp/s`）：增益下探至 `0.60x`，配合亚像素余数累积实现 `1px` 级微调点窗口关闭按钮；
 * - 中速常规区（`38..560 dp/s`）：连续平滑幂函数过渡，无任何阶跃突变感；
 * - 高速跨屏区（`> 560 dp/s`）：增益平滑拉升至 `3.35x` 上限，单拇指一划即可轻松横跨 2K/4K 大屏。
 */
class PointerAccelerationCurve(
    var sensitivity: Float = 1.0f,
) {
    private var remainderRemoteX: Float = 0f
    private var remainderRemoteY: Float = 0f

    /** 单步位移结算结果：同时提供更新后的 `[0, 1]` 光标单位坐标与远端整数像素相对增量。 */
    data class StepResult(
        val cursorU: Float,
        val cursorV: Float,
        val deltaRemotePxX: Int,
        val deltaRemotePxY: Int,
        val appliedGain: Float,
    )

    /**
     * 根据手指像素位移 `(fingerDxPx, fingerDyPx)` 与帧间隔 `dtMs` 计算加速后的光标新位置与整数像素增量。
     */
    fun advance(
        currentCursorU: Float,
        currentCursorV: Float,
        fingerDxPx: Float,
        fingerDyPx: Float,
        dtMs: Long,
        density: Float,
        remoteWidth: Int,
        remoteHeight: Int,
    ): StepResult {
        val safeW = max(remoteWidth, 1)
        val safeH = max(remoteHeight, 1)
        val safeDensity = if (density.isFinite() && density > 0f) density else 2.75f
        if (!fingerDxPx.isFinite() || !fingerDyPx.isFinite() ||
            (fingerDxPx == 0f && fingerDyPx == 0f)
        ) {
            return StepResult(
                cursorU = currentCursorU.coerceIn(0f, 1f),
                cursorV = currentCursorV.coerceIn(0f, 1f),
                deltaRemotePxX = 0,
                deltaRemotePxY = 0,
                appliedGain = MIN_GAIN,
            )
        }

        val dxDp = fingerDxPx / safeDensity
        val dyDp = fingerDyPx / safeDensity
        val distDp = hypot(dxDp, dyDp)
        val clampedDtSec = (dtMs.coerceIn(4L, 120L)).toFloat() / 1000f
        val speedDpPerSec = distDp / clampedDtSec

        val gain = computeGain(speedDpPerSec) * sensitivity.coerceIn(0.3f, 2.5f)
        val resolutionScale = (max(safeW, safeH).toFloat() / 1920f).coerceIn(0.85f, 1.85f)
        val rawRemoteDx = dxDp * BASE_REMOTE_PX_PER_DP * resolutionScale * gain + remainderRemoteX
        val rawRemoteDy = dyDp * BASE_REMOTE_PX_PER_DP * resolutionScale * gain + remainderRemoteY

        val intDx = rawRemoteDx.toInt()
        val intDy = rawRemoteDy.toInt()
        remainderRemoteX = rawRemoteDx - intDx.toFloat()
        remainderRemoteY = rawRemoteDy - intDy.toFloat()

        val nextU = (currentCursorU + rawRemoteDx.minus(remainderRemoteX) / safeW.toFloat()).coerceIn(0f, 1f)
        val nextV = (currentCursorV + rawRemoteDy.minus(remainderRemoteY) / safeH.toFloat()).coerceIn(0f, 1f)

        return StepResult(
            cursorU = nextU,
            cursorV = nextV,
            deltaRemotePxX = intDx.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()),
            deltaRemotePxY = intDy.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()),
            appliedGain = gain,
        )
    }

    /** 清空亚像素累积余数（在手指重新按下开启新手势序列或切换模式时调用）。 */
    fun reset() {
        remainderRemoteX = 0f
        remainderRemoteY = 0f
    }

    companion object {
        const val MIN_GAIN: Float = 0.60f
        const val MAX_GAIN: Float = 3.35f
        private const val LOW_SPEED_DP_S: Float = 38f
        private const val HIGH_SPEED_DP_S: Float = 560f
        private const val BASE_REMOTE_PX_PER_DP: Float = 1.45f

        /** 计算给定手指速度（`dp/s`）下的平滑加速度增益因子，严格单调不减且全定义域连续。 */
        fun computeGain(speedDpPerSec: Float): Float {
            if (!speedDpPerSec.isFinite() || speedDpPerSec <= LOW_SPEED_DP_S) {
                val ratio = (speedDpPerSec.coerceAtLeast(0f) / LOW_SPEED_DP_S).coerceIn(0f, 1f)
                return MIN_GAIN + (0.88f - MIN_GAIN) * ratio
            }
            if (speedDpPerSec >= HIGH_SPEED_DP_S) {
                return MAX_GAIN
            }
            val t = ((speedDpPerSec - LOW_SPEED_DP_S) / (HIGH_SPEED_DP_S - LOW_SPEED_DP_S)).coerceIn(0f, 1f)
            val curved = t.pow(0.82f)
            return 0.88f + (MAX_GAIN - 0.88f) * curved
        }
    }
}

/** 双指手势意图分类。 */
enum class TwoFingerIntent {
    Undecided,
    WheelScroll,
    CanvasZoomPan,
}

/**
 * 双指自起始帧以来的单指位移与方向余弦证据，用于辅助区分平行同向滚屏与单指锚定斜向捏合。
 */
data class TwoFingerMotionEvidence(
    val finger0TravelDp: Float,
    val finger1TravelDp: Float,
    val directionCos: Float,
)

/**
 * 双指手势意图仲裁器：区分「双指同向平滑滚轮」与「双指捏合缩放/平移画布」。
 *
 * 设计原因与取舍：
 * 1. **放大态自然分工**：在 [SessionControlMode.SnugScroll] 放大（`> 1.03x`）时，单指负责滚远端内容，
 *    双指一律归属 [TwoFingerIntent.CanvasZoomPan] 负责平移/缩放本地视口，彻底消除「想看旁边却滚跑网页」的割裂；
 * 2. **同向证据优先与近指距物理门槛**：两指明显同向滑行时仅当质心达 `11dp` 锁为滚轮，防止微张/微收误触发缩放；
 *    尚未达 `11dp` 时需同时满足清晰指距变化（`>= 12dp` 或 `>= 8dp && >= 9%`）且变化不小于质心位移才锁为缩放；
 * 3. **单指锚定放宽**：达 `11dp` 后若呈一指锚定形态（长指 `>= 6dp`、短指 `< 长指 * 0.25`），
 *    缩放主导门槛由 `0.80` 放宽至 `0.55`，兼顾单手斜向捏合与双手同向滚屏。
 */
object TwoFingerGestureArbiter {
    const val SNUG_ZOOM_PAN_THRESHOLD: Float = 1.03f
    private const val SCROLL_SLOP_DP: Float = 11f
    private const val PINCH_SLOP_DP: Float = 12f
    private const val RATIO_PINCH_MIN_DP: Float = 8f
    private const val PINCH_RATIO: Float = 0.09f
    private const val DIAGONAL_PINCH_MIN_DP: Float = 7f
    private const val PARALLEL_MIN_TRAVEL_DP: Float = 3f
    private const val PARALLEL_COS_THRESHOLD: Float = 0.90f
    private const val PARALLEL_MIN_LENGTH_RATIO: Float = 0.25f
    private const val ANCHORED_LONGER_MIN_DP: Float = 6f
    private const val NORMAL_DOMINANCE: Float = 0.80f
    private const val ANCHORED_DOMINANCE: Float = 0.55f

    /**
     * 根据模式、当前缩放倍率、双指间距变化、质心移动与可选单指方向证据判定双指手势意图。
     *
     * 约束：所有像素值统一转 `dp` 后比较，非有限数值或退化零指距（`<= 1px`）安全返回 [TwoFingerIntent.Undecided]，
     * 杜绝 `NaN`/`Infinity` 污染状态机。
     */
    fun resolve(
        mode: SessionControlMode,
        initialSpanPx: Float,
        currentSpanPx: Float,
        centroidTravelPx: Float,
        density: Float,
        currentZoom: Float = 1f,
        motionEvidence: TwoFingerMotionEvidence? = null,
    ): TwoFingerIntent {
        if (mode == SessionControlMode.ViewOnly) {
            return TwoFingerIntent.CanvasZoomPan
        }
        if (mode == SessionControlMode.SnugScroll && currentZoom > SNUG_ZOOM_PAN_THRESHOLD) {
            return TwoFingerIntent.CanvasZoomPan
        }
        if (!initialSpanPx.isFinite() || !currentSpanPx.isFinite() || !centroidTravelPx.isFinite() ||
            initialSpanPx <= 1f || currentSpanPx < 0f || centroidTravelPx < 0f
        ) {
            return TwoFingerIntent.Undecided
        }
        val safeDensity = if (density.isFinite() && density > 0f) density else 2.75f
        val spanDeltaDp = abs(currentSpanPx - initialSpanPx) / safeDensity
        val travelDp = centroidTravelPx / safeDensity
        val ratioDelta = abs(currentSpanPx / initialSpanPx - 1f)
        if (!spanDeltaDp.isFinite() || !travelDp.isFinite() || !ratioDelta.isFinite()) {
            return TwoFingerIntent.Undecided
        }

        val parallel: Boolean
        val anchored: Boolean
        if (motionEvidence != null &&
            motionEvidence.finger0TravelDp.isFinite() &&
            motionEvidence.finger1TravelDp.isFinite() &&
            motionEvidence.directionCos.isFinite()
        ) {
            val l0 = motionEvidence.finger0TravelDp.coerceAtLeast(0f)
            val l1 = motionEvidence.finger1TravelDp.coerceAtLeast(0f)
            val shorter = min(l0, l1)
            val longer = max(l0, l1)
            parallel = shorter >= PARALLEL_MIN_TRAVEL_DP &&
                shorter >= longer * PARALLEL_MIN_LENGTH_RATIO &&
                motionEvidence.directionCos >= PARALLEL_COS_THRESHOLD
            anchored = longer >= ANCHORED_LONGER_MIN_DP &&
                shorter < longer * PARALLEL_MIN_LENGTH_RATIO
        } else {
            parallel = false
            anchored = false
        }

        if (parallel) {
            return if (travelDp >= SCROLL_SLOP_DP) TwoFingerIntent.WheelScroll else TwoFingerIntent.Undecided
        }
        if (travelDp >= SCROLL_SLOP_DP) {
            val dominance = if (anchored) ANCHORED_DOMINANCE else NORMAL_DOMINANCE
            return if (spanDeltaDp >= DIAGONAL_PINCH_MIN_DP && spanDeltaDp >= travelDp * dominance) {
                TwoFingerIntent.CanvasZoomPan
            } else {
                TwoFingerIntent.WheelScroll
            }
        }
        val clearPinch = spanDeltaDp >= PINCH_SLOP_DP ||
            (spanDeltaDp >= RATIO_PINCH_MIN_DP && ratioDelta >= PINCH_RATIO)
        return if (clearPinch && spanDeltaDp >= travelDp) {
            TwoFingerIntent.CanvasZoomPan
        } else {
            TwoFingerIntent.Undecided
        }
    }
}

/** 鼠标指针模式（Trackpad）确定性手势状态机输出动作。 */
sealed interface TrackpadAction {
    data class MoveCursor(val u: Float, val v: Float, val dxRemote: Int, val dyRemote: Int) : TrackpadAction
    data class ClickButton(val button: SessionMouseButton, val count: Int = 1) : TrackpadAction
    data class SetLeftButtonPressed(val pressed: Boolean) : TrackpadAction
    data object TriggerLongPressHaptic : TrackpadAction
}

/**
 * 鼠标指针模式单指手势状态机（0ms 首击即发 + 双击按住拖拽 + 可选长按震动左键拖拽 + 急停防误触）：
 * 1. **0ms 首击即发**：单指轻点抬手瞬间立即下发左键单击，彻底消除 175ms 延迟粘滞感；若在 [DOUBLE_TAP_TIMEOUT_MS]
 *    内再次按下并轻点，直接补发第二次单击，在远端自然构成标准双击；
 * 2. **双击第二下按住拖拽**：双击窗口内第二击按下后滑动或按住满 [DOUBLE_TAP_HOLD_LOCK_MS]，触发震动并仅下发
 *    `Left Pressed(true)` 进入拖拽，松手补发释放；
 * 3. **可选长按震动左键拖拽**：开启 [longPressDragEnabled] 时，按住满 [LONG_PRESS_DRAG_ARM_MS]（300ms）震动预备拖拽，
 *    紧接着滑动直接拉起左键拖拽；原地保持满 [LONG_PRESS_TIMEOUT_MS] 且未移动抬手仍触发右键单击；关闭时保持按住满
 *    [LONG_PRESS_TIMEOUT_MS] 即时触发右键；
 * 4. **急停防误触**：当首指按下瞬间刹停了惯性滚轮（`brakedMomentum = true`），未滑动直接抬手吞掉点击且不入双击窗；
 * 5. **零卡左键**：任何 [cancel] 在处于 `LeftDragging` 时必定补发 `SetLeftButtonPressed(false)`。
 */
class TrackpadSingleFingerMachine(
    private val curve: PointerAccelerationCurve = PointerAccelerationCurve(),
    var longPressDragEnabled: Boolean = false,
) {
    private enum class State {
        Idle,
        FirstDown,
        LongPressDragArmed,
        SecondDownPending,
        LeftDragging,
        MovingPointer,
        LongPressedConsumed,
    }

    private var state: State = State.Idle
    private var downX: Float = 0f
    private var downY: Float = 0f
    private var lastX: Float = 0f
    private var lastY: Float = 0f
    private var downTimeMs: Long = 0L
    private var lastMoveTimeMs: Long = 0L
    private var lastSingleTapUpTimeMs: Long = -1_000L
    private var brakedThisGesture: Boolean = false

    val isLeftButtonHeld: Boolean get() = state == State.LeftDragging

    /** 首击已 0ms 即发，不存在延迟待兑现的单击。 */
    val hasPendingSingleTap: Boolean get() = false

    /**
     * 处理单指按下事件；若刚刹停惯性滑行（[brakedMomentum] 为 `true`），禁止进入双击候选并在无拖动抬手时吞掉点击。
     */
    fun onDown(
        x: Float,
        y: Float,
        nowMs: Long,
        brakedMomentum: Boolean = false,
    ): List<TrackpadAction> {
        curve.reset()
        val actions = mutableListOf<TrackpadAction>()
        if (state == State.LeftDragging) {
            actions += TrackpadAction.SetLeftButtonPressed(false)
        }
        brakedThisGesture = brakedMomentum
        val withinDoubleTap = !brakedMomentum &&
            lastSingleTapUpTimeMs >= 0L &&
            (nowMs - lastSingleTapUpTimeMs) <= DOUBLE_TAP_TIMEOUT_MS
        state = if (withinDoubleTap) State.SecondDownPending else State.FirstDown
        downX = x
        downY = y
        lastX = x
        lastY = y
        downTimeMs = nowMs
        lastMoveTimeMs = nowMs
        return actions
    }

    /**
     * 处理单指移动事件：驱动速度加速度曲线更新 0ms 光标，并在双击按住或长按预备拖动时无缝拉起左键拖拽。
     */
    fun onMove(
        x: Float,
        y: Float,
        nowMs: Long,
        density: Float,
        currentCursorU: Float,
        currentCursorV: Float,
        remoteWidth: Int,
        remoteHeight: Int,
    ): List<TrackpadAction> {
        val safeDensity = if (density.isFinite() && density > 0f) density else 2.75f
        val slopPx = TAP_SLOP_DP * safeDensity
        val totalDist = hypot(x - downX, y - downY)
        val actions = mutableListOf<TrackpadAction>()

        when (state) {
            State.FirstDown -> {
                if (totalDist > slopPx) {
                    state = State.MovingPointer
                } else {
                    return emptyList()
                }
            }
            State.LongPressDragArmed -> {
                if (totalDist > slopPx * 0.65f) {
                    state = State.LeftDragging
                    actions += TrackpadAction.SetLeftButtonPressed(true)
                } else {
                    return emptyList()
                }
            }
            State.SecondDownPending -> {
                if (totalDist > slopPx * 0.75f) {
                    state = State.LeftDragging
                    actions += TrackpadAction.TriggerLongPressHaptic
                    actions += TrackpadAction.SetLeftButtonPressed(true)
                } else {
                    return emptyList()
                }
            }
            State.MovingPointer, State.LeftDragging -> Unit
            State.Idle, State.LongPressedConsumed -> return emptyList()
        }

        val dtMs = max(nowMs - lastMoveTimeMs, 4L)
        val step = curve.advance(
            currentCursorU = currentCursorU,
            currentCursorV = currentCursorV,
            fingerDxPx = x - lastX,
            fingerDyPx = y - lastY,
            dtMs = min(dtMs, 100L),
            density = safeDensity,
            remoteWidth = remoteWidth,
            remoteHeight = remoteHeight,
        )
        lastX = x
        lastY = y
        lastMoveTimeMs = nowMs
        actions += TrackpadAction.MoveCursor(
            u = step.cursorU,
            v = step.cursorV,
            dxRemote = step.deltaRemotePxX,
            dyRemote = step.deltaRemotePxY,
        )
        return actions
    }

    /**
     * 手指原地按住静止期间的定时检查：
     * - `FirstDown`：开启长按拖拽时满 300ms 震动预备拖拽；未开启时满 460ms 直接触发右键；
     * - `SecondDownPending`：满 150ms 无需滑动即锁入左键按住态。
     */
    fun onHoldTimeoutCheck(nowMs: Long): List<TrackpadAction> {
        val heldMs = nowMs - downTimeMs
        return when (state) {
            State.FirstDown -> {
                if (longPressDragEnabled && heldMs >= LONG_PRESS_DRAG_ARM_MS) {
                    state = State.LongPressDragArmed
                    listOf(TrackpadAction.TriggerLongPressHaptic)
                } else if (!longPressDragEnabled && heldMs >= LONG_PRESS_TIMEOUT_MS) {
                    state = State.LongPressedConsumed
                    lastSingleTapUpTimeMs = -1_000L
                    listOf(
                        TrackpadAction.TriggerLongPressHaptic,
                        TrackpadAction.ClickButton(SessionMouseButton.Right, count = 1),
                    )
                } else {
                    emptyList()
                }
            }
            State.SecondDownPending -> {
                if (heldMs >= DOUBLE_TAP_HOLD_LOCK_MS) {
                    state = State.LeftDragging
                    lastSingleTapUpTimeMs = -1_000L
                    listOf(
                        TrackpadAction.TriggerLongPressHaptic,
                        TrackpadAction.SetLeftButtonPressed(true),
                    )
                } else {
                    emptyList()
                }
            }
            else -> emptyList()
        }
    }

    /** 处理单指抬起事件：首击 0ms 即发左键单击，急停按下抬手则吞掉防误触。 */
    fun onUp(nowMs: Long): List<TrackpadAction> {
        val wasBraked = brakedThisGesture
        brakedThisGesture = false
        return when (state) {
            State.FirstDown -> {
                state = State.Idle
                if (wasBraked) {
                    lastSingleTapUpTimeMs = -1_000L
                    emptyList()
                } else {
                    lastSingleTapUpTimeMs = nowMs
                    listOf(TrackpadAction.ClickButton(SessionMouseButton.Left, count = 1))
                }
            }
            State.LongPressDragArmed -> {
                state = State.Idle
                lastSingleTapUpTimeMs = -1_000L
                if ((nowMs - downTimeMs) >= LONG_PRESS_TIMEOUT_MS) {
                    listOf(TrackpadAction.ClickButton(SessionMouseButton.Right, count = 1))
                } else {
                    emptyList()
                }
            }
            State.SecondDownPending -> {
                state = State.Idle
                lastSingleTapUpTimeMs = -1_000L
                // 首击已在 0ms 发出，第二击即时再发 1 次单击即可在远端构成原生双击
                listOf(TrackpadAction.ClickButton(SessionMouseButton.Left, count = 1))
            }
            State.LeftDragging -> {
                state = State.Idle
                lastSingleTapUpTimeMs = -1_000L
                listOf(TrackpadAction.SetLeftButtonPressed(false))
            }
            State.MovingPointer, State.LongPressedConsumed -> {
                state = State.Idle
                lastSingleTapUpTimeMs = -1_000L
                emptyList()
            }
            State.Idle -> emptyList()
        }
    }

    /** 保留兼容签名：首击已 0ms 即发，无需延迟兑现。 */
    fun flushPendingSingleTap(@Suppress("UNUSED_PARAMETER") nowMs: Long): List<TrackpadAction> = emptyList()

    /** 升级为双指手势、切换模式或生命周期中断时强制中止单指状态机；若处于左键拖拽态立即补发释放左键。 */
    fun cancel(): List<TrackpadAction> {
        val wasDragging = state == State.LeftDragging
        state = State.Idle
        brakedThisGesture = false
        lastSingleTapUpTimeMs = -1_000L
        curve.reset()
        return if (wasDragging) {
            listOf(TrackpadAction.SetLeftButtonPressed(false))
        } else {
            emptyList()
        }
    }

    companion object {
        const val TAP_SLOP_DP: Float = 8f
        const val DOUBLE_TAP_TIMEOUT_MS: Long = 240L
        const val DOUBLE_TAP_HOLD_LOCK_MS: Long = 150L
        const val LONG_PRESS_DRAG_ARM_MS: Long = 300L
        const val LONG_PRESS_TIMEOUT_MS: Long = 460L
    }
}
