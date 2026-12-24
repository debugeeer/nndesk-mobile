// @author kongweiguang
package com.nndesk.mobile.bridge

import com.nndesk.mobile.bridge.RustCoreMappers.readableError
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Windows UIPI / 高权限窗口拦截状态的纯函数归约器（对齐 iOS `RemoteSessionStore.onSystemControlAck`）。
 *
 * 设计原因：把「回执 → UI 状态」的判定从带 JNI 依赖的会话适配器中剥离成纯函数，
 * 方便 JVM 单测覆盖被动探测、服务接管成功/失败、主动提权被拒等分支。
 */
internal object SessionElevationPolicy {
    const val ACTION_HOST_SERVICE_TAKEOVER: String = "HostServiceTakeover"
    const val ACTION_INPUT_ELEVATION_REQUIRED: String = "InputElevationRequired"
    const val ACTION_ENABLE_HOST_SERVICE: String = "EnableHostService"
    const val TAKEOVER_RECONNECT_HINT: String = "被控端高权限系统服务已就绪，正在自动切换并重连…"
    const val ELEVATION_TIMEOUT_HINT: String = "被控端 30 秒内未确认高权限控制，请在远端处理 UAC 提示后重试"

    /**
     * 根据被控端 `SystemControlAck` 回执归约新的会话状态；与提权无关的动作返回 `null` 交由调用方走通用分支。
     *
     * 约束：被动探测（detail 不含「系统服务」「观看模式」）仅点亮横幅不弹提示；
     * 主动请求被拒、`EnableHostService` 回执或服务接管失败必须立即解除 `inputElevationPending`，防止按钮卡在等待态 30s。
     */
    fun reduceAck(
        state: RemoteSessionUiState,
        action: String,
        accepted: Boolean,
        detail: String?,
    ): RemoteSessionUiState? {
        val text = detail?.trim()?.takeIf { it.isNotEmpty() }
        return when (action) {
            ACTION_HOST_SERVICE_TAKEOVER -> if (accepted) {
                state.copy(
                    inputElevationRequired = false,
                    inputElevationPending = false,
                    bannerMessage = text ?: TAKEOVER_RECONNECT_HINT,
                )
            } else {
                state.copy(inputElevationPending = false, bannerMessage = text ?: "被控端服务接管失败，请稍后手动重连")
            }
            ACTION_INPUT_ELEVATION_REQUIRED -> when {
                accepted && text != null && text.contains("自动切换至服务托管") ->
                    state.copy(inputElevationRequired = false, inputElevationPending = false, bannerMessage = text)
                accepted -> state.copy(inputElevationRequired = false)
                isPassiveProbe(text) -> state.copy(inputElevationRequired = true)
                else -> state.copy(inputElevationPending = false, bannerMessage = text ?: "未能启用高权限控制")
            }
            ACTION_ENABLE_HOST_SERVICE -> if (accepted) {
                state.copy(
                    inputElevationRequired = false,
                    inputElevationPending = false,
                    bannerMessage = text ?: "被控端已启用系统服务高权限控制",
                )
            } else {
                state.copy(
                    inputElevationPending = false,
                    bannerMessage = text ?: "未能启用高权限控制，请在被控端手动开启后台系统服务",
                )
            }
            else -> null
        }
    }

    /** 被动探测回执判定：缺省 detail 或不含主动请求关键字即视为被动 UIPI 命中。 */
    fun isPassiveProbe(detail: String?): Boolean =
        detail == null || (!detail.contains("系统服务") && !detail.contains("观看模式"))

    /** 会话错误文本是否指向 UIPI / UAC 高权限窗口拦截（用于点亮可操作横幅）。 */
    fun looksLikeUipiBlock(message: String): Boolean {
        val lower = message.lowercase()
        return lower.contains("uipi") || message.contains("高权限窗口") || message.contains("管理员权限窗口")
    }
}

/**
 * 会话内「启用高权限控制」请求协调器：负责防重入、`30s` 超时自动复位与代次守卫。
 *
 * 设计原因：超时定时器必须绑定发起时的 `connectGeneration`，换代（重连/新建连）后旧定时器到期不得
 * 篡改新会话状态；把这部分状态机拆出适配器也让其保持单文件 500 行以内。
 */
internal class SessionElevationCoordinator(
    private val scope: CoroutineScope,
    private val state: MutableStateFlow<RemoteSessionUiState>,
    private val currentGeneration: () -> Long,
    private val timeoutMs: Long = ELEVATION_TIMEOUT_MS,
) {
    private var timeoutJob: Job? = null

    /**
     * 发起提权请求；`send` 为真实 RPC（由调用方绑定当前句柄）。重复点击、无句柄时直接忽略。
     */
    fun request(send: suspend () -> Unit) {
        if (state.value.inputElevationPending) return
        val gen = currentGeneration()
        state.update { it.copy(inputElevationPending = true) }
        timeoutJob?.cancel()
        scope.launch {
            runCatching { send() }
                .onSuccess {
                    if (gen != currentGeneration()) return@onSuccess
                    timeoutJob = scope.launch {
                        delay(timeoutMs)
                        if (gen == currentGeneration()) {
                            state.update {
                                if (it.inputElevationPending) {
                                    it.copy(
                                        inputElevationPending = false,
                                        bannerMessage = SessionElevationPolicy.ELEVATION_TIMEOUT_HINT,
                                    )
                                } else {
                                    it
                                }
                            }
                        }
                    }
                }
                .onFailure { err ->
                    if (gen == currentGeneration()) {
                        state.update {
                            it.copy(inputElevationPending = false, bannerMessage = "未能启用高权限控制：${readableError(err)}")
                        }
                    }
                }
        }
    }

    /** 处理回执；返回 `true` 表示已被提权归约器消费。 */
    fun onAck(action: String, accepted: Boolean, detail: String?): Boolean {
        var handled = false
        state.update { cur ->
            val next = SessionElevationPolicy.reduceAck(cur, action, accepted, detail)
            if (next != null) handled = true
            next ?: cur
        }
        if (handled && !state.value.inputElevationPending) {
            timeoutJob?.cancel()
            timeoutJob = null
        }
        return handled
    }

    /** 外部已通过代次闸门原子归约回执后，若脱离等待态则取消超时定时器，防止误弹超时提示。 */
    fun cancelTimeoutIfIdle() {
        if (!state.value.inputElevationPending) {
            timeoutJob?.cancel()
            timeoutJob = null
        }
    }

    /** 换代或断开时清空横幅与等待态并撤销超时定时器。 */
    fun reset() {
        timeoutJob?.cancel()
        timeoutJob = null
        state.update { it.copy(inputElevationRequired = false, inputElevationPending = false) }
    }

    companion object {
        const val ELEVATION_TIMEOUT_MS: Long = 30_000L
    }
}
