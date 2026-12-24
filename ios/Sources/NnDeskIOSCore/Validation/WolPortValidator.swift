// @author kongweiguang

import Foundation

/// WoL 端口表单校验结果；非法草稿保留原文并返回内联错误，绝不静默回退。
public struct WolPortValidation: Equatable, Sendable {
    public let port: Int?
    public let errorMessage: String?

    public init(port: Int?, errorMessage: String?) {
        self.port = port
        self.errorMessage = errorMessage
    }

    public var isValid: Bool {
        errorMessage == nil && port != nil
    }
}

/// 与 Android 对齐的 WoL 端口语义：留空使用默认 9，其余仅接受 1...65535 的十进制整数。
public enum WolPortValidator {
    public static let defaultPort = 9
    public static let rangeError = "端口需为 1–65535 之间的整数"

    /// 先处理空值契约，再解析整数与范围；解析失败直接返回内联错误且不改写草稿。
    public static func validate(draft: String) -> WolPortValidation {
        let trimmed = draft.trimmingCharacters(in: .whitespacesAndNewlines)
        if trimmed.isEmpty {
            return WolPortValidation(port: defaultPort, errorMessage: nil)
        }
        guard let port = Int(trimmed), (1...65_535).contains(port) else {
            return WolPortValidation(port: nil, errorMessage: rangeError)
        }
        return WolPortValidation(port: port, errorMessage: nil)
    }
}
