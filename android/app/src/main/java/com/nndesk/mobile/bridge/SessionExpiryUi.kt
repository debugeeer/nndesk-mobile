// @author kongweiguang
package com.nndesk.mobile.bridge

import com.nndesk.mobile.bridge.RustCoreMappers.readableError
import com.nndesk.mobile.core.MobileException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/** 账号令牌过期（HTTP 401）时向用户展示的统一文案。 */
internal const val SESSION_EXPIRED_NOTICE = "登录已过期，请重新登录"

/**
 * 判断异常是否代表账号会话失效。
 *
 * 设计原因：Rust 内核以结构化 `MobileException.AuthFailed` 返回 401，某些调用链可能再包一层
 * `IllegalStateException`/协程异常，因此沿 cause 链查找，避免漏判或误判普通网络抖动。
 */
internal fun isSessionAuthFailure(error: Throwable): Boolean {
    var current: Throwable? = error
    val visited = HashSet<Throwable>()
    while (current != null && visited.add(current)) {
        if (current is MobileException.AuthFailed) return true
        current = current.cause
    }
    return false
}

/**
 * 同步清除旧账号投影：账号主机与远端主控端立即移除，仅保留本机条目和用户本地设备。
 * 本函数不写过期或成功文案，由主动登出、401 各自按真实结果反馈，避免补载失败后残留登录态。
 */
internal fun ConsoleUiState.clearAccountSessionProjection(): ConsoleUiState {
    val remainingDevices = devices.filterNot { it.discoverySource == DiscoverySourceUi.ACCOUNT_SYNC }
    return copy(
        devices = remainingDevices,
        lanPeers = lanPeers.filterNot { it.discoverySource == DiscoverySourceUi.ACCOUNT_SYNC },
        moreDevices = moreDevices.filter { it.isLocal },
        expandedDeviceId = expandedDeviceId?.takeIf { id -> remainingDevices.any { it.deviceId == id } },
        refreshingDevices = false,
        account = account.copy(
            loggedIn = false,
            username = "",
            syncedDeviceCount = 0,
            syncSummary = "",
            lastSyncEpochSecs = null,
            probing = false,
            authenticating = false,
            syncing = false,
            errorMessage = null,
        ),
        bannerMessage = null,
        bannerIsError = false,
        bannerFromInitialization = false,
    )
}

/** 401 在通用登出投影清理后追加过期提示；主动登出可复用清理但使用自己的真实结果文案。 */
internal fun ConsoleUiState.applySessionExpiredNotice(): ConsoleUiState {
    val cleared = clearAccountSessionProjection()
    return cleared.copy(
        account = cleared.account.copy(errorMessage = SESSION_EXPIRED_NOTICE),
        bannerMessage = SESSION_EXPIRED_NOTICE,
        bannerIsError = true,
        bannerFromInitialization = false,
    )
}

/**
 * 仅在账号代次和刷新请求序号都未变化时提交快照；同 epoch 下较旧的请求也不得倒序覆盖。
 * 设计原因：把双重检查和状态拷贝放在同一个 `StateFlow.update` 原子重试块中，避免旧账号或旧请求污染新状态。
 */
internal fun ConsoleUiState.commitSnapshotIfEpochCurrent(
    startEpoch: Long,
    currentEpoch: Long,
    startRequest: Long = 0L,
    currentRequest: Long = 0L,
    commit: ConsoleUiState.() -> ConsoleUiState,
): ConsoleUiState {
    if (startEpoch != currentEpoch || startRequest != currentRequest) return this
    return commit()
}

/** 快照补载失败时的统一收敛：仅显式抑制或已有 401 提示时隐藏横幅，普通未登录刷新仍显示可读错误。 */
internal fun ConsoleUiState.applySnapshotReloadFailure(
    message: String,
    suppressErrorBanner: Boolean,
): ConsoleUiState {
    if (account.errorMessage == SESSION_EXPIRED_NOTICE || suppressErrorBanner) {
        return copy(refreshingDevices = false)
    }
    return copy(
        refreshingDevices = false,
        bannerMessage = message,
        bannerIsError = true,
    )
}

