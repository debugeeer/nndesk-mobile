// @author kongweiguang

import Foundation

/// 供离线单元测试注入的内存态终端客户端桩。
public final class MockTerminalClient: TerminalClientProtocol, @unchecked Sendable {
    private let lock = NSLock()
    private var tabs: [TerminalSessionTab]
    private var grids: [String: TerminalGridSnapshot]
    public private(set) var sentRawPayloads: [(String, Data)] = []
    public private(set) var resizedHistory: [(String, Int32, Int32)] = []
    private let callbacks: TerminalClientCallbacks

    public init(callbacks: TerminalClientCallbacks) {
        let initialId = "term-mock-1"
        let tab = TerminalSessionTab(sessionId: initialId, name: "pwsh #1", shell: "pwsh", rows: 24, cols: 80)
        self.tabs = [tab]
        let defaultCells = Array(repeating: TerminalCellItem(text: " "), count: 24 * 80)
        self.grids = [initialId: TerminalGridSnapshot(sessionId: initialId, rows: 24, cols: 80, cells: defaultCells)]
        self.callbacks = callbacks
        callbacks.onSessionsUpdated(self.tabs)
    }

    public func listSessions() -> [TerminalSessionTab] {
        lock.withLock { tabs }
    }

    public func gridSnapshot(sessionId: String) -> TerminalGridSnapshot? {
        lock.withLock { grids[sessionId] }
    }

    public func extractSelectionText(sessionId: String, startRow: Int32, startCol: Int32, endRow: Int32, endCol: Int32) -> String {
        "NDESK_MOCK_SELECTION"
    }

    public func sendStdin(sessionId: String, data: Data) {
        lock.withLock { sentRawPayloads.append((sessionId, data)) }
        callbacks.onGridUpdated(sessionId)
    }

    public func sendText(sessionId: String, text: String) {
        sendStdin(sessionId: sessionId, data: Data(text.utf8))
    }

    public func resizeSession(sessionId: String, rows: Int32, cols: Int32) {
        lock.withLock {
            resizedHistory.append((sessionId, rows, cols))
            let count = Int(max(rows, 1) * max(cols, 1))
            grids[sessionId] = TerminalGridSnapshot(
                sessionId: sessionId,
                rows: rows,
                cols: cols,
                cells: Array(repeating: TerminalCellItem(text: " "), count: count)
            )
        }
        callbacks.onGridUpdated(sessionId)
    }

    public func scrollBy(sessionId: String, deltaLines: Int32) {}
    public func scrollToBottom(sessionId: String) {}

    public func openSession(name: String, shell: String?, rows: Int32, cols: Int32) async throws -> String {
        let id = "term-\(UUID().uuidString.prefix(8))"
        let tab = TerminalSessionTab(sessionId: id, name: name, shell: shell ?? "pwsh", rows: rows, cols: cols)
        let currentTabs = lock.withLock {
            tabs.append(tab)
            grids[id] = TerminalGridSnapshot(
                sessionId: id,
                rows: rows,
                cols: cols,
                cells: Array(repeating: TerminalCellItem(text: " "), count: Int(rows * cols))
            )
            return tabs
        }
        callbacks.onSessionsUpdated(currentTabs)
        return id
    }

    public func attachSession(sessionId: String, rows: Int32, cols: Int32) async throws {
        resizeSession(sessionId: sessionId, rows: rows, cols: cols)
    }

    public func renameSession(sessionId: String, newName: String) async throws {
        let currentTabs = lock.withLock {
            if let idx = tabs.firstIndex(where: { $0.sessionId == sessionId }) {
                tabs[idx].name = newName
            }
            return tabs
        }
        callbacks.onSessionsUpdated(currentTabs)
    }

    public func killSession(sessionId: String) async throws {
        let currentTabs = lock.withLock {
            tabs.removeAll { $0.sessionId == sessionId }
            grids.removeValue(forKey: sessionId)
            return tabs
        }
        callbacks.onSessionsUpdated(currentTabs)
    }

