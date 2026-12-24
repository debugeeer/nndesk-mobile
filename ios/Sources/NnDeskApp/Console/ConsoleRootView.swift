// @author kongweiguang
#if canImport(SwiftUI) && canImport(UIKit)
import NnDeskIOSCore
import SwiftUI

/// 三栏主控台根视图（顶栏 `2B` 徽标 + `nnDesk` + 口令快连 + 旋转刷新，底栏 `设备 | 远程协助 | 我的`）。
///
/// 设计原因与约束：
/// - 省电与隐私铁律：仅当主控台列表页（`设备` 或 `远程协助`）处于前台活跃可见态时才开启 LAN 发现，
///   切入设置页、进入设备详情或退至后台立即关闭局域网广播监听；
/// - 若后台保活远控会话，顶栏下方紧贴渲染 `ActiveSessionReturnStrip` 供一键秒回桌面。
@MainActor
public struct ConsoleRootView: View {
    @Environment(\.nnDeskColors) private var colors
    @Environment(\.nnDeskMetrics) private var metrics
    @Environment(\.nnDeskMotion) private var motion
    @Environment(\.scenePhase) private var scenePhase

    @Bindable private var container: AppContainer

    public init(container: AppContainer) {
        self.container = container
    }

    private var consoleStore: ConsoleStore {
        container.consoleStore
    }

    private var shouldEnableLanDiscovery: Bool {
        guard scenePhase == .active else { return false }
        guard case .console = container.activeRoute else { return false }
        return consoleStore.selectedTab == .devices || consoleStore.selectedTab == .remoteAssist
    }

    /// 仅在前台且已登录时启动周期心跳同步；切换账号会改变 Key 并立即重新同步。
    private var accountHeartbeatTaskKey: String? {
        guard scenePhase == .active, consoleStore.account.signedIn else { return nil }
        return "\(consoleStore.account.serverUrl)|\(consoleStore.account.username ?? "")"
    }

    public var body: some View {
        VStack(spacing: 0) {
            consoleTopBar

            if container.hasActiveSession {
                let peerTitle = container.sessionStore.snapshot.remoteHostName.isEmpty
                    ? "远端电脑"
                    : container.sessionStore.snapshot.remoteHostName
                ActiveSessionReturnStrip(
                    peerName: peerTitle,
                    onReturnSession: {
                        container.returnToActiveSession()
                    },
                    onDisconnect: {
                        Task {
                            await container.exitActiveSession()
                        }
                    }
                )
            }

            GeometryReader { geo in
                let maxContentWidth = min(geo.size.width, CGFloat(metrics.consoleMaxWidth))
                ZStack(alignment: .top) {
                    colors.surfaceSubtle.ignoresSafeArea()

                    Group {
                        switch consoleStore.selectedTab {
                        case .devices:
                            DevicesTabView(container: container)
                        case .remoteAssist:
                            RemoteAssistTabView(container: container)
                        case .profile:
                            ProfileSettingsTabView(container: container)
                        }
                    }
                    .frame(width: maxContentWidth)
                    .frame(maxHeight: .infinity, alignment: .top)
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity)
            }

            consoleBottomTabBar
        }
        .background(colors.sidebar.ignoresSafeArea())
        .onAppear {
            consoleStore.setLanDiscoveryEnabled(shouldEnableLanDiscovery)
        }
        .onDisappear {
            consoleStore.setLanDiscoveryEnabled(false)
        }
        .onChange(of: shouldEnableLanDiscovery) { _, enabled in
            consoleStore.setLanDiscoveryEnabled(enabled)
        }
        // 开启局域网自动发现期间每 2.5 秒异步拉取一次设备快照，确保同网段新上线主机实时可见且不阻塞主线程。
        .task(id: shouldEnableLanDiscovery) {
            guard shouldEnableLanDiscovery else { return }
            await consoleStore.refreshLocalDevicesOnly()
            while !Task.isCancelled {
                try? await Task.sleep(for: .milliseconds(2500))
                guard !Task.isCancelled else { break }
                await consoleStore.refreshLocalDevicesOnly()
            }
        }
        // 前台活跃且已登录时每 30 秒周期刷新服务端心跳与设备列表；回到前台立即刷新一次，瞬时网络抖动静默重试。
        .task(id: accountHeartbeatTaskKey) {
            guard accountHeartbeatTaskKey != nil else { return }
            await consoleStore.refreshAccountHeartbeatAndDevices(silent: true)
            while !Task.isCancelled {
                try? await Task.sleep(for: .seconds(30))
                guard !Task.isCancelled, accountHeartbeatTaskKey != nil else { break }
                await consoleStore.refreshAccountHeartbeatAndDevices(silent: true)
            }
        }
    }

