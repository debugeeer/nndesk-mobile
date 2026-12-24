// @author kongweiguang

import Foundation
import NnDeskMobileCore
import XCTest
@testable import NnDeskIOSCore

final class WaveCDeviceSnapshotAndRenameTests: XCTestCase {
    /// 异步设备快照刷新：在途等待不阻塞主线程，新代次结果胜出，并同步校正「更多」选中状态。
    @MainActor
    func testAsyncSnapshotRefreshUpdatesListsAndReconcilesSelection() async throws {
        let local = DeviceInfoItemUI(
            endpointId: "local-1",
            name: "nnDesk iOS",
            kind: .localController,
            platform: "ios",
            online: true,
            lastSeenUnixSecs: 1,
            isLocal: true
        )
        let oldController = DeviceInfoItemUI(
            endpointId: "ctrl-old",
            name: "旧主控",
            kind: .desktopController,
            platform: "macos",
            online: true,
            lastSeenUnixSecs: 2,
            isLocal: false
        )
        let newController = DeviceInfoItemUI(
            endpointId: "ctrl-new",
            name: "新主控",
            kind: .browserController,
            platform: "web",
            online: true,
            lastSeenUnixSecs: 3,
            isLocal: false
        )
        let host = DeviceItem(
            deviceId: "host-1",
            name: "主机",
            endpointId: "ep-host-1",
            shortEndpointId: "ep-host"
        )
        let refreshedHost = DeviceItem(
            deviceId: "host-1",
            name: "已刷新主机",
            endpointId: "ep-host-1",
            shortEndpointId: "ep-host",
            status: .online
        )

        let mock = MockMobileBackend(devices: [host])
        mock.mockMoreDevices = [local, oldController]
        let store = ConsoleStore(backend: mock)
        await waitUntil { mock.loadDeviceSnapshotCallCount == 1 && store.devices == [host] }
        let initialSnapshotCalls = mock.loadDeviceSnapshotCallCount
        store.selectedDeviceInfo = oldController
        XCTAssertEqual(store.selectedMoreEndpointId, oldController.endpointId)

        let gate = TestGate<DeviceSnapshot>()
        let calls = CallCounter()
        mock.loadDeviceSnapshotHandler = { @Sendable in
            let count = await calls.next()
            if count == 1 {
                return try await gate.suspend()
            }
            return DeviceSnapshot(devices: [refreshedHost], moreDevices: [local, newController])
        }

        let firstRequest = Task { @MainActor in
            await store.refreshLocalDevicesOnly()
        }
        await waitForGate(gate)

        // 首次快照仍在挂起：主线程可继续执行，旧状态尚未被污染。
        XCTAssertEqual(store.devices, [host])
        XCTAssertEqual(store.moreDevices, [local, oldController])
        XCTAssertEqual(store.selectedMoreEndpointId, oldController.endpointId)

        await store.refreshLocalDevicesOnly()
        XCTAssertEqual(store.devices, [refreshedHost])
        XCTAssertEqual(store.moreDevices, [local, newController])
        XCTAssertNil(store.selectedDeviceInfo)
        XCTAssertNil(store.selectedMoreEndpointId)

        // 释放迟到的旧请求：代次校验必须丢弃旧快照，不得覆盖更新后的列表。
        await gate.resume(with: DeviceSnapshot(devices: [host], moreDevices: [local, oldController]))
        await firstRequest.value
        XCTAssertEqual(store.devices, [refreshedHost])
        XCTAssertEqual(store.moreDevices, [local, newController])
        XCTAssertEqual(mock.loadDeviceSnapshotCallCount, initialSnapshotCalls + 2)
    }

    /// P0-A：跨模块更新重命名草稿时自动清除旧错误，不再直接写 internal(set) errorMessage。
    @MainActor
    func testRenameFormStateUpdateDraftClearsErrorMessage() async {
        let form = RenameFormState(initialName: "旧名称")
        form.updateDraft("新名称")
        XCTAssertEqual(form.draft, "新名称")
        XCTAssertNil(form.errorMessage)

        let failed = await form.submit { _ in
            throw NSError(domain: "Test", code: 1, userInfo: [NSLocalizedDescriptionKey: "保存失败"])
        }
        XCTAssertNil(failed)
        XCTAssertEqual(form.errorMessage, "保存失败")

        form.updateDraft("更新后的名称")
        XCTAssertEqual(form.draft, "更新后的名称")
        XCTAssertNil(form.errorMessage)

        form.updateDraft("   ")
        let invalid = await form.submit { _ in "unused" }
        XCTAssertNil(invalid)
        XCTAssertNotNil(form.errorMessage)
        form.clearError()
        XCTAssertNil(form.errorMessage)
    }

