// @author kongweiguang

import Foundation

/// Mock 的账号、同步与设置端口独立成扩展，避免运行时测试桩文件持续膨胀。
extension MockMobileBackend {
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

    public func logoutAccount() async throws -> AccountLogoutResult {
        let handler = lock.withLock { logoutHandler }
        let result = if let handler {
            try await handler()
        } else {
            lock.withLock { mockLogoutResult }
        }
        lock.withLock {
            mockAccount = AccountSnapshot()
            mockMoreDevices = mockMoreDevices.filter(\.isLocal)
        }
        return result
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
}
