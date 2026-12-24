// @author kongweiguang
package com.nndesk.mobile.ui.session

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.pow

/**
 * 滚轮惯性初速度（单位：`dp/s`），剥离屏幕像素密度差异，使 60Hz/120Hz 及不同 DPI 设备手感一致。
 */
data class ScrollMomentumVelocity(
    val vxDpPerSec: Double,
    val vyDpPerSec: Double,
)

/**
 * 滚轮离手速度采样器（对齐 Snug 级触控物理参数）：
 * - 仅统计离手前 [VELOCITY_WINDOW_MS]（`105ms`）内的有效滑动样本；
 * - 若离手前已停顿超过 [STALL_CUTOFF_MS]（`68ms`）则判定为“停稳松手”，不起滑；
 * - 当主轴速度超过次轴 [AXIS_LOCK_RATIO]（`2.6x`）时自动锁定主轴清零次轴，彻底杜绝竖向阅读时的斜向漂移。
 */
class ScrollVelocityTracker {
    private data class Sample(
        val timeMs: Long,
        val dxDp: Double,
        val dyDp: Double,
    )

    private val samples = ArrayDeque<Sample>(16)

    /**
     * 记录一帧手指位移样本（自动转换为 `dp` 并淘汰超过 120ms 的陈旧样本）。
     */
    fun addSample(timeMs: Long, dxPx: Float, dyPx: Float, density: Float) {
        if (!dxPx.isFinite() || !dyPx.isFinite()) return
        val safeDensity = if (density.isFinite() && density > 0f) density.toDouble() else 2.75
        samples.addLast(Sample(timeMs, dxPx.toDouble() / safeDensity, dyPx.toDouble() / safeDensity))
        val cutoff = timeMs - SAMPLE_RETAIN_MS
        while (samples.size > MAX_RETAINED_SAMPLES && samples.first().timeMs < cutoff) {
            samples.removeFirst()
        }
    }

    /**
     * 离手瞬间计算惯性起滑初速度；使用成对差分区间（至少 2 个样本，累加 `drop(1)`）对齐 `[first.timeMs, releaseTimeMs]`，
     * 避免把首样本之前的位移错误计入时间窗导致低于 `140dp/s` 的匀速滑动误触发惯性。
     */
    fun computeLaunchVelocity(releaseTimeMs: Long): ScrollMomentumVelocity? {
        val last = samples.lastOrNull() ?: return null
        if (releaseTimeMs - last.timeMs > STALL_CUTOFF_MS) return null

        val recent = samples.filter { (releaseTimeMs - it.timeMs) <= VELOCITY_WINDOW_MS }
        if (recent.size < 2) return null
        val first = recent.first()
        val spanSec = (releaseTimeMs - first.timeMs).coerceAtLeast(MIN_SPAN_MS).toDouble() / 1000.0
        val measured = recent.drop(1)

        var vx = measured.sumOf { it.dxDp } / spanSec
        var vy = measured.sumOf { it.dyDp } / spanSec

        // 2.6x 主轴锁定防斜漂：纵向刷网页/文档时抑制轻微手抖引起的横向抖动
        if (abs(vy) > abs(vx) * AXIS_LOCK_RATIO) {
            vx = 0.0
        } else if (abs(vx) > abs(vy) * AXIS_LOCK_RATIO) {
            vy = 0.0
        }

        val speed = hypot(vx, vy)
        if (speed < MIN_LAUNCH_SPEED_DP_S) return null
        if (speed > MAX_LAUNCH_SPEED_DP_S) {
            val scale = MAX_LAUNCH_SPEED_DP_S / speed
            vx *= scale
            vy *= scale
        }
        return ScrollMomentumVelocity(vxDpPerSec = vx, vyDpPerSec = vy)
    }

    /** 清空全部历史采样（每次新滚轮手势开始或结束时调用）。 */
    fun reset() {
        samples.clear()
    }

