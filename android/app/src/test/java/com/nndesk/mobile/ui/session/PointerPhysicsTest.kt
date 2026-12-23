// @author kongweiguang
package com.nndesk.mobile.ui.session

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [PointerAccelerationCurve]、[WheelScrollAccumulator]、[TwoFingerGestureArbiter]、
 * [TrackpadSingleFingerMachine]、[ScrollVelocityTracker] 与 [InertialScrollEngine] 的外置 JVM 单元测试。
 */
class PointerPhysicsTest {

    @Test
    fun `pointer acceleration curve is monotonic and preserves subpixel slow precision`() {
        val slowGain = PointerAccelerationCurve.computeGain(15f)
        val midGain = PointerAccelerationCurve.computeGain(180f)
        val fastGain = PointerAccelerationCurve.computeGain(650f)

        assertTrue(slowGain in PointerAccelerationCurve.MIN_GAIN..0.88f)
        assertTrue(midGain > slowGain)
        assertTrue(fastGain > midGain)
        assertEquals(PointerAccelerationCurve.MAX_GAIN, fastGain, 0.001f)

        val curve = PointerAccelerationCurve()
        var u = 0.5f
        var v = 0.5f
        var totalRemoteDx = 0
        repeat(16) {
            val step = curve.advance(
                currentCursorU = u,
                currentCursorV = v,
                fingerDxPx = 0.45f,
                fingerDyPx = 0f,
                dtMs = 16L,
                density = 3.0f,
                remoteWidth = 1920,
                remoteHeight = 1080,
            )
            u = step.cursorU
            v = step.cursorV
            totalRemoteDx += step.deltaRemotePxX
        }
        assertTrue("慢速微移累积应至少前进 1px 但不过冲: $totalRemoteDx", totalRemoteDx in 1..6)
        assertTrue(u > 0.5f)
    }

    @Test
    fun `trackpad single tap fires immediately at 0ms and second tap completes native double click`() {
        val machine = TrackpadSingleFingerMachine()

        // 首击抬手瞬间 0ms 即发左键单击，零 175ms 粘滞延迟
        assertTrue(machine.onDown(100f, 100f, nowMs = 1_000L).isEmpty())
        val firstTap = machine.onUp(nowMs = 1_055L)
        assertFalse(machine.hasPendingSingleTap)
        assertEquals(
            listOf(TrackpadAction.ClickButton(SessionMouseButton.Left, count = 1)),
            firstTap,
        )

        // 240ms 内第二击轻点再发 1 次单击，在远端自然构成标准双击
        assertTrue(machine.onDown(102f, 101f, nowMs = 1_140L).isEmpty())
        val secondTap = machine.onUp(nowMs = 1_190L)
        assertEquals(
            listOf(TrackpadAction.ClickButton(SessionMouseButton.Left, count = 1)),
            secondTap,
        )
    }

    @Test
    fun `trackpad double tap hold drag and optional long press haptic drag work cleanly`() {
        val machine = TrackpadSingleFingerMachine()
        machine.onDown(300f, 300f, nowMs = 5_000L)
        machine.onUp(nowMs = 5_050L)
        assertTrue(machine.onDown(301f, 300f, nowMs = 5_130L).isEmpty())

        val dragStart = machine.onMove(
            x = 345f,
            y = 320f,
            nowMs = 5_160L,
            density = 2.5f,
            currentCursorU = 0.5f,
            currentCursorV = 0.5f,
            remoteWidth = 1920,
            remoteHeight = 1080,
        )
        assertTrue(machine.isLeftButtonHeld)
        assertEquals(TrackpadAction.TriggerLongPressHaptic, dragStart[0])
        assertEquals(TrackpadAction.SetLeftButtonPressed(true), dragStart[1])
        assertTrue(dragStart[2] is TrackpadAction.MoveCursor)
        assertEquals(listOf(TrackpadAction.SetLeftButtonPressed(false)), machine.onUp(nowMs = 5_300L))
        assertFalse(machine.isLeftButtonHeld)

        // 开启可选长按震动左键拖拽：300ms 预备震动 -> 拖动立即锁入左键拖拽 -> 松手释放
        val lpDrag = TrackpadSingleFingerMachine(longPressDragEnabled = true)
        lpDrag.onDown(100f, 100f, nowMs = 6_000L)
        assertEquals(listOf(TrackpadAction.TriggerLongPressHaptic), lpDrag.onHoldTimeoutCheck(nowMs = 6_310L))
        val armedMove = lpDrag.onMove(140f, 100f, 6_340L, 2.5f, 0.5f, 0.5f, 1920, 1080)
        assertTrue(lpDrag.isLeftButtonHeld)
        assertEquals(TrackpadAction.SetLeftButtonPressed(true), armedMove[0])
        assertEquals(listOf(TrackpadAction.SetLeftButtonPressed(false)), lpDrag.onUp(nowMs = 6_500L))
    }

