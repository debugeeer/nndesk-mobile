// @author kongweiguang

import Foundation
import XCTest
@testable import NnDeskIOSCore

final class DeviceSyncAndMoreViewModelsTests: XCTestCase {
    /// 无远端受控电脑时，「更多」只读投影仍必须保留本机主控设备。
    @MainActor
    func testMoreDevicesKeepsLocalPhoneWithZeroRemoteHosts() throws {
        let mock = MockMobileBackend(devices: [])
        let store = ConsoleStore(backend: mock)

        XCTAssertTrue(store.devices.isEmpty)
        XCTAssertEqual(store.moreDevices.count, 1)
        let local = try XCTUnwrap(store.moreDevices.first)
        XCTAssertTrue(local.isLocal)
        XCTAssertEqual(local.kind, .localController)
        XCTAssertEqual(local.endpointId, mock.mockEndpointId)
        XCTAssertEqual(local.platformLabel, "iOS")
        XCTAssertFalse(local.kindLabel.isEmpty)

        // 刷新后仍保持本机条目，不因远端主机列表为空而消失。
        store.refreshMoreDevices()
        XCTAssertEqual(store.moreDevices.map(\.endpointId), [mock.mockEndpointId])
    }

    /// 切换账号或登出后必须清除旧账号远端主控条目，并关闭已失效设备的只读信息弹窗。
    @MainActor
    func testAccountSwitchAndLogoutClearStaleControllersAndSelectedDeviceInfo() async throws {
        let local = DeviceInfoItemUI(
            endpointId: "local-phone",
            name: "nnDesk iOS",
            kind: .localController,
            platform: "ios",
            online: true,
            lastSeenUnixSecs: 100,
            relayUrl: nil,
            directAddrs: [],
            isLocal: true
        )
        let aliceController = DeviceInfoItemUI(
            endpointId: "alice-mac-controller",
            name: "Alice 的 Mac",
            kind: .desktopController,
            platform: "macos",
            online: true,
            lastSeenUnixSecs: 200,
            relayUrl: nil,
            directAddrs: [],
            isLocal: false
        )
        let bobController = DeviceInfoItemUI(
            endpointId: "bob-browser-controller",
            name: "Bob 的浏览器",
            kind: .browserController,
            platform: "web",
            online: true,
            lastSeenUnixSecs: 300,
            relayUrl: "https://relay.example.com",
            directAddrs: [],
            isLocal: false
        )

        let mock = MockMobileBackend(devices: [])
        mock.mockEndpointId = local.endpointId
        mock.mockAccount = AccountSnapshot(
            signedIn: true,
            username: "alice",
            serverUrl: "https://cloud.example.com",
            syncSummary: "已同步",
            syncedHostCount: 0
        )
        mock.mockMoreDevices = [local, aliceController]

        let store = ConsoleStore(backend: mock)
        XCTAssertEqual(store.moreDevices, [local, aliceController])
        store.selectedDeviceInfo = aliceController

        // 账号切换：后端投影换成 Bob 的设备，旧账号主控必须消失并关闭弹窗选中项。
        mock.mockAccount = AccountSnapshot(
            signedIn: true,
            username: "bob",
            serverUrl: "https://cloud.example.com",
            syncSummary: "已同步",
            syncedHostCount: 0
        )
        mock.mockMoreDevices = [local, bobController]
        store.refreshAccountSnapshot()

        XCTAssertEqual(store.moreDevices, [local, bobController])
        XCTAssertNil(store.selectedDeviceInfo)
        XCTAssertFalse(store.moreDevices.contains { $0.endpointId == aliceController.endpointId })

        // 登出：仅保留本机条目，并清空当前选中的远端主控弹窗。
        store.selectedDeviceInfo = bobController
        let loggedOut = await store.logoutAccount()
        XCTAssertTrue(loggedOut)
        XCTAssertEqual(store.moreDevices, [local])
        XCTAssertNil(store.selectedDeviceInfo)
        XCTAssertFalse(store.account.signedIn)
    }

