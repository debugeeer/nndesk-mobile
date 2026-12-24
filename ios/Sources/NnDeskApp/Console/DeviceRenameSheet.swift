// @author kongweiguang
#if canImport(SwiftUI) && canImport(UIKit)
import NnDeskIOSCore
import SwiftUI

/// 可复用设备重命名弹层：
/// - 预填当前名称并校验 1–64 个字符；
/// - 提交期间禁用输入与按钮并禁止下滑关闭，避免误丢在途请求；
/// - 失败时保留用户草稿并在可滚动表单内展示明确错误，键盘出现时仍可查看并修改。
@MainActor
public struct DeviceRenameSheet: View {
    @Environment(\.nnDeskColors) private var colors
    @Environment(\.dismiss) private var dismiss

    private let titleText: String
    private let subtitleText: String
    private let initialName: String
    private let confirmTitle: String
    private let onRenamed: (@MainActor (String) -> Void)?
    private let operation: @MainActor (String) async throws -> String

    @State private var form: RenameFormState
    @FocusState private var fieldFocused: Bool

    public init(
        title: String = "重命名电脑",
        subtitle: String,
        initialName: String,
        confirmTitle: String = "保存",
        onRenamed: (@MainActor (String) -> Void)? = nil,
        operation: @escaping @MainActor (String) async throws -> String
    ) {
        self.titleText = title
        self.subtitleText = subtitle
        self.initialName = initialName
        self.confirmTitle = confirmTitle
        self.onRenamed = onRenamed
        self.operation = operation
        self._form = State(initialValue: RenameFormState(initialName: initialName))
    }

    public var body: some View {
        let fieldShape = RoundedRectangle(cornerRadius: 8, style: .continuous)
        let errorShape = RoundedRectangle(cornerRadius: 8, style: .continuous)

        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 14) {
                    Text(subtitleText)
                        .font(.system(size: 13))
                        .foregroundStyle(colors.muted)
                        .fixedSize(horizontal: false, vertical: true)

                    TextField(
                        "输入设备名称（1–64 个字符）",
                        text: Binding(
                            get: { form.draft },
                            set: { next in
                                form.updateDraft(next)
                            }
                        )
                    )
                    .focused($fieldFocused)
                    .disabled(form.isSubmitting)
                    .font(.system(size: 15))
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                    .submitLabel(.done)
                    .onSubmit {
                        triggerSubmit()
                    }
                    .foregroundStyle(colors.foreground)
                    .padding(.horizontal, 12)
                    .frame(minHeight: 48)
                    .background(fieldShape.fill(colors.surfaceSubtle))
                    .overlay(
                        fieldShape.strokeBorder(
                            form.errorMessage == nil ? colors.borderStrong : colors.danger,
                            lineWidth: 1
                        )
                    )

                    HStack {
                        Text("去除首尾空白后需为 1–64 个字符")
                            .font(.system(size: 12))
                            .foregroundStyle(colors.subtle)
                        Spacer()
                        Text("\(form.trimmedName.unicodeScalars.count)/\(DeviceNameValidator.maxLength)")
                            .font(.system(size: 12, weight: .medium))
                            .foregroundStyle(form.trimmedName.unicodeScalars.count > DeviceNameValidator.maxLength ? colors.danger : colors.muted)
                    }

                    if let message = form.errorMessage, !message.isEmpty {
                        HStack(alignment: .top, spacing: 8) {
                            Image(systemName: "exclamationmark.triangle.fill")
                                .font(.system(size: 13, weight: .semibold))
                                .foregroundStyle(colors.danger)
                            Text(message)
                                .font(.system(size: 13, weight: .medium))
                                .foregroundStyle(colors.danger)
                                .fixedSize(horizontal: false, vertical: true)
                        }
                        .padding(10)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .background(errorShape.fill(colors.dangerSoft))
                        .overlay(errorShape.strokeBorder(colors.danger.opacity(0.45), lineWidth: 1))
                        .accessibilityLabel("错误：\(message)")
                    }

                    if form.isSubmitting {
                        HStack(spacing: 8) {
                            ProgressView()
                                .controlSize(.small)
                            Text("正在保存…")
                                .font(.system(size: 13, weight: .medium))
                                .foregroundStyle(colors.muted)
                        }
                    }

                    PrimaryActionButton(
                        title: form.isSubmitting ? "保存中…" : confirmTitle,
                        isLoading: form.isSubmitting,
                        isDisabled: !form.canSubmit
                    ) {
                        triggerSubmit()
                    }

                    Spacer(minLength: 0)
                }
                .padding(18)
                .frame(maxWidth: .infinity, alignment: .leading)
            }
            .scrollDismissesKeyboard(.interactively)
            .background(colors.surface.ignoresSafeArea())
            .navigationTitle(titleText)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("取消") {
                        dismiss()
                    }
                    .disabled(form.isSubmitting)
                }
            }
        }
        .interactiveDismissDisabled(form.isSubmitting)
        .onAppear {
            form.reset(initialName: initialName)
            fieldFocused = true
        }
    }

    private func triggerSubmit() {
        guard !form.isSubmitting else { return }
        Task { @MainActor in
            if let canonical = await form.submit(operation) {
                onRenamed?(canonical)
                dismiss()
            }
        }
    }
}
#endif