    @Test
    fun `momentum brake swallows tap without double click and lets drag resume`() {
        val brake = MomentumBrakeState()
        assertTrue(brake.onFirstDown(wasCoasting = true))
        assertTrue(brake.shouldSwallowTap())
        assertFalse(brake.allowsDoubleTap())

        val machine = TrackpadSingleFingerMachine()
        // 先完成一次普通点击使双击窗口打开
        machine.onDown(200f, 200f, nowMs = 1_000L)
        machine.onUp(nowMs = 1_040L)

        // 紧接着在惯性滑行中落下急停并抬手：既不能误判双击，也不能触发误点链接
        assertTrue(machine.onDown(200f, 200f, nowMs = 1_120L, brakedMomentum = true).isEmpty())
        assertTrue(machine.onUp(nowMs = 1_160L).isEmpty())

        // 急停后若不抬手直接滑动，则正常移动光标
        machine.onDown(200f, 200f, nowMs = 2_000L, brakedMomentum = true)
        val moved = machine.onMove(250f, 200f, 2_030L, 2.5f, 0.5f, 0.5f, 1920, 1080)
        assertTrue(moved.any { it is TrackpadAction.MoveCursor })
        assertTrue(machine.onUp(nowMs = 2_080L).isEmpty())
    }

    @Test
    fun `trackpad long press fires haptic right click and cancel releases held drag`() {
        val machine = TrackpadSingleFingerMachine()
        machine.onDown(400f, 400f, nowMs = 8_000L)
        val longPress = machine.onHoldTimeoutCheck(nowMs = 8_500L)
        assertEquals(
            listOf(
                TrackpadAction.TriggerLongPressHaptic,
                TrackpadAction.ClickButton(SessionMouseButton.Right, count = 1),
            ),
            longPress,
        )
        assertTrue(machine.onUp(nowMs = 8_600L).isEmpty())

        machine.onDown(100f, 100f, nowMs = 9_000L)
        machine.onUp(nowMs = 9_040L)
        machine.onDown(100f, 100f, nowMs = 9_110L)
        assertTrue(machine.onHoldTimeoutCheck(nowMs = 9_280L).contains(TrackpadAction.SetLeftButtonPressed(true)))
        assertTrue(machine.isLeftButtonHeld)
        assertEquals(listOf(TrackpadAction.SetLeftButtonPressed(false)), machine.cancel())
        assertFalse(machine.isLeftButtonHeld)
    }