    // MARK: - 56pt 极简品牌顶栏

    private var consoleTopBar: some View {
        VStack(spacing: 0) {
            HStack(spacing: 0) {
                HStack(spacing: 9) {
                    NnDesk2BLogoCanvas(size: 24)
                    Text("nnDesk")
                        .font(.system(size: 18, weight: .semibold))
                        .foregroundStyle(colors.foreground)
                }

                Spacer()

                HStack(spacing: 2) {
                    if consoleStore.selectedTab != .remoteAssist {
                        Button {
                            withAnimation(motion.transitionAnimation) {
                                consoleStore.selectedTab = .remoteAssist
                            }
                        } label: {
                            Image(systemName: "link")
                                .font(.system(size: 17, weight: .medium))
                                .foregroundStyle(colors.muted)
                                .frame(width: 48, height: 48)
                                .contentShape(Rectangle())
                        }
                        .buttonStyle(.plain)
                        .accessibilityLabel("口令快连")
                    }

                    Button {
                        Task {
                            await consoleStore.refreshDevices()
                        }
                    } label: {
                        Image(systemName: "arrow.clockwise")
                            .font(.system(size: 17, weight: .medium))
                            .foregroundStyle(colors.muted)
                            .rotationEffect(.degrees(consoleStore.isRefreshing && motion.motionAllowed ? 360 : 0))
                            .animation(
                                consoleStore.isRefreshing && motion.motionAllowed
                                    ? .linear(duration: 0.8).repeatForever(autoreverses: false)
                                    : .default,
                                value: consoleStore.isRefreshing
                            )
                            .frame(width: 48, height: 48)
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel("刷新设备在线状态")
                }
            }
            .padding(.leading, 16)
            .padding(.trailing, 6)
            .frame(height: CGFloat(metrics.topBarHeight))
            .background(colors.sidebar)

            Rectangle()
                .fill(colors.border)
                .frame(height: 1)
        }
    }

    // MARK: - 64pt 底部三栏导航栏

    private var consoleBottomTabBar: some View {
        VStack(spacing: 0) {
            Rectangle()
                .fill(colors.border)
                .frame(height: 1)

            HStack(spacing: 0) {
                ForEach(ConsoleTab.allCases) { tab in
                    let isSelected = consoleStore.selectedTab == tab
                    Button {
                        withAnimation(motion.transitionAnimation) {
                            consoleStore.selectedTab = tab
                        }
                    } label: {
                        VStack(spacing: 3) {
                            ZStack {
                                Capsule(style: .continuous)
                                    .fill(isSelected ? colors.selected : NnDeskPalette.clear)
                                    .frame(width: 56, height: 28)

                                Image(systemName: tabSymbolName(for: tab, selected: isSelected))
                                    .font(.system(size: 17, weight: isSelected ? .semibold : .regular))
                                    .foregroundStyle(isSelected ? colors.accent : colors.muted)
                            }

                            Text(tab.title)
                                .font(.system(size: CGFloat(metrics.fontMicro), weight: isSelected ? .semibold : .medium))
                                .foregroundStyle(isSelected ? colors.foreground : colors.muted)
                        }
                        .frame(maxWidth: .infinity, minHeight: 52)
                        .padding(.vertical, 6)
                        .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel(tab.title)
                }
            }
            .padding(.horizontal, 8)
            .frame(height: CGFloat(metrics.bottomBarHeight))
            .background(colors.sidebar)
        }
    }

    private func tabSymbolName(for tab: ConsoleTab, selected: Bool) -> String {
        switch tab {
        case .devices:
            "desktopcomputer"
        case .remoteAssist:
            selected ? "arrow.left.arrow.right.circle.fill" : "arrow.left.arrow.right.circle"
        case .profile:
            selected ? "person.crop.circle.fill" : "person.crop.circle"
        }
    }
}
#endif