    public func closeClient() async {}
}

/// 供离线单元测试注入的内存态端口映射客户端桩。
public final class MockPortForwardClient: PortForwardClientProtocol, @unchecked Sendable {
    private let lock = NSLock()
    private var tunnels: [PortForwardTunnelItem] = []
    private let onUpdated: @Sendable ([PortForwardTunnelItem]) -> Void

    public init(onUpdated: @escaping @Sendable ([PortForwardTunnelItem]) -> Void) {
        self.onUpdated = onUpdated
    }

    public func checkLocalPort(_ preferredPort: Int) -> LocalPortCheckResult {
        let occupied = lock.withLock { Set(tunnels.filter(\.enabled).map(\.localPort)) }
        if preferredPort < PortForwardValidator.minUnprivilegedLocalPort {
            let suggested = PortForwardPreset.defaultSuggestedLocalPort(for: preferredPort)
            return LocalPortCheckResult(
                requestedPort: preferredPort,
                available: false,
                suggestedPort: suggested,
                reason: "特权端口不可绑定，推荐 \(suggested)"
            )
        }
        if occupied.contains(preferredPort) {
            var next = preferredPort + 1
            while occupied.contains(next) { next += 1 }
            return LocalPortCheckResult(
                requestedPort: preferredPort,
                available: false,
                suggestedPort: next,
                reason: "端口已占用，推荐 \(next)"
            )
        }
        return LocalPortCheckResult(requestedPort: preferredPort, available: true, suggestedPort: preferredPort)
    }

    public func suggestLocalPort(remotePort: Int) -> Int {
        checkLocalPort(remotePort).suggestedPort
    }

    public func listTunnels() -> [PortForwardTunnelItem] {
        lock.withLock { tunnels }
    }

    public func addTunnel(name: String, localPort: Int, remoteHost: String, remotePort: Int) async throws -> PortForwardTunnelItem {
        let effectivePort = localPort == 0 ? suggestLocalPort(remotePort: remotePort) : localPort
        let hint: String? = [80, 443, 3000, 5173, 8000, 8080].contains(remotePort)
            ? "http://127.0.0.1:\(effectivePort)"
            : nil
        let item = PortForwardTunnelItem(
            ruleId: UUID().uuidString.lowercased(),
            name: name.isEmpty ? "转发 \(remoteHost):\(remotePort)" : name,
            localPort: effectivePort,
            remoteHost: remoteHost,
            remotePort: remotePort,
            enabled: true,
            state: .listening,
            localUrlHint: hint
        )
        let snap = lock.withLock {
            tunnels.append(item)
            return tunnels
        }
        onUpdated(snap)
        return item
    }

    public func setTunnelEnabled(ruleId: String, enabled: Bool) async throws -> PortForwardTunnelItem {
        let (item, snap) = try lock.withLock { () -> (PortForwardTunnelItem, [PortForwardTunnelItem]) in
            guard let idx = tunnels.firstIndex(where: { $0.ruleId == ruleId }) else {
                throw NSError(domain: "MockPortForward", code: 404)
            }
            tunnels[idx].enabled = enabled
            tunnels[idx].state = enabled ? .listening : .stopped
            return (tunnels[idx], tunnels)
        }
        onUpdated(snap)
        return item
    }

    public func removeTunnel(ruleId: String) async throws -> Bool {
        let (removed, snap) = lock.withLock { () -> (Bool, [PortForwardTunnelItem]) in
            let before = tunnels.count
            tunnels.removeAll { $0.ruleId == ruleId }
            return (tunnels.count != before, tunnels)
        }
        if removed { onUpdated(snap) }
        return removed
    }

    public func closeClient() async {}
}