    @Test
    fun `two finger arbiter handles diagonal thumb pinch zoomed snug pan and parallel scroll`() {
        // 平行同向滑动 -> 滚轮
        assertEquals(
            TwoFingerIntent.WheelScroll,
            TwoFingerGestureArbiter.resolve(SessionControlMode.Trackpad, 260f, 266f, 42f, 2.75f),
        )
        // 单手拇指锚定斜向捏合（spanDelta=28px 虽小于 12dp=33px，但 >= 0.55*travel 且 >= 7dp）-> 缩放而非滚轮
        assertEquals(
            TwoFingerIntent.CanvasZoomPan,
            TwoFingerGestureArbiter.resolve(SessionControlMode.Trackpad, 400f, 428f, 32f, 2.75f),
        )
        // 单指滚屏模式放大态（>1.03x）自然分工：双指一律平移/缩放本地视口
        assertEquals(
            TwoFingerIntent.CanvasZoomPan,
            TwoFingerGestureArbiter.resolve(SessionControlMode.SnugScroll, 260f, 262f, 60f, 2.75f, currentZoom = 1.45f),
        )
        // 观看模式始终本地缩放平移
        assertEquals(
            TwoFingerIntent.CanvasZoomPan,
            TwoFingerGestureArbiter.resolve(SessionControlMode.ViewOnly, 260f, 262f, 80f, 2.75f),
        )

        val wheel = WheelScrollAccumulator(dpPerWheelNotch = 34f)
        assertEquals(0 to 120, wheel.consumePanDelta(0f, 34f * 2.75f, 2.75f))
    }

    /** 验证双指仲裁矩阵覆盖近指距门槛、平行同向优先、单指锚定放宽及 `SnugScroll` 严格边界。 */
    @Test
    fun `two finger arbiter enforces dp matrix parallel priority anchored dominance and zoom boundary`() {
        val d = 2.75f
        // 近指距微变与短位移保持 Undecided；质心达 11dp 后落入 WheelScroll
        assertEquals(
            TwoFingerIntent.Undecided,
            TwoFingerGestureArbiter.resolve(SessionControlMode.Trackpad, 40f * d, 44f * d, 6f * d, d),
        )
        assertEquals(
            TwoFingerIntent.WheelScroll,
            TwoFingerGestureArbiter.resolve(SessionControlMode.Trackpad, 40f * d, 44f * d, 11f * d, d),
        )
        assertEquals(
            TwoFingerIntent.WheelScroll,
            TwoFingerGestureArbiter.resolve(SessionControlMode.Trackpad, 50f * d, 55f * d, 12f * d, d),
        )
        assertEquals(
            TwoFingerIntent.WheelScroll,
            TwoFingerGestureArbiter.resolve(SessionControlMode.Trackpad, 100f * d, 112f * d, 36f * d, d),
        )

        // 明确同向证据优先：未满 11dp 保持 Undecided，满 11dp 即使指距变化 12dp 仍归属滚轮
        val parallelEvidence = TwoFingerMotionEvidence(finger0TravelDp = 6f, finger1TravelDp = 18f, directionCos = 0.98f)
        assertEquals(
            TwoFingerIntent.Undecided,
            TwoFingerGestureArbiter.resolve(SessionControlMode.Trackpad, 80f * d, 92f * d, 10f * d, d, motionEvidence = parallelEvidence),
        )
        assertEquals(
            TwoFingerIntent.WheelScroll,
            TwoFingerGestureArbiter.resolve(SessionControlMode.Trackpad, 80f * d, 92f * d, 12f * d, d, motionEvidence = parallelEvidence),
        )

        // 纯对向展开（比例 >= 9% 且 >= 8dp，或绝对值 >= 12dp）直接判为缩放
        assertEquals(
            TwoFingerIntent.CanvasZoomPan,
            TwoFingerGestureArbiter.resolve(SessionControlMode.Trackpad, 40f * d, 48f * d, 0f, d),
        )
        assertEquals(
            TwoFingerIntent.CanvasZoomPan,
            TwoFingerGestureArbiter.resolve(SessionControlMode.Trackpad, 200f * d, 212f * d, 0f, d),
        )

        // 单指锚定（0.55 主导门槛） vs 普通形态（0.80 主导门槛）
        val anchoredEvidence = TwoFingerMotionEvidence(finger0TravelDp = 0f, finger1TravelDp = 7f, directionCos = 0f)
        assertEquals(
            TwoFingerIntent.CanvasZoomPan,
            TwoFingerGestureArbiter.resolve(SessionControlMode.Trackpad, 100f * d, 107f * d, 12f * d, d, motionEvidence = anchoredEvidence),
        )
        assertEquals(
            TwoFingerIntent.WheelScroll,
            TwoFingerGestureArbiter.resolve(SessionControlMode.Trackpad, 100f * d, 107f * d, 12f * d, d, motionEvidence = null),
        )

        // SnugScroll zoom == 1.03 仍走正常仲裁，> 1.03 强制归属画布缩放平移；ViewOnly 始终画布缩放平移
        assertEquals(
            TwoFingerIntent.WheelScroll,
            TwoFingerGestureArbiter.resolve(
                SessionControlMode.SnugScroll,
                100f * d,
                102f * d,
                14f * d,
                d,
                currentZoom = TwoFingerGestureArbiter.SNUG_ZOOM_PAN_THRESHOLD,
            ),
        )
        assertEquals(
            TwoFingerIntent.CanvasZoomPan,
            TwoFingerGestureArbiter.resolve(
                SessionControlMode.SnugScroll,
                100f * d,
                102f * d,
                14f * d,
                d,
                currentZoom = TwoFingerGestureArbiter.SNUG_ZOOM_PAN_THRESHOLD + 0.001f,
            ),
        )
        assertEquals(
            TwoFingerIntent.CanvasZoomPan,
            TwoFingerGestureArbiter.resolve(SessionControlMode.ViewOnly, 40f * d, 40f * d, 0f, d),
        )
    }

