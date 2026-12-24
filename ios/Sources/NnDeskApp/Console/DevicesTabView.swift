// @author kongweiguang
#if canImport(SwiftUI) && canImport(UIKit)
import NnDeskIOSCore
import SwiftUI

/// Tab 1「设备」列表页：展示收藏置顶/在线优先受控电脑卡片、同账号免密标签、空状态引导与局域网已发现设备。
@MainActor
public struct DevicesTabView: View {
    @Environment(\.nnDeskColors) private var colors
    @Environment(\.nnDeskMetrics) private var metrics
    @Environment(\.nnDeskMotion) private var motion

    @Bindable private var container: AppContainer
    @State private var isMoreDevicesExpanded: Bool = false

    public init(container: AppContainer) {
        self.container = container
    }

    private var store: ConsoleStore {
        container.consoleStore
    }

    /// 按「收藏置顶 -> 在线优先 -> 名称」排序后的已绑定/同步电脑列表。
    private var sortedSavedDevices: [DeviceItem] {
        let base = store.savedDevices.isEmpty ? store.devices.filter { $0.discoverySource != .lanMdns } : store.savedDevices
        return base.sorted { lhs, rhs in
            if lhs.favorite != rhs.favorite { return lhs.favorite && !rhs.favorite }
            if lhs.status.isOnline != rhs.status.isOnline { return lhs.status.isOnline && !rhs.status.isOnline }
            return lhs.name.localizedCaseInsensitiveCompare(rhs.name) == .orderedAscending
        }
    }

    /// 过滤掉已在设备簿中展示的同 `endpointId` 局域网节点，避免重复展示。
    private var unsavedLanDevices: [DeviceItem] {
        let savedEndpoints = Set(sortedSavedDevices.map { $0.endpointId.lowercased() })
        return store.lanDevices.filter { !savedEndpoints.contains($0.endpointId.lowercased()) }
    }

    private var activeSessionEndpointLower: String? {
        guard container.hasActiveSession else { return nil }
        let ep = container.sessionStore.snapshot.targetEndpoint.trimmingCharacters(in: .whitespacesAndNewlines)
        return ep.isEmpty ? nil : ep.lowercased()
    }

    public var body: some View {
        ScrollView {
            LazyVStack(spacing: 12) {
                if sortedSavedDevices.isEmpty {
                    emptyGuideCard
                    lanDiscoveredSection(peers: store.lanDevices)
                } else {
                    ForEach(sortedSavedDevices) { device in
                        deviceSummaryCard(device: device)
                    }

                    if !unsavedLanDevices.isEmpty {
                        lanDiscoveredSection(peers: unsavedLanDevices)
                            .padding(.top, 4)
                    }
                }

                // 无论是否存在远端受控电脑，「更多」只读设备信息区块始终渲染（至少包含本机）。
                moreDevicesSection
            }
            .padding(.horizontal, 16)
            .padding(.vertical, 14)
        }
        .refreshable {
            await store.refreshDevices()
        }
        .sheet(
            item: Binding(
                get: { store.selectedDeviceInfo },
                set: { store.selectedDeviceInfo = $0 }
            )
        ) { item in
            DeviceInfoSheet(item: item, onDismiss: { store.selectedDeviceInfo = nil })
                .presentationDetents([.medium, .large])
                .presentationDragIndicator(.visible)
        }
    }

    // MARK: - 「更多」只读设备信息区块

