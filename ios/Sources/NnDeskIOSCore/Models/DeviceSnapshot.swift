// @author kongweiguang

import Foundation

/// 单次异步拉取的设备目录快照：同时承载可交互设备列表与「更多」只读投影。
///
/// 设计原因：Rust 侧 `load_device_snapshot_async` 在 Tokio reactor 上一次性聚合 SQLite 与 LAN 发现结果，
/// iOS 主线程只需 `await` 一次即可原子替换两个列表，避免同步 `listDevices` 触发 `block_on` 卡顿。
public struct DeviceSnapshot: Equatable, Sendable {
    public var devices: [DeviceItem]
    public var moreDevices: [DeviceInfoItemUI]

    public init(
        devices: [DeviceItem] = [],
        moreDevices: [DeviceInfoItemUI] = []
    ) {
        self.devices = devices
        self.moreDevices = moreDevices
    }
}