    /// P1-C：bindBackend 必须通过异步快照加载初始设备，绝不调用同步 listDevices。
    @MainActor
    func testBindBackendLoadsInitialDevicesViaAsyncSnapshotWithoutSyncListDevices() async throws {
        let local = DeviceInfoItemUI(
            endpointId: "local-bind",
            name: "nnDesk iOS",
            kind: .localController,
            platform: "ios",
            online: true,
            lastSeenUnixSecs: 1,
            isLocal: true
        )
        let host = DeviceItem(
            deviceId: "host-bind",
            name: "异步主机",
            endpointId: "ep-host-bind",
            shortEndpointId: "ep-host"
        )
        let mock = MockMobileBackend(devices: [host])
        mock.mockMoreDevices = [local]
        let store = ConsoleStore(backend: mock)

        XCTAssertEqual(mock.listDevicesCallCount, 0)
        await waitUntil { mock.loadDeviceSnapshotCallCount == 1 && store.devices == [host] }
        XCTAssertEqual(store.devices, [host])
        XCTAssertEqual(store.moreDevices, [local])
        XCTAssertEqual(mock.listDevicesCallCount, 0, "bindBackend 不得同步调用 listDevices()") 
        XCTAssertEqual(mock.loadDeviceSnapshotCallCount, 1)
    }

    /// P1-C：登录/登出/刷新推进会话代次后，迟到的初始快照必须被丢弃。
    @MainActor
    func testBindBackendDiscardsStaleInitialSnapshotAfterAccountChange() async throws {
        let gate = TestGate<DeviceSnapshot>()
        let staleHost = DeviceItem(
            deviceId: "host-stale",
            name: "旧账号主机",
            endpointId: "ep-stale",
            shortEndpointId: "ep-stale"
        )
        let mock = MockMobileBackend(devices: [staleHost])
        mock.mockAccount = AccountSnapshot(
            signedIn: true,
            username: "alice",
            serverUrl: "https://cloud.example.com",
            syncSummary: "已同步",
            syncedHostCount: 1
        )
        mock.loadDeviceSnapshotHandler = { @Sendable in
            try await gate.suspend()
        }
        let store = ConsoleStore(backend: mock)
        await waitForGate(gate)

        mock.mockAccount = AccountSnapshot(
            signedIn: true,
            username: "bob",
            serverUrl: "https://cloud.example.com",
            syncSummary: "已同步",
            syncedHostCount: 0
        )
        store.refreshAccountSnapshot()
        await gate.resume(with: DeviceSnapshot(devices: [staleHost], moreDevices: []))
        for _ in 0..<20 { await Task.yield() }

        XCTAssertTrue(store.devices.isEmpty, "旧账号的初始快照不得回填到新会话")
    }

    /// P0-F：普通偏好保存沿用权威设备名，快照刷新同步 settings.deviceName。
    @MainActor
    func testPreferenceSavePreservesAuthoritativeDeviceNameAndSyncsSettings() async {
        let mock = MockMobileBackend()
        XCTAssertEqual(mock.loadSettings().deviceName, "nnDesk iOS")
        let local = DeviceInfoItemUI(
            endpointId: mock.mockEndpointId,
            name: "服务端权威名",
            kind: .localController,
            platform: "ios",
            online: true,
            lastSeenUnixSecs: 1,
            isLocal: true
        )
        mock.mockMoreDevices = [local]
        mock.mockSettings.deviceName = "陈旧本地名"
        let store = ConsoleStore(backend: mock)

        XCTAssertEqual(store.localDeviceName, "服务端权威名")
        XCTAssertEqual(store.settings.deviceName, "服务端权威名")

        store.updateSettings { $0.themeMode = .dark }
        XCTAssertEqual(store.settings.themeMode, .dark)
        XCTAssertEqual(store.settings.deviceName, "服务端权威名")
        XCTAssertEqual(store.localDeviceName, "服务端权威名")

        mock.mockMoreDevices = [local.replacingName("服务端新权威名")]
        store.refreshMoreDevices()
        XCTAssertEqual(store.settings.deviceName, "服务端新权威名")
        XCTAssertEqual(store.localDeviceName, "服务端新权威名")

        mock.mockMoreDevices = [local.replacingName("快照刷新权威名")]
        await store.reloadDeviceSnapshot()
        XCTAssertEqual(store.settings.deviceName, "快照刷新权威名")
        XCTAssertEqual(store.localDeviceName, "快照刷新权威名")
    }