    private var moreDevicesSection: some View {
        let cardShape = RoundedRectangle(cornerRadius: CGFloat(metrics.radiusCard), style: .continuous)

        return DisclosureGroup(isExpanded: $isMoreDevicesExpanded) {
            VStack(spacing: 0) {
                if store.moreDevices.isEmpty {
                    Text("暂无更多设备信息")
                        .font(.system(size: CGFloat(metrics.fontSm)))
                        .foregroundStyle(colors.muted)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .padding(.vertical, CGFloat(metrics.md))
                } else {
                    ForEach(Array(store.moreDevices.enumerated()), id: \.element.id) { index, item in
                        if index > 0 {
                            Rectangle()
                                .fill(colors.border)
                                .frame(height: CGFloat(metrics.hairline))
                        }
                        moreDeviceRow(item: item)
                    }
                }
            }
            .padding(.top, CGFloat(metrics.sm))
        } label: {
            HStack(spacing: CGFloat(metrics.sm)) {
                Image(systemName: "info.circle")
                    .font(.system(size: 15, weight: .medium))
                    .foregroundStyle(colors.muted)

                VStack(alignment: .leading, spacing: 2) {
                    Text("更多")
                        .font(.system(size: CGFloat(metrics.fontHeading), weight: .semibold))
                        .foregroundStyle(colors.foreground)

                    Text("本机与主控端只读状态信息")
                        .font(.system(size: CGFloat(metrics.fontXs)))
                        .foregroundStyle(colors.muted)
                }

                Spacer()
            }
            .frame(minHeight: CGFloat(metrics.minTouchTarget))
            .contentShape(Rectangle())
        }
        .tint(colors.accent)
        .animation(motion.transitionAnimation, value: isMoreDevicesExpanded)
        .padding(.horizontal, CGFloat(metrics.lg))
        .padding(.vertical, CGFloat(metrics.md))
        .background(cardShape.fill(colors.surface))
        .overlay(cardShape.strokeBorder(colors.border, lineWidth: CGFloat(metrics.hairline)))
    }

