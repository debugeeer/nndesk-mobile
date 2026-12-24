// @author kongweiguang

import Foundation
import Observation

/// 三栏主控台（设备列表、独立设备详情与快速启动、远程协助口令拆填、自建服账号与设置）状态容器。
@Observable
@MainActor
public final class ConsoleStore {
    public var selectedTab: ConsoleTab = .devices
    public internal(set) var devices: [DeviceItem] = [] {
        didSet {
            let identities = Set(devices.map(DeviceCredentialKey.init))
            for previous in oldValue where !identities.contains(DeviceCredentialKey(previous)) {
                deviceAuthorization.remember("", for: previous)
                catalogRequests[previous.deviceId] = nil
                if let state = deviceAppsMap[previous.deviceId] {
                    deviceAppsMap[previous.deviceId] = DeviceAppsState(customApps: state.customApps)
                }
            }
        }
    }
    /// 「更多」只读设备信息列表（本机固定居首，不含任何可连接/可修改标识）。
    public internal(set) var moreDevices: [DeviceInfoItemUI] = []
    /// 当前打开的只读设备信息弹窗条目；条目在同步/登出/切账号后消失时自动清空以关闭弹窗。
    public var selectedDeviceInfo: DeviceInfoItemUI?
    public internal(set) var isRefreshing: Bool = false
    public internal(set) var lanDiscoveryEnabled: Bool = false
    @ObservationIgnored private var isHeartbeatRefreshing: Bool = false
    public internal(set) var deviceAppsMap: [String: DeviceAppsState] = [:]
    @ObservationIgnored private var catalogRequests: [String: UUID] = [:]

    // 远程协助表单与最近连接
    public var assistTicketDraft: String = ""
    public var assistCredentialDraft: String = ""
    public internal(set) var assistParsed: ParsedAssistTicket = ParsedAssistTicket()
    public internal(set) var assistError: String?
    public internal(set) var isConnectingAssist: Bool = false
    public internal(set) var recentPeers: [RecentPeerItem] = []

    // 自建服务器账号与偏好设置
    public var deviceAuthorization = DeviceAuthorization()
    public internal(set) var account: AccountSnapshot = AccountSnapshot() {
        didSet {
            let previousIdentity = AccountIdentity(oldValue)
            let nextIdentity = AccountIdentity(account)
            if previousIdentity != nextIdentity {
                deviceAuthorization = DeviceAuthorization()
                // 登出或切换账号后立即重取只读投影，并清除已失效的远端主控条目与弹窗选中项。
                refreshMoreDevices(clearOnFailure: true)
            }
        }
    }
    public var serverUrlDraft: String = "" {
        didSet {
            let oldUrl = normalizedRegistrationServerUrl(oldValue)
            let newUrl = normalizedRegistrationServerUrl(serverUrlDraft)
            guard oldUrl != newUrl else { return }
            inviteCodeDraft = ""
            accountAuthGeneration &+= 1
            registrationState = RegistrationPolicyState(
                normalizedUrl: newUrl.isEmpty ? nil : newUrl,
                generation: accountAuthGeneration
            )
            serverProbe = nil
            accountError = nil
            isProbingServer = false
            isAccountBusy = false
        }
    }
    public var usernameDraft: String = ""
    public var passwordDraft: String = ""
    public var inviteCodeDraft: String = ""
    public internal(set) var serverProbe: ServerProbeSnapshot?
    /// 同一次探测/注册结果的 URL、策略、错误与代次；换 URL 时同步失效。
    public internal(set) var registrationState = RegistrationPolicyState()
    public var probedServerUrl: String? { registrationState.normalizedUrl }
    public var registrationMode: RegistrationMode { registrationState.mode }
    public var registrationErrorCode: String? { registrationState.errorCode }
    @ObservationIgnored var accountAuthGeneration: UInt64 = 0
    public internal(set) var isProbingServer: Bool = false
    public internal(set) var isAccountBusy: Bool = false
    public internal(set) var accountError: String?
    public internal(set) var settings: AppPreferences = AppPreferences()
    public internal(set) var localEndpointId: String = ""
    /// 「我的」页免凭据本机网络环境体检报告（含 NAT/IPv6/TUN 探测、代理直连规则与双角色 AI 排障提示词）。
    public internal(set) var localLinkDiagnosis: LinkDiagnosisSnapshot?
    public internal(set) var isDiagnosingLocalLink: Bool = false
    public internal(set) var localLinkDiagnosisError: String?
    public let appVersion: String = {
        // 仅在宿主为主应用 Bundle（com.nndesk.mobile）时读取 Info.plist，避免 macOS `swift test` 误读 xctest/Xcode 版本号。
        if Bundle.main.bundleIdentifier == "com.nndesk.mobile",
           let raw = Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String {
            let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
            if !trimmed.isEmpty { return trimmed }
        }
        return "0.1.6"
    }()

