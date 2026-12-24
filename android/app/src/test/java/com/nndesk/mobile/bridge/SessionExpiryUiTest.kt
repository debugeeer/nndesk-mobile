// @author kongweiguang
package com.nndesk.mobile.bridge

import com.nndesk.mobile.core.MobileException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P0-09 账号 401 过期收敛回归测试：
 * 1. 前台/手动同步遇到 AuthFailed 时先刷新账号快照，再清理旧账号主机与远端「更多」条目；
 * 2. 写入统一重新登录提示且保留原服务器地址，普通网络错误不得误触发过期态。
 */
class SessionExpiryUiTest {

    private fun deviceInfo(
        endpointId: String,
        name: String,
        isLocal: Boolean,
    ) = DeviceInfoItemUi(
        endpointId = endpointId,
        name = name,
        kind = if (isLocal) DeviceInfoKindUi.LOCAL_CONTROLLER else DeviceInfoKindUi.DESKTOP_CONTROLLER,
        platform = if (isLocal) "android" else "windows",
        online = true,
        lastSeenEpochSecs = 1_733_500_000L,
        relayUrl = null,
        directAddrs = emptyList(),
        isLocal = isLocal,
    )

    @Test
    fun `periodic sync 401 refreshes account snapshot clears stale hosts and sets expiry notice`() = runBlocking {
        val localDevice = DeviceCardUi(
            deviceId = "local-saved",
            endpointId = "local-ep",
            name = "本地保留设备",
            discoverySource = DiscoverySourceUi.SAVED,
        )
        val staleAccountHost = DeviceCardUi(
            deviceId = "account-host",
            endpointId = "host-ep",
            name = "家里主力台式机",
            discoverySource = DiscoverySourceUi.ACCOUNT_SYNC,
            sameAccountTrusted = true,
        )
        val localInfo = deviceInfo("local-ep", "Pixel 9 Pro", isLocal = true)
        val remoteController = deviceInfo("remote-controller", "家里主力台式机", isLocal = false)
        val serverUrl = "https://account.example.com"
        val state = MutableStateFlow(
            ConsoleUiState(
                localEndpointId = "local-ep",
                localDeviceName = "Pixel 9 Pro",
                devices = listOf(localDevice, staleAccountHost),
                lanPeers = listOf(staleAccountHost),
                moreDevices = listOf(localInfo, remoteController),
                expandedDeviceId = staleAccountHost.deviceId,
                account = AccountStateUi(
                    loggedIn = true,
                    serverUrl = serverUrl,
                    username = "kong",
                    syncedDeviceCount = 1,
                    syncSummary = "已同步 1 台电脑 · 同账号免密已就绪",
                    errorMessage = "旧错误",
                ),
            ),
        )

        var reloadCount = 0
        val handler = AccountSessionExpiryHandler(
            state = state,
            readAccountSnapshot = { AccountStateUi(serverUrl = serverUrl) },
            reloadLocalDevices = { reloadCount += 1 },
        )

        val handled = handler.handleSyncFailure(MobileException.AuthFailed("令牌已失效"))

        assertTrue(handled)
        assertEquals(1, reloadCount)
        val after = state.value
        assertFalse(after.account.loggedIn)
        assertEquals("", after.account.username)
        assertEquals(0, after.account.syncedDeviceCount)
        assertEquals(serverUrl, after.account.serverUrl)
        assertEquals(SESSION_EXPIRED_NOTICE, after.account.errorMessage)
        assertEquals(SESSION_EXPIRED_NOTICE, after.bannerMessage)
        assertTrue(after.bannerIsError)
        assertEquals(listOf(localDevice.deviceId), after.devices.map { it.deviceId })
        assertTrue(after.lanPeers.isEmpty())
        assertEquals(listOf(localInfo), after.moreDevices)
        assertTrue(after.moreDevices.all { it.isLocal })
        assertEquals(null, after.expandedDeviceId)

        // 普通网络错误不触发过期态，也不额外重载快照。
        val stable = state.value
        assertFalse(handler.handleSyncFailure(MobileException.Network("连接超时")))
        assertEquals(1, reloadCount)
        assertEquals(stable, state.value)
    }