/// 供离线单元测试注入的完整 `MobileBackendProtocol` 内存模拟后端。
public final class MockMobileBackend: MobileBackendProtocol, @unchecked Sendable {
    let lock = NSLock()
    public var mockEndpointId: String
    public var mockCacheDir: String
    public var mockDevices: [DeviceItem]
    public var mockMoreDevices: [DeviceInfoItemUI]
    public var listMoreDevicesFailureError: String?
    public var mockRemoteApps: [RemoteAppItem]
    public var mockDiagnosis: LinkDiagnosisSnapshot = MockMobileBackend.defaultMockDiagnosis(isLocalOnly: true)
    public var mockRecentPeers: [RecentPeerItem] = []
    public var mockAccount: AccountSnapshot = AccountSnapshot()
    public var mockSettings: AppPreferences = AppPreferences()
    public var probeHandler: (@Sendable (String) async throws -> ServerProbeSnapshot)?
    public var loginHandler: (@Sendable (String, String, String) async throws -> AccountSnapshot)?
    public var refreshHeartbeatHandler: (@Sendable () async throws -> [DeviceItem])?
    public var loadDeviceSnapshotHandler: (@Sendable () async throws -> DeviceSnapshot)?
    public var loadDeviceSnapshotFailureError: String?
    public var renameLocalDeviceHandler: (@Sendable (String) async throws -> String)?
    public var renameLocalDeviceFailureError: String?
    public var refreshHeartbeatFailureError: String?
    public var renameFailureError: String?
    public var favoriteFailureError: String?
    public var wolFailureError: String?
    public var deleteFailureError: String?
    public var wakeFailureError: String?
    public private(set) var refreshHeartbeatCallCount: Int = 0
    public private(set) var listDevicesCallCount: Int = 0
    public private(set) var loadDeviceSnapshotCallCount: Int = 0
    public private(set) var renameLocalDeviceCallCount: Int = 0
    public private(set) var registrationInviteCodes: [String?] = []
    public private(set) var networkChangedCount: Int = 0
    public private(set) var lanDiscoveryEnabledFlag: Bool = false
    public private(set) var lastSessionClient: MockRemoteSessionClient?
    public private(set) var lastTerminalClient: MockTerminalClient?
    public private(set) var lastTransferClient: MockFileTransferClient?
    public private(set) var lastPortForwardClient: MockPortForwardClient?
    public private(set) var sessionConnectCallCount: Int = 0
    public private(set) var lastConnectRequest: SessionConnectRequest?
    public private(set) var lastLaunchedAppTarget: ToolLaunchTarget?
    public private(set) var lastLaunchedApp: RemoteAppItem?
    public private(set) var openTerminalCallCount: Int = 0
    public private(set) var openFileTransferCallCount: Int = 0
    public private(set) var openPortForwardCallCount: Int = 0
    public var simulateInitialDownloadFailure: Bool = false
    public var failNextSessionConnectError: String?
    public var nextSessionGrantedFullControl: Bool = true
    public var connectSessionDelayMs: Int = 0

    public init(
        endpointId: String = "nndesk-ios-mock-endpoint-0001",
        cacheDir: String? = nil,
        devices: [DeviceItem] = []
    ) {
        self.mockEndpointId = endpointId
        let tempRoot = cacheDir ?? FileManager.default.temporaryDirectory
            .appendingPathComponent("nndesk-ios-mock-\(UUID().uuidString.prefix(8))").path
        try? FileManager.default.createDirectory(atPath: tempRoot, withIntermediateDirectories: true)
        self.mockCacheDir = tempRoot
        self.mockDevices = devices
        self.mockMoreDevices = [
            DeviceInfoItemUI(
                endpointId: endpointId,
                name: "nnDesk iOS",
                kind: .localController,
                platform: "ios",
                online: true,
                lastSeenUnixSecs: Int64(Date().timeIntervalSince1970),
                relayUrl: nil,
                directAddrs: [],
                isLocal: true
            ),
        ]
        self.mockRemoteApps = [
            RemoteAppItem(name: "Visual Studio Code", executablePath: "C:\\Program Files\\Microsoft VS Code\\Code.exe", iconKey: "code"),
            RemoteAppItem(name: "PowerShell 7", executablePath: "C:\\Program Files\\PowerShell\\7\\pwsh.exe", iconKey: "terminal"),
        ]
    }