    @ObservationIgnored var onToast: ((String, ToastStyle) -> Void)?
    @ObservationIgnored var backend: (any MobileBackendProtocol)?
    @ObservationIgnored var bonjourBrowser: (any BonjourPeerBrowserProtocol)?
    @ObservationIgnored var customQuickAppsStorageURL: URL?

    /// 已保存或同账号同步的受控电脑列表（收藏置顶 -> 在线优先）。
    public var savedDevices: [DeviceItem] {
        devices.filter { $0.discoverySource != .lanMdns }
    }

    /// 同 Wi-Fi 局域网实时发现的附近电脑列表。
    public var lanDevices: [DeviceItem] {
        devices.filter { $0.discoverySource == .lanMdns }
    }

    public init(
        backend: (any MobileBackendProtocol)?,
        bonjourBrowser: (any BonjourPeerBrowserProtocol)? = nil
    ) {
        self.backend = backend
        self.bonjourBrowser = bonjourBrowser
        if let backend {
            bindBackend(backend)
        }
    }

    /// 绑定已就绪的底层运行时并加载初始设备、账号与偏好快照。
    public func bindBackend(_ backend: any MobileBackendProtocol) {
        self.backend = backend
        self.localEndpointId = backend.localEndpointId()
        self.settings = backend.loadSettings()
        self.account = backend.accountSnapshot()
        if !account.serverUrl.isEmpty && serverUrlDraft.isEmpty {
            serverUrlDraft = account.serverUrl
        }
        if let user = account.username, usernameDraft.isEmpty {
            usernameDraft = user
        }
        self.recentPeers = backend.listRecentPeers()
        self.devices = (try? backend.listDevices()) ?? []
        self.refreshMoreDevices(clearOnFailure: true)
        // 持久数据存放至 Application Support（而非 Library/Caches），避免系统低存储清理时丢失用户自定义快速启动列表。
        if let appSupport = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first {
            let nndeskDir = appSupport.appendingPathComponent("nnDesk", isDirectory: true)
            try? FileManager.default.createDirectory(at: nndeskDir, withIntermediateDirectories: true)
            self.customQuickAppsStorageURL = nndeskDir.appendingPathComponent("custom_quick_apps.json")
        } else {
            self.customQuickAppsStorageURL = URL(fileURLWithPath: backend.cacheDirPath())
                .deletingLastPathComponent()
                .appendingPathComponent("custom_quick_apps.json")
        }
        loadPersistedCustomQuickApps()
    }

    public func device(byId id: String) -> DeviceItem? {
        devices.first { $0.deviceId == id }
    }

    public func appsState(for deviceId: String) -> DeviceAppsState {
        deviceAppsMap[deviceId] ?? DeviceAppsState()
    }

    // MARK: - 设备管理与局域网发现

    /// 从底层重新拉取账号状态快照（用于冷启动后台会话恢复完成后刷新 UI 登录状态与草稿默认值）。
    public func refreshAccountSnapshot() {
        guard let backend else { return }
        account = backend.accountSnapshot()
        if !account.serverUrl.isEmpty && serverUrlDraft.isEmpty {
            serverUrlDraft = account.serverUrl
        }
        if let user = account.username, usernameDraft.isEmpty {
            usernameDraft = user
        }
        refreshMoreDevices()
    }

