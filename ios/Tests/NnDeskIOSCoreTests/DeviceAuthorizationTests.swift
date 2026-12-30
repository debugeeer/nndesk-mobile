// @author kongweiguang
import XCTest
import NnDeskMobileCore
@testable import NnDeskIOSCore

final class DeviceAuthorizationTests: XCTestCase {
    /// 发现心跳过期时，当前设备的会话仍允许远端目录与工具使用同一可达门禁。
    @MainActor
    func testActiveSessionOverridesOfflineDiscovery() async {
        let peer = device("desk", "abc")
        XCTAssertFalse(peer.reachable(activeSession: false))
        XCTAssertTrue(peer.reachable(activeSession: true))
        let backend = MockMobileBackend(devices: [peer])
        backend.mockRemoteApps = [RemoteAppItem(name: "Editor", executablePath: "editor")]
        let store = ConsoleStore(backend: backend)
        await store.refreshRemoteApps(for: peer)
        XCTAssertFalse(store.appsState(for: peer.deviceId).hasLoadedOnce)
        await store.refreshRemoteApps(for: peer, activeSessionHandle: 1)
        XCTAssertEqual(store.appsState(for: peer.deviceId).remoteApps.map(\.name), ["Editor"])
    }

    /// 延迟失败和网络错误保留新密码，明确拒绝后下次请求回到输入框。
    func testOnlyMatchingAuthFailuresInvalidateCredentials() {
        var cache = DeviceAuthorization()
        let peer = device("desk", "abc")
        let other = device("other", "abc")
        cache.remember("new", for: peer)
        cache.remember("new", for: other)
        cache.reject(MobileError.Network(reason: "timeout"), submitted: "new", for: peer)
        cache.reject(MobileError.AuthFailed(reason: "denied"), submitted: "old", for: peer)
        XCTAssertEqual(cache.credential(for: peer, activeSession: false), "new")
        cache.reject(DeviceHandshakeFailure(reason: "验证码已过期"), submitted: "new", for: peer)
        XCTAssertNil(cache.credential(for: peer, activeSession: false))
        XCTAssertEqual(cache.credential(for: other, activeSession: false), "new")
        XCTAssertTrue(DeviceAuthorization.isAuthenticationFailure(MobileError.AuthFailed(reason: "denied")))
        XCTAssertFalse(DeviceAppsState(errorMessage: "验证码已过期").needsAutomaticRefresh(reconnected: false))
    }

    /// 同账号接管冲突及真实策略拒绝文案不属于凭据认证失败，不得撤销已保存凭据与获胜模式。
    func testTakeoverConflictPolicyReasonsAreNotAuthErrorsAndPreserveCredentials() {
        var cache = DeviceAuthorization()
        let peer = device("desk", "abc")
        cache.remember("123456", for: peer, authKind: .unattendedPassword)

        let conflicts: [MobileError] = [
            .SessionTakeoverConflict(
                holderName: "Office-PC",
                takeoverAllowed: true,
                reason: "SessionConflict { active_kind: Desktop }"
            ),
            .SessionTakeoverConflict(
                holderName: "Office-PC",
                takeoverAllowed: false,
                reason: "被控端未开启同账号接管或当前设备非同账号受信任设备，禁止接管"
            ),
            .SessionTakeoverConflict(
                holderName: "Guest-PC",
                takeoverAllowed: false,
                reason: "当前占用交互桌面的会话不属于同账号受信任设备，禁止抢占"
            ),
        ]

        for error in conflicts {
            XCTAssertFalse(
                DeviceAuthorization.isAuthenticationFailure(error),
                "SessionTakeoverConflict must not be classified as an authentication failure"
            )
            cache.reject(error, submitted: "123456", for: peer)
            XCTAssertEqual(cache.credential(for: peer, activeSession: false), "123456")
            XCTAssertEqual(cache.authKind(for: peer), .unattendedPassword)
        }
    }

    /// 别名、替换端点及另一设备不应继承凭据，同一端点的大小写差异除外。
    func testCredentialScopeAndRevocation() {
        var cache = DeviceAuthorization()
        let first = device("desk", "abc")
        XCTAssertNil(cache.credential(for: first, activeSession: false))
        cache.remember("  p-in word  ", for: first)
        XCTAssertEqual(cache.credential(for: device("desk", "ABC"), activeSession: false), "p-in word")
        XCTAssertNil(cache.credential(for: device("other", "abc"), activeSession: false))
        XCTAssertNil(cache.credential(for: device("desk", "def"), activeSession: false))
        cache.remember(" \n", for: first)
        XCTAssertNil(cache.credential(for: first, activeSession: false))
    }