    /// 远端解绑失败不改写本机已退出的事实，但必须显示准确警告而非成功文案。
    @MainActor
    func testLogoutRemoteFailureKeepsLocalExitAndShowsUnconfirmedWarning() async {
        let mock = MockMobileBackend()
        mock.mockAccount = AccountSnapshot(
            signedIn: true,
            username: "alice",
            serverUrl: "https://cloud.example.com",
            syncSummary: "已同步",
            syncedHostCount: 0
        )
        mock.mockLogoutResult = AccountLogoutResult(
            localCleared: true,
            remoteUnbindAttempted: true,
            remoteUnbindSucceeded: false,
            remoteUnbindError: "DELETE 500",
            tokenLogoutAttempted: true,
            tokenLogoutSucceeded: false,
            tokenLogoutError: "offline"
        )
        let store = ConsoleStore(backend: mock)
        var toasts: [(text: String, style: ToastStyle)] = []
        store.onToast = { text, style in
            toasts.append((text, style))
        }

        let loggedOut = await store.logoutAccount()

        XCTAssertFalse(loggedOut)
        XCTAssertFalse(store.account.signedIn)
        let message = store.accountError ?? ""
        XCTAssertTrue(message.hasPrefix("本机已退出，远端免密信任撤销尚未确认"))
        XCTAssertTrue(message.contains("远端令牌注销尚未确认"))
        XCTAssertTrue(message.contains("DELETE 500"))
        XCTAssertFalse(message.contains("已从服务端解绑"))
        XCTAssertEqual(toasts.last?.text, message)
        XCTAssertEqual(toasts.last?.style, .warning)
    }

    /// 手动同步的服务端成功与本地刷新失败必须分开反馈，保留重新加载入口。
    @MainActor
    func testManualSyncDistinguishesServerSuccessFromLocalReloadFailure() async {
        let mock = MockMobileBackend()
        mock.mockAccount = AccountSnapshot(
            signedIn: true,
            username: "alice",
            serverUrl: "https://cloud.example.com",
            syncSummary: "已同步",
            syncedHostCount: 0
        )
        let store = ConsoleStore(backend: mock)
        await waitUntil { mock.loadDeviceSnapshotCallCount == 1 }
        mock.loadDeviceSnapshotHandler = { @Sendable in
            throw MockMobileBackend.mockError("device database load failed")
        }
        var toasts: [(text: String, style: ToastStyle)] = []
        store.onToast = { text, style in
            toasts.append((text, style))
        }

        await store.syncAccountDevices()

        let expected = "服务端同步完成，但本地列表刷新失败，请稍后重试"
        XCTAssertEqual(store.accountError, expected)
        XCTAssertEqual(toasts.last?.text, expected)
        XCTAssertEqual(toasts.last?.style, .warning)
        XCTAssertTrue(store.account.signedIn)
    }

    /// 只读设备信息标签必须为可读中文并覆盖全部 UniFFI 枚举分支。
    func testDeviceInfoLabelsAndReadOnlyShape() {
        XCTAssertEqual(DeviceInfoKindUI.localHost.kindLabel, "本机主机")
        XCTAssertEqual(DeviceInfoKindUI.localController.kindLabel, "本机主控端")
        XCTAssertEqual(DeviceInfoKindUI.mobileController.kindLabel, "移动端主控")
        XCTAssertEqual(DeviceInfoKindUI.desktopController.kindLabel, "桌面端主控")
        XCTAssertEqual(DeviceInfoKindUI.browserController.kindLabel, "浏览器主控")
        XCTAssertEqual(DeviceInfoKindUI.unknownController.kindLabel, "未知主控端")

        func item(platform: String) -> DeviceInfoItemUI {
            DeviceInfoItemUI(
                endpointId: "ep-1",
                name: "设备",
                kind: .mobileController,
                platform: platform,
                online: true,
                lastSeenUnixSecs: 1,
                relayUrl: nil,
                directAddrs: [],
                isLocal: false
            )
        }

        XCTAssertEqual(item(platform: "ios").platformLabel, "iOS")
        XCTAssertEqual(item(platform: "android").platformLabel, "Android")
        XCTAssertEqual(item(platform: "windows").platformLabel, "Windows")
        XCTAssertEqual(item(platform: "macos").platformLabel, "macOS")
        XCTAssertEqual(item(platform: "linux").platformLabel, "Linux")
        XCTAssertEqual(item(platform: "web").platformLabel, "浏览器")
        XCTAssertEqual(item(platform: "").platformLabel, "未知平台")

        // 只读视图模型不得暴露 deviceId 字段。
        let mirroredLabels = Set(Mirror(reflecting: item(platform: "ios")).children.compactMap(\.label))
        XCTAssertFalse(mirroredLabels.contains("deviceId"))
    }

