// @author kongweiguang
package com.nndesk.mobile.bridge

import com.nndesk.mobile.bridge.RustCoreMappers.readableError
import com.nndesk.mobile.bridge.RustCoreMappers.toUiAccount
import com.nndesk.mobile.core.MobileCoreRuntime
import com.nndesk.mobile.core.MobileException
import com.nndesk.mobile.core.MobileLogoutResult
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * 自建 `nndesk-server` 账号探测、登录、注册、同步与吊销协调器，
 * 从 `RustMobileCoreBackend` 拆分以保持单文件清晰精简。
 */
internal class RustAccountCoordinator(
    private val runtime: MobileCoreRuntime,
    private val scope: CoroutineScope,
    private val state: MutableStateFlow<ConsoleUiState>,
    private val reloadSnapshot: (autoSelectFirstOnline: Boolean) -> Unit,
    private val emitBanner: (message: String, isError: Boolean) -> Unit,
    /** 内核成功切换账号会话后、发布 UI 快照前调用，用于使进行中的旧快照失效。 */
    private val onAccountSessionChanged: () -> Unit = {},
    /** 登录切换或退出后立即重读「更多」只读列表，避免旧账号主控端残留。 */
    private val refreshMoreDevices: () -> Unit = {},
    /** 可等待的完整快照刷新；仅主动登出/401 补载显式抑制错误横幅，普通刷新保留可读错误。 */
    private val reloadSnapshotAwaitable: suspend (isUserInitiated: Boolean, suppressErrorBanner: Boolean) -> Boolean = {
            isUserInitiated, _ ->
        reloadSnapshot(isUserInitiated)
        true
    },
) {

    private val sessionExpiryHandler = AccountSessionExpiryHandler(
        state = state,
        readAccountSnapshot = {
            runtime.accountSnapshot().toUiAccount(state.value.account)
        },
        onSessionInvalidated = onAccountSessionChanged,
        reloadLocalDevices = { reloadSnapshotAwaitable(false, true) },
    )

    /** 探测、登录、注册共用同一代次；任一新操作都使之前的异步结果失效。 */
    private val accountOpGeneration = AtomicLong(0L)
    /** 主动登出单飞标记；重复点击不得递增代次并吞掉首次远端撤销结果。 */
    private val logoutInFlight = AtomicBoolean(false)
    @Volatile
    private var serverDraftUrl: String = ""

    /** 草稿 URL 一变化就使旧探测/认证失效，并原子清除旧 URL 的策略与错误。 */
    fun onServerUrlDraftChanged(serverUrl: String) {
        val clean = normalizeServerUrl(serverUrl)
        if (clean == serverDraftUrl) return
        serverDraftUrl = clean
        val generation = accountOpGeneration.incrementAndGet()
        state.update {
            it.copy(
                account = it.account.copy(
                    serverUrl = clean,
                    probing = false,
                    probeLatencyMs = null,
                    probeRelayReady = null,
                    probeMessage = null,
                    authenticating = false,
                    errorMessage = null,
                    registration = RegistrationPolicyStateUi(
                        normalizedUrl = clean,
                        generation = generation,
                    ),
                ),
            )
        }
    }

    /** 异步探测自建服务器延迟与中继服务就绪状态。 */
    fun probeServer(serverUrl: String) {
        val clean = normalizeServerUrl(serverUrl)
        val generation = accountOpGeneration.incrementAndGet()
        serverDraftUrl = clean
        if (clean.isEmpty()) {
            state.update {
                it.copy(
                    account = it.account.copy(
                        probing = false,
                        authenticating = false,
                        probeMessage = "请输入服务器地址",
                        probeLatencyMs = null,
                        errorMessage = null,
                        registration = RegistrationPolicyStateUi(generation = generation),
                    ),
                )
            }
            return
        }
        state.update {
            it.copy(
                account = it.account.copy(
                    serverUrl = clean,
                    probing = true,
                    authenticating = false,
                    probeMessage = null,
                    errorMessage = null,
                    registration = RegistrationPolicyStateUi(
                        normalizedUrl = clean,
                        generation = generation,
                    ),
                ),
            )
        }
        scope.launch {
            val result = runCatching { runtime.probeServer(clean) }
            state.update { current ->
                val account = current.account
                val superseded = !account.canApplyRegistrationProbe(
                    clean,
                    generation,
                    accountOpGeneration.get(),
                )
                if (superseded) {
                    current
                } else {
                    result.fold(
                        onSuccess = { probe ->
                            current.copy(
                                account = account.copy(
                                    probing = false,
                                    probeLatencyMs = probe.latencyMs,
                                    probeRelayReady = probe.relayUrl != null,
                                    probeMessage = "连通正常 · ${probe.latencyMs} ms（${probe.relayStatus}）",
                                    errorMessage = null,
                                    registration = RegistrationPolicyStateUi(
                                        normalizedUrl = clean,
                                        mode = RegistrationModeUi.from(probe.registrationMode),
                                        generation = generation,
                                    ),
                                ),
                            )
                        },
                        onFailure = { err ->
                            current.copy(
                                account = account.copy(
                                    probing = false,
                                    probeLatencyMs = null,
                                    probeMessage = "探测失败：${readableError(err)}",
                                    registration = RegistrationPolicyStateUi(
                                        normalizedUrl = clean,
                                        generation = generation,
                                    ),
                                ),
                            )
                        },
                    )
                }
            }
        }
    }

    /** 登录自建服务器并同步受控主机列表。 */
    fun loginAccount(serverUrl: String, username: String, password: String) {
        val cleanUrl = normalizeServerUrl(serverUrl)
        serverDraftUrl = cleanUrl
        val generation = accountOpGeneration.incrementAndGet()
        state.update { current ->
            val previous = current.account.registration
            val base = if (previous.matches(cleanUrl)) {
                previous
            } else {
                RegistrationPolicyStateUi(normalizedUrl = cleanUrl)
            }
            current.copy(
                account = current.account.copy(
                    serverUrl = cleanUrl,
                    probing = false,
                    authenticating = true,
                    errorMessage = null,
                    registration = base.copy(errorCode = null, generation = generation),
                ),
            )
        }
        scope.launch {
            val result = runCatching { runtime.loginAccount(cleanUrl, username.trim(), password) }
            result.onSuccess { onAccountSessionChanged() }
            var applied = false
            state.update { current ->
                if (accountOpGeneration.get() != generation ||
                    normalizeServerUrl(current.account.serverUrl) != cleanUrl
                ) {
                    current
                } else {
                    applied = true
                    result.fold(
                        onSuccess = { snap ->
                            val mapped = snap.toUiAccount(current.account)
                            current.copy(
                                account = mapped.copy(
                                    registration = mapped.registration.copy(
                                        normalizedUrl = cleanUrl,
                                        errorCode = null,
                                        generation = generation,
                                    ),
                                ),
                            )
                        },
                        onFailure = { err ->
                            current.copy(
                                account = current.account.copy(
                                    authenticating = false,
                                    errorMessage = readableError(err),
                                ),
                            )
                        },
                    )
                }
            }
            if (applied) {
                result.onSuccess {
                    refreshMoreDevices()
                    reloadSnapshotAwaitable(true, false)
                    emitBanner("登录成功，已同步 ${it.syncedHostCount} 台受控电脑", false)
                }
            }
        }
    }

    /** 注册自建服务器账号并自动完成登录与同步。 */
    fun registerAccount(
        serverUrl: String,
        username: String,
        password: String,
        inviteCode: String?,
    ) {
        val cleanUrl = normalizeServerUrl(serverUrl)
        serverDraftUrl = cleanUrl
        val generation = accountOpGeneration.incrementAndGet()
        val policy = state.value.account.registrationModeFor(cleanUrl)
        if (policy == RegistrationModeUi.CLOSED) {
            state.update {
                it.copy(
                    account = it.account.copy(
                        serverUrl = cleanUrl,
                        probing = false,
                        authenticating = false,
                        errorMessage = RegistrationPolicy.recoveryMessage(
                            RegistrationPolicy.REGISTRATION_CLOSED,
                            "服务端健康探测已声明关闭注册",
                        ),
                        registration = RegistrationPolicyStateUi(
                            normalizedUrl = cleanUrl,
                            mode = RegistrationModeUi.CLOSED,
                            errorCode = RegistrationPolicy.REGISTRATION_CLOSED,
                            generation = generation,
                        ),
                    ),
                )
            }
            return
        }
        if (policy == RegistrationModeUi.INVITE && inviteCode.isNullOrBlank()) {
            state.update { current ->
                val previous = current.account.registration
                val base = if (previous.matches(cleanUrl)) {
                    previous
                } else {
                    RegistrationPolicyStateUi(normalizedUrl = cleanUrl)
                }
                current.copy(
                    account = current.account.copy(
                        serverUrl = cleanUrl,
                        probing = false,
                        authenticating = false,
                        errorMessage = "该服务器要求邀请码，请输入后重试",
                        registration = base.copy(errorCode = null, generation = generation),
                    ),
                )
            }
            return
        }
        val requestInvite = policy.sanitizeInviteCode(inviteCode)
        state.update { current ->
            val previous = current.account.registration
            val base = if (previous.matches(cleanUrl)) {
                previous
            } else {
                RegistrationPolicyStateUi(normalizedUrl = cleanUrl)
            }
            current.copy(
                account = current.account.copy(
                    serverUrl = cleanUrl,
                    probing = false,
                    authenticating = true,
                    errorMessage = null,
                    registration = base.copy(errorCode = null, generation = generation),
                ),
            )
        }
        scope.launch {
            val result = runCatching {
                runtime.registerAccount(cleanUrl, username.trim(), password, requestInvite)
            }
            result.onSuccess { onAccountSessionChanged() }
            var applied = false
            state.update { current ->
                if (accountOpGeneration.get() != generation ||
                    normalizeServerUrl(current.account.serverUrl) != cleanUrl
                ) {
                    current
                } else {
                    applied = true
                    result.fold(
                        onSuccess = { snap ->
                            val mapped = snap.toUiAccount(current.account)
                            current.copy(
                                account = mapped.copy(
                                    registration = mapped.registration.copy(
                                        normalizedUrl = cleanUrl,
                                        errorCode = null,
                                        generation = generation,
                                    ),
                                ),
                            )
                        },
                        onFailure = { err ->
                            val errorCode = when (err) {
                                is MobileException.InviteCodeInvalid -> RegistrationPolicy.INVITE_CODE_INVALID
                                is MobileException.RegistrationClosed -> RegistrationPolicy.REGISTRATION_CLOSED
                                else -> null
                            }
                            val detail = readableError(err)
                            val previous = current.account.registration
                            val mode = when (errorCode) {
                                RegistrationPolicy.INVITE_CODE_INVALID -> RegistrationModeUi.INVITE
                                RegistrationPolicy.REGISTRATION_CLOSED -> RegistrationModeUi.CLOSED
                                else -> if (previous.matches(cleanUrl)) previous.mode else RegistrationModeUi.UNKNOWN
                            }
                            current.copy(
                                account = current.account.copy(
                                    authenticating = false,
                                    errorMessage = RegistrationPolicy.recoveryMessage(errorCode, detail),
                                    registration = RegistrationPolicyStateUi(
                                        normalizedUrl = cleanUrl,
                                        mode = mode,
                                        errorCode = errorCode,
                                        generation = generation,
                                    ),
                                ),
                            )
                        },
                    )
                }
            }
            if (applied) {
                result.onSuccess {
                    refreshMoreDevices()
                    reloadSnapshotAwaitable(true, false)
                    emitBanner("注册并登录成功", false)
                }
            }
        }
    }

    /** 手动拉取最新同账号受控电脑列表。 */
    fun syncAccountDevices() {
        state.update { it.copy(account = it.account.copy(syncing = true, errorMessage = null)) }
        val requestAccount = state.value.account
        scope.launch {
            val result = runCatching { runtime.syncAccountDevices() }
            if (result.isSuccess) {
                val refreshed = reloadSnapshotAwaitable(false, false)
                if (refreshed) {
                    emitBanner("服务端同步完成，已刷新最新电脑列表", false)
                } else {
                    val message = "服务端同步完成，但本地列表刷新失败，请稍后重试"
                    state.update {
                        it.copy(
                            account = it.account.copy(
                                syncing = false,
                                errorMessage = message,
                            ),
                        )
                    }
                    emitBanner(message, true)
                }
            } else {
                val err = result.exceptionOrNull()
                if (err != null && isSessionAuthFailure(err)) {
                    val handled = sessionExpiryHandler.handleSyncFailure(err)
                    if (handled) {
                        emitBanner(SESSION_EXPIRED_NOTICE, true)
                    } else {
                        val current = state.value.account
                        val sameOperation = current.loggedIn == requestAccount.loggedIn &&
                            current.serverUrl == requestAccount.serverUrl &&
                            current.username == requestAccount.username &&
                            current.registration.generation == requestAccount.registration.generation
                        // 旧 401 已被新登录取代时不回写旧错误或新账号的 syncing 状态。
                        if (sameOperation) {
                            state.update { it.copy(account = it.account.copy(syncing = false)) }
                            emitBanner(readableError(err), true)
                        }
                    }
                } else {
                    state.update { it.copy(account = it.account.copy(syncing = false)) }
                    emitBanner(readableError(err ?: IllegalStateException("同步失败")), true)
                }
            }
        }
    }

    /** 退出登录，并按本地、远端解绑、令牌注销的真实结果分别提示，绝不假报远端已解绑。 */
    fun logoutAccount() {
        if (!logoutInFlight.compareAndSet(false, true)) return
        val generation = accountOpGeneration.incrementAndGet()
        try {
            scope.launch {
                try {
                    runCatching { runtime.logoutAccount() }
                        .onSuccess { result ->
                            if (accountOpGeneration.get() != generation) return@onSuccess
                            // 持久化清理失败不代表内存会话仍有效；独立读取内核快照，失败时也安全按未确认处理。
                            val latestAccount = runCatching { runtime.accountSnapshot() }.getOrNull()
                            onAccountSessionChanged()
                            if (result.localCleared || latestAccount?.signedIn != true) {
                                state.update { current ->
                                    // 清理前再次核对操作代次，迟到的旧登出不得清掉已经切换的新账号。
                                    if (accountOpGeneration.get() == generation) {
                                        current.clearAccountSessionProjection()
                                    } else {
                                        current
                                    }
                                }
                            }
                            refreshMoreDevices()
                            runCatching { reloadSnapshotAwaitable(true, true) }
                            if (accountOpGeneration.get() != generation) return@onSuccess
                            val (message, isError) = logoutFeedback(result)
                            var applied = false
                            state.update { current ->
                                applied = accountOpGeneration.get() == generation
                                if (!applied) {
                                    current
                                } else {
                                    current.copy(
                                        account = current.account.copy(
                                            errorMessage = if (isError) message else null,
                                        ),
                                    )
                                }
                            }
                            if (applied) emitBanner(message, isError)
                        }
                        .onFailure {
                            if (accountOpGeneration.get() == generation) {
                                emitBanner(readableError(it), true)
                            }
                        }
                } finally {
                    logoutInFlight.set(false)
                }
            }.invokeOnCompletion {
                // 即使协程尚未开始就被取消，完成回调也会释放单飞标记。
                logoutInFlight.set(false)
            }
        } catch (error: Throwable) {
            // launch 本身失败时没有协程完成回调，必须同步回滚，允许后续重试。
            logoutInFlight.set(false)
            throw error
        }
    }

    /** 将三段结构化结果折叠为准确文案；任一远端步骤未确认都使用警告而非成功横幅。 */
    private fun logoutFeedback(result: MobileLogoutResult): Pair<String, Boolean> {
        val warnings = buildList {
            if (!result.localCleared) add("本地凭据或缓存清理尚未确认")
            if (result.remoteUnbindAttempted && !result.remoteUnbindSucceeded) {
                add("远端免密信任撤销尚未确认")
            }
            if (result.tokenLogoutAttempted && !result.tokenLogoutSucceeded) {
                add("远端令牌注销尚未确认")
            }
        }
        if (warnings.isEmpty()) {
            val message = if (result.remoteUnbindAttempted) {
                "已退出登录，本机免密信任已从服务端解绑且令牌已注销"
            } else {
                "已退出登录"
            }
            return message to false
        }
        val details = listOfNotNull(
            result.localError,
            result.remoteUnbindError,
            result.tokenLogoutError,
        ).filter { it.isNotBlank() }.joinToString("；")
        val suffix = if (details.isEmpty()) "" else "（$details）"
        return "本机已退出，${warnings.joinToString("；")}$suffix" to true
    }
}