    /// P0-F：所有设备写操作遇到 401 都统一刷新账号快照、清理陈旧主机/更多投影并提示重新登录。
    @MainActor
    func testDeviceMutationAuthFailureUsesUnifiedSessionExpiryCleanup() async {
        enum MutationCase: CaseIterable {
            case rename, favorite, configureWol, delete
        }
        for mutation in MutationCase.allCases {
            let local = DeviceInfoItemUI(
                endpointId: "local-phone",
                name: "nnDesk iOS",
                kind: .localController,
                platform: "ios",
                online: true,
                lastSeenUnixSecs: 1,
                isLocal: true
            )
            let controller = DeviceInfoItemUI(
                endpointId: "remote-controller",
                name: "远端主控",
                kind: .desktopController,
                platform: "macos",
                online: true,
                lastSeenUnixSecs: 2,
                isLocal: false
            )
            let savedHost = DeviceItem(
                deviceId: "host-saved",
                name: "账号主机",
                endpointId: "ep-saved",
                shortEndpointId: "ep-saved",
                discoverySource: .saved
            )
            let lanHost = DeviceItem(
                deviceId: "host-lan",
                name: "局域网主机",
                endpointId: "ep-lan",
                shortEndpointId: "ep-lan",
                discoverySource: .lanMdns
            )
            let mock = MockMobileBackend(devices: [savedHost, lanHost])
            mock.mockMoreDevices = [local, controller]
            mock.mockAccount = AccountSnapshot(
                signedIn: true,
                username: "alice",
                serverUrl: "https://cloud.example.com",
                syncSummary: "已同步",
                syncedHostCount: 1
            )
            let store = ConsoleStore(backend: mock)
            await waitUntil { store.devices.count == 2 }
            store.selectedDeviceInfo = controller
            var toasts: [(text: String, style: ToastStyle)] = []
            store.onToast = { text, style in
                toasts.append((text, style))
            }
            mock.mockAccount = AccountSnapshot()
            let authFailure = "401 unauthorized"
            switch mutation {
            case .rename:
                mock.renameFailureError = authFailure
                _ = await store.renameDevice(deviceId: savedHost.deviceId, newName: "被拒绝名称")
            case .favorite:
                mock.favoriteFailureError = authFailure
                _ = await store.toggleFavorite(deviceId: savedHost.deviceId)
            case .configureWol:
                mock.wolFailureError = authFailure
                _ = await store.configureWol(
                    deviceId: savedHost.deviceId,
                    macAddress: "AA:BB:CC:DD:EE:FF",
                    broadcastAddr: nil,
                    port: 9
                )
            case .delete:
                mock.deleteFailureError = authFailure
                _ = await store.deleteDevice(deviceId: savedHost.deviceId)
            }

            XCTAssertFalse(store.account.signedIn, "\(mutation) 应刷新账号快照")
            XCTAssertEqual(store.devices.map(\.deviceId), [lanHost.deviceId], "\(mutation) 应清理旧账号主机")
            XCTAssertEqual(store.moreDevices, [local], "\(mutation) 应清理远端更多投影")
            XCTAssertNil(store.selectedDeviceInfo, "\(mutation) 应关闭失效弹窗")
            XCTAssertEqual(store.accountError, "登录已过期，请重新登录")
            XCTAssertEqual(toasts.last?.text, "登录已过期，请重新登录")
            XCTAssertEqual(toasts.last?.style, .warning)
        }
    }

