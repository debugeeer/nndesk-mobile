// @author kongweiguang
#if canImport(SwiftUI) && canImport(UIKit)
import Foundation
import NnDeskIOSCore
import SwiftUI

// MARK: - RemoteSessionView 顶部穿透式性能 HUD、重连/提权横幅与握手/失败恢复轻卡片扩展

extension RemoteSessionView {
    func topTelemetryAndStatusOverlay(safeAreaInsets: EdgeInsets) -> some View {
        let topPad = max(safeAreaInsets.top + 6, 8)
        let trailPad = max(safeAreaInsets.trailing + 12, 14)
        let leadPad = max(safeAreaInsets.leading + 12, 14)

        return VStack(spacing: 6) {
            HStack(spacing: 8) {
                if store.snapshot.interactionMode == .viewOnly {
                    HStack(spacing: 5) {
                        Image(systemName: "lock.fill")
                            .font(.system(size: 11, weight: .semibold))
                            .foregroundStyle(colors.warning)
                        Text("观看模式")
                            .font(.system(size: CGFloat(metrics.fontMicro), weight: .semibold))
                            .foregroundStyle(colors.hudForeground)
                        if store.snapshot.grantedFullControl {
                            Button {
                                store.setInteractionMode(.mousePointer)
                            } label: {
                                Text("解锁操控")
                                    .font(.system(size: CGFloat(metrics.fontMicro), weight: .semibold))
                                    .foregroundStyle(colors.accent)
                                    .padding(.horizontal, 6)
                                    .frame(minWidth: 44, minHeight: 44)
                                    .contentShape(Rectangle())
                            }
                            .buttonStyle(.plain)
                        }
                    }
                    .padding(.horizontal, 10)
                    .frame(minHeight: 44)
                    .background(Capsule(style: .continuous).fill(colors.hudSurface).frame(height: 36))
                    .overlay(Capsule(style: .continuous).strokeBorder(colors.hudBorder, lineWidth: 1).frame(height: 36))
                    .contentShape(Capsule(style: .continuous))
                    .onTapGesture {}
                }

                Spacer(minLength: 4)

                if store.hudVisible && store.snapshot.phase == .streaming {
                    Text(store.snapshot.headerTelemetryLine)
                        .font(.system(size: CGFloat(metrics.monoXs), weight: .medium, design: .monospaced))
                        .monospacedDigit()
                        .foregroundStyle(colors.hudForeground)
                        .padding(.horizontal, 10)
                        .padding(.vertical, 5)
                        .background(Capsule(style: .continuous).fill(colors.hudSurface))
                        .overlay(Capsule(style: .continuous).strokeBorder(colors.hudBorder, lineWidth: 1))
                        .allowsHitTesting(false)
                }
            }
            .padding(.top, topPad)
            .padding(.leading, leadPad)
            .padding(.trailing, trailPad)

            if store.snapshot.phase == .reconnecting {
                reconnectingBanner
            } else if store.snapshot.phase == .streaming,
                      let warning = store.snapshot.videoStallWarning {
                videoRecoveryBanner(warning)
            } else if store.inputElevationRequired && store.snapshot.phase == .streaming {
                inputElevationBanner
            }
        }
    }