    public func localEndpointId() -> String { mockEndpointId }
    public func cacheDirPath() -> String { mockCacheDir }
    public func notifyNetworkChanged() { lock.withLock { networkChangedCount += 1 } }
    public func setLanDiscoveryEnabled(_ enabled: Bool) { lock.withLock { lanDiscoveryEnabledFlag = enabled } }
    public func listDevices() throws -> [DeviceItem] {
        lock.withLock {
            listDevicesCallCount += 1
            return mockDevices
        }
    }

    public func listMoreDevices() throws -> [DeviceInfoItemUI] {
        try lock.withLock {
            if let failure = listMoreDevicesFailureError {
                throw Self.mockError(failure)
            }
            return mockMoreDevices
        }
    }

    public func loadDeviceSnapshotAsync() async throws -> DeviceSnapshot {
        lock.withLock { loadDeviceSnapshotCallCount += 1 }
        if let handler = lock.withLock({ loadDeviceSnapshotHandler }) {
            return try await handler()
        }
        if let failure = lock.withLock({ loadDeviceSnapshotFailureError }) {
            throw Self.mockError(failure)
        }
        return lock.withLock {
            DeviceSnapshot(devices: mockDevices, moreDevices: mockMoreDevices)
        }
    }

    public func parseAssistInput(_ rawText: String) -> ParsedAssistTicket { AssistTicketParser.parse(rawText) }
    public func listRecentPeers() -> [RecentPeerItem] { lock.withLock { mockRecentPeers } }

    public func saveRecentPeer(endpointId: String, displayName: String, ticketOrId: String, os: DeviceOsKind, starred: Bool?) throws -> [RecentPeerItem] {
        lock.withLock {
            if let idx = mockRecentPeers.firstIndex(where: { $0.endpointId == endpointId }) {
                mockRecentPeers[idx].displayName = displayName
                mockRecentPeers[idx].ticketOrId = ticketOrId
                if let starred { mockRecentPeers[idx].starred = starred }
            } else {
                mockRecentPeers.insert(
                    RecentPeerItem(
                        endpointId: endpointId,
                        shortEndpointId: String(endpointId.prefix(8)),
                        displayName: displayName,
                        ticketOrId: ticketOrId,
                        os: os,
                        starred: starred ?? false,
                        lastConnectedUnixSecs: Int64(Date().timeIntervalSince1970)
                    ),
                    at: 0
                )
            }
            return mockRecentPeers
        }
    }

    public func removeRecentPeer(endpointId: String) throws -> [RecentPeerItem] {
        lock.withLock {
            mockRecentPeers.removeAll { $0.endpointId == endpointId }
            return mockRecentPeers
        }
    }

    public func clearRecentPeers() throws {
        lock.withLock { mockRecentPeers.removeAll() }
    }

    public func renameDevice(deviceId: String, newName: String) async throws -> DeviceItem {
        try lock.withLock {
            if let failure = renameFailureError {
                throw Self.mockError(failure)
            }
            guard let idx = mockDevices.firstIndex(where: { $0.deviceId == deviceId }) else {
                throw NSError(domain: "MockBackend", code: 404)
            }
            mockDevices[idx].name = newName
            return mockDevices[idx]
        }
    }

    public func renameLocalDevice(newName: String) async throws -> String {
        lock.withLock { renameLocalDeviceCallCount += 1 }
        if let handler = lock.withLock({ renameLocalDeviceHandler }) {
            return try await handler(newName)
        }
        return try lock.withLock {
            if let failure = renameLocalDeviceFailureError {
                throw Self.mockError(failure)
            }
            let trimmed = newName.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !trimmed.isEmpty else {
                throw Self.mockError("本机设备名称不能为空")
            }
            let canonical = String(trimmed.prefix(64))
            mockSettings.deviceName = canonical
            for idx in mockMoreDevices.indices where mockMoreDevices[idx].isLocal {
                mockMoreDevices[idx] = mockMoreDevices[idx].replacingName(canonical)
            }
            return canonical
        }
    }

