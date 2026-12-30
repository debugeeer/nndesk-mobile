// @author kongweiguang

import Foundation
import NnDeskMobileCore
import XCTest
@testable import NnDeskIOSCore

/// 同账号会话接管专项回归测试：
/// 1. `SessionFailurePresentation.from(lastError:)` 正确归类被接管文案并提示停止自动重连；
/// 2. `RemoteSessionStore` 写入 `takeoverConflict`、单次显式接管后保持持久化 `forceTakeover = false`，
///    并在 `takeoverAllowed = false` 或非 `.failed` 态忽略 `reconnectWithTakeover()`；
/// 3. 同一 `.failed` 态迟到快照保留 `takeoverConflict`，切至非 `.failed` 阶段自动清零。
final class SessionTakeoverRegressionTests: XCTestCase {
    /// 验证被接管错误文案归类为专用接管提示卡片，并明确告知已停止自动重连。
    func testSessionFailurePresentationClassifiesTakenOverNotice() {
        let reasons = [
            "会话已被您的另一台设备（Office-PC）接管",
            "当前会话已被 MacBook-Pro 接管",
        ]

        for reason in reasons {
            let presentation = SessionFailurePresentation.from(lastError: reason)
            XCTAssertTrue(presentation.isLockScreenOrAccessDenied)
            XCTAssertEqual(presentation.symbolName, "person.2.fill")
            XCTAssertEqual(presentation.title, "会话已被其他设备接管")
            XCTAssertTrue(presentation.message.contains(reason))
            XCTAssertTrue(presentation.message.contains("已停止自动重连"))
            XCTAssertNil(presentation.detail)
        }
    }

    /// 验证允许接管冲突 -> 单次 `forceTakeover = true` 接管 -> 失败后普通重连回归 `forceTakeover = false`
    /// 以及 `.streaming` 态调用 `reconnectWithTakeover()` 为空操作。
    @MainActor
    func testTakeoverConflictReconnectWithTakeoverAndPersistedRequestReset() async {
        let backend = TakeoverConnectBackend()
        let conflictReason = "当前会话正由 Office-PC 占用，确认后可接管"
        backend.enqueueConnectError(
            MobileError.SessionTakeoverConflict(
                holderName: "Office-PC",
                takeoverAllowed: true,
                reason: conflictReason
            )
        )
        backend.enqueueConnectError(MobileError.Network(reason: "接管重连网络超时"))

        let store = RemoteSessionStore(backend: backend)
        let connected = await store.connect(
            SessionConnectRequest(ticketOrEndpoint: "ep-takeover", deviceName: "Win11-Studio")
        )

        XCTAssertFalse(connected)
        XCTAssertEqual(store.snapshot.phase, .failed)
        XCTAssertEqual(store.snapshot.lastError, conflictReason)
        XCTAssertEqual(
            store.takeoverConflict,
            SessionTakeoverConflictInfo(
                holderName: "Office-PC",
                takeoverAllowed: true,
                reason: conflictReason
            )
        )
        XCTAssertEqual(store.lastConnectRequest?.forceTakeover, false)
        XCTAssertEqual(backend.recordedRequests.count, 1)
        XCTAssertEqual(backend.recordedRequests[0].forceTakeover, false)

        // 用户显式确认接管：本次请求携带 forceTakeover = true，但持久化重连请求必须保持 false。
        await store.reconnectWithTakeover()
        XCTAssertEqual(backend.recordedRequests.count, 2)
        XCTAssertEqual(backend.recordedRequests[1].forceTakeover, true)
        XCTAssertEqual(store.lastConnectRequest?.forceTakeover, false)
        XCTAssertEqual(store.snapshot.phase, .failed)
        XCTAssertNil(store.takeoverConflict)

        // 接管失败后点击普通「重新连接」，绝不得隐式携带 forceTakeover = true。
        await store.reconnect()
        XCTAssertEqual(backend.recordedRequests.count, 3)
        XCTAssertEqual(backend.recordedRequests[2].forceTakeover, false)
        XCTAssertEqual(store.snapshot.phase, .streaming)
        XCTAssertNil(store.takeoverConflict)

        // 非 `.failed` 态调用 `reconnectWithTakeover()` 必须为空操作。
        await store.reconnectWithTakeover()
        XCTAssertEqual(backend.recordedRequests.count, 3)

        await store.disconnect()
    }

