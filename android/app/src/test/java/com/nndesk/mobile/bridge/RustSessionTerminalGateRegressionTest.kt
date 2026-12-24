// @author kongweiguang
package com.nndesk.mobile.bridge

import com.nndesk.mobile.core.MobileRemoteSessionInterface
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.mock

/** 完整快照终态闸门与句柄槽位的确定性并发回归。 */
class RustSessionTerminalGateRegressionTest {
    @Test
    fun `late streaming snapshot cannot overwrite terminal failure and fresh generation can retry`() = runBlocking {
        val state = MutableStateFlow(RemoteSessionUiState(phase = SessionLifecyclePhase.STREAMING))
        val gate = GenerationStateGate(state)
        val gen = gate.beginNewGeneration { current ->
            current.copy(phase = SessionLifecyclePhase.STREAMING)
        }!!
        val slot = SessionSurfaceSlot(
            attachVideoSurfaceFn = { _, _, _, _ -> 1L },
            detachVideoSurfaceFn = { _, _ -> },
            captureSurfaceReleaseWatermarkFn = { _, _ -> 0L },
            commitSurfacePresentationFn = { _, _, _ -> true },
        )
        val firstSession = mock(MobileRemoteSessionInterface::class.java)
        slot.setSession(firstSession, gen)

        // 旧 STREAMING 快照已经取得，但尚未进入提交闸门。
        val oldSnapshotAcquired = CompletableDeferred<Unit>()
        val releaseOldSnapshot = CompletableDeferred<Unit>()
        val lateCommit = async(start = CoroutineStart.UNDISPATCHED) {
            oldSnapshotAcquired.complete(Unit)
            releaseOldSnapshot.await()
            gate.updateSnapshotIfLive(gen) { current ->
                current.copy(phase = SessionLifecyclePhase.STREAMING, errorMessage = null)
            }
        }
        oldSnapshotAcquired.await()

        // 同代次先进入 FAILED 并完成句柄摘除，然后再释放旧快照。
        assertTrue(
            gate.updateIfLive(gen) { current ->
                current.copy(
                    phase = SessionLifecyclePhase.FAILED,
                    errorMessage = "terminal failure",
                )
            },
        )
        assertNotNull(slot.takeSessionIfSameWithAttachment(firstSession))
        assertNull(slot.session)
        releaseOldSnapshot.complete(Unit)

        assertFalse("terminal snapshot gate must reject the late STREAMING snapshot", lateCommit.await())
        assertEquals(SessionLifecyclePhase.FAILED, state.value.phase)
        assertEquals("terminal failure", state.value.errorMessage)
        assertNull(slot.session)

        // 新代次重置终态约束，允许正常重连和新句柄安装。
        val newGen = gate.beginNewGeneration { current ->
            current.copy(
                phase = SessionLifecyclePhase.CONNECTING_TRANSPORT,
                errorMessage = null,
            )
        }!!
        assertTrue(
            gate.updateSnapshotIfLive(newGen) { current ->
                current.copy(phase = SessionLifecyclePhase.STREAMING)
            },
        )
        val secondSession = mock(MobileRemoteSessionInterface::class.java)
        slot.setSession(secondSession, newGen)
        assertEquals(SessionLifecyclePhase.STREAMING, state.value.phase)
        assertTrue(slot.session === secondSession)
    }
}
