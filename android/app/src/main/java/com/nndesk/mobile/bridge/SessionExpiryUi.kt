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
 * 在已经刷新内核快照的基础上兜底清理账号残留并写入过期提示：
 * - 账号主机与「更多」远端主控端不可继续展示，仅保留本机只读条目与未受影响的本地设备；
 * - 账号状态回到未登录并展示可恢复的重新登录提示，顶部横幅同步告知。
 */
internal fun ConsoleUiState.applySessionExpiredNotice(): ConsoleUiState {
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
            errorMessage = SESSION_EXPIRED_NOTICE,
        ),
        bannerMessage = SESSION_EXPIRED_NOTICE,
        bannerIsError = true,
        bannerFromInitialization = false,
    )
}

/**
 * 仅在账号会话代次未变化时提交快照；旧读取在登录/退出跨挂起后必须原样丢弃。
 * 设计原因：把代次检查和状态拷贝放在同一个 `StateFlow.update` 原子重试块中，
 * 避免旧账号的 signed-out 快照覆盖新账号的设备与登录态。
 */
internal fun ConsoleUiState.commitSnapshotIfEpochCurrent(
    startEpoch: Long,
    currentEpoch: Long,
    commit: ConsoleUiState.() -> ConsoleUiState,
): ConsoleUiState {
    if (startEpoch != currentEpoch) return this
    return commit()
}

/**
 * 在刷新权威快照后仅当账号仍未登录时写入过期态；
 * 设计原因：401 处理可能跨挂起等待，期间用户可能已登录新账号，不能被旧会话的过期回调覆盖。
 * 返回是否真正应用了过期态。
 */
internal fun MutableStateFlow<ConsoleUiState>.applySessionExpiredNoticeIfSignedOut(): Boolean {
    var applied = false
    update { current ->
        if (current.account.loggedIn) {
            applied = false
            current
        } else {
            applied = true
            current.applySessionExpiredNotice()
        }
    }
    return applied
}

/**
 * 统一处理前台同步遇到 401 的 UI 收敛：先刷新内核账号/设备快照，再按权威登录态决定是否兜底清理。
 * 独立成类便于单测直接验证“刷新快照 → 校验会话归属 → 清旧主机 → 账号态与提示”的调用顺序。
 */
internal class AccountSessionExpiryHandler(
    private val state: MutableStateFlow<ConsoleUiState>,
    private val reloadSnapshot: suspend () -> Unit,
) {
    suspend fun handleSyncFailure(error: Throwable): Boolean {
        if (!isSessionAuthFailure(error)) return false
        runCatching { reloadSnapshot() }
        // 刷新后若已有新账号登录，旧 401 不得清掉新会话与设备列表。
        return state.applySessionExpiredNoticeIfSignedOut()
    }
}

/**
 * 统一设备写操作失败出口：401 先刷新账号快照并清理陈旧主机/更多投影，再返回统一过期提示；
 * 普通业务/网络失败保持原有错误横幅语义，绝不误清账号数据。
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