/** 身份快照仅用于判断操作归属，不包含可变的同步或横幅状态。 */
private data class AccountSessionIdentity(
    val loggedIn: Boolean,
    val serverUrl: String,
    val username: String,
    val authenticating: Boolean,
    val registrationGeneration: Long,
)

/** 提取登录身份与认证代次，用于拦截补载期间发生的新登录。 */
private fun AccountStateUi.sessionIdentity() = AccountSessionIdentity(
    loggedIn = loggedIn,
    serverUrl = serverUrl,
    username = username,
    authenticating = authenticating,
    registrationGeneration = registration.generation,
)

/**
 * 统一处理同步遇到 401 的 UI 收敛：独立读取内核账号快照，确认已登出后先失效旧读取并清理，再异步补载本地设备。
 * 设备库失败不影响已经确认的账号失效状态；补载期间出现新登录时返回 false，避免旧 401 继续传播过期结果。
 */
internal class AccountSessionExpiryHandler(
    private val state: MutableStateFlow<ConsoleUiState>,
    private val readAccountSnapshot: () -> AccountStateUi,
    private val onSessionInvalidated: () -> Unit = {},
    private val reloadLocalDevices: suspend () -> Unit = {},
) {
    /** 先确认内核已登出再清理；返回 true 仅表示过期提示仍属于原会话，避免旧 401 污染新登录。 */
    suspend fun handleSyncFailure(error: Throwable): Boolean {
        if (!isSessionAuthFailure(error)) return false
        val expectedIdentity = state.value.account.sessionIdentity()
        val latestAccount = try {
            readAccountSnapshot()
        } catch (_: Throwable) {
            return false
        }
        // 内核仍有有效登录（通常是新账号）时，旧 401 不得清理当前 UI。
        if (latestAccount.loggedIn) return false

        // 先推进 epoch/request，同一时刻即可让所有旧快照提交失效，再清理旧账号投影。
        onSessionInvalidated()
        var applied = false
        state.update { current ->
            applied = false
            if (current.account.sessionIdentity() != expectedIdentity) {
                current
            } else {
                applied = true
                current.applySessionExpiredNotice()
            }
        }
        if (!applied) return false
        val clearedIdentity = state.value.account.sessionIdentity()
        runCatching { reloadLocalDevices() }
        // 补载跨挂起期间若已开始/完成新登录，只保留新状态，不把旧 401 结果继续返回给调用方。
        val remainsCurrent = state.value.account.sessionIdentity() == clearedIdentity
        if (!remainsCurrent) {
            state.update { current ->
                if (!current.account.loggedIn) return@update current
                val clearsBanner = current.bannerMessage == SESSION_EXPIRED_NOTICE
                current.copy(
                    account = if (current.account.errorMessage == SESSION_EXPIRED_NOTICE) {
                        current.account.copy(errorMessage = null)
                    } else {
                        current.account
                    },
                    bannerMessage = if (clearsBanner) null else current.bannerMessage,
                    bannerIsError = if (clearsBanner) false else current.bannerIsError,
                    bannerFromInitialization = if (clearsBanner) {
                        false
                    } else {
                        current.bannerFromInitialization
                    },
                )
            }
        }
        return remainsCurrent
    }
}

/**
 * 统一设备写操作失败出口：401 先独立确认并清理会话，普通业务/网络失败保持原有错误横幅语义。
 */
internal suspend fun handleDeviceMutationFailure(
    error: Throwable,
    handler: AccountSessionExpiryHandler,
    emitBanner: (String, Boolean) -> Unit,
): DeviceMutationResultUi {
    if (isSessionAuthFailure(error)) {
        return if (handler.handleSyncFailure(error)) {
            DeviceMutationResultUi.Failure(SESSION_EXPIRED_NOTICE)
        } else {
            // 已被新登录会话取代：只返回本次操作的失败信息，不展示过期横幅。
            DeviceMutationResultUi.Failure(readableError(error))
        }
    }
    val message = readableError(error)
    emitBanner(message, true)
    return DeviceMutationResultUi.Failure(message)
}
