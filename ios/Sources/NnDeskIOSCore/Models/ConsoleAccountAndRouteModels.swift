// @author kongweiguang

import Foundation

/// 应用前后台三态生命周期相位（1:1 对齐 SwiftUI `ScenePhase`，保持核心层零 UI 框架依赖）。
///
/// 设计原因：严格区分 `.inactive`（下拉系统通知栏/控制中心或 iPad 分屏失焦，画面仍可见）与 `.background`（真正退后台/锁屏），
/// 避免 `.inactive` 误停视频硬解造成肉眼可见冻屏，同时确保 `.inactive` 首时间释放物理键与修饰键防卡键。
public enum AppScenePhase: String, Equatable, Sendable {
    case active
    case inactive
    case background
}

/// 自建服务器注册策略（与 Rust normalized `registration_mode` 一一对应）。
public enum RegistrationMode: String, Equatable, Sendable {
    case open
    case invite
    case closed
    case unknown

    public static func from(_ raw: String?) -> RegistrationMode {
        switch raw?.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() {
        case "open": .open
        case "invite", "invite_code", "invite-only", "invite_only": .invite
        case "closed", "disabled", "registration_closed", "registration_disabled": .closed
        default: .unknown
        }
    }

    public var requiresInviteCode: Bool { self == .invite }
    public var isClosed: Bool { self == .closed }
}

/// 注册结构化错误码与恢复文案，供 Android/iOS 保持一致的可操作提示。
public enum RegistrationPolicy {
    public static let inviteCodeInvalid = "invite_code_invalid"
    public static let registrationClosed = "registration_closed"

    public static func recoveryMessage(code: String?, detail: String) -> String {
        let suffix = detail.isEmpty ? "" : "（\(detail)）"
        switch code {
        case inviteCodeInvalid:
            return "邀请码无效，请检查后重试，或联系管理员获取新邀请码。\(suffix)"
        case registrationClosed:
            return "该服务器已关闭注册，请登录已有账号或联系管理员。\(suffix)"
        default:
            return detail
        }
    }
}

/// 注册策略快照所属 URL 的唯一归一化入口（去除首尾空白和尾部斜杠）。
public func normalizedRegistrationServerUrl(_ raw: String) -> String {
    raw.trimmingCharacters(in: .whitespacesAndNewlines).replacingOccurrences(
        of: "/+$",
        with: "",
        options: .regularExpression
    )
}

/// `(normalizedUrl, policy, error, generation)` 必须整体提交，禁止不同次探测的字段混搭。
public struct RegistrationPolicyState: Equatable, Sendable {
    public var normalizedUrl: String?
    public var mode: RegistrationMode
    public var errorCode: String?
    public var generation: UInt64

    public init(
        normalizedUrl: String? = nil,
        mode: RegistrationMode = .unknown,
        errorCode: String? = nil,
        generation: UInt64 = 0
    ) {
        self.normalizedUrl = normalizedUrl
        self.mode = mode
        self.errorCode = errorCode
        self.generation = generation
    }

    public func matches(_ raw: String) -> Bool {
        guard let normalizedUrl, !normalizedUrl.isEmpty else { return false }
        return normalizedUrl == normalizedRegistrationServerUrl(raw)
    }
}

/// 自建服务器连通测速探测结果。
public struct ServerProbeSnapshot: Equatable, Sendable {
    public let latencyMs: Int
    public let serverVersion: String
    public let registrationMode: String
    /// 归一化策略便捷访问，旧版或未知值安全回退 `.unknown`。
    public var policy: RegistrationMode { RegistrationMode.from(registrationMode) }
    public let relayStatus: String
    public let relayUrl: String?
    public let relayQuicPort: Int?

    public init(
        latencyMs: Int,
        serverVersion: String,
        registrationMode: String,
        relayStatus: String,
        relayUrl: String? = nil,
        relayQuicPort: Int? = nil
    ) {
        self.latencyMs = latencyMs
        self.serverVersion = serverVersion
        self.registrationMode = registrationMode
        self.relayStatus = relayStatus
        self.relayUrl = relayUrl
        self.relayQuicPort = relayQuicPort
    }
}

/// 自建服账号登录与受控电脑同步快照。
public struct AccountSnapshot: Equatable, Sendable {
    public var signedIn: Bool
    public var username: String?
    public var serverUrl: String
    public var syncSummary: String
    public var syncedHostCount: Int
    public var lastSyncedUnixSecs: Int64?
    public var advertisedRelayUrl: String?
    public var relayQuicPort: Int?

