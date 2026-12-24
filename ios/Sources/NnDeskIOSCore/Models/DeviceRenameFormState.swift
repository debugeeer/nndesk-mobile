// @author kongweiguang

import Foundation
import Observation

/// 设备名称校验错误（重命名弹层与设置页共用）。
public enum DeviceNameValidationError: Error, LocalizedError, Equatable, Sendable {
    case empty
    case tooLong(max: Int)

    public var errorDescription: String? {
        switch self {
        case .empty:
            "设备名称不能为空"
        case .tooLong(let max):
            "设备名称不能超过 \(max) 个字符"
        }
    }
}

/// 统一设备名称清洗规则：去除首尾空白后必须为 1–64 个字符。
public enum DeviceNameValidator {
    public static let maxLength = 64

    /// 返回规范化后的设备名称；校验失败时抛出可本地化的明确原因。
    public static func normalize(_ raw: String) throws -> String {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else {
            throw DeviceNameValidationError.empty
        }
        guard trimmed.unicodeScalars.count <= maxLength else {
            throw DeviceNameValidationError.tooLong(max: maxLength)
        }
        return trimmed
    }
}

/// 可复用重命名表单状态机（Foundation-only，供 SwiftUI 弹层与 WSL 单测共享）。
///
/// 约束：
/// - 校验与提交均在主线程状态容器内完成，提交期间用 `isSubmitting` 阻断重复提交与误关闭；
/// - 失败只更新 `errorMessage`，绝不覆盖用户草稿；成功后以服务端权威规范化名称回填。
@Observable
@MainActor
public final class RenameFormState {
    public var draft: String
    public internal(set) var errorMessage: String?
    public internal(set) var isSubmitting: Bool = false

    public init(initialName: String = "") {
        self.draft = initialName
    }

    /// 去除首尾空白后的当前输入。
    public var trimmedName: String {
        draft.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    /// 当前草稿是否可直接提交（不替代点击提交后的内联错误提示）。
    public var canSubmit: Bool {
        guard !isSubmitting else { return false }
        return (try? DeviceNameValidator.normalize(draft)) != nil
    }

    /// 重新预填草稿并清空旧错误（切换编辑目标或重新打开表单时使用）。
    public func reset(initialName: String) {
        draft = initialName
        errorMessage = nil
        isSubmitting = false
    }

    /// 更新草稿并立即清除旧错误，供跨模块输入框绑定；禁止外部直接写 `errorMessage`。
    public func updateDraft(_ value: String) {
        draft = value
        clearError()
    }

    /// 清除内联错误提示。
    public func clearError() {
        errorMessage = nil
    }

    /// 执行一次提交；返回服务端/内核规范化后的权威名称，失败或校验不通过返回 `nil`。
    @discardableResult
    public func submit(_ operation: @MainActor (String) async throws -> String) async -> String? {
        guard !isSubmitting else { return nil }
        let normalized: String
        do {
            normalized = try DeviceNameValidator.normalize(draft)
        } catch {
            errorMessage = (error as? LocalizedError)?.errorDescription ?? "设备名称无效"
            return nil
        }
        isSubmitting = true
        errorMessage = nil
        defer { isSubmitting = false }
        do {
            let canonical = try await operation(normalized)
            draft = canonical
            errorMessage = nil
            return canonical
        } catch {
            errorMessage = LiveRustTypeMappers.describeError(error)
            return nil
        }
    }
}