    private func moreDeviceRow(item: DeviceInfoItemUI) -> some View {
        let iconShape = RoundedRectangle(cornerRadius: CGFloat(metrics.radiusCtrl), style: .continuous)

        return Button {
            store.selectedDeviceInfo = item
        } label: {
            HStack(spacing: CGFloat(metrics.md)) {
                Circle()
                    .fill(statusDotColor(for: item))
                    .frame(width: 8, height: 8)

                ZStack {
                    iconShape.fill(colors.surfaceSubtle)
                    Image(systemName: item.platformSystemImageName)
                        .font(.system(size: 15, weight: .medium))
                        .foregroundStyle(item.online == true ? colors.accent : colors.muted)
                }
                .frame(width: 34, height: 34)

                VStack(alignment: .leading, spacing: 2) {
                    HStack(spacing: 6) {
                        Text(item.name)
                            .font(.system(size: CGFloat(metrics.fontBody), weight: .semibold))
                            .foregroundStyle(colors.foreground)
                            .lineLimit(1)

                        if item.isLocal {
                            Text("本机")
                                .font(.system(size: CGFloat(metrics.fontMicro), weight: .medium))
                                .foregroundStyle(colors.muted)
                                .padding(.horizontal, 7)
                                .padding(.vertical, 2)
                                .background(
                                    Capsule(style: .continuous)
                                        .fill(colors.surfaceSubtle)
                                )
                                .overlay(
                                    Capsule(style: .continuous)
                                        .strokeBorder(colors.border, lineWidth: CGFloat(metrics.hairline))
                                )
                        }
                    }

                    Text("\(item.platformLabel) · \(item.kindLabel)")
                        .font(.system(size: CGFloat(metrics.fontXs)))
                        .foregroundStyle(colors.muted)
                        .lineLimit(1)
                }
                .frame(maxWidth: .infinity, alignment: .leading)

                Image(systemName: "chevron.right")
                    .font(.system(size: 13, weight: .semibold))
                    .foregroundStyle(colors.muted)
            }
            .frame(minHeight: CGFloat(metrics.minTouchTarget))
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel("\(item.name)，\(item.platformLabel)，\(item.kindLabel)")
    }

    private func statusDotColor(for item: DeviceInfoItemUI) -> Color {
        switch item.online {
        case .some(true):
            colors.successDot
        case .some(false):
            colors.osOffline
        case .none:
            colors.subtle
        }
    }

    // MARK: - 受控电脑摘要卡片

    private func deviceSummaryCard(device: DeviceItem) -> some View {
        let isCurrentSessionTarget = activeSessionEndpointLower == device.endpointId.lowercased()
        let isOnline = device.reachable(activeSession: isCurrentSessionTarget)
        let cardShape = RoundedRectangle(cornerRadius: 12, style: .continuous)
        let borderColor = isCurrentSessionTarget ? colors.accent : colors.border

        return Button {
            container.openDeviceDetail(deviceId: device.deviceId)
        } label: {
            HStack(spacing: 12) {
                DeviceOsBadge(os: device.os, online: isOnline, size: 40)

                VStack(alignment: .leading, spacing: 4) {
                    HStack(spacing: 6) {
                        Text(device.name)
                            .font(.system(size: 16, weight: .semibold))
                            .foregroundStyle(colors.foreground)
                            .lineLimit(1)

                        if device.favorite {
                            Image(systemName: "star.fill")
                                .font(.system(size: 13))
                                .foregroundStyle(colors.warning)
                        }

                        if device.sameAccountTrusted {
                            AccentTagPill(text: "同账号")
                        }
                    }

                    Text(subtitleForDevice(device, activeSession: isCurrentSessionTarget))
                        .font(
                            isCurrentSessionTarget
                                ? .system(size: 12, weight: .medium)
                                : .system(size: 11, design: .monospaced)
                        )
                        .foregroundStyle(isCurrentSessionTarget ? colors.accent : colors.subtle)
                        .lineLimit(1)
                }
                .frame(maxWidth: .infinity, alignment: .leading)

                StatusPillView(
                    isOnline: isOnline,
                    offlineDetail: formatRelativeOfflineTime(lastSeenEpochSecs: device.lastSeenUnixSecs)
                )

                Image(systemName: "chevron.right")
                    .font(.system(size: 14, weight: .semibold))
                    .foregroundStyle(colors.muted)
            }
            .padding(.horizontal, 14)
            .padding(.vertical, 13)
            .frame(minHeight: 74)
            .background(cardShape.fill(colors.surface))
            .overlay(cardShape.strokeBorder(borderColor, lineWidth: 1))
            .contentShape(cardShape)
        }
        .buttonStyle(.plain)
    }

    /// 生成设备卡片副标题：区分私网局域网地址（`LAN`）与公网穿透地址（`直连`），避免把公网 IP 误标为 `LAN`。
    private func subtitleForDevice(_ device: DeviceItem, activeSession: Bool) -> String {
        if activeSession {
            return "远控会话进行中 · 点击管理或进入"
        }
        if let firstAddr = device.lanAddresses.first, !firstAddr.isEmpty {
            let prefix = Self.isPrivateOrLocalAddress(firstAddr) ? "LAN" : "直连"
            return "\(prefix) \(firstAddr)"
        }
        return device.shortEndpointId
    }

    /// 判断 `host:port`（含 `[ipv6]:port`）是否属于 RFC1918 / 回环 / 链路本地等内网地址。
    private static func isPrivateOrLocalAddress(_ raw: String) -> Bool {
        let host: String
        if raw.hasPrefix("["), let close = raw.firstIndex(of: "]") {
            host = String(raw[raw.index(after: raw.startIndex)..<close]).lowercased()
        } else if let colon = raw.lastIndex(of: ":") {
            host = String(raw[..<colon]).lowercased()
        } else {
            host = raw.lowercased()
        }
        if host == "::1" || host.hasPrefix("fe80:") || host.hasPrefix("fc") || host.hasPrefix("fd") {
            return true
        }
        let octets = host.split(separator: ".").compactMap { Int($0) }
        guard octets.count == 4 else { return false }
        let (a, b) = (octets[0], octets[1])
        return a == 10
            || a == 127
            || (a == 172 && (16...31).contains(b))
            || (a == 192 && b == 168)
            || (a == 169 && b == 254)
    }

    // MARK: - 空状态引导卡

    private var emptyGuideCard: some View {
        let cardShape = RoundedRectangle(cornerRadius: 12, style: .continuous)
        let iconBgShape = RoundedRectangle(cornerRadius: 10, style: .continuous)

        return VStack(alignment: .leading, spacing: 14) {
            HStack(spacing: 12) {
                ZStack {
                    iconBgShape.fill(colors.accentSoft)
                    Image(systemName: "desktopcomputer")
                        .font(.system(size: 20, weight: .semibold))
                        .foregroundStyle(colors.accent)
                }
                .frame(width: 44, height: 44)

                VStack(alignment: .leading, spacing: 3) {
                    Text("添加你的第一台远程电脑")
                        .font(.system(size: 16, weight: .semibold))
                        .foregroundStyle(colors.foreground)

                    Text("同账号免密直连 · 常用应用 · 文件互传与终端")
                        .font(.system(size: 12))
                        .foregroundStyle(colors.muted)
                }
            }

            Text("登录自建服务器即可自动同步名下全部受控电脑并开启免验证码直连；也可直接输入伙伴发来的 nnd1: 协助口令临时连接。")
                .font(.system(size: 14))
                .foregroundStyle(colors.muted)
                .fixedSize(horizontal: false, vertical: true)

            VStack(spacing: 10) {
                PrimaryActionButton(title: "登录自建服同步我的电脑") {
                    withAnimation(motion.transitionAnimation) {
                        store.selectedTab = .profile
                    }
                }

                OutlineActionButton(title: "输入协助口令远控他人") {
                    withAnimation(motion.transitionAnimation) {
                        store.selectedTab = .remoteAssist
                    }
                }
            }
        }
        .padding(18)
        .background(cardShape.fill(colors.surface))
        .overlay(cardShape.strokeBorder(colors.border, lineWidth: 1))
    }

    // MARK: - 局域网已发现电脑区块

    private func lanDiscoveredSection(peers: [DeviceItem]) -> some View {
        let cardShape = RoundedRectangle(cornerRadius: 12, style: .continuous)

        return VStack(alignment: .leading, spacing: 10) {
            HStack {
                Text("局域网已发现电脑")
                    .font(.system(size: 16, weight: .semibold))
                    .foregroundStyle(colors.foreground)

                Spacer()

                AccentTagPill(
                    text: store.lanDiscoveryEnabled ? "LAN 实时发现" : "同网段直连",
                    isSuccess: store.lanDiscoveryEnabled
                )
            }

            if peers.isEmpty {
                Text("连接同一 Wi-Fi 后，开启局域网发现的 nnDesk 电脑会自动出现在此处，一键低延迟直连。")
                    .font(.system(size: 13))
                    .foregroundStyle(colors.muted)
                    .fixedSize(horizontal: false, vertical: true)

                Button {
                    withAnimation(motion.transitionAnimation) {
                        store.selectedTab = .remoteAssist
                    }
                } label: {
                    HStack(spacing: 4) {
                        Text("前往「远程协助」通过 IP 或口令连接")
                        Image(systemName: "chevron.right")
                            .font(.system(size: 11, weight: .semibold))
                    }
                    .font(.system(size: 13, weight: .medium))
                    .foregroundStyle(colors.accent)
                    .frame(minHeight: 48, alignment: .leading)
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
            } else {
                ForEach(Array(peers.enumerated()), id: \.element.id) { index, peer in
                    if index > 0 {
                        Rectangle()
                            .fill(colors.border)
                            .frame(height: 1)
                    }
                    lanPeerRow(peer: peer)
                }
            }
        }
        .padding(16)
        .background(cardShape.fill(colors.surface))
        .overlay(cardShape.strokeBorder(colors.border, lineWidth: 1))
    }

    private func lanPeerRow(peer: DeviceItem) -> some View {
        HStack(spacing: 10) {
            Circle()
                .fill(colors.successDot)
                .frame(width: 8, height: 8)

            DeviceOsBadge(os: peer.os, online: true, size: 34)

            VStack(alignment: .leading, spacing: 2) {
                HStack(spacing: 6) {
                    Text(peer.name)
                        .font(.system(size: 14, weight: .semibold))
                        .foregroundStyle(colors.foreground)
                        .lineLimit(1)

                    AccentTagPill(text: "LAN 直连")
                }

                Text(peer.lanAddresses.first ?? peer.shortEndpointId)
                    .font(.system(size: 11, design: .monospaced))
                    .foregroundStyle(colors.subtle)
                    .lineLimit(1)
            }
            .frame(maxWidth: .infinity, alignment: .leading)

            Button {
                container.openDeviceDetail(deviceId: peer.deviceId)
            } label: {
                Text("查看")
                    .font(.system(size: 13, weight: .semibold))
                    .foregroundStyle(colors.accent)
                    .padding(.horizontal, 12)
                    .padding(.vertical, 7)
                    .background(
                        RoundedRectangle(cornerRadius: 8, style: .continuous)
                            .strokeBorder(colors.borderStrong, lineWidth: 1)
                    )
                    .frame(minHeight: 48)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
        }
        .frame(minHeight: 54)
    }
}
#endif