    /// 本机重命名：成功立即更新权威显示名；失败保留表单草稿并返回明确错误。
    @MainActor
    func testRenameLocalDeviceSuccessAndFailurePreserveDisplayAndDraft() async throws {
        let mock = MockMobileBackend()
        let store = ConsoleStore(backend: mock)
        XCTAssertEqual(store.localDeviceName, "nnDesk iOS")

        let canonical = try await store.renameLocalDevice(newName: "  Pocket Phone  ")
        XCTAssertEqual(canonical, "Pocket Phone")
        XCTAssertEqual(store.localDeviceName, "Pocket Phone")
        XCTAssertEqual(mock.loadSettings().deviceName, "Pocket Phone")
        XCTAssertTrue(store.moreDevices.filter(\.isLocal).allSatisfy { $0.name == "Pocket Phone" })

        mock.renameLocalDeviceFailureError = "服务端拒绝修改名称"
        let form = RenameFormState(initialName: store.localDeviceName)
        form.draft = "  我的新手机  "
        let result = await form.submit { newName in
            try await store.renameLocalDevice(newName: newName)
        }
        XCTAssertNil(result)
        XCTAssertEqual(form.draft, "  我的新手机  ")
        XCTAssertEqual(form.errorMessage, "服务端拒绝修改名称")
        XCTAssertFalse(form.isSubmitting)
        XCTAssertEqual(store.localDeviceName, "Pocket Phone")
        XCTAssertEqual(mock.renameLocalDeviceCallCount, 2)

        // 空串与超过 64 字符必须在前端校验阶段拦截，不调用后端且保留草稿。
        let invalid = RenameFormState(initialName: "原名")
        invalid.draft = "   "
        let blankResult = await invalid.submit { _ in
            XCTFail("空白名称不应提交到后端")
            return "unused"
        }
        XCTAssertNil(blankResult)
        XCTAssertNotNil(invalid.errorMessage)
        XCTAssertEqual(invalid.draft, "   ")

        invalid.draft = String(repeating: "名", count: 65)
        let tooLongResult = await invalid.submit { _ in
            XCTFail("超过 64 字符不应提交到后端")
            return "unused"
        }
        XCTAssertNil(tooLongResult)
        XCTAssertNotNil(invalid.errorMessage)
        XCTAssertEqual(invalid.draft.count, 65)
    }

    /// 前台周期同步收到 401：刷新账号快照、清除旧账号主机与远端「更多」投影并提示重新登录。
    @MainActor
    func testPeriodicSyncAuthFailureClearsStaleHostsAndPublishesExpiryNotice() async {
        let local = DeviceInfoItemUI(
            endpointId: "local-phone",
            name: "nnDesk iOS",
            kind: .localController,
            platform: "ios",
            online: true,
            lastSeenUnixSecs: 1,
            isLocal: true
        )
        let controller = DeviceInfoItemUI(
            endpointId: "remote-controller",
            name: "远端主控",
            kind: .desktopController,
            platform: "macos",
            online: true,
            lastSeenUnixSecs: 2,
            isLocal: false
        )
        let staleHost = DeviceItem(
            deviceId: "host-stale",
            name: "旧账号主机",
            endpointId: "ep-stale",
            shortEndpointId: "ep-stale",
            discoverySource: .saved
        )
        let lanHost = DeviceItem(
            deviceId: "lan-only",
            name: "局域网主机",
            endpointId: "ep-lan",
            shortEndpointId: "ep-lan",
            discoverySource: .lanMdns
        )

        let mock = MockMobileBackend(devices: [staleHost, lanHost])
        mock.mockEndpointId = local.endpointId
        mock.mockAccount = AccountSnapshot(
            signedIn: true,
            username: "alice",
            serverUrl: "https://cloud.example.com",
            syncSummary: "已同步",
            syncedHostCount: 1
        )
        mock.mockMoreDevices = [local, controller]
        let store = ConsoleStore(backend: mock)
        await waitUntil { store.devices.count == 2 }
        store.selectedDeviceInfo = controller
        var toasts: [(text: String, style: ToastStyle)] = []
        store.onToast = { text, style in
            toasts.append((text, style))
        }

        mock.refreshHeartbeatHandler = {
            mock.mockAccount = AccountSnapshot()
            throw MobileError.AuthFailed(reason: "token expired")
        }

        await store.refreshAccountHeartbeatAndDevices(silent: true)

        XCTAssertFalse(store.account.signedIn)
        XCTAssertEqual(store.devices.map(\.deviceId), [lanHost.deviceId])
        XCTAssertEqual(store.moreDevices, [local])
        XCTAssertNil(store.selectedDeviceInfo)
        XCTAssertEqual(store.accountError, "登录已过期，请重新登录")
        XCTAssertEqual(toasts.last?.text, "登录已过期，请重新登录")
        XCTAssertEqual(toasts.last?.style, .warning)
        XCTAssertEqual(mock.refreshHeartbeatCallCount, 1)
    }

