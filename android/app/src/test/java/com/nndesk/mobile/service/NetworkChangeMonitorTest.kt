// @author kongweiguang
package com.nndesk.mobile.service

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [NetworkChangeState] 的纯 JVM 单元测试：
 * 1. 验证 `onAvailable(new)` 后迟到的 `onLost(old)` 不会擦除签名或取消已排队的防抖通知；
 * 2. 验证 `stop()` 立即取消已排队的防抖任务并忽略后续迟到回调；
 * 3. 验证外部 `onDispatch` 内重入调用 `stop()` 不死锁且阻止后续已排队任务执行。
 */
class NetworkChangeMonitorTest {

    private class FakeScheduler {
        val scheduled = CopyOnWriteArrayList<Runnable>()
        val canceled = CopyOnWriteArrayList<Runnable>()

        fun schedule(delayMs: Long, action: Runnable) {
            assertEquals(350L, delayMs)
            scheduled.add(action)
        }

        fun cancel(action: Runnable) {
            canceled.add(action)
            scheduled.remove(action)
        }

        fun runPending() {
            val snapshot = ArrayList(scheduled)
            scheduled.clear()
            snapshot.forEach(Runnable::run)
        }
    }

    @Test
    fun `late onLost for old network after onAvailable for new network still dispatches`() {
        val scheduler = FakeScheduler()
        val dispatches = AtomicInteger(0)
        val state = NetworkChangeState(
            debounceDelayMs = 350L,
            schedule = scheduler::schedule,
            cancel = scheduler::cancel,
            onDispatch = { dispatches.incrementAndGet() },
        )
        state.start()

        // 初始 Wi-Fi 注册不应触发重绑；切至 5G 后排队防抖。
        assertTrue(state.onNetworkChanged(101L, "101|w=true|c=false|e=false|if=wlan0|ip=192.168.1.2"))
        assertTrue(scheduler.scheduled.isEmpty())

        assertTrue(state.onNetworkChanged(202L, "202|w=false|c=true|e=false|if=rmnet0|ip=10.0.0.2"))
        assertEquals(1, scheduler.scheduled.size)

        // 旧网络迟到的 onLost 必须被忽略，不能取消已排队的 5G 通知。
        assertFalse(state.onLost(101L))
        assertEquals(1, scheduler.scheduled.size)
        assertTrue(scheduler.canceled.isEmpty())

        scheduler.runPending()
        assertEquals(1, dispatches.get())
    }

    @Test
    fun `onLost for active network cancels pending debounce and allows subsequent network dispatch`() {
        val scheduler = FakeScheduler()
        val dispatches = AtomicInteger(0)
        val state = NetworkChangeState(
            debounceDelayMs = 350L,
            schedule = scheduler::schedule,
            cancel = scheduler::cancel,
            onDispatch = { dispatches.incrementAndGet() },
        )
        state.start()

        assertTrue(state.onNetworkChanged(101L, "101|w=true|ip=192.168.1.2"))
        assertTrue(state.onNetworkChanged(101L, "101|w=true|ip=192.168.1.3"))
        assertEquals(1, scheduler.scheduled.size)
        val cancelledCandidate = scheduler.scheduled.first()

        assertTrue(state.onLost(101L))
        assertTrue(scheduler.scheduled.isEmpty())
        // 模拟取消前已出队的旧 Runnable 执行，也应被代次守卫拦截。
        cancelledCandidate.run()
        assertEquals(0, dispatches.get())

        assertTrue(state.onNetworkChanged(202L, "202|c=true|ip=10.0.0.9"))
        assertEquals(1, scheduler.scheduled.size)
        scheduler.runPending()
        assertEquals(1, dispatches.get())
    }

    @Test
    fun `stop cancels queued dispatch and blocks stale task even after restart`() {
        val scheduler = FakeScheduler()
        val dispatches = AtomicInteger(0)
        val state = NetworkChangeState(
            debounceDelayMs = 350L,
            schedule = scheduler::schedule,
            cancel = scheduler::cancel,
            onDispatch = { dispatches.incrementAndGet() },
        )
        state.start()
        assertTrue(state.onNetworkChanged(101L, "101|w=true|ip=192.168.1.2"))
        assertTrue(state.onNetworkChanged(202L, "202|c=true|ip=10.0.0.2"))
        val staleTask = scheduler.scheduled.single()

        state.stop()
        assertFalse(state.isRegistered())
        assertTrue(scheduler.scheduled.isEmpty())
        assertFalse(state.onNetworkChanged(303L, "303|c=true|ip=10.0.0.3"))
        assertFalse(state.onLost(202L))

        staleTask.run()
        assertEquals(0, dispatches.get())

        // 重启后旧任务仍不得误触发回调。
        state.start()
        staleTask.run()
        assertEquals(0, dispatches.get())
    }

    @Test
    fun `reentrant stop inside dispatch does not deadlock and prevents newly queued dispatch`() {
        val scheduler = FakeScheduler()
        val dispatches = AtomicInteger(0)
        lateinit var state: NetworkChangeState
        state = NetworkChangeState(
            debounceDelayMs = 350L,
            schedule = scheduler::schedule,
            cancel = scheduler::cancel,
            onDispatch = {
                dispatches.incrementAndGet()
                state.stop()
            },
        )
        state.start()
        assertTrue(state.onNetworkChanged(101L, "101|w=true|ip=192.168.1.2"))
        assertTrue(state.onNetworkChanged(202L, "202|c=true|ip=10.0.0.2"))
        val firstTask = scheduler.scheduled.single()

        scheduler.runPending()
        assertEquals(1, dispatches.get())
        assertFalse(state.isRegistered())
        assertFalse(state.onNetworkChanged(303L, "303|c=true|ip=10.0.0.3"))
        assertTrue(scheduler.scheduled.isEmpty())
        firstTask.run()
        assertEquals(1, dispatches.get())
    }
}