    companion object {
        const val VELOCITY_WINDOW_MS: Long = 105L
        const val STALL_CUTOFF_MS: Long = 68L
        const val AXIS_LOCK_RATIO: Double = 2.6
        const val MIN_LAUNCH_SPEED_DP_S: Double = 140.0
        const val MAX_LAUNCH_SPEED_DP_S: Double = 3_200.0
        private const val SAMPLE_RETAIN_MS: Long = 120L
        private const val MAX_RETAINED_SAMPLES: Int = 6
        private const val MIN_SPAN_MS: Long = 16L
    }
}

/**
 * 帧率无关 `60/120Hz` 滚轮惯性衰减引擎：
 * - 每帧衰减因子为 `0.95^(dt * 60)`，确保 60Hz、90Hz、120Hz 屏幕下经过相同物理时间后的剩余速度与滑行总距离一致；
 * - 内部挂载 [WheelScrollAccumulator] 保留高精度微步浮点余数，低速尾段依旧丝滑不丢步；
 * - 任何新触控落下时调用 [brake] 可在第 1 毫秒立即刹停并返回是否命中急停，配合 [MomentumBrakeState] 杜绝误点链接。
 */
class InertialScrollEngine(
    dpPerWheelNotch: Float = WheelScrollAccumulator.DEFAULT_DP_PER_WHEEL_NOTCH,
) {
    private val accumulator = WheelScrollAccumulator(dpPerWheelNotch = dpPerWheelNotch)
    private var vxDpPerSec: Double = 0.0
    private var vyDpPerSec: Double = 0.0
    private var active: Boolean = false

    /** 当前是否正在惯性滑行中。 */
    val isCoasting: Boolean get() = active

    /** 当前剩余速率（`dp/s`），用于单测核验衰减曲线。 */
    val currentSpeedDpPerSec: Double get() = if (active) hypot(vxDpPerSec, vyDpPerSec) else 0.0

    /** 启动新一轮惯性滑行，自动清零上一轮的微步余数。 */
    fun start(velocity: ScrollMomentumVelocity) {
        accumulator.reset()
        vxDpPerSec = velocity.vxDpPerSec
        vyDpPerSec = velocity.vyDpPerSec
        active = hypot(vxDpPerSec, vyDpPerSec) >= STOP_SPEED_DP_S
    }

    /**
     * 推进一个 VSync 帧（`dtSec` 经 `[1/240, 0.05]` 夹紧防掉帧突跳），返回本帧应发往远端的 `(deltaX, deltaY)` 微步；
     * 若本帧不足 1 微步返回 `null` 但继续滑行；速度降至 [STOP_SPEED_DP_S] 以下自动停机（`isCoasting == false`）。
     */
    fun step(dtSec: Double, density: Float): Pair<Int, Int>? {
        if (!active) return null
        val safeDt = dtSec.coerceIn(MIN_DT_SEC, MAX_DT_SEC)
        val decay = decayFactor(safeDt)
        vxDpPerSec *= decay
        vyDpPerSec *= decay

        if (hypot(vxDpPerSec, vyDpPerSec) < STOP_SPEED_DP_S) {
            stopInternal()
            return null
        }

        val safeDensity = if (density.isFinite() && density > 0f) density else 2.75f
        val dxPx = (vxDpPerSec * safeDt * safeDensity).toFloat()
        val dyPx = (vyDpPerSec * safeDt * safeDensity).toFloat()
        return accumulator.consumePanDelta(dxPx, dyPx, safeDensity)
    }

    /**
     * 首毫秒急停：立即终止惯性滑行并返回调用前是否处于滑行态（`true` 表示本次触碰触发了急停）。
     */
    fun brake(): Boolean {
        val wasCoasting = active
        stopInternal()
        return wasCoasting
    }

    private fun stopInternal() {
        active = false
        vxDpPerSec = 0.0
        vyDpPerSec = 0.0
        accumulator.reset()
    }

    companion object {
        const val DECAY_PER_60HZ_FRAME: Double = 0.95
        const val STOP_SPEED_DP_S: Double = 22.0
        const val MIN_DT_SEC: Double = 1.0 / 240.0
        const val MAX_DT_SEC: Double = 0.05

        /** 计算给定物理帧间隔 `dtSec` 对应的帧率无关指数衰减系数 `0.95^(dt * 60)`。 */
        fun decayFactor(dtSec: Double): Double = DECAY_PER_60HZ_FRAME.pow(dtSec * 60.0)
    }
}