    /// 轻量刷新本地设备簿与局域网 mDNS 实时发现缓存（不发起远端 HTTP 同步、不触发顶部刷新指示器）。
    public func refreshLocalDevicesOnly() {
        guard let backend else { return }
        if let local = try? backend.listDevices() {
            devices = local
        }
        account = backend.accountSnapshot()
        refreshMoreDevices()
    }

    public func refreshDevices() async {
        guard let backend, !isRefreshing else { return }
        isRefreshing = true
        defer { isRefreshing = false }

        if account.signedIn {
            if let synced = try? await backend.syncAccountDevices() {
                devices = synced
                account = backend.accountSnapshot()
                refreshMoreDevices()
                return
            }
        }
        if let local = try? backend.listDevices() {
            devices = local
        }
        account = backend.accountSnapshot()
        refreshMoreDevices()
    }

    /// 刷新「更多」只读设备投影；账号切换/登出时失败也剔除旧账号远端条目，避免残留他人设备。
    public func refreshMoreDevices() {
        refreshMoreDevices(clearOnFailure: false)
    }

    func refreshMoreDevices(clearOnFailure: Bool) {
        guard let backend else {
            if clearOnFailure {
                moreDevices = []
                reconcileSelectedDeviceInfo()
            }
            return
        }
        do {
            moreDevices = try backend.listMoreDevices()
        } catch {
            if clearOnFailure {
                moreDevices = moreDevices.filter(\.isLocal)
            }
        }
        reconcileSelectedDeviceInfo()
    }

    /// 选中的只读条目被刷新删除或更新时同步关闭/替换，确保弹窗不展示过期或已登出的设备信息。
    private func reconcileSelectedDeviceInfo() {
        guard let selected = selectedDeviceInfo else { return }
        guard let updated = moreDevices.first(where: {
            $0.endpointId == selected.endpointId && $0.kind == selected.kind && $0.isLocal == selected.isLocal
        }) else {
            selectedDeviceInfo = nil
            return
        }
        if updated != selected {
            selectedDeviceInfo = updated
        }
    }

    /// 前台周期心跳与设备同步：静默处理后台瞬时网络抖动，并用账号身份校验拦截登出/切账号后的迟到响应。
    public func refreshAccountHeartbeatAndDevices(silent: Bool = true) async {
        guard let backend, account.signedIn, !isRefreshing, !isHeartbeatRefreshing else { return }
        let identity = AccountIdentity(account)
        isHeartbeatRefreshing = true
        defer { isHeartbeatRefreshing = false }
        do {
            let synced = try await backend.refreshAccountHeartbeatAndDevices()
            guard account.signedIn, AccountIdentity(account) == identity else { return }
            devices = synced
            let latestAccount = backend.accountSnapshot()
            account = latestAccount
            refreshMoreDevices(clearOnFailure: !latestAccount.signedIn)
        } catch {
            guard !silent, account.signedIn, AccountIdentity(account) == identity else { return }
            accountError = LiveRustTypeMappers.describeError(error)
        }
    }

    public func setLanDiscoveryEnabled(_ enabled: Bool) {
        if !enabled {
            bonjourBrowser?.stopBrowsing()
        }
        guard lanDiscoveryEnabled != enabled else { return }
        lanDiscoveryEnabled = enabled
        backend?.setLanDiscoveryEnabled(enabled)
        if enabled {
            bonjourBrowser?.startBrowsing()
        }
    }

    public func renameDevice(deviceId: String, newName: String) async -> Bool {
        guard let backend else { return false }
        let trimmed = newName.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else {
            onToast?("电脑名称不能为空", .warning)
            return false
        }
        do {
            let updated = try await backend.renameDevice(deviceId: deviceId, newName: trimmed)
            replaceDeviceInList(updated)
            onToast?("已重命名为「\(updated.name)」", .success)
            return true
        } catch {
            onToast?(LiveRustTypeMappers.describeError(error), .error)
            return false
        }
    }

    @discardableResult
    public func toggleFavorite(deviceId: String) async -> Bool {
        guard let backend, let target = device(byId: deviceId) else { return false }
        do {
            let updated = try await backend.setDeviceFavorite(deviceId: deviceId, favorite: !target.favorite)
            // 仅在后端服务端优先写回成功后提交新状态；失败时绝不做乐观翻转。
            devices = (try? backend.listDevices()) ?? devices.map { $0.deviceId == deviceId ? updated : $0 }
            return true
        } catch {
            onToast?(LiveRustTypeMappers.describeError(error), .error)
            return false
        }
    }