    public init(
        signedIn: Bool = false,
        username: String? = nil,
        serverUrl: String = "",
        syncSummary: String = "未登录自建服务器",
        syncedHostCount: Int = 0,
        lastSyncedUnixSecs: Int64? = nil,
        advertisedRelayUrl: String? = nil,
        relayQuicPort: Int? = nil
    ) {
        self.signedIn = signedIn
        self.username = username
        self.serverUrl = serverUrl
        self.syncSummary = syncSummary
        self.syncedHostCount = syncedHostCount
        self.lastSyncedUnixSecs = lastSyncedUnixSecs
        self.advertisedRelayUrl = advertisedRelayUrl
        self.relayQuicPort = relayQuicPort
    }

    /// 是否处于旧版自建服只读降级模式（服务端尚未支持移动端 `controller` 注册，无法下发免密白名单）。
    public var isLegacyServerMode: Bool {
        signedIn && syncSummary.contains("兼容旧服")
    }

    /// 面向「我的」账号卡片展示的去重同步状态文案：直接复用内核已拼好的完整摘要，避免重复出现「已同步 N 台」。
    public var displaySyncStatusLine: String {
        let trimmed = syncSummary.trimmingCharacters(in: .whitespacesAndNewlines)
        if trimmed.hasPrefix("已同步") {
            return trimmed
        }
        if trimmed.isEmpty {
            return "已同步 \(syncedHostCount) 台电脑"
        }
        return "已同步 \(syncedHostCount) 台电脑 · \(trimmed)"
    }
}

/// 登出三段结果：本地清理、远端免密解绑与令牌注销分别建模，失败不得被假报为成功。
public struct AccountLogoutResult: Equatable, Sendable {
    public let localCleared: Bool
    public let localError: String?
    public let remoteUnbindAttempted: Bool
    public let remoteUnbindSucceeded: Bool
    public let remoteUnbindError: String?
    public let tokenLogoutAttempted: Bool
    public let tokenLogoutSucceeded: Bool
    public let tokenLogoutError: String?

    public init(
        localCleared: Bool = true,
        localError: String? = nil,
        remoteUnbindAttempted: Bool = false,
        remoteUnbindSucceeded: Bool = false,
        remoteUnbindError: String? = nil,
        tokenLogoutAttempted: Bool = false,
        tokenLogoutSucceeded: Bool = false,
        tokenLogoutError: String? = nil
    ) {
        self.localCleared = localCleared
        self.localError = localError
        self.remoteUnbindAttempted = remoteUnbindAttempted
        self.remoteUnbindSucceeded = remoteUnbindSucceeded
        self.remoteUnbindError = remoteUnbindError
        self.tokenLogoutAttempted = tokenLogoutAttempted
        self.tokenLogoutSucceeded = tokenLogoutSucceeded
        self.tokenLogoutError = tokenLogoutError
    }

    /// 任一步骤未确认时返回准确警告；本机内存会话已经退出，但不假报远端已解绑。
    public var errorMessage: String? {
        var warnings: [String] = []
        if !localCleared { warnings.append("本地凭据或缓存清理尚未确认") }
        if remoteUnbindAttempted && !remoteUnbindSucceeded {
            warnings.append("远端免密信任撤销尚未确认")
        }
        if tokenLogoutAttempted && !tokenLogoutSucceeded {
            warnings.append("远端令牌注销尚未确认")
        }
        guard !warnings.isEmpty else { return nil }
        let details = [localError, remoteUnbindError, tokenLogoutError]
            .compactMap { $0 }
            .filter { !$0.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }
            .joined(separator: "；")
        let suffix = details.isEmpty ? "" : "（\(details)）"
        return "本机已退出，\(warnings.joined(separator: "；"))\(suffix)"
    }

    /// 全部需要执行的步骤均确认时使用的成功文案。
    public var successMessage: String {
        remoteUnbindAttempted
            ? "已退出登录，本机免密信任已从服务端解绑且令牌已注销"
            : "已退出登录"
    }
}

/// 「我的」页面可持久化偏好设置模型。
public struct AppPreferences: Equatable, Codable, Sendable {
    public var deviceName: String
    public var themeMode: NnDeskThemeMode
    public var reduceMotion: Bool
    public var defaultInteractionMode: SessionInteractionMode
    public var defaultQualityPreset: StreamQualityPreset
    public var defaultTargetFps: Int
    public var defaultLandscape: Bool
    public var audioEnabled: Bool
    public var clipboardSyncEnabled: Bool
    public var autoReadClipboardAssist: Bool
    public var relayMode: RelayRoutingMode
    public var customRelayUrls: [String]

