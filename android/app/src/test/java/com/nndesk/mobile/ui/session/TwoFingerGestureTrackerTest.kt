// @author kongweiguang
package com.nndesk.mobile.ui.session

import com.nndesk.mobile.bridge.RemoteSessionController
import com.nndesk.mobile.bridge.SessionInteractionMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.anyBoolean
import org.mockito.Mockito.anyInt
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock

/**
 * [TwoFingerGestureTracker] 与 [selectTwoFingerPair] 的 JVM 单元测试：
 * 覆盖双指短滑/往返防误触右键、轻点放行、第三指加入保持锁定双指身份及换指重锚清零余量。
 */
class TwoFingerGestureTrackerTest {

    private val density = 2.75f
    private val geo = SessionViewportGeometry(
        containerWidthPx = 1080f,
        containerHeightPx = 2400f,
        rawRemoteWidth = 1920,
        rawRemoteHeight = 1080,
    )

    /** 验证双指短滑 8dp 及滑出 8dp 再滑回原点均不再具备右键轻点资格，而微小轻点仍允许右键。 */
    @Test
    fun `rejects two finger tap after short swipe or out and back movement`() {
        val tracker = TwoFingerGestureTracker()
        val refs = TouchGestureRuntimeRefs()
        val ctrl = mock(RemoteSessionController::class.java)

        // 1. 短滑 8dp -> 取消右键轻点资格
        feedFrame(tracker, id0 = 1L, x0 = 100f, y0 = 100f, id1 = 2L, x1 = 300f, y1 = 100f, nowMs = 100L, ctrl = ctrl, refs = refs)
        feedFrame(
            tracker,
            id0 = 1L,
            x0 = 100f,
            y0 = 100f + 8f * density,
            id1 = 2L,
            x1 = 300f,
            y1 = 100f + 8f * density,
            nowMs = 130L,
            ctrl = ctrl,
            refs = refs,
        )
        assertFalse(tracker.isEligibleForTwoFingerTap())

        // 2. 滑出 8dp 再滑回 0dp -> 周期最大值仍超阈值，不得误判右键
        tracker.reset()
        feedFrame(tracker, id0 = 1L, x0 = 100f, y0 = 100f, id1 = 2L, x1 = 300f, y1 = 100f, nowMs = 200L, ctrl = ctrl, refs = refs)
        feedFrame(
            tracker,
            id0 = 1L,
            x0 = 100f,
            y0 = 100f + 8f * density,
            id1 = 2L,
            x1 = 300f,
            y1 = 100f + 8f * density,
            nowMs = 220L,
            ctrl = ctrl,
            refs = refs,
        )
        feedFrame(tracker, id0 = 1L, x0 = 100f, y0 = 100f, id1 = 2L, x1 = 300f, y1 = 100f, nowMs = 240L, ctrl = ctrl, refs = refs)
        assertFalse(tracker.isEligibleForTwoFingerTap())

        // 3. 位移与指距变化均小于 6dp -> 允许轻点右键
        tracker.reset()
        feedFrame(tracker, id0 = 1L, x0 = 100f, y0 = 100f, id1 = 2L, x1 = 300f, y1 = 100f, nowMs = 300L, ctrl = ctrl, refs = refs)
        feedFrame(
            tracker,
            id0 = 1L,
            x0 = 100f + 2f * density,
            y0 = 100f + 3f * density,
            id1 = 2L,
            x1 = 300f + 4f * density,
            y1 = 100f + 3f * density,
            nowMs = 340L,
            ctrl = ctrl,
            refs = refs,
        )
        assertTrue(tracker.isEligibleForTwoFingerTap())
    }

    /** 验证第三指插在列表首位时仍保持已锁定的 `(pointerId0, pointerId1)` 身份与起点锚点。 */
    @Test
    fun `keeps locked pointer pair when a third finger joins`() {
        val tracker = TwoFingerGestureTracker()
        val refs = TouchGestureRuntimeRefs()
        val ctrl = mock(RemoteSessionController::class.java)

        val initialPointers = listOf(10L to (100f to 200f), 20L to (300f to 200f))
        val firstPair = selectTwoFingerPair(initialPointers, tracker.active, tracker.pointerId0, tracker.pointerId1) { it.first }
        feedFrame(
            tracker,
            id0 = firstPair.first.first,
            x0 = firstPair.first.second.first,
            y0 = firstPair.first.second.second,
            id1 = firstPair.second.first,
            x1 = firstPair.second.second.first,
            y1 = firstPair.second.second.second,
            nowMs = 1_000L,
            ctrl = ctrl,
            refs = refs,
        )
        assertEquals(10L, tracker.pointerId0)
        assertEquals(20L, tracker.pointerId1)

        // 第三指（id=99）插入列表最前，选择器仍应稳定返回原 (10, 20) 顺序
        val withThirdFinger = listOf(99L to (800f to 900f), 20L to (300f to 210f), 10L to (100f to 210f))
        val keptPair = selectTwoFingerPair(withThirdFinger, tracker.active, tracker.pointerId0, tracker.pointerId1) { it.first }
        assertEquals(10L, keptPair.first.first)
        assertEquals(20L, keptPair.second.first)
        feedFrame(
            tracker,
            id0 = keptPair.first.first,
            x0 = keptPair.first.second.first,
            y0 = keptPair.first.second.second,
            id1 = keptPair.second.first,
            x1 = keptPair.second.second.first,
            y1 = keptPair.second.second.second,
            nowMs = 1_020L,
            ctrl = ctrl,
            refs = refs,
        )
        assertEquals(10L, tracker.pointerId0)
        assertEquals(20L, tracker.pointerId1)
        assertEquals(1_000L, tracker.downTimeMs)
        assertEquals(100f, tracker.initialX0, 0.01f)
        assertEquals(300f, tracker.initialX1, 0.01f)
    }