    public func configureWol(deviceId: String, macAddress: String?, broadcastAddr: String?, port: Int?) async -> Bool {
        guard let backend else { return false }
        do {
            let updated = try await backend.configureDeviceWol(
                deviceId: deviceId,
                macAddress: macAddress,
                broadcastAddr: broadcastAddr,
                port: port
            )
            replaceDeviceInList(updated)
            onToast?(updated.hasWol ? "已保存远程开机 MAC 配置" : "已清除远程开机配置", .success)
            return true
        } catch {
            onToast?(LiveRustTypeMappers.describeError(error), .error)
            return false
        }
    }

    public func wakeDevice(deviceId: String) async -> Bool {
        guard let backend else { return false }
        do {
            try await backend.wakeDevice(deviceId: deviceId)
            onToast?("已发送 Wake-on-LAN 唤醒魔术包", .success)
            return true
        } catch {
            onToast?(LiveRustTypeMappers.describeError(error), .error)
            return false
        }
    }

    public func deleteDevice(deviceId: String) async -> Bool {
        guard let backend else { return false }
        do {
            let removed = try await backend.deleteDevice(deviceId: deviceId)
            if removed {
                devices.removeAll { $0.deviceId == deviceId }
                onToast?("已从设备列表移除", .info)
            }
            return removed
        } catch {
            onToast?(LiveRustTypeMappers.describeError(error), .error)
            return false
        }
    }

    /// 从设备详情「更多」面板向在线受控电脑发送锁屏/重启/关机指令（建立轻量控制会话执行后自动断开）。
    public func sendDevicePowerAction(
        device: DeviceItem,
        action: RemotePowerActionKind,
        credential: String = ""
    ) async -> Bool {
        guard let backend else { return false }
        let resolvedAuth = ConnectionAuthKind.resolve(
            sameAccountTrusted: device.sameAccountTrusted,
            rawCredential: credential,
            explicitKind: deviceAuthorization.authKind(for: device)
        )
        let req = SessionConnectRequest(
            ticketOrEndpoint: device.endpointId,
            deviceId: device.deviceId,
            deviceName: device.name,
            directAddrs: device.lanAddresses,
            relayUrl: device.relayUrl,
            authKind: resolvedAuth.kind,
            credential: resolvedAuth.normalizedCredential,
            // 远端电源控制（锁屏/重启/关机）需要完整操控权限，不能以只读观看模式发起。
            initialInteractionMode: .mousePointer,
            qualityPreset: .smooth,
            targetFps: 30,
            audioEnabled: false,
            allowUnattendedFallback: resolvedAuth.allowUnattendedFallback
        )
        var tempSession: (any RemoteSessionClientProtocol)?
        do {
            let opened = try await backend.connectSession(request: req, callbacks: RemoteSessionCallbacks())
            tempSession = opened
            deviceAuthorization.confirm(opened.snapshot().authKind, submitted: credential, for: device)
            try await opened.sendPowerAction(action)
            try? await opened.disconnect(reason: "power_action_done")
            tempSession = nil
            onToast?("远端电源指令已送达", .success)
            return true
        } catch {
            deviceAuthorization.reject(error, submitted: credential, for: device)
            if let opened = tempSession {
                try? await opened.disconnect(reason: "power_action_failed")
            }
            onToast?(LiveRustTypeMappers.describeError(error), .error)
            return false
        }
    }

    // MARK: - 快速启动已装桌面应用管理

