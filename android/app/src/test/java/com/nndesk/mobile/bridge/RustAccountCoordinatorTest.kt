// @author kongweiguang
package com.nndesk.mobile.bridge

import com.nndesk.mobile.core.MobileAccountSnapshot
import com.nndesk.mobile.core.MobileCoreRuntime
import com.nndesk.mobile.core.MobileException
import com.nndesk.mobile.core.MobileLogoutResult
import com.nndesk.mobile.core.MobileServerProbe
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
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
        `when`(runtime.accountSnapshot()).thenReturn(
            MobileAccountSnapshot(
                false,
                "",
                "https://sync.example.com",
                "未登录",
                0,
                null,
                null,
                null,
            ),
        )
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.IO)
        val coordinator = RustAccountCoordinator(
            runtime = runtime,
            scope = scope,
            state = state,
            reloadSnapshot = {},
            emitBanner = { message, isError -> lastBanner = message to isError },
            refreshMoreDevices = {},
            reloadSnapshotAwaitable = { _, _ ->
                reloadCount += 1
                true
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

    /** 服务端同步成功不等于本地列表刷新成功，两种结果必须分别提示。 */
    @Test
    fun `manual sync distinguishes server success from local reload failure`() = runBlocking {
        val runtime = mock(MobileCoreRuntime::class.java)
        doAnswer { emptyList<com.nndesk.mobile.core.MobileDeviceItem>() }
            .`when`(runtime).syncAccountDevices()
        val state = MutableStateFlow(
            ConsoleUiState(
                account = AccountStateUi(
                    loggedIn = true,
                    serverUrl = "https://sync.example.com",
                    username = "kong",
                    syncing = true,
                ),
            ),
        )
        var lastBanner: Pair<String, Boolean>? = null
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.IO)
        val coordinator = RustAccountCoordinator(
            runtime = runtime,
            scope = scope,
            state = state,
            reloadSnapshot = {},
            emitBanner = { message, isError -> lastBanner = message to isError },
            reloadSnapshotAwaitable = { _, _ -> false },
        )
        try {
            coordinator.syncAccountDevices()
            job.children.toList().joinAll()
            val expected = "服务端同步完成，但本地列表刷新失败，请稍后重试"
            assertEquals(expected to true, lastBanner)
            assertEquals(expected, state.value.account.errorMessage)
            assertFalse(state.value.account.syncing)
        } finally {
            scope.cancel()
        }
    }

    /** 远端失败时保留本机退出事实，同时明确显示免密信任与令牌尚未确认。 */
    @Test
    fun `logout warning preserves local exit and unconfirmed remote revocation`() = runBlocking {
        val runtime = mock(MobileCoreRuntime::class.java)
        val result = MobileLogoutResult(
            localCleared = true,
            localError = null,
            remoteUnbindAttempted = true,
            remoteUnbindSucceeded = false,
            remoteUnbindError = "DELETE 500",
            tokenLogoutAttempted = true,
            tokenLogoutSucceeded = false,
            tokenLogoutError = "offline",
        )
        doAnswer { result }.`when`(runtime).logoutAccount()
        val state = MutableStateFlow(
            ConsoleUiState(
                account = AccountStateUi(
                    loggedIn = true,
                    serverUrl = "https://sync.example.com",
                    username = "kong",
                ),
            ),
        )
        var lastBanner: Pair<String, Boolean>? = null
        var invalidated = 0
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.IO)
        val coordinator = RustAccountCoordinator(
            runtime = runtime,
            scope = scope,
            state = state,
            reloadSnapshot = {},
            emitBanner = { message, isError -> lastBanner = message to isError },
            onAccountSessionChanged = { invalidated += 1 },
            reloadSnapshotAwaitable = { _, _ -> true },
        )
        try {
            coordinator.logoutAccount()
            job.children.toList().joinAll()
            val message = lastBanner?.first.orEmpty()
            assertEquals(1, invalidated)
            assertEquals(true, lastBanner?.second)
            assertTrue(message.startsWith("本机已退出，远端免密信任撤销尚未确认"))
            assertTrue(message.contains("远端令牌注销尚未确认"))
            assertTrue(message.contains("DELETE 500"))
            assertEquals(message, state.value.account.errorMessage)
            assertFalse(message.contains("已从服务端解绑"))
        } finally {
            scope.cancel()
        }
    }

    /** 旧 401 在补载期间遇到新登录时，不得回写旧错误或覆盖新登录横幅。 */
    @Test
    fun `stale manual sync 401 does not overwrite newer login banner`() = runBlocking {
        val runtime = mock(MobileCoreRuntime::class.java)
        doAnswer { throw MobileException.AuthFailed("Account A 401") }
            .`when`(runtime).syncAccountDevices()
        `when`(runtime.accountSnapshot()).thenReturn(
            MobileAccountSnapshot(
                false,
                "",
                "https://account-a.example.com",
                "未登录",
                0,
                null,
                null,
                null,
            ),
        )
        val state = MutableStateFlow(
            ConsoleUiState(
                account = AccountStateUi(
                    loggedIn = true,
                    serverUrl = "https://account-a.example.com",
                    username = "account-a",
                ),
            ),
        )
        val reloadStarted = CompletableDeferred<Unit>()
        val releaseReload = CompletableDeferred<Unit>()
        var lastBanner: Pair<String, Boolean>? = null
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.IO)
        val coordinator = RustAccountCoordinator(
            runtime = runtime,
            scope = scope,
            state = state,
            reloadSnapshot = {},
            emitBanner = { message, isError -> lastBanner = message to isError },
            reloadSnapshotAwaitable = { _, _ ->
                reloadStarted.complete(Unit)
                releaseReload.await()
                true
            },
        )
        try {
            coordinator.syncAccountDevices()
            reloadStarted.await()
            state.update { current ->
                current.copy(
                    account = AccountStateUi(
                        loggedIn = true,
                        serverUrl = "https://account-b.example.com",
                        username = "account-b",
                        registration = current.account.registration.copy(
                            generation = current.account.registration.generation + 1,
                        ),
                    ),
                    bannerMessage = "登录成功",
                    bannerIsError = false,
                )
            }
            releaseReload.complete(Unit)
            job.children.toList().joinAll()

            assertEquals("account-b", state.value.account.username)
            assertEquals("登录成功", state.value.bannerMessage)
            assertEquals(null, lastBanner)
        } finally {
            releaseReload.complete(Unit)
            scope.cancel()
        }
    }

    /** 主动登出后设备库抛错，旧账号投影也必须已经同步清空，不能等待补载成功才退出。 */
    @Test
    fun `active logout clears account projection even when device reload throws`() = runBlocking {
        val runtime = mock(MobileCoreRuntime::class.java)
        val result = MobileLogoutResult(
            localCleared = true,
            localError = null,
            remoteUnbindAttempted = true,
            remoteUnbindSucceeded = true,
            remoteUnbindError = null,
            tokenLogoutAttempted = true,
            tokenLogoutSucceeded = true,
            tokenLogoutError = null,
        )
        doAnswer { result }.`when`(runtime).logoutAccount()
        val localDevice = DeviceCardUi(
            deviceId = "local-saved",
            endpointId = "local-ep",
            name = "本地保留设备",
            discoverySource = DiscoverySourceUi.SAVED,
        )
        val accountDevice = DeviceCardUi(
            deviceId = "account-host",
            endpointId = "host-ep",
            name = "旧账号主机",
            discoverySource = DiscoverySourceUi.ACCOUNT_SYNC,
        )
        val localInfo = DeviceInfoItemUi(
            endpointId = "local-ep",
            name = "本机",
            kind = DeviceInfoKindUi.LOCAL_CONTROLLER,
            platform = "android",
            online = true,
            lastSeenEpochSecs = null,
            relayUrl = null,
            directAddrs = emptyList(),
            isLocal = true,
        )
        val remoteInfo = localInfo.copy(
            endpointId = "remote-controller",
            kind = DeviceInfoKindUi.DESKTOP_CONTROLLER,
            isLocal = false,
        )
        val state = MutableStateFlow(
            ConsoleUiState(
                devices = listOf(localDevice, accountDevice),
                lanPeers = listOf(accountDevice),
                moreDevices = listOf(localInfo, remoteInfo),
                expandedDeviceId = accountDevice.deviceId,
                account = AccountStateUi(
                    loggedIn = true,
                    serverUrl = "https://sync.example.com",
                    username = "kong",
                    syncedDeviceCount = 1,
                ),
            ),
        )
        var lastBanner: Pair<String, Boolean>? = null
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.IO)
        val coordinator = RustAccountCoordinator(
            runtime = runtime,
            scope = scope,
            state = state,
            reloadSnapshot = {},
            emitBanner = { message, isError -> lastBanner = message to isError },
            reloadSnapshotAwaitable = { _, _ ->
                throw IllegalStateException("device database load failed")
            },
        )
        try {
            coordinator.logoutAccount()
            job.children.toList().joinAll()

            assertFalse(state.value.account.loggedIn)
            assertEquals("", state.value.account.username)
            assertEquals(0, state.value.account.syncedDeviceCount)
            assertEquals(listOf(localDevice), state.value.devices)
            assertTrue(state.value.lanPeers.isEmpty())
            assertEquals(listOf(localInfo), state.value.moreDevices)
            assertEquals(null, state.value.expandedDeviceId)
            assertEquals(
                "已退出登录，本机免密信任已从服务端解绑且令牌已注销" to false,
                lastBanner,
            )
        } finally {
            scope.cancel()
        }
    }
}