    /** 验证任一锁定指被替换时平滑重锚、清空滚轮余量与速度采样且不产生突发滚轮或缩放。 */
    @Test
    fun `pointer replacement reanchors and clears residual wheel and velocity state`() {
        val tracker = TwoFingerGestureTracker()
        val refs = TouchGestureRuntimeRefs()
        val ctrl = mock(RemoteSessionController::class.java)
        val wheelEvents = mutableListOf<Pair<Int, Int>>()
        doAnswer { invocation ->
            wheelEvents += invocation.getArgument<Int>(0) to invocation.getArgument<Int>(1)
            null
        }.`when`(ctrl).sendMouseWheel(anyInt(), anyInt(), anyBoolean())
        val transforms = mutableListOf<ViewportTransform>()

        // 1. 先锁定滚轮并写入速度样本，再向累加器存入 0.2dp（约 0.71 微步 < 1 微步）的未发射余数
        feedFrame(tracker, id0 = 1L, x0 = 100f, y0 = 100f, id1 = 2L, x1 = 300f, y1 = 100f, nowMs = 500L, ctrl = ctrl, refs = refs, onTransform = { transforms += it })
        feedFrame(
            tracker,
            id0 = 1L,
            x0 = 100f,
            y0 = 100f + 12f * density,
            id1 = 2L,
            x1 = 300f,
            y1 = 100f + 12f * density,
            nowMs = 516L,
            ctrl = ctrl,
            refs = refs,
            onTransform = { transforms += it },
        )
        assertEquals(TwoFingerIntent.WheelScroll, tracker.intent)
        val emittedBeforeReplace = wheelEvents.size
        assertTrue(emittedBeforeReplace > 0)
        refs.wheelAccumulator.reset()
        assertNull(refs.wheelAccumulator.consumePanDelta(0f, 0.2f * density, density))

        // 2. 指 2 离屏被指 3 替换且质心与指距大幅跳变 -> 必须重锚清余量，零突发滚轮、零缩放、保留原起始时间
        val replacedPair = selectTwoFingerPair(
            items = listOf(1L to 0, 3L to 0),
            active = tracker.active,
            pointerId0 = tracker.pointerId0,
            pointerId1 = tracker.pointerId1,
            idOf = { it.first },
        )
        assertEquals(1L, replacedPair.first.first)
        assertEquals(3L, replacedPair.second.first)
        feedFrame(
            tracker,
            id0 = 1L,
            x0 = 100f,
            y0 = 100f + 232f * density,
            id1 = 3L,
            x1 = 600f,
            y1 = 100f + 232f * density,
            nowMs = 600L,
            ctrl = ctrl,
            refs = refs,
            onTransform = { transforms += it },
        )
        assertEquals(1L, tracker.pointerId0)
        assertEquals(3L, tracker.pointerId1)
        assertEquals(500L, tracker.downTimeMs)
        assertEquals(TwoFingerIntent.Undecided, tracker.intent)
        assertEquals(emittedBeforeReplace, wheelEvents.size)
        assertNull(refs.scrollVelocityTracker.computeLaunchVelocity(600L))
        assertTrue(transforms.isEmpty())
        // 若旧 0.71 微步余数未被清空，再喂 0.2dp 会凑满 1.41 微步并返回 (0, 1)
        assertNull(refs.wheelAccumulator.consumePanDelta(0f, 0.2f * density, density))

        // 3. 锁定缩放态后再发生换指且指距暴增 300px，重锚帧同样不得产生突发缩放回调
        tracker.reset()
        transforms.clear()
        feedFrame(tracker, id0 = 1L, x0 = 100f, y0 = 100f, id1 = 2L, x1 = 100f + 40f * density, y1 = 100f, nowMs = 700L, ctrl = ctrl, refs = refs, onTransform = { transforms += it })
        feedFrame(tracker, id0 = 1L, x0 = 100f, y0 = 100f, id1 = 2L, x1 = 100f + 60f * density, y1 = 100f, nowMs = 716L, ctrl = ctrl, refs = refs, onTransform = { transforms += it })
        assertEquals(TwoFingerIntent.CanvasZoomPan, tracker.intent)
        val transformsBeforeReplace = transforms.size
        assertTrue(transformsBeforeReplace > 0)
        feedFrame(tracker, id0 = 1L, x0 = 100f, y0 = 100f, id1 = 4L, x1 = 100f + 160f * density, y1 = 100f, nowMs = 732L, ctrl = ctrl, refs = refs, onTransform = { transforms += it })
        assertEquals(4L, tracker.pointerId1)
        assertEquals(TwoFingerIntent.Undecided, tracker.intent)
        assertEquals(transformsBeforeReplace, transforms.size)
    }