    /// 合并同设备在途请求，替换端点后丢弃旧请求的成功和错误回调。
    public func refreshRemoteApps(
        for device: DeviceItem,
        credential: String = "",
        activeSessionHandle: Int64? = nil,
        activeSessionForThisPeer: Bool = false
    ) async {
        guard let backend, device.reachable(activeSession: activeSessionForThisPeer || activeSessionHandle != nil) else { return }
        var state = appsState(for: device.deviceId)
        guard !state.loading else { return }
        let request = UUID()
        catalogRequests[device.deviceId] = request
        defer {
            if catalogRequests[device.deviceId] == request { catalogRequests[device.deviceId] = nil }
        }
        state.loading = true
        state.errorMessage = nil
        deviceAppsMap[device.deviceId] = state

        let target = ToolLaunchTarget.fromDevice(
            device,
            activeSessionHandle: activeSessionHandle,
            credential: credential,
            authKind: deviceAuthorization.authKind(for: device)
        )
        do {
            let apps = try await backend.listRemoteAppsV2(target: target)
            guard catalogRequests[device.deviceId] == request else { return }
            var next = appsState(for: device.deviceId)
            next.loading = false
            next.hasLoadedOnce = true
            next.remoteApps = apps
            next.errorMessage = nil
            deviceAppsMap[device.deviceId] = next
        } catch {
            guard catalogRequests[device.deviceId] == request else { return }
            deviceAuthorization.reject(error, submitted: credential, for: device)
            var next = appsState(for: device.deviceId)
            next.loading = false
            next.errorMessage = LiveRustTypeMappers.describeError(error)
            deviceAppsMap[device.deviceId] = next
        }
    }

    public func addCustomQuickApp(deviceId: String, app: RemoteAppItem) {
        var custom = app
        custom.isCustom = true
        var state = appsState(for: deviceId)
        state.customApps.removeAll { $0.stableKey == custom.stableKey }
        state.customApps.insert(custom, at: 0)
        deviceAppsMap[deviceId] = state
        persistCustomQuickApps()
    }

    public func removeCustomQuickApp(deviceId: String, executablePath: String) {
        let key = executablePath.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        var state = appsState(for: deviceId)
        state.customApps.removeAll { $0.stableKey == key }
        deviceAppsMap[deviceId] = state
        persistCustomQuickApps()
    }

    public func launchQuickApp(
        _ app: RemoteAppItem,
        on device: DeviceItem,
        credential: String = "",
        activeSessionHandle: Int64? = nil
    ) async -> Bool {
        guard let backend else { return false }
        setQuickAppLaunching(deviceId: device.deviceId, appKey: app.stableKey)
        defer { setQuickAppLaunching(deviceId: device.deviceId, appKey: nil) }

        let target = ToolLaunchTarget.fromDevice(
            device,
            activeSessionHandle: activeSessionHandle,
            credential: credential,
            authKind: deviceAuthorization.authKind(for: device)
        )
        do {
            try await backend.launchRemoteApp(target: target, app: app)
            return true
        } catch {
            deviceAuthorization.reject(error, submitted: credential, for: device)
            onToast?("启动「\(app.name)」失败：\(LiveRustTypeMappers.describeError(error))", .error)
            return false
        }
    }

    func setQuickAppLaunching(deviceId: String, appKey: String?) {
        var state = appsState(for: deviceId)
        state.launchingAppKey = appKey
        deviceAppsMap[deviceId] = state
    }

    func replaceDeviceInList(_ updated: DeviceItem) {
        if let idx = devices.firstIndex(where: { $0.deviceId == updated.deviceId }) {
            devices[idx] = updated
        }
    }

    private struct AccountIdentity: Equatable {
        let signedIn: Bool
        let username: String?
        let serverUrl: String

        init(_ account: AccountSnapshot) {
            self.signedIn = account.signedIn
            self.username = account.username
            self.serverUrl = account.serverUrl
        }
    }

    func loadPersistedCustomQuickApps() {
        guard let url = customQuickAppsStorageURL,
              let data = try? Data(contentsOf: url),
              let decoded = try? JSONDecoder().decode([String: [RemoteAppItem]].self, from: data)
        else { return }
        for (devId, list) in decoded {
            var st = appsState(for: devId)
            st.customApps = list
            deviceAppsMap[devId] = st
        }
    }

    func persistCustomQuickApps() {
        guard let url = customQuickAppsStorageURL else { return }
        let map = deviceAppsMap.mapValues(\.customApps).filter { !$0.value.isEmpty }
        if let data = try? JSONEncoder().encode(map) {
            try? data.write(to: url, options: .atomic)
        }
    }
}