    /// 已确认的 6 位密码模式随凭据保留，只有新输入或明确拒绝才清除。
    func testConfirmedSixDigitPasswordKindSurvivesUntilCredentialChanges() {
        var cache = DeviceAuthorization()
        let peer = device("desk", "abc")
        cache.remember("123456", for: peer, authKind: .unattendedPassword)
        XCTAssertEqual(cache.authKind(for: peer), .unattendedPassword)
        cache.confirm(.unattendedPassword, submitted: "123456", for: peer)
        XCTAssertEqual(cache.authKind(for: peer), .unattendedPassword)
        cache.remember("654321", for: peer)
        XCTAssertNil(cache.authKind(for: peer))
    }

    /// 与 Android 一致，匹配会话或同账号授权均不传送缓存中的密码。
    func testTrustedAndActiveSessionsBypassThePrompt() {
        var cache = DeviceAuthorization()
        var peer = device("desk", "abc")
        cache.remember("secret", for: peer)
        XCTAssertEqual(cache.credential(for: peer, activeSession: true), "")
        peer.sameAccountTrusted = true
        XCTAssertEqual(cache.credential(for: peer, activeSession: false), "")
    }

    /// 同账号免密只取决于内核签发的 `sameAccountTrusted`，不能由发现来源等旁路推断。
    func testSameAccountTrustDecoupledFromDiscoveryProvenance() {
        var cache = DeviceAuthorization()
        let savedUntrusted = DeviceItem(
            deviceId: "desk-saved",
            name: "Desk",
            endpointId: "ep-saved",
            shortEndpointId: "ep-saved",
            discoverySource: .saved,
            sameAccountTrusted: false
        )
        cache.remember("secret", for: savedUntrusted)
        XCTAssertFalse(savedUntrusted.isSameAccountTrusted)
        XCTAssertEqual(cache.credential(for: savedUntrusted, activeSession: false), "secret")
        XCTAssertEqual(
            ConnectionAuthKind.resolve(
                sameAccountTrusted: savedUntrusted.isSameAccountTrusted,
                rawCredential: "123456"
            ).kind,
            .temporaryPin
        )

        let lanTrusted = DeviceItem(
            deviceId: "desk-lan",
            name: "Desk",
            endpointId: "ep-lan",
            shortEndpointId: "ep-lan",
            discoverySource: .lanMdns,
            sameAccountTrusted: true
        )
        XCTAssertTrue(lanTrusted.isSameAccountTrusted)
        XCTAssertEqual(cache.credential(for: lanTrusted, activeSession: false), "")
        XCTAssertEqual(
            ConnectionAuthKind.resolve(
                sameAccountTrusted: lanTrusted.isSameAccountTrusted,
                rawCredential: "123456"
            ).kind,
            .trustedPeer
        )
    }

    /// 失败等待手动操作，重连在旧请求结束后允许刷新一次。
    func testCatalogRefreshAfterReconnectOrFailure() {
        XCTAssertTrue(DeviceAppsState().needsAutomaticRefresh(reconnected: false))
        XCTAssertFalse(DeviceAppsState(loading: true).needsAutomaticRefresh(reconnected: true))
        let failed = DeviceAppsState(errorMessage: "offline")
        XCTAssertFalse(failed.needsAutomaticRefresh(reconnected: false))
        XCTAssertTrue(failed.needsAutomaticRefresh(reconnected: true))
        XCTAssertFalse(DeviceAppsState(hasLoadedOnce: true).needsAutomaticRefresh(reconnected: false))
    }

    /// 替换端点时释放旧请求和身份，保留用户管理的本地路径。
    @MainActor
    func testReplacingEndpointClearsRemoteCatalogAndPendingLoad() {
        let store = ConsoleStore(backend: nil)
        let previous = device("desk", "abc")
        let custom = RemoteAppItem(name: "custom", executablePath: "custom", isCustom: true)
        store.devices = [previous]
        store.deviceAuthorization.remember("old", for: previous)
        store.deviceAppsMap[previous.deviceId] = DeviceAppsState(loading: true, remoteApps: [custom], customApps: [custom])
        store.devices = [device("desk", "def")]
        let next = store.appsState(for: "desk")
        XCTAssertFalse(next.loading)
        XCTAssertTrue(next.remoteApps.isEmpty)
        XCTAssertEqual(next.customApps, [custom])
        XCTAssertNil(store.deviceAuthorization.credential(for: previous, activeSession: false))
    }

    /// 固定非身份字段，让测试只比较设备记录与端点。
    private func device(_ id: String, _ endpoint: String) -> DeviceItem {
        DeviceItem(deviceId: id, name: "Desk", endpointId: endpoint, shortEndpointId: endpoint)
    }
}