    /** 设备库真实抛错时，独立账号确认和 401 清理不得被提前返回跳过。 */
    @Test
    fun `real device load failure after independent signed out read still clears stale account data`() = runBlocking {
        val staleHost = DeviceCardUi(
            deviceId = "host-1",
            endpointId = "ep-host",
            name = "旧账号主机",
            discoverySource = DiscoverySourceUi.ACCOUNT_SYNC,
        )
        val localInfo = deviceInfo("local-ep", "本机", isLocal = true)
        val remoteInfo = deviceInfo("ep-remote", "旧主控端", isLocal = false)
        val state = MutableStateFlow(
            ConsoleUiState(
                devices = listOf(staleHost),
                moreDevices = listOf(localInfo, remoteInfo),
                expandedDeviceId = staleHost.deviceId,
                account = AccountStateUi(loggedIn = true, username = "kong", serverUrl = "https://x"),
            ),
        )
        val handler = AccountSessionExpiryHandler(
            state = state,
            readAccountSnapshot = {
                AccountStateUi(serverUrl = "https://x")
            },
            reloadLocalDevices = {
                // 不预先改写登录态；真实设备加载失败发生在独立账号确认和 UI 清理之后。
                throw IllegalStateException("device database load failed")
            },
        )

        assertTrue(handler.handleSyncFailure(IllegalStateException("wrapped", MobileException.AuthFailed("401"))))

        val after = state.value
        assertTrue(after.devices.isEmpty())
        assertEquals(listOf(localInfo), after.moreDevices)
        assertFalse(after.account.loggedIn)
        assertEquals(SESSION_EXPIRED_NOTICE, after.bannerMessage)
        assertEquals(SESSION_EXPIRED_NOTICE, after.account.errorMessage)
        assertEquals(null, after.expandedDeviceId)
    }

    @Test
    fun `device mutation 401s refresh snapshot clear stale hosts and publish expiry notice`() = runBlocking {
        val mutations = listOf("renameDevice", "toggleFavorite", "configureDeviceWol", "deleteDevice")
        for (mutation in mutations) {
            val localDevice = DeviceCardUi(
                deviceId = "local-saved",
                endpointId = "local-ep",
                name = "本地保留设备",
                discoverySource = DiscoverySourceUi.SAVED,
            )
            val staleAccountHost = DeviceCardUi(
                deviceId = "account-host",
                endpointId = "host-ep",
                name = "家里主力台式机",
                discoverySource = DiscoverySourceUi.ACCOUNT_SYNC,
                sameAccountTrusted = true,
            )
            val localInfo = deviceInfo("local-ep", "Pixel 9 Pro", isLocal = true)
            val remoteController = deviceInfo("remote-controller", "家里主力台式机", isLocal = false)
            val serverUrl = "https://account.example.com"
            val state = MutableStateFlow(
                ConsoleUiState(
                    localEndpointId = "local-ep",
                    localDeviceName = "Pixel 9 Pro",
                    devices = listOf(localDevice, staleAccountHost),
                    lanPeers = listOf(staleAccountHost),
                    moreDevices = listOf(localInfo, remoteController),
                    expandedDeviceId = staleAccountHost.deviceId,
                    account = AccountStateUi(
                        loggedIn = true,
                        serverUrl = serverUrl,
                        username = "kong",
                        syncedDeviceCount = 1,
                        errorMessage = "旧错误",
                    ),
                ),
            )

            var reloadCount = 0
            val handler = AccountSessionExpiryHandler(
                state = state,
                readAccountSnapshot = { AccountStateUi(serverUrl = serverUrl) },
                reloadLocalDevices = { reloadCount += 1 },
            )

            val result = handleDeviceMutationFailure(
                MobileException.AuthFailed("401 on $mutation"),
                handler,
            ) { _, _ -> }

            assertEquals("$mutation must map to failure", true, result is DeviceMutationResultUi.Failure)
            assertEquals(
                "$mutation must expose unified expiry notice",
                SESSION_EXPIRED_NOTICE,
                (result as DeviceMutationResultUi.Failure).message,
            )
            assertEquals("$mutation must refresh account snapshot once", 1, reloadCount)
            val after = state.value
            assertFalse("$mutation must clear logged-in state", after.account.loggedIn)
            assertEquals(serverUrl, after.account.serverUrl)
            assertEquals(SESSION_EXPIRED_NOTICE, after.account.errorMessage)
            assertEquals(SESSION_EXPIRED_NOTICE, after.bannerMessage)
            assertTrue(after.bannerIsError)
            assertEquals(listOf(localDevice.deviceId), after.devices.map { it.deviceId })
            assertTrue(after.lanPeers.isEmpty())
            assertEquals(listOf(localInfo), after.moreDevices)
            assertTrue(after.moreDevices.all { it.isLocal })
            assertEquals(null, after.expandedDeviceId)
        }
    }