    /// 重命名表单状态机：提交期间阻断重复提交，失败保留草稿与错误，成功回填权威名称。
    @MainActor
    func testRenameFormStateBlocksDuplicateSubmitWhilePendingAndPreservesDraftOnFailure() async {
        let gate = TestGate<String>()
        let calls = CallCounter()
        let form = RenameFormState(initialName: "旧名称")
        form.draft = "  新名称  "

        let firstSubmit = Task { @MainActor in
            await form.submit { normalized in
                _ = await calls.next()
                XCTAssertEqual(normalized, "新名称")
                return try await gate.suspend()
            }
        }
        await waitForGate(gate)

        XCTAssertTrue(form.isSubmitting)
        XCTAssertFalse(form.canSubmit)

        let duplicate = await form.submit { _ in
            XCTFail("提交中不得重复执行")
            return "不应执行"
        }
        XCTAssertNil(duplicate)
        let callCount = await calls.current
        XCTAssertEqual(callCount, 1)

        await gate.resume(with: "服务端规范名")
        let submitted = await firstSubmit.value
        XCTAssertEqual(submitted, "服务端规范名")
        XCTAssertEqual(form.draft, "服务端规范名")
        XCTAssertNil(form.errorMessage)
        XCTAssertFalse(form.isSubmitting)

        let failing = RenameFormState(initialName: "原名称")
        failing.draft = "保留草稿"
        let failed = await failing.submit { _ in
            throw NSError(domain: "Test", code: 1, userInfo: [NSLocalizedDescriptionKey: "服务端拒绝"])
        }
        XCTAssertNil(failed)
        XCTAssertEqual(failing.draft, "保留草稿")
        XCTAssertEqual(failing.errorMessage, "服务端拒绝")
        XCTAssertFalse(failing.isSubmitting)
    }

    /// 真实 FFI 链接验证：异步快照与未登录本机重命名均能返回权威名称并同步到只读投影。
    func testLiveRustAsyncSnapshotAndLocalRenameRoundTrip() async throws {
        let rootDir = FileManager.default.temporaryDirectory
            .appendingPathComponent("nndesk-wave-c-\(UUID().uuidString.prefix(8))", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: rootDir) }

        let backend = try LiveRustMobileBackend(
            filesDir: rootDir.appendingPathComponent("files", isDirectory: true).path,
            cacheDir: rootDir.appendingPathComponent("cache", isDirectory: true).path,
            deviceName: "Initial Phone",
            masterKeyStorage: InMemoryMasterKeyStorage()
        )

        let initial = try await backend.loadDeviceSnapshotAsync()
        XCTAssertTrue(initial.devices.isEmpty)
        XCTAssertEqual(initial.moreDevices.filter(\.isLocal).map(\.name), ["Initial Phone"])

        let canonical = try await backend.renameLocalDevice(newName: "  Pocket Phone  ")
        XCTAssertEqual(canonical, "Pocket Phone")
        XCTAssertEqual(backend.loadSettings().deviceName, "Pocket Phone")

        let renamed = try await backend.loadDeviceSnapshotAsync()
        XCTAssertEqual(renamed.moreDevices.filter(\.isLocal).map(\.name), ["Pocket Phone"])
    }
}

private actor CallCounter {
    private var value = 0

    func next() -> Int {
        value += 1
        return value
    }

    var current: Int { value }
}

private actor TestGate<Value: Sendable> {
    private var continuation: CheckedContinuation<Value, Error>?
    private var waiting = false

    var isWaiting: Bool { waiting }

    func suspend() async throws -> Value {
        waiting = true
        return try await withCheckedThrowingContinuation { continuation in
            self.continuation = continuation
        }
    }

    func resume(with value: Value) {
        continuation?.resume(returning: value)
        continuation = nil
    }
}

private func waitForGate<Value: Sendable>(_ gate: TestGate<Value>) async {
    for _ in 0..<400 {
        if await gate.isWaiting { return }
        await Task.yield()
    }
    XCTFail("等待异步门闩超时")
}

@MainActor
private func waitUntil(
    timeoutTicks: Int = 800,
    _ condition: @MainActor () -> Bool
) async {
    for _ in 0..<timeoutTicks {
        if condition() { return }
        await Task.yield()
    }
    XCTFail("等待异步条件超时")
}