    public func setDeviceFavorite(deviceId: String, favorite: Bool) async throws -> DeviceItem {
        try lock.withLock {
            if let failure = favoriteFailureError {
                throw Self.mockError(failure)
            }
            guard let idx = mockDevices.firstIndex(where: { $0.deviceId == deviceId }) else {
                throw NSError(domain: "MockBackend", code: 404)
            }
            mockDevices[idx].favorite = favorite
            return mockDevices[idx]
        }
    }

    public func configureDeviceWol(deviceId: String, macAddress: String?, broadcastAddr: String?, port: Int?) async throws -> DeviceItem {
        try lock.withLock {
            if let failure = wolFailureError {
                throw Self.mockError(failure)
            }
            guard let idx = mockDevices.firstIndex(where: { $0.deviceId == deviceId }) else {
                throw NSError(domain: "MockBackend", code: 404)
            }
            mockDevices[idx].hasWol = (macAddress?.isEmpty == false)
            mockDevices[idx].wolMac = macAddress
            mockDevices[idx].wolBroadcast = broadcastAddr
            mockDevices[idx].wolPort = port
            return mockDevices[idx]
        }
    }

    public func wakeDevice(deviceId: String) async throws {
        if let failure = lock.withLock({ wakeFailureError }) {
            throw Self.mockError(failure)
        }
    }

    public func deleteDevice(deviceId: String) async throws -> Bool {
        try lock.withLock {
            if let failure = deleteFailureError {
                throw Self.mockError(failure)
            }
            let before = mockDevices.count
            mockDevices.removeAll { $0.deviceId == deviceId }
            return mockDevices.count != before
        }
    }

    public func probeServer(serverUrl: String) async throws -> ServerProbeSnapshot {
        let handler = lock.withLock { probeHandler }
        if let handler {
            return try await handler(serverUrl)
        }
        return ServerProbeSnapshot(latencyMs: 12, serverVersion: "0.1.0", registrationMode: "open", relayStatus: "active")
    }

    public func loginAccount(serverUrl: String, username: String, password: String) async throws -> AccountSnapshot {
        let handler = lock.withLock { loginHandler }
        if let handler {
            return try await handler(serverUrl, username, password)
        }
        return lock.withLock {
            mockAccount = AccountSnapshot(signedIn: true, username: username, serverUrl: serverUrl, syncSummary: "已同步", syncedHostCount: mockDevices.count)
            return mockAccount
        }
    }

    public func registerAccount(serverUrl: String, username: String, password: String, inviteCode: String?) async throws -> AccountSnapshot {
        lock.withLock { registrationInviteCodes.append(inviteCode) }
        return try await loginAccount(serverUrl: serverUrl, username: username, password: password)
    }

    public func logoutAccount() async throws {
        lock.withLock {
            mockAccount = AccountSnapshot()
            mockMoreDevices = mockMoreDevices.filter(\.isLocal)
        }
    }

    public func syncAccountDevices() async throws -> [DeviceItem] { try listDevices() }

    public func refreshAccountHeartbeatAndDevices() async throws -> [DeviceItem] {
        lock.withLock { refreshHeartbeatCallCount += 1 }
        if let handler = lock.withLock({ refreshHeartbeatHandler }) {
            return try await handler()
        }
        if let failure = lock.withLock({ refreshHeartbeatFailureError }) {
            throw Self.mockError(failure)
        }
        return try listDevices()
    }

    public func accountSnapshot() -> AccountSnapshot { lock.withLock { mockAccount } }
    public func loadSettings() -> AppPreferences { lock.withLock { mockSettings } }

    public func saveSettings(_ settings: AppPreferences) throws -> AppPreferences {
        lock.withLock { mockSettings = settings }
        return settings
    }