    /** 验证跨密度一致性以及零指距、`NaN` 和无效密度的安全退化防护。 */
    @Test
    fun `two finger arbiter is density invariant and guards degenerate or non finite inputs`() {
        for (density in listOf(1f, 2.75f, 3.5f)) {
            assertEquals(
                "density=$density",
                TwoFingerIntent.CanvasZoomPan,
                TwoFingerGestureArbiter.resolve(SessionControlMode.Trackpad, 40f * density, 48f * density, 0f, density),
            )
            assertEquals(
                "density=$density",
                TwoFingerIntent.WheelScroll,
                TwoFingerGestureArbiter.resolve(SessionControlMode.Trackpad, 50f * density, 55f * density, 12f * density, density),
            )
            assertEquals(
                "density=$density",
                TwoFingerIntent.Undecided,
                TwoFingerGestureArbiter.resolve(SessionControlMode.Trackpad, 40f * density, 44f * density, 6f * density, density),
            )
        }

        // 零指距、NaN、Infinity 与无效密度均不得抛出异常或误判为缩放
        assertEquals(
            TwoFingerIntent.Undecided,
            TwoFingerGestureArbiter.resolve(SessionControlMode.Trackpad, 0f, 50f, 30f, 2.75f),
        )
        assertEquals(
            TwoFingerIntent.Undecided,
            TwoFingerGestureArbiter.resolve(SessionControlMode.Trackpad, Float.NaN, 100f, 40f, 2.75f),
        )
        assertEquals(
            TwoFingerIntent.Undecided,
            TwoFingerGestureArbiter.resolve(SessionControlMode.Trackpad, 100f, Float.POSITIVE_INFINITY, 40f, 2.75f),
        )
        assertEquals(
            TwoFingerIntent.Undecided,
            TwoFingerGestureArbiter.resolve(SessionControlMode.Trackpad, 100f, 120f, Float.NaN, 2.75f),
        )
        val badEvidence = TwoFingerMotionEvidence(Float.NaN, 12f, Float.POSITIVE_INFINITY)
        assertEquals(
            TwoFingerIntent.CanvasZoomPan,
            TwoFingerGestureArbiter.resolve(SessionControlMode.Trackpad, 40f * 2.75f, 48f * 2.75f, 0f, 0f, motionEvidence = badEvidence),
        )
        assertEquals(
            TwoFingerIntent.CanvasZoomPan,
            TwoFingerGestureArbiter.resolve(SessionControlMode.Trackpad, 40f * 2.75f, 48f * 2.75f, 0f, -1f),
        )
        assertEquals(
            TwoFingerIntent.CanvasZoomPan,
            TwoFingerGestureArbiter.resolve(SessionControlMode.Trackpad, 40f * 2.75f, 48f * 2.75f, 0f, Float.NaN),
        )
    }