    /// 服务端优先写回失败时必须返回真实错误并保留上一次已提交状态，绝不弹出成功提示。
    @MainActor
    func testMutationFailurePropagatesErrorAndRetainsPreviousState() async {
        let original = DeviceItem(
            deviceId: "dev-mut-1",
            name: "旧名称",
            endpointId: "ep-mut-1",
            shortEndpointId: "ep-mut",
            os: .windows,
            status: .online,
            discoverySource: .saved,
            favorite: false,
            lanAddresses: [],
            relayUrl: nil,
            hasWol: false,
            wolMac: nil,
            wolBroadcast: nil,
            wolPort: nil,
            sameAccountTrusted: true,
            lastSeenUnixSecs: 123
        )
        let mock = MockMobileBackend(devices: [original])
        let store = ConsoleStore(backend: mock)
        for _ in 0..<200 where store.devices != [original] {
            await Task.yield()
        }
        XCTAssertEqual(store.devices, [original])
        var toasts: [(text: String, style: ToastStyle)] = []
        store.onToast = { text, style in
            toasts.append((text, style))
        }

        mock.renameFailureError = "服务端拒绝重命名"
        let renamed = await store.renameDevice(deviceId: original.deviceId, newName: "新名称")
        XCTAssertFalse(renamed)
        XCTAssertEqual(store.device(byId: original.deviceId)?.name, "旧名称")
        XCTAssertEqual(toasts.last?.text, "服务端拒绝重命名")
        XCTAssertEqual(toasts.last?.style, .error)
        XCTAssertFalse(toasts.contains { $0.style == .success })

        toasts.removeAll()
        mock.favoriteFailureError = "收藏写回失败"
        let favorited = await store.toggleFavorite(deviceId: original.deviceId)
        XCTAssertFalse(favorited)
        XCTAssertEqual(store.device(byId: original.deviceId)?.favorite, false)
        XCTAssertEqual(toasts.last?.text, "收藏写回失败")
        XCTAssertEqual(toasts.last?.style, .error)
        XCTAssertFalse(toasts.contains { $0.style == .success })

        toasts.removeAll()
        mock.wolFailureError = "WoL 配置写回失败"
        let wolSaved = await store.configureWol(
            deviceId: original.deviceId,
            macAddress: "AA:BB:CC:DD:EE:FF",
            broadcastAddr: "255.255.255.255",
            port: 9
        )
        XCTAssertFalse(wolSaved)
        let afterWolFailure = store.device(byId: original.deviceId)
        XCTAssertEqual(afterWolFailure?.hasWol, false)
        XCTAssertNil(afterWolFailure?.wolMac)
        XCTAssertNil(afterWolFailure?.wolBroadcast)
        XCTAssertNil(afterWolFailure?.wolPort)
        XCTAssertEqual(toasts.last?.text, "WoL 配置写回失败")
        XCTAssertEqual(toasts.last?.style, .error)
        XCTAssertFalse(toasts.contains { $0.style == .success })

        toasts.removeAll()
        mock.deleteFailureError = "删除写回失败"
        let deleted = await store.deleteDevice(deviceId: original.deviceId)
        XCTAssertFalse(deleted)
        XCTAssertNotNil(store.device(byId: original.deviceId))
        XCTAssertEqual(toasts.last?.text, "删除写回失败")
        XCTAssertEqual(toasts.last?.style, .error)
        XCTAssertFalse(toasts.contains { $0.style == .success })
    }

    /// 前台心跳同步：瞬时网络失败保持静默，且并发触发时只允许一次在途请求。
    @MainActor
    func testHeartbeatRefreshSilentOnTransientFailureAndGuardsOverlap() async throws {
        let mock = MockMobileBackend(devices: [])
        mock.mockAccount = AccountSnapshot(
            signedIn: true,
            username: "alice",
            serverUrl: "https://cloud.example.com",
            syncSummary: "已同步",
            syncedHostCount: 0
        )
        let store = ConsoleStore(backend: mock)

        mock.refreshHeartbeatFailureError = "瞬时网络抖动"
        await store.refreshAccountHeartbeatAndDevices()
        XCTAssertEqual(mock.refreshHeartbeatCallCount, 1)
        XCTAssertNil(store.accountError)
        XCTAssertNil(store.selectedDeviceInfo)

        let callsBefore = mock.refreshHeartbeatCallCount
        mock.refreshHeartbeatFailureError = nil
        mock.refreshHeartbeatHandler = {
            try await Task.sleep(for: .milliseconds(80))
            return []
        }
        let first = Task { @MainActor in
            await store.refreshAccountHeartbeatAndDevices()
        }
        try await Task.sleep(for: .milliseconds(15))
        await store.refreshAccountHeartbeatAndDevices()
        await first.value
        XCTAssertEqual(mock.refreshHeartbeatCallCount, callsBefore + 1)
    }
}