/**
 * 首毫秒轻点急停防误触状态（`MomentumBrake`）：
 * 惯性滑行中按下瞬间置位 `brakedMomentum = true`——若未拖动直接抬手则吞掉此次点击绝不误点链接，
 * 且本次手势绝不误判为双击候选；若手指继续滑动则无缝衔接新一轮滚动或移动。
 */
class MomentumBrakeState {
    /** 本次手势首指按下瞬间是否刚刹停了正在滑行的惯性滚轮。 */
    var brakedMomentum: Boolean = false
        private set

    /** 在首指按下第 1 毫秒记录急停结果。 */
    fun onFirstDown(wasCoasting: Boolean): Boolean {
        brakedMomentum = wasCoasting
        return wasCoasting
    }

    /** 未滑动直接抬手时是否应吞掉点击以防误点链接。 */
    fun shouldSwallowTap(): Boolean = brakedMomentum

    /** 本次按下是否允许进入双击候选（刚急停的按下严禁误判双击）。 */
    fun allowsDoubleTap(): Boolean = !brakedMomentum

    /** 手势彻底结束或取消时复位标记。 */
    fun reset() {
        brakedMomentum = false
    }
}

/**
 * 高精度平滑滚轮累积器（统一用于双指滚轮、单指滚屏、惯性尾段与虚拟鼠标滚轮条）：
 * 按协议高精度微步（`120` 微步 = `1` 标准刻度）保留浮点余数；极性统一为自然滚动：
 * 手指上滑（`dyPx < 0`）发出负向 `deltaY`（页面向下滚动），手指下滑（`dyPx > 0`）发出正向 `deltaY`（向上滚动）。
 */
class WheelScrollAccumulator(
    private val dpPerWheelNotch: Float = DEFAULT_DP_PER_WHEEL_NOTCH,
) {
    private var remainderMicroX: Float = 0f
    private var remainderMicroY: Float = 0f

    /** 输入手指位移 `(dxPx, dyPx)`，返回 `(deltaX, deltaY)` 高精度滚轮微步；不足 1 微步时暂存余数返回 `null`。 */
    fun consumePanDelta(
        dxPx: Float,
        dyPx: Float,
        density: Float,
    ): Pair<Int, Int>? {
        if (!dxPx.isFinite() || !dyPx.isFinite()) return null
        val safeDensity = if (density.isFinite() && density > 0f) density else 2.75f
        val scale = MICRO_STEPS_PER_NOTCH / (dpPerWheelNotch * safeDensity)

        val totalX = dxPx * scale + remainderMicroX
        val totalY = dyPx * scale + remainderMicroY
        val outX = totalX.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
        val outY = totalY.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
        remainderMicroX = totalX - outX.toFloat()
        remainderMicroY = totalY - outY.toFloat()

        if (outX == 0 && outY == 0) return null
        return outX to outY
    }

    /** 手势结束或切换捏合缩放时清空滚轮微步余数。 */
    fun reset() {
        remainderMicroX = 0f
        remainderMicroY = 0f
    }

    companion object {
        const val MICRO_STEPS_PER_NOTCH: Float = 120f
        /** 滚轮累积器与惯性衰减引擎共享的默认每刻度物理位移（`dp`），保持 34f 不变。 */
        const val DEFAULT_DP_PER_WHEEL_NOTCH: Float = 34f
    }
}