    /** 验证双指滑动后换指重锚并在 230ms 内抬起不会误放行右键，且非有限坐标帧不会污染状态。 */
    @Test
    fun `rejects two finger tap after pointer replacement and ignores non finite frames`() {
        val tracker = TwoFingerGestureTracker()
        val refs = TouchGestureRuntimeRefs()
        val ctrl = mock(RemoteSessionController::class.java)

        // 双指滑动 10dp（尚在 Undecided 区间）-> 换指重锚 -> 230ms 内抬起仍必须拒绝右键
        feedFrame(tracker, id0 = 1L, x0 = 100f, y0 = 100f, id1 = 2L, x1 = 300f, y1 = 100f, nowMs = 1_000L, ctrl = ctrl, refs = refs)
        feedFrame(
            tracker,
            id0 = 1L,
            x0 = 100f,
            y0 = 100f + 10f * density,
            id1 = 2L,
            x1 = 300f,
            y1 = 100f + 10f * density,
            nowMs = 1_030L,
            ctrl = ctrl,
            refs = refs,
        )
        assertEquals(TwoFingerIntent.Undecided, tracker.intent)
        assertFalse(tracker.isEligibleForTwoFingerTap())
        feedFrame(
            tracker,
            id0 = 1L,
            x0 = 100f,
            y0 = 100f + 10f * density,
            id1 = 3L,
            x1 = 300f,
            y1 = 100f + 10f * density,
            nowMs = 1_060L,
            ctrl = ctrl,
            refs = refs,
        )
        assertEquals(TwoFingerIntent.Undecided, tracker.intent)
        assertEquals(1_000L, tracker.downTimeMs)
        assertTrue(tracker.maxCentroidTravelDp >= 10f)
        assertFalse(tracker.isEligibleForTwoFingerTap())

        // 即使滑动距离未超 6dp，只要周期内发生过换指也不得误判为双指轻点右键
        tracker.reset()
        feedFrame(tracker, id0 = 1L, x0 = 100f, y0 = 100f, id1 = 2L, x1 = 300f, y1 = 100f, nowMs = 2_000L, ctrl = ctrl, refs = refs)
        assertTrue(tracker.isEligibleForTwoFingerTap())
        feedFrame(tracker, id0 = 1L, x0 = 100f, y0 = 100f, id1 = 4L, x1 = 300f, y1 = 100f, nowMs = 2_030L, ctrl = ctrl, refs = refs)
        assertFalse(tracker.isEligibleForTwoFingerTap())

        // 含 NaN/Infinity 的异常帧不得污染已记录的位移统计与轻点资格
        tracker.reset()
        feedFrame(tracker, id0 = 1L, x0 = 100f, y0 = 100f, id1 = 2L, x1 = 300f, y1 = 100f, nowMs = 3_000L, ctrl = ctrl, refs = refs)
        feedFrame(tracker, id0 = 1L, x0 = Float.NaN, y0 = 100f, id1 = 2L, x1 = 300f, y1 = Float.POSITIVE_INFINITY, nowMs = 3_016L, ctrl = ctrl, refs = refs)
        assertEquals(0f, tracker.maxCentroidTravelDp, 0.0001f)
        assertEquals(0f, tracker.maxSpanDeltaDp, 0.0001f)
        assertTrue(tracker.isEligibleForTwoFingerTap())
    }

    /** 统一调用 [TwoFingerGestureTracker.onFrameWithIds]，减少测试样板并固定视口与密度条件。 */
    private fun feedFrame(
        tracker: TwoFingerGestureTracker,
        id0: Long,
        x0: Float,
        y0: Float,
        id1: Long,
        x1: Float,
        y1: Float,
        nowMs: Long,
        ctrl: RemoteSessionController,
        refs: TouchGestureRuntimeRefs,
        onTransform: (ViewportTransform) -> Unit = {},
    ) {
        tracker.onFrameWithIds(
            id0 = id0,
            x0 = x0,
            y0 = y0,
            id1 = id1,
            x1 = x1,
            y1 = y1,
            nowMs = nowMs,
            mode = SessionInteractionMode.POINTER,
            geo = geo,
            density = density,
            allowRemote = true,
            dispId = 0,
            ctrl = ctrl,
            refs = refs,
            onCursorMoved = { _, _ -> },
            onTransformChanged = onTransform,
        )
    }
}
