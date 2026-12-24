// @author kongweiguang
package com.nndesk.mobile.ui.session

import com.nndesk.mobile.bridge.RemoteSessionController
import com.nndesk.mobile.bridge.SessionInteractionMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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

        // 1. 先锁定滚轮并连续采集两帧高速样本（满足 < 68ms 且换指前存在真实有效速度），再存入 0.2dp 未发射余数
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
        feedFrame(
            tracker,
            id0 = 1L,
            x0 = 100f,
            y0 = 100f + 24f * density,
            id1 = 2L,
            x1 = 300f,
            y1 = 100f + 24f * density,
            nowMs = 532L,
            ctrl = ctrl,
            refs = refs,
            onTransform = { transforms += it },
        )
        assertEquals(TwoFingerIntent.WheelScroll, tracker.intent)
        val emittedBeforeReplace = wheelEvents.size
        assertTrue(emittedBeforeReplace > 0)
        assertNotNull("换指前必须存在有效速度样本，防止空测假阳性", refs.scrollVelocityTracker.computeLaunchVelocity(532L))
        refs.wheelAccumulator.reset()
        assertNull(refs.wheelAccumulator.consumePanDelta(0f, 0.2f * density, density))

        // 2. 指 2 离屏被指 3 替换（距上一帧 0ms < 68ms）且质心与指距大幅跳变 -> 必须重锚清余量与速度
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
            nowMs = 532L,
            ctrl = ctrl,
            refs = refs,
            onTransform = { transforms += it },
        )
        assertEquals(1L, tracker.pointerId0)
        assertEquals(3L, tracker.pointerId1)
        assertEquals(500L, tracker.downTimeMs)
        assertEquals(TwoFingerIntent.Undecided, tracker.intent)
        assertEquals(emittedBeforeReplace, wheelEvents.size)
        assertNull(refs.scrollVelocityTracker.computeLaunchVelocity(532L))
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

    /** 验证双指滚轮锁定瞬间完整回放累计首段位移、后续逐帧连续衔接，且单帧直达 34dp 输出 120 微步。 */
    @Test
    fun `replays accumulated first scroll delta on lock and continues incrementally`() {
        val tracker = TwoFingerGestureTracker()
        val refs = TouchGestureRuntimeRefs()
        val ctrl = mock(RemoteSessionController::class.java)
        val wheelEvents = mutableListOf<Pair<Int, Int>>()
        doAnswer { invocation ->
            wheelEvents += invocation.getArgument<Int>(0) to invocation.getArgument<Int>(1)
            null
        }.`when`(ctrl).sendMouseWheel(anyInt(), anyInt(), anyBoolean())

        // 0 -> 3 -> 7 -> 12dp：锁定前零输出，锁定瞬间补发完整 12dp（约 42 微步）
        feedFrame(tracker, id0 = 1L, x0 = 100f, y0 = 100f, id1 = 2L, x1 = 300f, y1 = 100f, nowMs = 0L, ctrl = ctrl, refs = refs)
        feedFrame(tracker, id0 = 1L, x0 = 100f, y0 = 100f + 3f * density, id1 = 2L, x1 = 300f, y1 = 100f + 3f * density, nowMs = 16L, ctrl = ctrl, refs = refs)
        feedFrame(tracker, id0 = 1L, x0 = 100f, y0 = 100f + 7f * density, id1 = 2L, x1 = 300f, y1 = 100f + 7f * density, nowMs = 32L, ctrl = ctrl, refs = refs)
        assertEquals(TwoFingerIntent.Undecided, tracker.intent)
        assertTrue(wheelEvents.isEmpty())

        feedFrame(tracker, id0 = 1L, x0 = 100f, y0 = 100f + 12f * density, id1 = 2L, x1 = 300f, y1 = 100f + 12f * density, nowMs = 48L, ctrl = ctrl, refs = refs)
        assertEquals(TwoFingerIntent.WheelScroll, tracker.intent)
        assertEquals(1, wheelEvents.size)
        assertTrue("首段 12dp 应约 42 微步，实际=${wheelEvents[0].second}", wheelEvents[0].second in 41..43)

        // 续滑至 17dp：累计总输出应约 60 微步（17 / 34 * 120 = 60）
        feedFrame(tracker, id0 = 1L, x0 = 100f, y0 = 100f + 17f * density, id1 = 2L, x1 = 300f, y1 = 100f + 17f * density, nowMs = 64L, ctrl = ctrl, refs = refs)
        val totalMicro = wheelEvents.sumOf { it.second }
        assertTrue("累计 17dp 应约 60 微步，实际=$totalMicro", totalMicro in 59..61)

        // 单帧直接移动 34dp：输出完整 120 微步
        tracker.reset()
        wheelEvents.clear()
        feedFrame(tracker, id0 = 1L, x0 = 100f, y0 = 100f, id1 = 2L, x1 = 300f, y1 = 100f, nowMs = 100L, ctrl = ctrl, refs = refs)
        feedFrame(tracker, id0 = 1L, x0 = 100f, y0 = 100f + 34f * density, id1 = 2L, x1 = 300f, y1 = 100f + 34f * density, nowMs = 116L, ctrl = ctrl, refs = refs)
        assertEquals(listOf(0 to 120), wheelEvents)
    }

    /** 验证双指捏合回放首段完整比例、锁定后不跨意图切换，以及慢滑速度隔离不触发虚假飞滚。 */
    @Test
    fun `replays initial pinch ratio locks intent monotonically and prevents slow drag fling`() {
        val tracker = TwoFingerGestureTracker()
        val refs = TouchGestureRuntimeRefs()
        val ctrl = mock(RemoteSessionController::class.java)
        val wheelEvents = mutableListOf<Pair<Int, Int>>()
        doAnswer { invocation ->
            wheelEvents += invocation.getArgument<Int>(0) to invocation.getArgument<Int>(1)
            null
        }.`when`(ctrl).sendMouseWheel(anyInt(), anyInt(), anyBoolean())
        val transforms = mutableListOf<ViewportTransform>()

        // 1. 捏合 100 -> 104 -> 108 -> 112dp（40L 时若未清零，速度为 4dp/24ms=166.67dp/s > 140dp/s）
        val center = 500f
        fun feedSpan(spanDp: Float, t: Long, cyOffsetDp: Float = 0f) {
            val half = spanDp * 0.5f * density
            val cy = 500f + cyOffsetDp * density
            feedFrame(tracker, 1L, center - half, cy, 2L, center + half, cy, t, ctrl, refs) { transforms += it }
        }
        feedSpan(100f, 0L, cyOffsetDp = 0f)
        feedSpan(104f, 16L, cyOffsetDp = 4f)
        feedSpan(108f, 32L, cyOffsetDp = 8f)
        assertEquals(TwoFingerIntent.Undecided, tracker.intent)
        assertTrue(transforms.isEmpty())
        assertNotNull("锁定缩放前必须存在真实速度样本，防止空测假阳性", refs.scrollVelocityTracker.computeLaunchVelocity(32L))
        assertNull(refs.wheelAccumulator.consumePanDelta(0f, 0.2f * density, density))
        feedSpan(112f, 40L, cyOffsetDp = 8f)
        assertEquals(TwoFingerIntent.CanvasZoomPan, tracker.intent)
        assertEquals(1.12f, transforms.single().zoom, 0.002f)
        // 锁定缩放后继续平行移动仍保持 CanvasZoomPan，且滚轮余量与速度已清零
        assertNull("40L 下若未清零会达到 166.67dp/s，必须为 null", refs.scrollVelocityTracker.computeLaunchVelocity(40L))
        assertNull(refs.wheelAccumulator.consumePanDelta(0f, 0.2f * density, density))
        feedSpan(112f, 56L, cyOffsetDp = 24f)
        assertEquals(TwoFingerIntent.CanvasZoomPan, tracker.intent)
        assertTrue(wheelEvents.isEmpty())

        // 2. 锁定 WheelScroll 后指距突增 20% 仍保持滚轮绝不切回缩放
        tracker.reset()
        transforms.clear()
        wheelEvents.clear()
        feedSpan(100f, 200L, cyOffsetDp = 0f)
        feedSpan(100f, 216L, cyOffsetDp = 12f)
        assertEquals(TwoFingerIntent.WheelScroll, tracker.intent)
        feedSpan(120f, 232L, cyOffsetDp = 20f)
        assertEquals(TwoFingerIntent.WheelScroll, tracker.intent)
        assertTrue(transforms.isEmpty())
        assertTrue(wheelEvents.isNotEmpty())

        // 3. 慢速 180ms 均匀滑动 12dp（约 66.7dp/s << 140dp/s）：锁定瞬间不把累计 12dp 塞入速度器，不起滑
        tracker.reset()
        wheelEvents.clear()
        for ((t, dp) in listOf(0L to 0f, 45L to 3f, 90L to 6f, 135L to 9f, 180L to 12f)) {
            feedSpan(100f, t, cyOffsetDp = dp)
        }
        assertEquals(TwoFingerIntent.WheelScroll, tracker.intent)
        assertNull("慢滑 180ms 移动 12dp 不得产生高速惯性", refs.scrollVelocityTracker.computeLaunchVelocity(180L))
    }

    /** 验证单指 `SCROLL` 首段回放、慢滑防飞滚、切入平移/拖拽清零、`allowRemote=false` 零发包及 `reset()` 零泄漏。 */
    @Test
    fun `single touch scroll replays initial delta guards velocity and resets on non remote or cancel`() {
        val refs = TouchGestureRuntimeRefs()
        val tracker = SingleTouchScrollTracker()
        val wheels = mutableListOf<Pair<Int, Int>>()

        // 1. 单指 0 -> 3 -> 7 -> 10dp：解锁瞬间补发完整 10dp（约 35 微步）
        tracker.onDown(100f, 100f, refs)
        tracker.onPreScrollMove(100f, 100f + 3f * density, 16L, density, canCollectScroll = true, refs = refs)
        tracker.onPreScrollMove(100f, 100f + 7f * density, 32L, density, canCollectScroll = true, refs = refs)
        tracker.onScrollMove(
            x = 100f,
            y = 100f + 10f * density,
            nowMs = 48L,
            density = density,
            justEntered = true,
            allowRemote = true,
            refs = refs,
        ) { wx, wy -> wheels += wx to wy }
        assertEquals(1, wheels.size)
        assertTrue("单指首段 10dp 应约 35 微步，实际=${wheels[0].second}", wheels[0].second in 34..36)

        // 2. 单指慢滑 180ms 移动 12dp 不得起滑
        tracker.onDown(100f, 100f, refs)
        tracker.onPreScrollMove(100f, 100f + 3f * density, 45L, density, canCollectScroll = true, refs = refs)
        tracker.onPreScrollMove(100f, 100f + 6f * density, 90L, density, canCollectScroll = true, refs = refs)
        tracker.onScrollMove(100f, 100f + 9f * density, 135L, density, justEntered = true, allowRemote = true, refs = refs) { _, _ -> }
        tracker.onScrollMove(100f, 100f + 12f * density, 180L, density, justEntered = false, allowRemote = true, refs = refs) { _, _ -> }
        assertNull(refs.scrollVelocityTracker.computeLaunchVelocity(180L))

        // 3. 切入键盘遮挡平移/长按拖拽（canCollectScroll=false / resetBuffers）时清零速度与亚微步余量
        refs.wheelAccumulator.consumePanDelta(0f, 0.2f * density, density)
        tracker.onPreScrollMove(100f, 100f + 14f * density, 196L, density, canCollectScroll = false, refs = refs)
        assertNull(refs.scrollVelocityTracker.computeLaunchVelocity(196L))
        assertNull(refs.wheelAccumulator.consumePanDelta(0f, 0.2f * density, density))

        // 4. allowRemote=false：双指与单指均零远端滚轮发送、零速度累积，且 reset 后无旧状态泄漏
        val twoFinger = TwoFingerGestureTracker()
        val ctrl = mock(RemoteSessionController::class.java)
        val blockedWheels = mutableListOf<Pair<Int, Int>>()
        doAnswer { invocation ->
            blockedWheels += invocation.getArgument<Int>(0) to invocation.getArgument<Int>(1)
            null
        }.`when`(ctrl).sendMouseWheel(anyInt(), anyInt(), anyBoolean())
        feedFrame(twoFinger, 1L, 100f, 100f, 2L, 300f, 100f, 300L, ctrl, refs, allowRemote = false)
        feedFrame(twoFinger, 1L, 100f, 100f + 5f * density, 2L, 300f, 100f + 5f * density, 316L, ctrl, refs, allowRemote = false)
        feedFrame(twoFinger, 1L, 100f, 100f + 25f * density, 2L, 300f, 100f + 25f * density, 332L, ctrl, refs, allowRemote = false)
        assertTrue(blockedWheels.isEmpty())
        assertNull(refs.scrollVelocityTracker.computeLaunchVelocity(332L))

        wheels.clear()
        tracker.onDown(100f, 100f, refs)
        tracker.onScrollMove(100f, 100f + 25f * density, 400L, density, justEntered = true, allowRemote = false, refs = refs) { wx, wy ->
            wheels += wx to wy
        }
        assertTrue(wheels.isEmpty())
        assertNull(refs.scrollVelocityTracker.computeLaunchVelocity(400L))

        twoFinger.reset()
        assertFalse(twoFinger.active)
        assertEquals(TwoFingerIntent.Undecided, twoFinger.intent)
        assertNull(refs.wheelAccumulator.consumePanDelta(0f, 0.2f * density, density))
    }

    /** 验证 `allowRemote: false -> true` 恢复瞬间不补发禁用期间累积位移，且不误触右键。 */
    @Test
    fun `does not replay movement accumulated while remote input is suppressed`() {
        val refs = TouchGestureRuntimeRefs()
        val single = SingleTouchScrollTracker()
        val wheels = mutableListOf<Pair<Int, Int>>()

        // 1. 单指判定期：按下(false) -> 移 100dp(false) -> 恢复(true) -> 再移 1dp(true) 仅输出约 3 微步（而非 356 微步）
        single.onDown(100f, 100f, refs, allowRemote = false)
        single.onPreScrollMove(100f, 100f + 100f * density, 16L, density, canCollectScroll = false, refs = refs)
        single.onScrollMove(100f, 100f + 100f * density, 32L, density, justEntered = true, allowRemote = true, refs = refs) { wx, wy ->
            wheels += wx to wy
        }
        assertTrue("恢复首帧应只重锚不补发", wheels.isEmpty())
        single.onScrollMove(100f, 100f + 101f * density, 48L, density, justEntered = false, allowRemote = true, refs = refs) { wx, wy ->
            wheels += wx to wy
        }
        val singleTotal = wheels.sumOf { it.second }
        assertTrue("恢复后移 1dp 应输出约 3..4 微步，实际=$singleTotal", singleTotal in 3..4)

        // 2. 单指已滚动期：禁用移 100dp -> 恢复重锚 -> 再移 1dp 同样只输出约 3..4 微步
        wheels.clear()
        single.onScrollMove(100f, 100f + 201f * density, 64L, density, justEntered = false, allowRemote = false, refs = refs) { wx, wy ->
            wheels += wx to wy
        }
        single.onScrollMove(100f, 100f + 201f * density, 80L, density, justEntered = false, allowRemote = true, refs = refs) { wx, wy ->
            wheels += wx to wy
        }
        assertTrue(wheels.isEmpty())
        single.onScrollMove(100f, 100f + 202f * density, 96L, density, justEntered = false, allowRemote = true, refs = refs) { wx, wy ->
            wheels += wx to wy
        }
        assertTrue(wheels.sumOf { it.second } in 3..4)

        // 3. 双指 Undecided 禁用期移 100dp -> 恢复重锚 -> 再移 1dp 保持 Undecided 且拒绝右键 -> 移至 12dp 仅补发约 42 微步
        val twoFinger = TwoFingerGestureTracker()
        val ctrl = mock(RemoteSessionController::class.java)
        val twoFingerWheels = mutableListOf<Pair<Int, Int>>()
        doAnswer { invocation ->
            twoFingerWheels += invocation.getArgument<Int>(0) to invocation.getArgument<Int>(1)
            null
        }.`when`(ctrl).sendMouseWheel(anyInt(), anyInt(), anyBoolean())

        feedFrame(twoFinger, 1L, 100f, 100f, 2L, 300f, 100f, 100L, ctrl, refs, allowRemote = true)
        feedFrame(twoFinger, 1L, 100f, 100f + 100f * density, 2L, 300f, 100f + 100f * density, 116L, ctrl, refs, allowRemote = false)
        assertTrue(twoFingerWheels.isEmpty())
        feedFrame(twoFinger, 1L, 100f, 100f + 100f * density, 2L, 300f, 100f + 100f * density, 132L, ctrl, refs, allowRemote = true)
        assertTrue(twoFingerWheels.isEmpty())
        assertEquals(TwoFingerIntent.Undecided, twoFinger.intent)
        assertFalse(twoFinger.isEligibleForTwoFingerTap())
        feedFrame(twoFinger, 1L, 100f, 100f + 101f * density, 2L, 300f, 100f + 101f * density, 148L, ctrl, refs, allowRemote = true)
        assertEquals(TwoFingerIntent.Undecided, twoFinger.intent)
        assertTrue(twoFingerWheels.isEmpty())
        feedFrame(twoFinger, 1L, 100f, 100f + 112f * density, 2L, 300f, 100f + 112f * density, 164L, ctrl, refs, allowRemote = true)
        assertEquals(TwoFingerIntent.WheelScroll, twoFinger.intent)
        val totalAfterRecover = twoFingerWheels.sumOf { it.second }
        assertTrue("双指恢复后移 12dp 应仅输出约 42 微步，实际=$totalAfterRecover", totalAfterRecover in 41..43)
    }

    /** 验证单指与双指 125dp/s 匀速滑动均低于 140dp/s 不起滑，而 16ms/10dp 快速甩动正常起滑。 */
    @Test
    fun `velocity tracker rejects 125dp_s steady drag and launches fast flicks`() {
        val refs = TouchGestureRuntimeRefs()
        val single = SingleTouchScrollTracker()

        // 1. 单指 125dp/s（0/16/32/48/64/80ms，每步 2dp，release=84ms）：真实区间 8dp / 68ms = 117.65dp/s < 140dp/s
        single.onDown(100f, 100f, refs)
        for ((t, dp) in listOf(16L to 2f, 32L to 4f, 48L to 6f, 64L to 8f)) {
            single.onPreScrollMove(100f, 100f + dp * density, t, density, canCollectScroll = true, refs = refs)
        }
        single.onScrollMove(100f, 100f + 10f * density, 80L, density, justEntered = true, allowRemote = true, refs = refs) { _, _ -> }
        assertNull("单指 125dp/s 不得起滑", refs.scrollVelocityTracker.computeLaunchVelocity(84L))

        // 2. 双指 125dp/s（0/16/32/48/64/80/96ms，每步 2dp，release=100ms）：真实区间 10dp / 84ms = 119.05dp/s < 140dp/s
        val twoFinger = TwoFingerGestureTracker()
        val ctrl = mock(RemoteSessionController::class.java)
        for ((t, dp) in listOf(0L to 0f, 16L to 2f, 32L to 4f, 48L to 6f, 64L to 8f, 80L to 10f, 96L to 12f)) {
            feedFrame(twoFinger, 1L, 100f, 100f + dp * density, 2L, 300f, 100f + dp * density, t, ctrl, refs)
        }
        assertEquals(TwoFingerIntent.WheelScroll, twoFinger.intent)
        assertNull("双指 125dp/s 不得起滑", refs.scrollVelocityTracker.computeLaunchVelocity(100L))

        // 3. 快速甩动 16ms/10dp（625dp/s）：20dp / 36ms = 555.56dp/s 正常起滑
        twoFinger.reset()
        for ((t, dp) in listOf(0L to 0f, 16L to 10f, 32L to 20f, 48L to 30f)) {
            feedFrame(twoFinger, 1L, 100f, 100f + dp * density, 2L, 300f, 100f + dp * density, t, ctrl, refs)
        }
        val fastVel = refs.scrollVelocityTracker.computeLaunchVelocity(52L)
        assertNotNull("快速甩动 16ms/10dp 应正常起滑", fastVel)
        assertTrue("实际速度=${fastVel!!.vyDpPerSec}", fastVel.vyDpPerSec > 500.0)
    }

    /** 验证 `SCROLL` 模式下键盘遮挡不阻断判定期锚点与首段滚轮回放，且恢复首帧 `hasValidAnchor()` 为 `false`。 */
    @Test
    fun `scroll pre move collection ignores keyboard occlusion and preserves first segment replay`() {
        assertTrue(
            shouldCollectSingleTouchScrollPreMove(
                mode = SessionInteractionMode.SCROLL,
                allowRemote = true,
                longPressDragArmed = false,
            ),
        )
        assertFalse(
            shouldCollectSingleTouchScrollPreMove(
                mode = SessionInteractionMode.SCROLL,
                allowRemote = true,
                longPressDragArmed = true,
            ),
        )
        assertFalse(
            shouldCollectSingleTouchScrollPreMove(
                mode = SessionInteractionMode.SCROLL,
                allowRemote = false,
                longPressDragArmed = false,
            ),
        )
        assertFalse(
            shouldCollectSingleTouchScrollPreMove(
                mode = SessionInteractionMode.TOUCH,
                allowRemote = true,
                longPressDragArmed = false,
            ),
        )

        val refs = TouchGestureRuntimeRefs()
        val tracker = SingleTouchScrollTracker()
        val wheels = mutableListOf<Pair<Int, Int>>()
        val canCollect = shouldCollectSingleTouchScrollPreMove(
            mode = SessionInteractionMode.SCROLL,
            allowRemote = true,
            longPressDragArmed = false,
        )
        tracker.onDown(100f, 100f, refs, allowRemote = true)
        assertTrue(tracker.hasValidAnchor())
        tracker.onPreScrollMove(100f, 100f + 3f * density, 16L, density, canCollect, refs)
        tracker.onPreScrollMove(100f, 100f + 7f * density, 32L, density, canCollect, refs)
        assertTrue(tracker.hasValidAnchor())
        tracker.onScrollMove(100f, 100f + 10f * density, 48L, density, justEntered = true, allowRemote = true, refs = refs) { wx, wy ->
            wheels += wx to wy
        }
        assertEquals(1, wheels.size)
        assertTrue("键盘遮挡下 SCROLL 首段 10dp 应约 35 微步，实际=${wheels[0].second}", wheels[0].second in 34..36)

        // 禁用期失效后 hasValidAnchor() 为 false，供上层跳过恢复首帧无语义定位移动
        tracker.onPreScrollMove(100f, 100f + 110f * density, 64L, density, canCollectScroll = false, refs = refs)
        assertFalse(tracker.hasValidAnchor())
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
        allowRemote: Boolean = true,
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
            allowRemote = allowRemote,
            dispId = 0,
            ctrl = ctrl,
            refs = refs,
            onCursorMoved = { _, _ -> },
            onTransformChanged = onTransform,
        )
    }
}