    @Test
    fun `scroll velocity tracker enforces 68ms stall cutoff 105ms window and 2_6x axis lock`() {
        val tracker = ScrollVelocityTracker()
        val density = 3.0f
        // 纵向为主（轻微横向抖动 < 1/2.6）应在 105ms 窗内锁定纯纵轴
        tracker.addSample(1_000L, dxPx = 6f, dyPx = -90f, density = density)
        tracker.addSample(1_020L, dxPx = 6f, dyPx = -90f, density = density)
        tracker.addSample(1_040L, dxPx = 6f, dyPx = -90f, density = density)
        val vel = tracker.computeLaunchVelocity(releaseTimeMs = 1_055L)
        assertNotNull(vel)
        assertEquals(0.0, vel!!.vxDpPerSec, 0.001)
        assertTrue(vel.vyDpPerSec < -1_000.0)

        // 停顿超过 68ms 才松手 -> 不起滑
        assertNull(tracker.computeLaunchVelocity(releaseTimeMs = 1_120L))
    }

    @Test
    fun `inertial scroll engine decays identically across 60Hz and 120Hz frame rates`() {
        val initial = ScrollMomentumVelocity(vxDpPerSec = 0.0, vyDpPerSec = -1_400.0)
        val eng60 = InertialScrollEngine().apply { start(initial) }
        val eng120 = InertialScrollEngine().apply { start(initial) }

        var total60 = 0
        repeat(60) { eng60.step(1.0 / 60.0, 2.75f)?.let { total60 += it.second } }

        var total120 = 0
        repeat(120) { eng120.step(1.0 / 120.0, 2.75f)?.let { total120 += it.second } }

        // 相同 1 秒物理时间后，60Hz 与 120Hz 剩余速度完全等价，总滚动微步误差 < 3%
        assertEquals(eng60.currentSpeedDpPerSec, eng120.currentSpeedDpPerSec, 0.5)
        val relDiff = abs(total60 - total120).toDouble() / abs(total60).coerceAtLeast(1)
        assertTrue("60Hz=$total60 vs 120Hz=$total120 误差过大: $relDiff", relDiff < 0.03)

        // 首毫秒急停立即返回 true 并清零滑行态，再次调用返回 false
        assertTrue(eng60.brake())
        assertFalse(eng60.isCoasting)
        assertFalse(eng60.brake())
    }

    /** 验证滚轮累积器与惯性衰减引擎共享同一 `34f` 默认每刻度物理位移常量。 */
    @Test
    fun `wheel accumulator and inertial engine share default 34dp notch constant`() {
        assertEquals(34f, WheelScrollAccumulator.DEFAULT_DP_PER_WHEEL_NOTCH, 0f)
        val defaultWheel = WheelScrollAccumulator()
        val explicitWheel = WheelScrollAccumulator(WheelScrollAccumulator.DEFAULT_DP_PER_WHEEL_NOTCH)
        assertEquals(
            explicitWheel.consumePanDelta(0f, 34f * 2.75f, 2.75f),
            defaultWheel.consumePanDelta(0f, 34f * 2.75f, 2.75f),
        )

        val initial = ScrollMomentumVelocity(vxDpPerSec = 0.0, vyDpPerSec = 900.0)
        val defaultEngine = InertialScrollEngine().apply { start(initial) }
        val explicitEngine = InertialScrollEngine(WheelScrollAccumulator.DEFAULT_DP_PER_WHEEL_NOTCH).apply { start(initial) }
        assertEquals(
            explicitEngine.step(1.0 / 60.0, 2.75f),
            defaultEngine.step(1.0 / 60.0, 2.75f),
        )
    }
}