    /// 验证被控端策略拒绝接管（`takeoverAllowed = false`）时，调用 `reconnectWithTakeover()` 不发起重连。
    @MainActor
    func testReconnectWithTakeoverIsNoOpWhenPolicyDisallowsTakeover() async {
        let backend = TakeoverConnectBackend()
        let deniedReason = "当前占用交互桌面的会话不属于同账号受信任设备，禁止抢占"
        backend.enqueueConnectError(
            MobileError.SessionTakeoverConflict(
                holderName: "Guest-PC",
                takeoverAllowed: false,
                reason: deniedReason
            )
        )

        let store = RemoteSessionStore(backend: backend)
        let connected = await store.connect(
            SessionConnectRequest(ticketOrEndpoint: "ep-denied", deviceName: "Win11-Studio")
        )

        XCTAssertFalse(connected)
        XCTAssertEqual(store.snapshot.phase, .failed)
        XCTAssertEqual(
            store.takeoverConflict,
            SessionTakeoverConflictInfo(
                holderName: "Guest-PC",
                takeoverAllowed: false,
                reason: deniedReason
            )
        )

        await store.reconnectWithTakeover()
        XCTAssertEqual(backend.recordedRequests.count, 1)
        XCTAssertEqual(store.snapshot.phase, .failed)
        XCTAssertEqual(store.takeoverConflict?.takeoverAllowed, false)
    }

    /// 验证同一 `.failed` 态迟到快照保留 `takeoverConflict`，切至 `.connecting`/`.streaming`/`.closed` 自动清零。
    @MainActor
    func testLateFailedSnapshotPreservesTakeoverConflictAndOtherPhasesClearIt() async {
        let backend = TakeoverConnectBackend()
        let conflictReason = "当前会话正由 Office-PC 占用，确认后可接管"
        let expectedConflict = SessionTakeoverConflictInfo(
            holderName: "Office-PC",
            takeoverAllowed: true,
            reason: conflictReason
        )
        backend.enqueueConnectError(
            MobileError.SessionTakeoverConflict(
                holderName: "Office-PC",
                takeoverAllowed: true,
                reason: conflictReason
            )
        )

        let store = RemoteSessionStore(backend: backend)
        _ = await store.connect(SessionConnectRequest(ticketOrEndpoint: "ep-late-failed"))
        XCTAssertEqual(store.snapshot.phase, .failed)
        XCTAssertEqual(store.takeoverConflict, expectedConflict)

        // 同一 `.failed` 态收到迟到 `.failed` 快照：保留接管冲突详情供用户确认。
        store.applyIncomingSnapshot(SessionSnapshot(phase: .failed, lastError: conflictReason))
        XCTAssertEqual(store.snapshot.phase, .failed)
        XCTAssertEqual(store.takeoverConflict, expectedConflict)

        // 切至 `.connecting` / `.streaming` / `.closed` 均立即清零。
        store.applyIncomingSnapshot(SessionSnapshot(phase: .connecting))
        XCTAssertEqual(store.snapshot.phase, .connecting)
        XCTAssertNil(store.takeoverConflict)

        // 从非 `.failed` 态切入 `.failed` 时不得保留残留的 `takeoverConflict`。
        store.takeoverConflict = expectedConflict
        store.applyIncomingSnapshot(SessionSnapshot(phase: .failed, lastError: "连接超时"))
        XCTAssertEqual(store.snapshot.phase, .failed)
        XCTAssertNil(store.takeoverConflict)

        store.snapshot = SessionSnapshot(phase: .failed, lastError: conflictReason)
        store.takeoverConflict = expectedConflict
        store.applyIncomingSnapshot(SessionSnapshot(phase: .streaming))
        XCTAssertEqual(store.snapshot.phase, .streaming)
        XCTAssertNil(store.takeoverConflict)

        store.snapshot = SessionSnapshot(phase: .failed, lastError: conflictReason)
        store.takeoverConflict = expectedConflict
        store.applyIncomingSnapshot(SessionSnapshot(phase: .closed))
        XCTAssertEqual(store.snapshot.phase, .closed)
        XCTAssertNil(store.takeoverConflict)
    }
}

