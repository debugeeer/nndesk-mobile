// @author kongweiguang

import Foundation
import NnDeskMobileCore
import XCTest
@testable import NnDeskIOSCore

final class DeviceSessionRegressionTests: XCTestCase {
    /// PIN 错误即使也是 AuthFailed，只要内核最新账号仍登录，就不得清理会话。
    @MainActor
    func testStructuredPinFailureWithLatestSignedInAccountDoesNotExpireSession() async {
        let host = DeviceItem(
            deviceId: "host-pin",
            name: "本地保留主机",
            endpointId: "ep-pin",
            shortEndpointId: "ep-pin",
            discoverySource: .saved
        )
        let mock = MockMobileBackend(devices: [host])
        mock.mockAccount = AccountSnapshot(
            signedIn: true,
            username: "alice",
            serverUrl: "https://cloud.example.com",
            syncSummary: "已同步",
            syncedHostCount: 1
        )
        let store = ConsoleStore(backend: mock)
        await waitUntil { store.devices == [host] }
        var toasts: [(text: String, style: ToastStyle)] = []
        store.onToast = { text, style in
            toasts.append((text, style))
        }
        mock.refreshHeartbeatHandler = {
            throw MobileError.AuthFailed(reason: "PIN 无效或已过期")
        }

        await store.refreshAccountHeartbeatAndDevices(silent: false)

        XCTAssertTrue(store.account.signedIn)
        XCTAssertEqual(store.devices, [host])
        XCTAssertEqual(store.accountError, "PIN 无效或已过期")
        XCTAssertFalse(toasts.contains { $0.text.contains("登录已过期") })
    }

    /// 修改成功后释放更早的在途快照，验证旧读取不得回滚刚写入的名称。
    @MainActor
    func testMutationSuccessInvalidatesOlderInflightSnapshot() async {
        let original = DeviceItem(
            deviceId: "host-race",
            name: "旧名称",
            endpointId: "ep-race",
            shortEndpointId: "ep-race",
            discoverySource: .saved
        )
        let mock = MockMobileBackend(devices: [original])
        let store = ConsoleStore(backend: mock)
        await waitUntil { store.devices == [original] }
        let gate = TestGate<DeviceSnapshot>()
        mock.loadDeviceSnapshotHandler = { @Sendable in
            try await gate.suspend()
        }
        let pendingReload = Task { @MainActor in
            await store.reloadDeviceSnapshot()
        }
        await waitForGate(gate)

        let renamed = await store.renameDevice(
            deviceId: original.deviceId,
            newName: "刚提交的新名称"
        )
        XCTAssertTrue(renamed)
        XCTAssertEqual(store.devices.first?.name, "刚提交的新名称")

        await gate.resume(with: DeviceSnapshot(
            devices: [original],
            moreDevices: mock.mockMoreDevices
        ))
        _ = await pendingReload.value
        XCTAssertEqual(
            store.devices.first?.name,
            "刚提交的新名称",
            "Late snapshot must not roll back a completed mutation"
        )
    }

    /// 账号归属与免密信任是两个独立事实，映射时不得互相替代。
    func testAccountOwnershipMappingIsIndependentFromTrustedFlag() {
        func makeItem(accountOwned: Bool, trusted: Bool) -> MobileDeviceItem {
            MobileDeviceItem(
                deviceId: "dev-ownership",
                name: "Device",
                endpointId: "ep-ownership",
                shortEndpointId: "ep-own",
                os: .windows,
                status: .offline,
                discoverySource: .saved,
                accountOwned: accountOwned,
                favorite: false,
                lanAddresses: [],
                relayUrl: nil,
                hasWol: false,
                wolMac: nil,
                wolBroadcast: nil,
                wolPort: nil,
                sameAccountTrusted: trusted,
                lastSeenUnixSecs: nil
            )
        }

        let local = LiveRustTypeMappers.toDeviceItem(makeItem(accountOwned: false, trusted: true))
        let account = LiveRustTypeMappers.toDeviceItem(makeItem(accountOwned: true, trusted: false))
        XCTAssertEqual(local.discoverySource, .saved)
        XCTAssertEqual(account.discoverySource, .accountSync)
    }
}
