// @author kongweiguang
package com.nndesk.mobile.ui.console

/**
 * 本机设备名称编辑表单状态。
 *
 * 设计原因：提交失败时必须原样保留用户草稿并展示内联错误，提交成功则用服务端返回的规范名称回填；
 * 将状态转换抽为纯函数便于 JVM 单测直接覆盖成功/失败与权威名称同步边界。
 */
internal data class LocalDeviceNameFormState(
    val draft: String = "",
    val authoritativeName: String = "",
    val submitting: Boolean = false,
    val errorMessage: String? = null,
) {
    val trimmedName: String
        get() = draft.trim()

    val characterCount: Int
        get() = trimmedName.codePointCount(0, trimmedName.length)

    /** 与 iOS/Rust 一致的 1–64 Unicode 码点校验；过长输入不得静默截断。 */
    val validationError: String?
        get() = when {
            trimmedName.isEmpty() -> "设备名称不能为空"
            characterCount > MAX_LENGTH -> "设备名称不能超过 $MAX_LENGTH 个字符"
            else -> null
        }

    val displayError: String?
        get() = errorMessage ?: validationError

    val canSubmit: Boolean
        get() = !submitting && validationError == null

    fun withDraft(value: String): LocalDeviceNameFormState =
        copy(draft = value, errorMessage = null)

    /** 无效草稿直接留在表单内联错误态，有效草稿才进入提交中状态。 */
    fun startSubmit(): LocalDeviceNameFormState {
        val validation = validationError
        return if (validation != null) {
            copy(submitting = false, errorMessage = validation)
        } else {
            copy(submitting = true, errorMessage = null)
        }
    }

    fun completeSuccess(canonicalName: String): LocalDeviceNameFormState =
        copy(
            draft = canonicalName,
            authoritativeName = canonicalName,
            submitting = false,
            errorMessage = null,
        )

    /** 提交失败保留草稿；错误信息留在表单内联展示，不丢失用户输入。 */
    fun completeFailure(message: String): LocalDeviceNameFormState =
        copy(submitting = false, errorMessage = message)

    /**
     * 同步内核权威名称：仅在用户尚未编辑草稿时回填，避免覆盖正在输入的内容。
     */
    fun withAuthoritativeName(name: String): LocalDeviceNameFormState {
        if (submitting || name.isBlank()) return this
        val userEdited = draft.trim().isNotEmpty() && draft != authoritativeName
        return copy(
            authoritativeName = name,
            draft = if (userEdited) draft else name,
        )
    }

    companion object {
        const val MAX_LENGTH = 64
    }
}
