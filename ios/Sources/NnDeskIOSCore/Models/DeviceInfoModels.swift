// @author kongweiguang

import Foundation

/// 「更多」只读设备条目类别（1:1 映射 UniFFI `MobileDeviceInfoKind`）。
public enum DeviceInfoKindUI: String, CaseIterable, Equatable, Hashable, Sendable {
    case localHost
    case localController
    case mobileController
    case desktopController
    case browserController
    case unknownController

    /// 面向只读设备信息展示的中文角色标签。
    public var kindLabel: String {
        switch self {
        case .localHost: "本机主机"
        case .localController: "本机主控端"
        case .mobileController: "移动端主控"
        case .desktopController: "桌面端主控"
        case .browserController: "浏览器主控"
        case .unknownController: "未知主控端"
        }
    }
}

/// 「更多」只读设备信息视图模型。
///
/// 设计原因：严格不包含 `deviceId`、连接凭据或任何修改能力，只承载状态展示字段，
/// 从类型层面杜绝只读条目被误接入远控、文件、终端、端口映射或设备管理操作。
public struct DeviceInfoItemUI: Identifiable, Equatable, Hashable, Sendable {
    public let endpointId: String
    public let name: String
    public let kind: DeviceInfoKindUI
    public let platform: String
    public let online: Bool?
    public let lastSeenUnixSecs: Int64?
    public let relayUrl: String?
    public let directAddrs: [String]
    public let isLocal: Bool

    public var id: String { endpointId }

    /// 中文设备角色标签。
    public var kindLabel: String { kind.kindLabel }

    /// 将内核平台标识归一化为面向用户的中文平台名。
    public var platformLabel: String {
        let trimmed = platform.trimmingCharacters(in: .whitespacesAndNewlines)
        return switch trimmed.lowercased() {
        case "ios": "iOS"
        case "ipados": "iPadOS"
        case "android": "Android"
        case "windows": "Windows"
        case "macos", "mac", "osx", "darwin": "macOS"
        case "linux": "Linux"
        case "web", "browser": "浏览器"
        case "": "未知平台"
        default: trimmed
        }
    }

    public init(
        endpointId: String,
        name: String,
        kind: DeviceInfoKindUI,
        platform: String,
        online: Bool? = nil,
        lastSeenUnixSecs: Int64? = nil,
        relayUrl: String? = nil,
        directAddrs: [String] = [],
        isLocal: Bool = false
    ) {
        self.endpointId = endpointId
        self.name = name
        self.kind = kind
        self.platform = platform
        self.online = online
        self.lastSeenUnixSecs = lastSeenUnixSecs
        self.relayUrl = relayUrl
        self.directAddrs = directAddrs
        self.isLocal = isLocal
    }

    /// 仅替换展示名称的不可变副本，供本机重命名成功后立即同步只读投影。
    func replacingName(_ newName: String) -> DeviceInfoItemUI {
        DeviceInfoItemUI(
            endpointId: endpointId,
            name: newName,
            kind: kind,
            platform: platform,
            online: online,
            lastSeenUnixSecs: lastSeenUnixSecs,
            relayUrl: relayUrl,
            directAddrs: directAddrs,
            isLocal: isLocal
        )
    }
}
