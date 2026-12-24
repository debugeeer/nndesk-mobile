// @author kongweiguang
#if canImport(SwiftUI) && canImport(UIKit)
import Foundation
import NnDeskIOSCore
import NnDeskIOSPlatform
import SwiftUI

/// 只读设备信息弹窗：展示「更多」列表中选中的本机/主控端静态状态信息。
///
/// 设计原因与约束：
/// - 仅提供关闭与复制 `EndpointId`，绝不渲染连接、观看、文件、终端、端口映射、WoL、收藏、重命名或删除入口；
/// - 全部颜色与度量取自 `NnDeskThemeTokens` / `NnDeskMetricsTokens`，保证与主控台视觉一致。
@MainActor
public struct DeviceInfoSheet: View {
    @Environment(\.nnDeskColors) private var colors
    @Environment(\.nnDeskMetrics) private var metrics

    public let item: DeviceInfoItemUI
    public let onDismiss: () -> Void

    @State private var copiedEndpointId: Bool = false
    @State private var copyResetTask: Task<Void, Never>?

    public init(item: DeviceInfoItemUI, onDismiss: @escaping () -> Void) {
        self.item = item
        self.onDismiss = onDismiss
    }

    public var body: some View {
        let cardShape = RoundedRectangle(cornerRadius: CGFloat(metrics.radiusCard), style: .continuous)

        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: CGFloat(metrics.lg)) {
                    headerCard(cardShape: cardShape)
                    readOnlyNoticeCard(cardShape: cardShape)
                    metadataCard(cardShape: cardShape)
                }
                .padding(.horizontal, CGFloat(metrics.lg))
                .padding(.vertical, CGFloat(metrics.md))
            }
            .background(colors.surfaceSubtle.ignoresSafeArea())
            .navigationTitle("设备信息")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("关闭", action: onDismiss)
                        .font(.system(size: CGFloat(metrics.fontBody), weight: .medium))
                        .foregroundStyle(colors.accent)
                }
            }
        }
        .onDisappear {
            copyResetTask?.cancel()
            copyResetTask = nil
        }
    }

    // MARK: - 顶部身份卡

    private func headerCard(cardShape: RoundedRectangle) -> some View {
        let iconShape = RoundedRectangle(cornerRadius: CGFloat(metrics.radiusPanel), style: .continuous)
        let isOnline = item.online == true

        return HStack(alignment: .top, spacing: CGFloat(metrics.md)) {
            ZStack {
                iconShape.fill(colors.surfaceSubtle)
                iconShape.strokeBorder(colors.border, lineWidth: CGFloat(metrics.hairline))
                Image(systemName: item.platformSystemImageName)
                    .font(.system(size: 22, weight: .medium))
                    .foregroundStyle(isOnline ? colors.accent : colors.muted)
            }
            .frame(width: 52, height: 52)

            VStack(alignment: .leading, spacing: 6) {
                Text(item.name)
                    .font(.system(size: CGFloat(metrics.fontHeading), weight: .semibold))
                    .foregroundStyle(colors.foreground)
                    .lineLimit(2)

                HStack(spacing: 6) {
                    AccentTagPill(text: item.kindLabel)
                    if item.isLocal {
                        quietLocalCapsule
                    }
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)

            statusBadge
        }
        .padding(CGFloat(metrics.lg))
        .background(cardShape.fill(colors.surface))
        .overlay(cardShape.strokeBorder(colors.border, lineWidth: CGFloat(metrics.hairline)))
    }

    private var quietLocalCapsule: some View {
        Text("本机")
            .font(.system(size: CGFloat(metrics.fontMicro), weight: .medium))
            .foregroundStyle(colors.muted)
            .padding(.horizontal, 8)
            .padding(.vertical, 3)
            .background(
                Capsule(style: .continuous)
                    .fill(colors.surfaceSubtle)
            )
            .overlay(
                Capsule(style: .continuous)
                    .strokeBorder(colors.border, lineWidth: CGFloat(metrics.hairline))
            )
    }

    private var statusBadge: some View {
        let statusText: String
        let isOnline: Bool
        switch item.online {
        case .some(true):
            statusText = "在线"
            isOnline = true
        case .some(false):
            statusText = "离线"
            isOnline = false
        case .none:
            statusText = "状态未知"
            isOnline = false
        }
        let pillColors = colors.statusPillColors(online: item.online == true)
        let foreground = item.online == nil ? colors.muted : pillColors.foreground
        let background = item.online == nil ? colors.hover : pillColors.background
        let dotColor: Color = if item.online == true {
            colors.successDot
        } else if item.online == false {
            colors.osOffline
        } else {
            colors.subtle
        }

        return HStack(spacing: 5) {
            Circle()
                .fill(dotColor)
                .frame(width: 7, height: 7)
            Text(statusText)
                .font(.system(size: CGFloat(metrics.fontXs), weight: .semibold))
                .foregroundStyle(foreground)
                .lineLimit(1)
        }
        .padding(.horizontal, 9)
        .padding(.vertical, 4)
        .background(
            Capsule(style: .continuous)
                .fill(background)
        )
        .overlay(
            Capsule(style: .continuous)
                .strokeBorder(isOnline ? colors.successPillBorder : colors.border, lineWidth: CGFloat(metrics.hairline))
        )
        .accessibilityLabel(item.online == nil ? "设备状态未知" : "设备\(statusText)")
    }

    // MARK: - 只读声明

    private func readOnlyNoticeCard(cardShape: RoundedRectangle) -> some View {
        HStack(alignment: .top, spacing: CGFloat(metrics.sm)) {
            Image(systemName: "lock.shield")
                .font(.system(size: 15, weight: .medium))
                .foregroundStyle(colors.muted)

            Text("此设备仅展示状态信息，不支持远程控制或设备操作")
                .font(.system(size: CGFloat(metrics.fontSm)))
                .foregroundStyle(colors.muted)
                .fixedSize(horizontal: false, vertical: true)
        }
        .padding(CGFloat(metrics.lg))
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(cardShape.fill(colors.surface))
        .overlay(cardShape.strokeBorder(colors.border, lineWidth: CGFloat(metrics.hairline)))
    }

    // MARK: - 只读元数据卡

    private func metadataCard(cardShape: RoundedRectangle) -> some View {
        VStack(alignment: .leading, spacing: 0) {
            metadataRow(title: "平台系统", value: item.platformLabel)
            divider
            metadataRow(title: "设备类型", value: item.kindLabel)
            divider
            metadataRow(title: "在线状态", value: onlineStatusText)
            if let lastSeen = item.lastSeenUnixSecs {
                divider
                metadataRow(title: "最近在线时间", value: formattedTimestamp(lastSeen))
            }
            divider
            endpointIdRow
            if let relay = item.relayUrl?.trimmingCharacters(in: .whitespacesAndNewlines), !relay.isEmpty {
                divider
                metadataRow(title: "中继地址", value: relay, monospaced: true)
            }
        }
        .padding(.horizontal, CGFloat(metrics.lg))
        .background(cardShape.fill(colors.surface))
        .overlay(cardShape.strokeBorder(colors.border, lineWidth: CGFloat(metrics.hairline)))
    }

    private var divider: some View {
        Rectangle()
            .fill(colors.border)
            .frame(height: CGFloat(metrics.hairline))
    }

    private var onlineStatusText: String {
        switch item.online {
        case .some(true): "在线"
        case .some(false): "离线"
        case .none: "状态未知"
        }
    }

    private func metadataRow(title: String, value: String, monospaced: Bool = false) -> some View {
        HStack(alignment: .top, spacing: CGFloat(metrics.md)) {
            Text(title)
                .font(.system(size: CGFloat(metrics.fontSm), weight: .medium))
                .foregroundStyle(colors.muted)
                .frame(width: 92, alignment: .leading)

            Text(value)
                .font(
                    monospaced
                        ? .system(size: CGFloat(metrics.monoXs), design: .monospaced)
                        : .system(size: CGFloat(metrics.fontSm))
                )
                .foregroundStyle(colors.foreground)
                .textSelection(.enabled)
                .fixedSize(horizontal: false, vertical: true)
                .frame(maxWidth: .infinity, alignment: .leading)
        }
        .padding(.vertical, CGFloat(metrics.md))
        .frame(minHeight: CGFloat(metrics.minTouchTarget))
    }

    private var endpointIdRow: some View {
        HStack(alignment: .top, spacing: CGFloat(metrics.md)) {
            Text("EndpointId")
                .font(.system(size: CGFloat(metrics.fontSm), weight: .medium))
                .foregroundStyle(colors.muted)
                .frame(width: 92, alignment: .leading)

            Text(item.endpointId)
                .font(.system(size: CGFloat(metrics.monoXs), design: .monospaced))
                .foregroundStyle(colors.foreground)
                .textSelection(.enabled)
                .lineLimit(2)
                .truncationMode(.middle)
                .frame(maxWidth: .infinity, alignment: .leading)

            Button(action: copyEndpointId) {
                HStack(spacing: 4) {
                    Image(systemName: copiedEndpointId ? "checkmark" : "doc.on.doc")
                        .font(.system(size: 12, weight: .medium))
                    Text(copiedEndpointId ? "已复制" : "复制")
                        .font(.system(size: CGFloat(metrics.fontXs), weight: .medium))
                }
                .foregroundStyle(copiedEndpointId ? colors.success : colors.accent)
                .padding(.horizontal, 10)
                .frame(minHeight: CGFloat(metrics.minTouchTarget))
                .background(
                    RoundedRectangle(cornerRadius: CGFloat(metrics.radiusCtrl), style: .continuous)
                        .fill(colors.surfaceSubtle)
                )
                .overlay(
                    RoundedRectangle(cornerRadius: CGFloat(metrics.radiusCtrl), style: .continuous)
                        .strokeBorder(colors.border, lineWidth: CGFloat(metrics.hairline))
                )
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel("复制 EndpointId")
        }
        .padding(.vertical, CGFloat(metrics.sm))
        .frame(minHeight: CGFloat(metrics.minTouchTarget))
    }

    private func copyEndpointId() {
        IosPasteboardBridge.writePlainText(item.endpointId)
        copiedEndpointId = true
        copyResetTask?.cancel()
        copyResetTask = Task {
            try? await Task.sleep(for: .seconds(1.5))
            guard !Task.isCancelled else { return }
            copiedEndpointId = false
        }
    }

    private func formattedTimestamp(_ unixSecs: Int64) -> String {
        guard unixSecs > 0 else { return "未知" }
        let date = Date(timeIntervalSince1970: TimeInterval(unixSecs))
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "zh_CN")
        formatter.dateFormat = "yyyy-MM-dd HH:mm"
        return formatter.string(from: date)
    }
}

extension DeviceInfoItemUI {
    /// 只读设备条目的平台 SF Symbol 图标名（与 `DeviceOsBadge` 语义保持一致）。
    var platformSystemImageName: String {
        let normalized = platform.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        switch normalized {
        case "ios", "ipados":
            return "iphone"
        case "android":
            return "phone.fill"
        case "windows":
            return "desktopcomputer"
        case "macos", "mac", "osx", "darwin":
            return "laptopcomputer"
        case "linux":
            return "terminal"
        case "web", "browser":
            return "globe"
        default:
            switch kind {
            case .localHost, .localController:
                return "iphone"
            case .mobileController:
                return "phone.fill"
            case .desktopController:
                return "desktopcomputer"
            case .browserController:
                return "globe"
            case .unknownController:
                return "questionmark.circle"
            }
        }
    }
}
#endif