    public init(
        deviceName: String = "nnDesk iOS",
        themeMode: NnDeskThemeMode = .system,
        reduceMotion: Bool = false,
        defaultInteractionMode: SessionInteractionMode = .mousePointer,
        defaultQualityPreset: StreamQualityPreset = .auto,
        defaultTargetFps: Int = 60,
        defaultLandscape: Bool = true,
        audioEnabled: Bool = true,
        clipboardSyncEnabled: Bool = true,
        autoReadClipboardAssist: Bool = false,
        relayMode: RelayRoutingMode = .defaultPublic,
        customRelayUrls: [String] = []
    ) {
        self.deviceName = deviceName
        self.themeMode = themeMode
        self.reduceMotion = reduceMotion
        self.defaultInteractionMode = defaultInteractionMode
        self.defaultQualityPreset = defaultQualityPreset
        self.defaultTargetFps = defaultTargetFps
        self.defaultLandscape = defaultLandscape
        self.audioEnabled = audioEnabled
        self.clipboardSyncEnabled = clipboardSyncEnabled
        self.autoReadClipboardAssist = autoReadClipboardAssist
        self.relayMode = relayMode
        self.customRelayUrls = customRelayUrls
    }
}

/// 顶层应用路由状态，统一驱动主控台、设备详情、全屏沉浸远控及独立全屏专业工具页。
public enum StandaloneToolKind: String, Equatable, Hashable, Sendable {
    case terminal
    case fileTransfer
    case portForward
}

/// 专业工具（终端、文件传输、端口映射）的目标寻址载荷，支持复用活跃会话句柄或免视频轻量直连。
public struct ToolLaunchTarget: Equatable, Hashable, Sendable {
    public var activeSessionHandle: Int64?
    public var ticketOrEndpoint: String
    public var deviceId: String?
    public var deviceName: String
    public var deviceOs: DeviceOsKind
    public var directAddrs: [String]
    public var relayUrl: String?
    public var authKind: ConnectionAuthKind
    public var credential: String

    public init(
        activeSessionHandle: Int64? = nil,
        ticketOrEndpoint: String,
        deviceId: String? = nil,
        deviceName: String = "远端电脑",
        deviceOs: DeviceOsKind = .windows,
        directAddrs: [String] = [],
        relayUrl: String? = nil,
        authKind: ConnectionAuthKind = .trustedPeer,
        credential: String = ""
    ) {
        self.activeSessionHandle = activeSessionHandle
        self.ticketOrEndpoint = ticketOrEndpoint
        self.deviceId = deviceId
        self.deviceName = deviceName
        self.deviceOs = deviceOs
        self.directAddrs = directAddrs
        self.relayUrl = relayUrl
        self.authKind = authKind
        self.credential = credential
    }

    /// 用于会话内工具抽屉判重复用的稳定目标标识（忽略端点 ID 大小写）。
    public var reuseIdentityKey: String {
        let endpointKey = ticketOrEndpoint.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let handleKey = activeSessionHandle.map(String.init) ?? "standalone"
        return "\(handleKey)::\(endpointKey)"
    }

    /// 从设备卡片构造工具目标；显式已确认模式优先，其余凭据仍统一清洗并识别 PIN/固定密码/受信任节点。
    public static func fromDevice(
        _ device: DeviceItem,
        activeSessionHandle: Int64? = nil,
        credential: String = "",
        authKind: ConnectionAuthKind? = nil
    ) -> ToolLaunchTarget {
        let resolvedAuth = ConnectionAuthKind.resolve(
            sameAccountTrusted: device.sameAccountTrusted,
            rawCredential: credential,
            explicitKind: authKind
        )
        return ToolLaunchTarget(
            activeSessionHandle: activeSessionHandle,
            ticketOrEndpoint: device.endpointId,
            deviceId: device.deviceId,
            deviceName: device.name,
            deviceOs: device.os,
            directAddrs: device.lanAddresses,
            relayUrl: device.relayUrl,
            authKind: resolvedAuth.kind,
            credential: resolvedAuth.normalizedCredential
        )
    }
}

/// 应用顶层展示路由。
public enum NnDeskAppRoute: Equatable, Sendable {
    case console
    case deviceDetail(deviceId: String)
    case remoteSession
    case standaloneTool(kind: StandaloneToolKind, target: ToolLaunchTarget)
}

/// 全局实心吐司提示条语义级别与消息模型。
public enum ToastStyle: String, Equatable, Sendable {
    case info
    case success
    case warning
    case error
}

public struct ToastBannerMessage: Identifiable, Equatable, Sendable {
    public let id: UUID
    public let text: String
    public let style: ToastStyle

    public init(id: UUID = UUID(), text: String, style: ToastStyle = .info) {
        self.id = id
        self.text = text
        self.style = style
    }
}

/// 共享内核运行时启动状态（严禁静默假后端兜底，失败时明确暴露错误与一键重试）。
public enum RuntimeBootstrapState: Equatable, Sendable {
    case initializing
    case ready(localEndpointId: String)
    case failed(message: String)

    public var isReady: Bool {
        if case .ready = self { return true }
        return false
    }
}