/// 包装 `MockMobileBackend` 的测试专用后端，用于记录每次建链参数并按序注入 `MobileError`。
private final class TakeoverConnectBackend: MobileBackendProtocol, @unchecked Sendable {
    private let lock = NSLock()
    private let base = MockMobileBackend()
    private var queuedErrors: [any Error] = []
    private var requests: [SessionConnectRequest] = []

    var recordedRequests: [SessionConnectRequest] {
        lock.withLock { requests }
    }

    /// 预置下一次 `connectSession` 抛出的结构化错误，队列耗尽后透传给 `MockMobileBackend`。
    func enqueueConnectError(_ error: any Error) {
        lock.withLock { queuedErrors.append(error) }
    }

    func localEndpointId() -> String { base.localEndpointId() }
    func cacheDirPath() -> String { base.cacheDirPath() }
    func notifyNetworkChanged() { base.notifyNetworkChanged() }
    func setLanDiscoveryEnabled(_ enabled: Bool) { base.setLanDiscoveryEnabled(enabled) }
    func listDevices() throws -> [DeviceItem] { try base.listDevices() }
    func listMoreDevices() throws -> [DeviceInfoItemUI] { try base.listMoreDevices() }
    func loadDeviceSnapshotAsync() async throws -> DeviceSnapshot { try await base.loadDeviceSnapshotAsync() }
    func parseAssistInput(_ rawText: String) -> ParsedAssistTicket { base.parseAssistInput(rawText) }
    func listRecentPeers() -> [RecentPeerItem] { base.listRecentPeers() }
    func saveRecentPeer(endpointId: String, displayName: String, ticketOrId: String, os: DeviceOsKind, starred: Bool?) throws -> [RecentPeerItem] {
        try base.saveRecentPeer(endpointId: endpointId, displayName: displayName, ticketOrId: ticketOrId, os: os, starred: starred)
    }
    func removeRecentPeer(endpointId: String) throws -> [RecentPeerItem] { try base.removeRecentPeer(endpointId: endpointId) }
    func clearRecentPeers() throws { try base.clearRecentPeers() }
    func renameDevice(deviceId: String, newName: String) async throws -> DeviceItem {
        try await base.renameDevice(deviceId: deviceId, newName: newName)
    }
    func renameLocalDevice(newName: String) async throws -> String {
        try await base.renameLocalDevice(newName: newName)
    }
    func setDeviceFavorite(deviceId: String, favorite: Bool) async throws -> DeviceItem {
        try await base.setDeviceFavorite(deviceId: deviceId, favorite: favorite)
    }
    func configureDeviceWol(deviceId: String, macAddress: String?, broadcastAddr: String?, port: Int?) async throws -> DeviceItem {
        try await base.configureDeviceWol(deviceId: deviceId, macAddress: macAddress, broadcastAddr: broadcastAddr, port: port)
    }
    func wakeDevice(deviceId: String) async throws { try await base.wakeDevice(deviceId: deviceId) }
    func deleteDevice(deviceId: String) async throws -> Bool { try await base.deleteDevice(deviceId: deviceId) }
    func probeServer(serverUrl: String) async throws -> ServerProbeSnapshot { try await base.probeServer(serverUrl: serverUrl) }
    func loginAccount(serverUrl: String, username: String, password: String) async throws -> AccountSnapshot {
        try await base.loginAccount(serverUrl: serverUrl, username: username, password: password)
    }
    func registerAccount(serverUrl: String, username: String, password: String, inviteCode: String?) async throws -> AccountSnapshot {
        try await base.registerAccount(serverUrl: serverUrl, username: username, password: password, inviteCode: inviteCode)
    }
    func logoutAccount() async throws -> AccountLogoutResult { try await base.logoutAccount() }
    func syncAccountDevices() async throws -> [DeviceItem] { try await base.syncAccountDevices() }
    func refreshAccountHeartbeatAndDevices() async throws -> [DeviceItem] { try await base.refreshAccountHeartbeatAndDevices() }
    func accountSnapshot() -> AccountSnapshot { base.accountSnapshot() }
    func loadSettings() -> AppPreferences { base.loadSettings() }
    func saveSettings(_ settings: AppPreferences) throws -> AppPreferences { try base.saveSettings(settings) }
    func exportDiagnosticLogs() -> String { base.exportDiagnosticLogs() }