    @Test
    fun `stale 401 after reload suspends does not wipe newer signed in account`() = runBlocking {
        val hostB = DeviceCardUi(
            deviceId = "host-b",
            endpointId = "ep-host-b",
            name = "Account B 主机",
            discoverySource = DiscoverySourceUi.ACCOUNT_SYNC,
        )
        val state = MutableStateFlow(
            ConsoleUiState(
                devices = listOf(
                    DeviceCardUi(
                        deviceId = "host-a",
                        endpointId = "ep-host-a",
                        name = "Account A 主机",
                        discoverySource = DiscoverySourceUi.ACCOUNT_SYNC,
                    ),
                ),
                account = AccountStateUi(
                    loggedIn = true,
                    serverUrl = "https://account-a.example.com",
                    username = "account-a",
                ),
            ),
        )
        val reloadStarted = CompletableDeferred<Unit>()
        val allowReloadFinish = CompletableDeferred<Unit>()
        val handler = AccountSessionExpiryHandler(
            state = state,
            readAccountSnapshot = {
                AccountStateUi(serverUrl = "https://account-a.example.com")
            },
            reloadLocalDevices = {
                reloadStarted.complete(Unit)
                allowReloadFinish.await()
            },
        )

        val mutationJob = async(start = CoroutineStart.UNDISPATCHED) {
            handleDeviceMutationFailure(
                MobileException.AuthFailed("Account A 401"),
                handler,
            ) { _, _ -> }
        }
        reloadStarted.await()
        // 旧 401 刷新挂起期间，用户成功登录 Account B。
        state.update {
            it.copy(
                devices = listOf(hostB),
                account = AccountStateUi(
                    loggedIn = true,
                    serverUrl = "https://account-b.example.com",
                    username = "account-b",
                ),
            )
        }
        allowReloadFinish.complete(Unit)

        val result = mutationJob.await()
        assertTrue(result is DeviceMutationResultUi.Failure)
        assertFalse(
            "stale 401 must not return expiry notice",
            (result as DeviceMutationResultUi.Failure).message.contains("登录已过期"),
        )
        val after = state.value
        assertTrue("Account B must remain signed in", after.account.loggedIn)
        assertEquals("https://account-b.example.com", after.account.serverUrl)
        assertEquals("account-b", after.account.username)
        assertEquals(listOf("host-b"), after.devices.map { it.deviceId })
        assertFalse(after.bannerMessage.orEmpty().contains("登录已过期"))
        assertFalse(after.account.errorMessage.orEmpty().contains("登录已过期"))
    }

    @Test
    fun `stale signed out snapshot is discarded after account B login advances epoch`() {
        val hostB = DeviceCardUi(
            deviceId = "host-b",
            endpointId = "ep-host-b",
            name = "Account B 主机",
            discoverySource = DiscoverySourceUi.ACCOUNT_SYNC,
        )
        val state = MutableStateFlow(
            ConsoleUiState(
                devices = listOf(hostB),
                account = AccountStateUi(
                    loggedIn = true,
                    serverUrl = "https://account-b.example.com",
                    username = "account-b",
                ),
            ),
        )

        // Account A 在 epoch 1 读到 signed-out 快照；Account B 登录后 epoch 增至 2。
        state.update { current ->
            current.commitSnapshotIfEpochCurrent(startEpoch = 1L, currentEpoch = 2L) {
                copy(
                    devices = emptyList(),
                    moreDevices = emptyList(),
                    account = AccountStateUi(),
                )
            }
        }

        val after = state.value
        assertTrue("Account B must remain signed in", after.account.loggedIn)
        assertEquals("account-b", after.account.username)
        assertEquals(listOf(hostB), after.devices)

        // 代次未变化的新快照仍可正常提交，避免保护逻辑误丢所有刷新。
        state.update { current ->
            current.commitSnapshotIfEpochCurrent(startEpoch = 2L, currentEpoch = 2L) {
                copy(localDeviceName = "fresh-snapshot")
            }
        }
        assertEquals("fresh-snapshot", state.value.localDeviceName)
        assertEquals(listOf(hostB), state.value.devices)
    }

