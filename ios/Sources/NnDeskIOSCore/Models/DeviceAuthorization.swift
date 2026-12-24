// @author kongweiguang
import Foundation
import NnDeskMobileCore

/// 设备记录和端点必须同时匹配。替换记录、切换设备时均不继承另一目标的凭据。
public struct DeviceCredentialKey: Hashable, Sendable {
    let deviceId: String
    let endpoint: String

    /// 端点大小写不影响节点身份，设备簿 ID 则保持原样。
    public init(_ device: DeviceItem) {
        deviceId = device.deviceId
        endpoint = device.endpointId.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
    }
}

/// 只驻留当前主控台内存。nil 表示需要人工输入，空字符串表示使用会话或同账号授权。
public struct DeviceAuthorization: Sendable {
    private var credentials: [DeviceCredentialKey: String] = [:]
    private var authKinds: [DeviceCredentialKey: ConnectionAuthKind] = [:]

    /// 空缓存不会将未信任主机视为已授权。
    public init() {}

    /// 信任与本机会话优先于密码，这两条路径都不应向后端发送多余凭据。
    public func credential(for device: DeviceItem, activeSession: Bool) -> String? {
        if device.isSameAccountTrusted || activeSession { return "" }
        return credentials[DeviceCredentialKey(device)]
    }

    /// 读取已确认模式；nil 表示应按本次输入重新协商，而不是沿用其他凭据的模式。
    public func authKind(for device: DeviceItem) -> ConnectionAuthKind? {
        authKinds[DeviceCredentialKey(device)]
    }

    /// 空白输入同时撤销旧缓存；新手工输入不携带模式，允许重新智能推断。
    public mutating func remember(
        _ value: String,
        for device: DeviceItem,
        authKind: ConnectionAuthKind? = nil
    ) {
        let cleaned = value.trimmingCharacters(in: .whitespacesAndNewlines)
        let key = DeviceCredentialKey(device)
        guard !key.endpoint.isEmpty && !key.deviceId.isEmpty else { return }
        guard !cleaned.isEmpty else {
            credentials[key] = nil
            authKinds[key] = nil
            return
        }
        credentials[key] = cleaned
        authKinds[key] = authKind
    }

    /// 仅在提交值仍匹配时保存获胜模式，迟到的旧会话不会污染新凭据。
    public mutating func confirm(
        _ authKind: ConnectionAuthKind,
        submitted: String,
        for device: DeviceItem
    ) {
        let key = DeviceCredentialKey(device)
        guard credentials[key] == submitted.trimmingCharacters(in: .whitespacesAndNewlines) else { return }
        authKinds[key] = authKind
    }

    /// 只撤销该次请求提交的值及模式，避免迟到的认证失败删除已更换的凭据。
    public mutating func reject(_ error: any Error, submitted: String, for device: DeviceItem) {
        let key = DeviceCredentialKey(device)
        guard credentials[key] == submitted.trimmingCharacters(in: .whitespacesAndNewlines),
              Self.isAuthenticationFailure(error) else { return }
        credentials[key] = nil
        authKinds[key] = nil
    }

    /// UniFFI 握手抛出结构化错误，异步快照和旧服务仅返回拒绝原因文本。
    public static func isAuthenticationFailure(_ error: any Error) -> Bool {
        if let failure = error as? MobileError, case .AuthFailed = failure { return true }
        let message = LiveRustTypeMappers.describeError(error)
        let pattern = #"认证或准入失败|(?:认证|鉴权|身份验证)(?:失败|被拒绝)|拒绝接入|鉴权拒绝|认证拒绝|PIN\s*(?:无效|错误|过期)|(?:密码|验证码|口令|凭据)(?:无效|错误|不正确|不匹配|已过期|过期)|(?:invalid|incorrect|wrong|expired) (?:pin|password|credential)|(?:pin|password|credential) (?:invalid|expired|mismatch)|auth(?:entication)? (?:failed|denied|rejected)"#
        return message.range(of: pattern, options: [.regularExpression, .caseInsensitive]) != nil
    }
}

public extension DeviceItem {
    /// 同账号免密授权只取决于内核签发的 `sameAccountTrusted`，不得由发现来源等旁路推断。
    var isSameAccountTrusted: Bool { sameAccountTrusted }

    /// 当前设备的活跃链路能够独立证明可达，覆盖发现心跳延迟。
    func reachable(activeSession: Bool) -> Bool { status.isOnline || activeSession }
}

/// 会话监听器跨 FFI 只传递文本，保留原始拒绝原因供同一个分类器使用。
struct DeviceHandshakeFailure: LocalizedError {
    let reason: String
    var errorDescription: String? { reason }
}
