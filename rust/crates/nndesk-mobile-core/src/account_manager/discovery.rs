//! 自建服健康发现到传输提示的统一转换。
//!
//! @author kongweiguang

use nndesk_transport::CustomRelayHint;

use super::same_server_url;
use crate::server_client::{ServerNatDiscoveryDto, parse_pem_certs_to_der};

/// 旧版健康接口只提供绑定端口；缺失时保持 `Unknown`，以兼容未声明的旧服务端。
fn apply_legacy_qad(hint: &mut CustomRelayHint, relay_url: Option<&str>, port: Option<u16>) {
    let Some(url) = relay_url.map(str::trim).filter(|url| !url.is_empty()) else {
        return;
    };
    let Some(port) = port else {
        return;
    };
    let host = reqwest::Url::parse(url)
        .ok()
        .and_then(|parsed| parsed.host_str().map(str::to_owned))
        .unwrap_or_else(|| url.to_owned());
    hint.set_qad_configured(url, &host, port);
}

/// 统一冷启动和在线提示：v2 是权威发现结果，只有没有扩展时才使用 legacy 端口。
pub(super) fn discovery_hint(
    relay_url: Option<&str>,
    stun_ports: Option<[u16; 2]>,
    quic_port: Option<u16>,
    cert_pem: Option<&str>,
    nat_discovery: Option<&ServerNatDiscoveryDto>,
) -> CustomRelayHint {
    let mut hint = match nat_discovery {
        None => CustomRelayHint::from_stun_ports(relay_url, stun_ports),
        Some(_) => CustomRelayHint::default(),
    };
    hint.extra_root_certs_der = parse_pem_certs_to_der(cert_pem);
    match nat_discovery {
        Some(nat) if nat.version == 2 => {
            for site in nat.stun_sites.iter().take(8) {
                hint.add_stun_site_with_discovery(
                    &site.id,
                    &site.host,
                    site.ports,
                    site.supports_rfc5780,
                );
            }
            if let Some(url) = relay_url.map(str::trim).filter(|url| !url.is_empty()) {
                if let Some(qad) = nat
                    .qad
                    .iter()
                    .find(|entry| same_server_url(&entry.relay_url, url))
                {
                    hint.set_qad_configured(url, &qad.host, qad.port);
                } else {
                    hint.set_qad_disabled(url);
                }
            }
        }
        None => apply_legacy_qad(&mut hint, relay_url, quic_port),
        // 未知版本不可按 v2 或 legacy 猜测 QAD 的语义。
        Some(_) => {}
    }
    hint
}
