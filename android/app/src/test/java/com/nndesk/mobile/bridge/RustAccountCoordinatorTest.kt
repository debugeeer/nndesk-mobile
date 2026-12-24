// @author kongweiguang
package com.nndesk.mobile.bridge

import com.nndesk.mobile.core.MobileAccountSnapshot
import com.nndesk.mobile.core.MobileCoreRuntime
import com.nndesk.mobile.core.MobileException
import com.nndesk.mobile.core.MobileServerProbe
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`

/** 账号探测与认证共享代次的回归测试，晚到的旧探测不得覆盖新登录。 */
class RustAccountCoordinatorTest {
    @Test
    fun `late probe cannot overwrite newer login registration state`() = runBlocking {
        val url = "https://account.example.com"
        val runtime = mock(MobileCoreRuntime::class.java)
        val probeStarted = CountDownLatch(1)
        val releaseProbe = CountDownLatch(1)
        doAnswer {
            probeStarted.countDown()
            releaseProbe.await(2, TimeUnit.SECONDS)
            MobileServerProbe(12, "0.2.0", "invite", "ready", null, null)
        }.`when`(runtime).probeServer(anyString())
        val account = MobileAccountSnapshot(
            true, "kong", url, "已同步", 0, null, null, null,
        )
        doAnswer { account }.`when`(runtime).loginAccount(anyString(), anyString(), anyString())
        `when`(runtime.accountSnapshot()).thenReturn(account)

        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.IO)
        val state = MutableStateFlow(ConsoleUiState())
        val coordinator = RustAccountCoordinator(runtime, scope, state, {}, { _, _ -> })
        try {
            coordinator.onServerUrlDraftChanged(url)
            coordinator.probeServer(url)
            assertTrue(probeStarted.await(2, TimeUnit.SECONDS))

            coordinator.loginAccount(url, "kong", "secret")
            withTimeout(2_000) {
                while (!state.value.account.loggedIn) delay(10)
            }
            val authGeneration = state.value.account.registration.generation
            assertTrue(authGeneration > 0)

            releaseProbe.countDown()
            job.children.toList().joinAll()
            assertEquals(authGeneration, state.value.account.registration.generation)
            assertEquals(RegistrationModeUi.UNKNOWN, state.value.account.registration.mode)
            assertFalse(state.value.account.probing)
            assertTrue(state.value.account.loggedIn)
        } finally {
            releaseProbe.countDown()
            scope.cancel()
        }
    }

    @Test
    fun `new probe invalidates in flight login and clears authenticating state`() = runBlocking {
        val url = "https://race.example.com"
        val runtime = mock(MobileCoreRuntime::class.java)
        val loginStarted = CountDownLatch(1)
        val releaseLogin = CountDownLatch(1)
        val account = MobileAccountSnapshot(
            true, "kong", url, "已同步", 0, null, null, null,
        )
        doAnswer {
            loginStarted.countDown()
            releaseLogin.await(2, TimeUnit.SECONDS)
            account
        }.`when`(runtime).loginAccount(anyString(), anyString(), anyString())
        doAnswer {
            MobileServerProbe(12, "0.2.0", "open", "ready", null, null)
        }.`when`(runtime).probeServer(anyString())

        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.IO)
        val state = MutableStateFlow(ConsoleUiState())
        val coordinator = RustAccountCoordinator(runtime, scope, state, {}, { _, _ -> })
        try {
            coordinator.loginAccount(url, "kong", "secret")
            assertTrue(loginStarted.await(2, TimeUnit.SECONDS))
            assertTrue(state.value.account.authenticating)

            coordinator.probeServer(url)
            withTimeout(2_000) {
                while (state.value.account.registration.mode != RegistrationModeUi.OPEN) delay(10)
            }
            val probeGeneration = state.value.account.registration.generation
            assertFalse(state.value.account.authenticating)

            releaseLogin.countDown()
            job.children.toList().joinAll()
            assertEquals(probeGeneration, state.value.account.registration.generation)
            assertEquals(RegistrationModeUi.OPEN, state.value.account.registration.mode)
            assertFalse(state.value.account.loggedIn)
            assertFalse(state.value.account.authenticating)
        } finally {
            releaseLogin.countDown()
            scope.cancel()
        }
    }

    @Test
    fun `manual sync 401 refreshes snapshot clears stale hosts and sets expiry notice`() = runBlocking {
        val runtime = mock(MobileCoreRuntime::class.java)
        doAnswer { throw MobileException.AuthFailed("令牌已过期") }
            .`when`(runtime).syncAccountDevices()
        val staleHost = DeviceCardUi(
            deviceId = "host-1",
            endpointId = "ep-host-1",
            name = "旧账号主机",
            discoverySource = DiscoverySourceUi.ACCOUNT_SYNC,
        )
        val localInfo = DeviceInfoItemUi(
            endpointId = "local-ep",
            name = "本机",
            kind = DeviceInfoKindUi.LOCAL_CONTROLLER,
            platform = "android",
            online = true,
            lastSeenEpochSecs = 1_733_500_000L,
            relayUrl = null,
            directAddrs = emptyList(),
            isLocal = true,
        )
        val remoteInfo = localInfo.copy(
            endpointId = "ep-remote",
            name = "旧主控端",
            kind = DeviceInfoKindUi.DESKTOP_CONTROLLER,
            platform = "windows",
            isLocal = false,
        )
        val state = MutableStateFlow(
            ConsoleUiState(
                devices = listOf(staleHost),
                moreDevices = listOf(localInfo, remoteInfo),
                account = AccountStateUi(
                    loggedIn = true,
                    serverUrl = "https://sync.example.com",
                    username = "kong",
                    syncedDeviceCount = 1,
                ),
            ),
        )
        var reloadCount = 0
        var lastBanner: Pair<String, Boolean>? = null
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.IO)
        val coordinator = RustAccountCoordinator(
            runtime = runtime,
            scope = scope,
            state = state,
            reloadSnapshot = {},
            emitBanner = { message, isError -> lastBanner = message to isError },
            refreshMoreDevices = {},
            reloadSnapshotAwaitable = {
                reloadCount += 1
                state.update { cur ->
                    cur.copy(
                        devices = emptyList(),
                        moreDevices = listOf(localInfo),
                        account = AccountStateUi(serverUrl = cur.account.serverUrl),
                    )
                }
            },
        )
        try {
            coordinator.syncAccountDevices()
            job.children.toList().joinAll()
            assertEquals(1, reloadCount)
            assertFalse(state.value.account.loggedIn)
            assertTrue(state.value.devices.isEmpty())
            assertEquals(listOf(localInfo), state.value.moreDevices)
            assertEquals("https://sync.example.com", state.value.account.serverUrl)
            assertEquals(SESSION_EXPIRED_NOTICE, state.value.account.errorMessage)
            assertEquals(SESSION_EXPIRED_NOTICE to true, lastBanner)
        } finally {
            scope.cancel()
        }
    }
}