    public func exportDiagnosticLogs() -> String { "nnDesk iOS Diagnostic Report (Mock)" }

    public func connectSession(request: SessionConnectRequest, callbacks: RemoteSessionCallbacks) async throws -> any RemoteSessionClientProtocol {
        let delayMs = lock.withLock { connectSessionDelayMs }
        if delayMs > 0 {
            try? await Task.sleep(for: .milliseconds(delayMs))
        }
        try lock.withLock {
            sessionConnectCallCount += 1
            lastConnectRequest = request
            if let errMsg = failNextSessionConnectError {
                throw NSError(domain: "MockBackend", code: 500, userInfo: [NSLocalizedDescriptionKey: errMsg])
            }
        }
        let fullCtrl = lock.withLock { nextSessionGrantedFullControl }
        let snap = SessionSnapshot(
            sessionId: "sess-mock-1",
            phase: .streaming,
            targetEndpoint: request.ticketOrEndpoint,
            remoteHostName: request.deviceName,
            grantedFullControl: fullCtrl,
            interactionMode: fullCtrl ? request.initialInteractionMode : .viewOnly,
            qualityPreset: request.qualityPreset,
            targetFps: request.targetFps,
            displays: [RemoteDisplayItem(id: 0, name: "显示屏 1", width: 1920, height: 1080)],
            telemetry: SessionTelemetrySnapshot(pathKind: .directLan, rttMs: 9, fps: 60, codecName: "HEVC", hwAccelerated: true),
            authKind: request.authKind
        )
        let client = MockRemoteSessionClient(initialSnapshot: snap, callbacks: callbacks)
        lock.withLock { lastSessionClient = client }
        callbacks.onSnapshotChanged(snap)
        return client
    }

    public func disconnectAllSessions(reason: String) async {}
    public func listRemoteApps(target: ToolLaunchTarget) async throws -> [RemoteAppItem] { mockRemoteApps }
    public func launchRemoteApp(target: ToolLaunchTarget, app: RemoteAppItem) async throws {
        lock.withLock {
            lastLaunchedAppTarget = target
            lastLaunchedApp = app
        }
    }

    public func checkLocalTcpPort(_ preferredPort: Int) -> LocalPortCheckResult {
        if preferredPort < PortForwardValidator.minUnprivilegedLocalPort {
            let s = PortForwardPreset.defaultSuggestedLocalPort(for: preferredPort)
            return LocalPortCheckResult(requestedPort: preferredPort, available: false, suggestedPort: s, reason: "特权端口")
        }
        return LocalPortCheckResult(requestedPort: preferredPort, available: true, suggestedPort: preferredPort)
    }

    public func openTerminalClient(target: ToolLaunchTarget, callbacks: TerminalClientCallbacks) async throws -> any TerminalClientProtocol {
        let c = MockTerminalClient(callbacks: callbacks)
        lock.withLock {
            openTerminalCallCount += 1
            lastTerminalClient = c
        }
        return c
    }

    public func openFileTransferClient(target: ToolLaunchTarget, onUpdated: @escaping @Sendable ([FileTransferTaskItem]) -> Void) async throws -> any FileTransferClientProtocol {
        let c = MockFileTransferClient(onUpdated: onUpdated)
        c.simulateInitialDownloadFailure = simulateInitialDownloadFailure
        lock.withLock {
            openFileTransferCallCount += 1
            lastTransferClient = c
        }
        return c
    }

    public func openPortForwardClient(target: ToolLaunchTarget, onUpdated: @escaping @Sendable ([PortForwardTunnelItem]) -> Void) async throws -> any PortForwardClientProtocol {
        let c = MockPortForwardClient(onUpdated: onUpdated)
        lock.withLock {
            openPortForwardCallCount += 1
            lastPortForwardClient = c
        }
        return c
    }

    private static func mockError(_ message: String) -> NSError {
        NSError(domain: "MockBackend", code: 500, userInfo: [NSLocalizedDescriptionKey: message])
    }
}