    /** 即使 epoch 相同，旧请求序号也不得倒序覆盖较新的快照。 */
    @Test
    fun `same epoch older request cannot overwrite newer snapshot`() {
        val hostB = DeviceCardUi(
            deviceId = "host-b",
            endpointId = "ep-host-b",
            name = "Account B 主机",
            discoverySource = DiscoverySourceUi.ACCOUNT_SYNC,
        )
        val state = MutableStateFlow(
            ConsoleUiState(
                devices = listOf(hostB),
                account = AccountStateUi(
                    loggedIn = true,
                    serverUrl = "https://account-b.example.com",
                    username = "account-b",
                ),
            ),
        )

        state.update { current ->
            current.commitSnapshotIfEpochCurrent(
                startEpoch = 2L,
                currentEpoch = 2L,
                startRequest = 1L,
                currentRequest = 2L,
            ) {
                copy(
                    devices = emptyList(),
                    account = AccountStateUi(),
                )
            }
        }
        assertTrue(state.value.account.loggedIn)
        assertEquals(listOf(hostB), state.value.devices)

        state.update { current ->
            current.commitSnapshotIfEpochCurrent(
                startEpoch = 2L,
                currentEpoch = 2L,
                startRequest = 2L,
                currentRequest = 2L,
            ) {
                copy(localDeviceName = "latest-request")
            }
        }
        assertEquals("latest-request", state.value.localDeviceName)
    }

    /** 精确编排“旧快照等待 → 401 清理 → 旧快照返回”，验证双重提交闸门。 */
    @Test
    fun `delayed signed in snapshot cannot return after 401 cleanup`() = runBlocking {
        val state = MutableStateFlow(
            ConsoleUiState(
                account = AccountStateUi(
                    loggedIn = true,
                    serverUrl = "https://account-a.example.com",
                    username = "account-a",
                ),
            ),
        )
        val epoch = AtomicLong(1L)
        val request = AtomicLong(1L)
        val oldSnapshotReady = CompletableDeferred<Unit>()
        val releaseOldSnapshot = CompletableDeferred<Unit>()
        val oldCommit = async(start = CoroutineStart.UNDISPATCHED) {
            oldSnapshotReady.complete(Unit)
            releaseOldSnapshot.await()
            state.update { current ->
                current.commitSnapshotIfEpochCurrent(
                    startEpoch = 1L,
                    currentEpoch = epoch.get(),
                    startRequest = 1L,
                    currentRequest = request.get(),
                ) {
                    copy(
                        account = AccountStateUi(
                            loggedIn = true,
                            serverUrl = "https://account-a.example.com",
                            username = "account-a",
                        ),
                        bannerMessage = null,
                    )
                }
            }
        }
        oldSnapshotReady.await()
        val handler = AccountSessionExpiryHandler(
            state = state,
            readAccountSnapshot = {
                AccountStateUi(serverUrl = "https://account-a.example.com")
            },
            onSessionInvalidated = {
                epoch.incrementAndGet()
                request.incrementAndGet()
            },
            reloadLocalDevices = {
                // 模拟清理后新发起的本地设备补载领取更新的请求序号。
                request.incrementAndGet()
            },
        )

        assertTrue(handler.handleSyncFailure(MobileException.AuthFailed("401")))
        assertFalse(state.value.account.loggedIn)
        releaseOldSnapshot.complete(Unit)
        oldCommit.await()

        assertFalse("late signed-in snapshot must be rejected", state.value.account.loggedIn)
        assertEquals(SESSION_EXPIRED_NOTICE, state.value.account.errorMessage)
        assertEquals(SESSION_EXPIRED_NOTICE, state.value.bannerMessage)
    }

    /** 普通未登录刷新保留数据库错误；只有显式抑制参数才隐藏横幅。 */
    @Test
    fun `ordinary signed out reload error is visible unless suppression is explicit`() {
        val ordinary = ConsoleUiState(account = AccountStateUi(loggedIn = false))
            .applySnapshotReloadFailure("device database load failed", suppressErrorBanner = false)
        assertEquals("device database load failed", ordinary.bannerMessage)
        assertTrue(ordinary.bannerIsError)

        val suppressed = ConsoleUiState(account = AccountStateUi(loggedIn = false))
            .applySnapshotReloadFailure("device database load failed", suppressErrorBanner = true)
        assertEquals(null, suppressed.bannerMessage)
        assertFalse(suppressed.bannerIsError)
    }

    @Test
    fun `auth failure detection follows wrapped cause chain`() {
        assertTrue(isSessionAuthFailure(MobileException.AuthFailed("401")))
        assertTrue(isSessionAuthFailure(IllegalStateException("wrapper", MobileException.AuthFailed("401"))))
        assertFalse(isSessionAuthFailure(MobileException.Network("网络不可达")))
        assertFalse(isSessionAuthFailure(IllegalStateException("普通异常")))
    }
}
