//! 服务端设备 DTO 到领域快照与只读主控条目的纯映射，隔离畸形输入且不触碰状态。
//!
//! @author kongweiguang

use chrono::{DateTime, Utc};
use nndesk_domain::{
    AccountHostSnapshot, CloudControllerEntry, DeviceOs, EndpointIdentity, MacAddress,
    WakeOnLanConfig,
};

use crate::server_client::ServerDeviceDto;

/// 判断设备是否属于主控端（显式角色或移动平台），主控端绝不进入主机信任集合。
pub(super) fn is_controller(dto: &ServerDeviceDto) -> bool {
    matches!(
        dto.role.as_deref().map(str::to_ascii_lowercase).as_deref(),
        Some("controller")
    ) || matches!(
        dto.os.trim().to_ascii_lowercase().as_str(),
        "android" | "ios"
    )
}

/// 解析服务端时间戳，格式异常时保留未知而不阻断整批同步。
pub(super) fn parse_last_seen(raw: &str) -> Option<DateTime<Utc>> {
    DateTime::parse_from_rfc3339(raw.trim())
        .ok()
        .map(|value| value.with_timezone(&Utc))
}

fn server_device_os(raw: &str) -> DeviceOs {
    match raw.trim().to_ascii_lowercase().as_str() {
        "windows" => DeviceOs::Windows,
        "macos" | "mac" => DeviceOs::MacOs,
        "linux" => DeviceOs::Linux,
        _ => DeviceOs::Unknown,
    }
}

/// 将服务端 WoL 字段转换为精确配置；MAC 缺失或畸形时清空，显式端口保留自定义值。
fn wol_from_dto(dto: &ServerDeviceDto) -> Option<WakeOnLanConfig> {
    let mac = MacAddress::parse(dto.wol_mac.as_deref()?).ok()?;
    let mut wol = WakeOnLanConfig::new(mac);
    if let Some(broadcast) = dto
        .wol_broadcast
        .as_deref()
        .map(str::trim)
        .filter(|value| !value.is_empty())
    {
        wol.broadcast_addr = broadcast.to_owned();
    }
    wol.port = dto.wol_port.unwrap_or(9);
    wol.validate().ok()?;
    Some(wol)
}

/// 将非主控端设备映射为账号主机快照；name 为空时回退短标识。
pub(crate) fn host_snapshot(
    dto: &ServerDeviceDto,
    endpoint_id: EndpointIdentity,
) -> AccountHostSnapshot {
    let name = dto.name.trim();
    AccountHostSnapshot {
        name: if name.is_empty() {
            endpoint_id.short_label()
        } else {
            name.to_owned()
        },
        endpoint_id,
        os: server_device_os(&dto.os),
        favorite: dto.favorite,
        wol: wol_from_dto(dto),
        relay_url: dto.relay_url.clone(),
        direct_addrs: dto.direct_addrs.clone(),
        online: dto.online,
        last_seen_at: parse_last_seen(&dto.last_seen_at),
    }
}

/// 将主控端设备映射为只读详情条目，保留平台原文与可选的委托主机关联。
pub(super) fn controller_entry(
    dto: &ServerDeviceDto,
    endpoint_id: EndpointIdentity,
) -> CloudControllerEntry {
    let name = dto.name.trim();
    let platform = dto.os.trim();
    CloudControllerEntry {
        endpoint_id,
        name: if name.is_empty() {
            "nnDesk Controller".to_owned()
        } else {
            name.to_owned()
        },
        platform: if platform.is_empty() {
            "unknown".to_owned()
        } else {
            platform.to_owned()
        },
        client_kind: dto.client_kind.clone(),
        host_endpoint_id: dto
            .host_endpoint_id
            .as_deref()
            .and_then(|raw| EndpointIdentity::parse(raw).ok()),
        online: dto.online,
        last_seen_at: parse_last_seen(&dto.last_seen_at),
        relay_url: dto.relay_url.clone(),
        direct_addrs: dto.direct_addrs.clone(),
    }
}
