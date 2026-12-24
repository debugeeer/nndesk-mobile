// @author kongweiguang
package com.nndesk.mobile.bridge

import com.nndesk.mobile.core.MobileAccountSnapshot
import com.nndesk.mobile.core.MobileCoreRuntime
import com.nndesk.mobile.core.MobileLogoutResult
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
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`

/** 主动登出的内核快照、持久化失败与操作代次回归。 */
class RustAccountLogoutRegressionTest {
    private fun logoutResult(localCleared: Boolean) = MobileLogoutResult(
        localCleared = localCleared,
        localError = if (localCleared) null else "SQLite busy",
        remoteUnbindAttempted = true,
        remoteUnbindSucceeded = true,
        remoteUnbindError = null,
        tokenLogoutAttempted = true,
        tokenLogoutSucceeded = true,
        tokenLogoutError = null,
    )

    private fun accountSnapshot(signedIn: Boolean, username: String, url: String) = MobileAccountSnapshot(
        signedIn,
        username,
        url,
        if (signedIn) "已同步" else "未登录",
        if (signedIn) 1 else 0,
        null,
        null,
        null,
    )

    @Test
    fun `local clear failure still clears signed out kernel projection and preserves warning`() = runBlocking {
        val runtime = mock(MobileCoreRuntime::class.java)
        doAnswer { logoutResult(localCleared = false) }.`when`(runtime).logoutAccount()
        `when`(runtime.accountSnapshot()).thenReturn(
            accountSnapshot(signedIn = false, username = "", url = "https://account-a.example.com"),
        )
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
        val state = MutableStateFlow(
            ConsoleUiState(
                devices = listOf(localDevice, accountDevice),
                lanPeers = listOf(accountDevice),
                moreDevices = listOf(localInfo, localInfo.copy(endpointId = "remote", isLocal = false)),
                expandedDeviceId = accountDevice.deviceId,
                account = AccountStateUi(
                    loggedIn = true,
                    serverUrl = "https://account-a.example.com",
                    username = "alice",
                    syncedDeviceCount = 1,
                ),
            ),
        )
        var lastBanner: Pair<String, Boolean>? = null
        var reloadFlags: Pair<Boolean, Boolean>? = null
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.IO)
        val coordinator = RustAccountCoordinator(
            runtime = runtime,
            scope = scope,
            state = state,
            reloadSnapshot = {},
            emitBanner = { message, isError -> lastBanner = message to isError },
            reloadSnapshotAwaitable = { isUserInitiated, suppressErrorBanner ->
                reloadFlags = isUserInitiated to suppressErrorBanner
                throw IllegalStateException("device database load failed")
            },
        )
        try {
            coordinator.logoutAccount()
            job.children.toList().joinAll()

            assertFalse(state.value.account.loggedIn)
            assertEquals("", state.value.account.username)
            assertEquals(listOf(localDevice), state.value.devices)
            assertTrue(state.value.lanPeers.isEmpty())
            assertEquals(listOf(localInfo), state.value.moreDevices)
            assertEquals(null, state.value.expandedDeviceId)
            val message = lastBanner?.first.orEmpty()
            assertEquals(true, lastBanner?.second)
            assertTrue(message.contains("本地凭据或缓存清理尚未确认"))
            assertTrue(message.contains("SQLite busy"))
            assertEquals(message, state.value.account.errorMessage)
            assertEquals(true to true, reloadFlags)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `stale logout result cannot clear newer account generation`() = runBlocking {
        val runtime = mock(MobileCoreRuntime::class.java)
        val logoutStarted = CompletableDeferred<Unit>()
        val releaseLogout = CompletableDeferred<Unit>()
        doAnswer {
            logoutStarted.complete(Unit)
            runBlocking { releaseLogout.await() }
            logoutResult(localCleared = true)
        }.`when`(runtime).logoutAccount()
        val urlB = "https://account-b.example.com"
        doAnswer { accountSnapshot(signedIn = true, username = "bob", url = urlB) }
            .`when`(runtime).loginAccount(anyString(), anyString(), anyString())
        val hostB = DeviceCardUi(
            deviceId = "host-b",
            endpointId = "host-b-ep",
            name = "Account B 主机",
            discoverySource = DiscoverySourceUi.ACCOUNT_SYNC,
        )
        val state = MutableStateFlow(
            ConsoleUiState(
                account = AccountStateUi(
                    loggedIn = true,
                    serverUrl = "https://account-a.example.com",
                    username = "alice",
                ),
            ),
        )
        val banners = mutableListOf<Pair<String, Boolean>>()
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.IO)
        val coordinator = RustAccountCoordinator(
            runtime = runtime,
            scope = scope,
            state = state,
            reloadSnapshot = {},
            emitBanner = { message, isError -> banners += message to isError },
            reloadSnapshotAwaitable = { _, _ ->
                state.update { it.copy(devices = listOf(hostB)) }
                true
            },
        )
        try {
            coordinator.logoutAccount()
            logoutStarted.await()
            coordinator.loginAccount(urlB, "bob", "secret")
            withTimeout(2_000) {
                while (state.value.account.username != "bob") delay(10)
            }
            releaseLogout.complete(Unit)
            job.children.toList().joinAll()

            assertTrue(state.value.account.loggedIn)
            assertEquals("bob", state.value.account.username)
            assertEquals(urlB, state.value.account.serverUrl)
            assertEquals(listOf(hostB), state.value.devices)
            assertEquals("登录成功，已同步 1 台受控电脑" to false, banners.last())
            assertTrue(banners.none { it.first.contains("已退出登录") })
        } finally {
            releaseLogout.complete(Unit)
            scope.cancel()
        }
    }

    /** 首次登出尚未返回时重复点击不得递增代次，Rust 只调用一次且保留首次远端失败警告。 */
    @Test
    fun `concurrent logout is single flight and preserves first remote failure`() = runBlocking {
        val runtime = mock(MobileCoreRuntime::class.java)
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val calls = AtomicInteger(0)
        doAnswer {
            calls.incrementAndGet()
            firstStarted.complete(Unit)
            runBlocking { releaseFirst.await() }
            MobileLogoutResult(
                localCleared = true,
                localError = null,
                remoteUnbindAttempted = true,
                remoteUnbindSucceeded = false,
                remoteUnbindError = "DELETE 500",
                tokenLogoutAttempted = true,
                tokenLogoutSucceeded = true,
                tokenLogoutError = null,
            )
        }.`when`(runtime).logoutAccount()
        `when`(runtime.accountSnapshot()).thenReturn(
            accountSnapshot(signedIn = false, username = "", url = "https://account-a.example.com"),
        )
        val state = MutableStateFlow(
            ConsoleUiState(
                account = AccountStateUi(
                    loggedIn = true,
                    serverUrl = "https://account-a.example.com",
                    username = "alice",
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
            reloadSnapshotAwaitable = { _, _ -> true },
        )
        try {
            coordinator.logoutAccount()
            firstStarted.await()
            coordinator.logoutAccount()
            coordinator.logoutAccount()
            assertEquals(1, calls.get())

            releaseFirst.complete(Unit)
            job.children.toList().joinAll()

            assertEquals(1, calls.get())
            assertFalse(state.value.account.loggedIn)
            val message = lastBanner?.first.orEmpty()
            assertEquals(true, lastBanner?.second)
            assertTrue(message.contains("远端免密信任撤销尚未确认"))
            assertTrue(message.contains("DELETE 500"))
        } finally {
            releaseFirst.complete(Unit)
            scope.cancel()
        }
    }

    /** 完成回调只释放一次；旧 owner 的迟到释放不得清空下一个请求的 owner。 */
    @Test
    fun `logout owner release is single and stale owner cannot clear next request`() = runBlocking {
        val runtime = mock(MobileCoreRuntime::class.java)
        val calls = AtomicInteger(0)
        val firstStarted = CompletableDeferred<Unit>()
        val secondStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val releaseSecond = CompletableDeferred<Unit>()
        doAnswer {
            when (calls.incrementAndGet()) {
                1 -> {
                    firstStarted.complete(Unit)
                    runBlocking { releaseFirst.await() }
                }
                2 -> {
                    secondStarted.complete(Unit)
                    runBlocking { releaseSecond.await() }
                }
            }
            logoutResult(localCleared = true)
        }.`when`(runtime).logoutAccount()
        `when`(runtime.accountSnapshot()).thenReturn(
            accountSnapshot(signedIn = false, username = "", url = "https://account-a.example.com"),
        )
        val state = MutableStateFlow(
            ConsoleUiState(
                account = AccountStateUi(
                    loggedIn = true,
                    serverUrl = "https://account-a.example.com",
                    username = "alice",
                ),
            ),
        )
        val banners = mutableListOf<Pair<String, Boolean>>()
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.IO)
        val coordinator = RustAccountCoordinator(
            runtime = runtime,
            scope = scope,
            state = state,
            reloadSnapshot = {},
            emitBanner = { message, isError -> banners += message to isError },
            reloadSnapshotAwaitable = { _, _ -> true },
        )
        val ownerField = RustAccountCoordinator::class.java.getDeclaredField("logoutOwner")
        ownerField.isAccessible = true
        val owner = ownerField.get(coordinator) as AtomicLong
        try {
            coordinator.logoutAccount()
            firstStarted.await()
            val firstOwner = owner.get()
            assertTrue(firstOwner > 0L)
            releaseFirst.complete(Unit)
            job.children.toList().joinAll()
            assertEquals(0L, owner.get())

            coordinator.logoutAccount()
            secondStarted.await()
            val secondOwner = owner.get()
            assertTrue(secondOwner > 0L)
            assertTrue(firstOwner != secondOwner)

            // 模拟首次请求的迟到完成回调，新 owner 必须保持不变。
            assertFalse(owner.compareAndSet(firstOwner, 0L))
            assertEquals(secondOwner, owner.get())
            releaseSecond.complete(Unit)
            job.children.toList().joinAll()

            assertEquals(0L, owner.get())
            assertEquals(2, calls.get())
            assertEquals(2, banners.size)
        } finally {
            releaseFirst.complete(Unit)
            releaseSecond.complete(Unit)
            scope.cancel()
        }
    }
}