    func connectSession(
        request: SessionConnectRequest,
        callbacks: RemoteSessionCallbacks
    ) async throws -> any RemoteSessionClientProtocol {
        let scriptedError: (any Error)? = lock.withLock {
            requests.append(request)
            return queuedErrors.isEmpty ? nil : queuedErrors.removeFirst()
        }
        if let scriptedError {
            throw scriptedError
        }
        return try await base.connectSession(request: request, callbacks: callbacks)
    }

    func disconnectAllSessions(reason: String) async { await base.disconnectAllSessions(reason: reason) }
    func listRemoteApps(target: ToolLaunchTarget) async throws -> [RemoteAppItem] { try await base.listRemoteApps(target: target) }
    func listRemoteAppsV2(target: ToolLaunchTarget) async throws -> [RemoteAppItem] { try await base.listRemoteAppsV2(target: target) }
    func filterRemoteApps(_ apps: [RemoteAppItem], query: String) -> [RemoteAppItem] { base.filterRemoteApps(apps, query: query) }
    func launchRemoteApp(target: ToolLaunchTarget, app: RemoteAppItem) async throws { try await base.launchRemoteApp(target: target, app: app) }
    func diagnoseSessionLink(sessionHandle: Int64) async throws -> LinkDiagnosisSnapshot {
        try await base.diagnoseSessionLink(sessionHandle: sessionHandle)
    }
    func diagnoseDeviceLink(target: ToolLaunchTarget) async throws -> LinkDiagnosisSnapshot {
        try await base.diagnoseDeviceLink(target: target)
    }
    func diagnoseLocalLink() async throws -> LinkDiagnosisSnapshot { try await base.diagnoseLocalLink() }
    func checkLocalTcpPort(_ preferredPort: Int) -> LocalPortCheckResult { base.checkLocalTcpPort(preferredPort) }
    func openTerminalClient(target: ToolLaunchTarget, callbacks: TerminalClientCallbacks) async throws -> any TerminalClientProtocol {
        try await base.openTerminalClient(target: target, callbacks: callbacks)
    }
    func openFileTransferClient(
        target: ToolLaunchTarget,
        onUpdated: @escaping @Sendable ([FileTransferTaskItem]) -> Void
    ) async throws -> any FileTransferClientProtocol {
        try await base.openFileTransferClient(target: target, onUpdated: onUpdated)
    }
    func openPortForwardClient(
        target: ToolLaunchTarget,
        onUpdated: @escaping @Sendable ([PortForwardTunnelItem]) -> Void
    ) async throws -> any PortForwardClientProtocol {
        try await base.openPortForwardClient(target: target, onUpdated: onUpdated)
    }
}