    private func videoRecoveryBanner(_ warning: String) -> some View {
        let stage: String = switch store.snapshot.videoRecoveryStage {
        case 1: "最小安全配置"
        case 2: "H.264 兼容模式"
        case 3: "H.264 降级"
        case 4: "自动恢复已耗尽"
        default: "标准低延迟"
        }
        let decoder = store.snapshot.activeDecoderName
            .flatMap { $0.isEmpty ? nil : " · \($0)" } ?? ""
        return HStack(spacing: 10) {
            Image(systemName: "exclamationmark.triangle.fill")
                .font(.system(size: 12, weight: .semibold))
                .foregroundStyle(colors.warning)
            VStack(alignment: .leading, spacing: 2) {
                Text(warning)
                    .font(.system(size: CGFloat(metrics.fontXs), weight: .medium))
                    .foregroundStyle(colors.hudForeground)
                    .lineLimit(2)
                Text("恢复阶段：\(stage)\(decoder)")
                    .font(.system(size: CGFloat(metrics.fontMicro)))
                    .foregroundStyle(colors.muted)
                    .lineLimit(1)
            }
            Button {
                Task { await store.retryVideoCompatibility() }
            } label: {
                Text(store.isRetryingVideoRecovery ? "正在重试…" : "兼容模式重试")
                    .font(.system(size: CGFloat(metrics.fontXs), weight: .semibold))
                    .foregroundStyle(colors.accent)
                    .padding(.horizontal, 6)
                    .frame(minWidth: 44, minHeight: 44)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .disabled(store.isRetryingVideoRecovery)
        }
        .padding(.leading, 14)
        .padding(.trailing, 6)
        .frame(minHeight: 52)
        .background(Capsule(style: .continuous).fill(colors.hudSurface))
        .overlay(Capsule(style: .continuous).strokeBorder(colors.warning.opacity(0.55), lineWidth: 1))
        .contentShape(Capsule(style: .continuous))
        .onTapGesture {}
    }

    private var reconnectingBanner: some View {
        let bannerText = store.serviceTakeoverReconnecting
            ? "被控端切入高权限系统服务，正在自动重连（第 \(max(store.snapshot.reconnectAttempt, 1)) 次）…"
            : "网络切换，正在重连（第 \(max(store.snapshot.reconnectAttempt, 1)) 次）…"
        return HStack(spacing: 10) {
            ProgressView()
                .tint(colors.warning)
                .controlSize(.small)
            Text(bannerText)
                .font(.system(size: CGFloat(metrics.fontXs), weight: .medium))
                .foregroundStyle(colors.hudForeground)
                .lineLimit(1)
            Button {
                Task { await store.reconnect() }
            } label: {
                Text("立即重试")
                    .font(.system(size: CGFloat(metrics.fontXs), weight: .semibold))
                    .foregroundStyle(colors.accent)
                    .padding(.horizontal, 6)
                    .frame(minWidth: 44, minHeight: 44)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)

            Button {
                onExitSession()
            } label: {
                Text("退出")
                    .font(.system(size: CGFloat(metrics.fontXs), weight: .semibold))
                    .foregroundStyle(colors.danger)
                    .padding(.horizontal, 6)
                    .frame(minWidth: 44, minHeight: 44)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
        }
        .padding(.leading, 14)
        .padding(.trailing, 6)
        .frame(minHeight: 44)
        .background(Capsule(style: .continuous).fill(colors.hudSurface).frame(height: 36))
        .overlay(Capsule(style: .continuous).strokeBorder(colors.warning.opacity(0.45), lineWidth: 1).frame(height: 36))
        .contentShape(Capsule(style: .continuous))
        .onTapGesture {}
    }

    private var inputElevationBanner: some View {
        HStack(spacing: 10) {
            Image(systemName: "lock.shield.fill")
                .font(.system(size: 12, weight: .semibold))
                .foregroundStyle(colors.warning)
            Text("远端高权限窗口限制键鼠输入")
                .font(.system(size: CGFloat(metrics.fontXs), weight: .medium))
                .foregroundStyle(colors.hudForeground)
                .lineLimit(1)
            if store.snapshot.grantedFullControl {
                Button {
                    Task { await store.requestInputElevation() }
                } label: {
                    Text(store.inputElevationInFlight ? "等待确认…" : "启用高权限控制")
                        .font(.system(size: CGFloat(metrics.fontXs), weight: .semibold))
                        .foregroundStyle(colors.accent)
                        .padding(.horizontal, 6)
                        .frame(minWidth: 44, minHeight: 44)
                        .contentShape(Rectangle())
                }
                .disabled(store.inputElevationInFlight)
                .buttonStyle(.plain)
            }
            Button {
                store.dismissInputElevationBanner()
            } label: {
                Image(systemName: "xmark")
                    .font(.system(size: 11, weight: .semibold))
                    .foregroundStyle(colors.muted)
                    .frame(width: 44, height: 44)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel("关闭高权限控制提示")
        }
        .padding(.leading, 14)
        .padding(.trailing, 4)
        .frame(minHeight: 44)
        .background(Capsule(style: .continuous).fill(colors.hudSurface).frame(height: 36))
        .overlay(Capsule(style: .continuous).strokeBorder(colors.warning.opacity(0.45), lineWidth: 1).frame(height: 36))
        .contentShape(Capsule(style: .continuous))
        .onTapGesture {}
    }

    @ViewBuilder
    var lifecycleStateCardOverlay: some View {
        let phase = store.snapshot.phase
        let isHandshake = phase == .connecting || phase == .authenticating || phase == .negotiating || phase == .disconnecting
        let isFailureCard = phase == .failed || (phase == .closed && store.snapshot.lastError != nil)
        if isHandshake || isFailureCard {
            let cardShape = RoundedRectangle(cornerRadius: CGFloat(metrics.radiusCard), style: .continuous)
            ZStack {
                colors.scrim.ignoresSafeArea()

                VStack(spacing: 12) {
                    if isFailureCard {
                        let activeConflict = (phase == .failed) ? store.takeoverConflict : nil
                        let allowTakeover = activeConflict?.takeoverAllowed == true
                        let failure = store.snapshot.failurePresentation
                        let iconName: String = if activeConflict != nil {
                            allowTakeover ? "person.2.fill" : "exclamationmark.triangle.fill"
                        } else {
                            failure.symbolName
                        }
                        let iconColor = if activeConflict != nil {
                            allowTakeover ? colors.warning : colors.danger
                        } else {
                            failure.isLockScreenOrAccessDenied ? colors.warning : colors.danger
                        }
                        let cardTitle = activeConflict != nil ? "会话已被其他设备占用" : failure.title
                        let cardMessage = activeConflict.map(formatTakeoverConflictMessage) ?? failure.message

                        Image(systemName: iconName)
                            .font(.system(size: 26, weight: .semibold))
                            .foregroundStyle(iconColor)

                        Text(cardTitle)
                            .font(.system(size: CGFloat(metrics.fontHeading), weight: .semibold))
                            .foregroundStyle(colors.foreground)
                            .multilineTextAlignment(.center)

                        Text(cardMessage)
                            .font(.system(size: CGFloat(metrics.fontSm)))
                            .foregroundStyle(colors.muted)
                            .multilineTextAlignment(.center)

                        if activeConflict == nil, let rawDetail = failure.detail {
                            Text(rawDetail)
                                .font(.system(size: CGFloat(metrics.monoXs), design: .monospaced))
                                .foregroundStyle(colors.muted)
                                .multilineTextAlignment(.center)
                                .lineLimit(3)
                                .padding(.horizontal, 10)
                                .padding(.vertical, 6)
                                .background(
                                    RoundedRectangle(cornerRadius: 8, style: .continuous)
                                        .fill(colors.surface)
                                )
                        }

                        HStack(spacing: 10) {
                            OutlineActionButton(title: "返回", action: onExitSession)
                            if allowTakeover {
                                PrimaryActionButton(title: "确认接管") {
                                    Task { await store.reconnectWithTakeover() }
                                }
                            } else {
                                PrimaryActionButton(title: "重新连接") {
                                    Task { await store.reconnect() }
                                }
                            }
                        }
                    } else {
                        ProgressView()
                            .tint(colors.accent)
                            .controlSize(.regular)

                        Text(store.snapshot.remoteHostName.isEmpty ? "远端电脑" : store.snapshot.remoteHostName)
                            .font(.system(size: CGFloat(metrics.fontHeading), weight: .semibold))
                            .foregroundStyle(colors.foreground)

                        Text(phase.statusLabel)
                            .font(.system(size: CGFloat(metrics.fontSm)))
                            .foregroundStyle(colors.muted)

                        OutlineActionButton(title: "取消连接", action: onExitSession)
                            .frame(maxWidth: 160)
                    }
                }
                .padding(20)
                .frame(minWidth: 260, maxWidth: 340)
                .background(cardShape.fill(colors.popupSurface))
                .overlay(cardShape.strokeBorder(colors.popupBorder, lineWidth: 1))
            }
        }
    }

    private func formatTakeoverConflictMessage(_ conflict: SessionTakeoverConflictInfo) -> String {
        let holder = conflict.holderName.trimmingCharacters(in: .whitespacesAndNewlines)
        if conflict.takeoverAllowed {
            let headline = holder.isEmpty
                ? "当前有另一台同账号设备正在控制此电脑，是否接管当前远控会话？"
                : "设备「\(holder)」正在控制此电脑，是否接管当前远控会话？"
            return "\(headline)\n接管后将优雅断开原设备的控制，并自动释放其占用的独占虚拟屏。"
        }
        let cleanReason = conflict.reason.trimmingCharacters(in: .whitespacesAndNewlines)
        let hasReadableReason = !cleanReason.isEmpty && !cleanReason.contains("SessionConflict")
        if !holder.isEmpty {
            let base = "设备「\(holder)」正在占用此电脑的交互桌面，当前策略不允许接管。"
            return hasReadableReason ? "\(base)\n\(cleanReason)" : base
        }
        if hasReadableReason {
            return cleanReason
        }
        return "当前会话已被占用，策略不允许接管。"
    }
}
#endif
