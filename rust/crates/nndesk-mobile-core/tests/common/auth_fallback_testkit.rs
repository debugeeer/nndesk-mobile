//! 6 位数字鉴权回归测试的 Loopback 主机与请求夹具。
//!
//! @author kongweiguang

use std::{
    collections::VecDeque,
    sync::{
        Arc, Mutex,
        atomic::{AtomicUsize, Ordering},
    },
    time::Duration,
};

use nndesk_application::ports::transport::{PeerTransport, TransportEndpoint};
use nndesk_domain::{AccessMode, ChromaSubsampling, ColorDepth, DeviceOs, VideoCodecKind};
use nndesk_mobile_core::{
    MobileAuthKind, MobileConnectRequest, MobileCoreRuntime, MobileInteractionMode,
    MobileQualityPreset, MobileRuntimeConfig,
};
use nndesk_protocol::{
    AuthMethod, ControlMessage, DisplayDescriptor, HostPlatformCapabilities, StreamNegotiation,
    compute_auth_proof_digest,
};
use nndesk_transport::{EndpointConfig, IrohTransportEndpoint, build_share_ticket};
use tempfile::TempDir;

use crate::common::InMemoryKeychainMock;

const SERVER_NONCE: [u8; 32] = [0x5A; 32];
const EXPECTED_CREDENTIAL: &[u8] = b"123456";

#[derive(Clone)]
pub struct AuthReply {
    accepted: bool,
    reason: Option<String>,
}

impl AuthReply {
    /// 构造明确的主机认证结果，让每个证明的接受/拒绝顺序完全确定。
    pub fn new(accepted: bool, reason: Option<&str>) -> Self {
        Self {
            accepted,
            reason: reason.map(str::to_owned),
        }
    }
}

#[derive(Default)]
pub struct HostObservation {
    pub proofs: Mutex<Vec<AuthMethod>>,
    pub probes: AtomicUsize,
}

/// 启动严格按脚本应答的 Loopback 主机；无证明就关闭的连接只计为挑战探测。
pub fn spawn_scripted_host(
    offered_methods: Vec<AuthMethod>,
    replies: Vec<AuthReply>,
    max_accepts: usize,
) -> (String, Arc<HostObservation>) {
    let observation = Arc::new(HostObservation::default());
    let observed = Arc::clone(&observation);
    let (ready_tx, ready_rx) = std::sync::mpsc::channel();
    std::thread::spawn(move || {
        let host_rt = tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .enable_all()
            .build()
            .unwrap();
        host_rt.block_on(async move {
            let mut cfg = EndpointConfig::loopback();
            cfg.bind_loopback_only = true;
            let host_ep = Arc::new(IrohTransportEndpoint::bind(cfg).await.unwrap());
            let mut addr = host_ep.local_peer_address().unwrap();
            if addr.direct_addrs.is_empty() {
                addr.direct_addrs = host_ep
                    .current_endpoint()
                    .unwrap()
                    .bound_sockets()
                    .into_iter()
                    .map(|socket| socket.to_string())
                    .collect();
            }
            let ticket = build_share_ticket(
                addr,
                Some("Auth-Fallback-Host".to_owned()),
                Some(DeviceOs::Windows),
            )
            .unwrap();
            ready_tx.send(ticket).unwrap();

            let mut replies = VecDeque::from(replies);
            for _ in 0..max_accepts {
                // 脚本耗尽后只留短窗口捕获异常额外重试，避免失败用例留下长时间后台任务。
                let accept_timeout = if replies.is_empty() {
                    Duration::from_millis(750)
                } else {
                    Duration::from_secs(8)
                };
                let Ok(Ok(peer_box)) = tokio::time::timeout(accept_timeout, host_ep.accept()).await
                else {
                    break;
                };
                let peer: Arc<dyn PeerTransport> = Arc::from(peer_box);
                drive_handshake(peer, &offered_methods, &mut replies, Arc::clone(&observed)).await;
            }
            tokio::time::sleep(Duration::from_millis(250)).await;
        });
    });
    (
        ready_rx.recv_timeout(Duration::from_secs(10)).unwrap(),
        observation,
    )
}

/// 逐连接执行 Hello/Challenge，并仅在客户端真正提交证明时消耗一个脚本应答。
async fn drive_handshake(
    peer: Arc<dyn PeerTransport>,
    offered_methods: &[AuthMethod],
    replies: &mut VecDeque<AuthReply>,
    observation: Arc<HostObservation>,
) {
    let hello = tokio::time::timeout(Duration::from_secs(4), peer.recv_control()).await;
    if !matches!(hello, Ok(Ok(Some(ControlMessage::Hello(_))))) {
        return;
    }
    if peer
        .send_control(&ControlMessage::AuthChallenge {
            nonce: SERVER_NONCE,
            methods: offered_methods.to_vec(),
        })
        .await
        .is_err()
    {
        return;
    }

    let next = tokio::time::timeout(Duration::from_secs(3), peer.recv_control()).await;
    let Ok(Ok(Some(ControlMessage::AuthResponse(proof)))) = next else {
        observation.probes.fetch_add(1, Ordering::SeqCst);
        let _ = peer
            .close(
                "probe complete",
                std::time::Instant::now() + Duration::from_secs(1),
            )
            .await;
        return;
    };
    let expected_proof =
        compute_auth_proof_digest(&SERVER_NONCE, &proof.client_nonce, EXPECTED_CREDENTIAL);
    if proof.proof_bytes != expected_proof {
        let _ = peer
            .send_control(&ControlMessage::AuthResult {
                accepted: false,
                reason: Some("proof digest mismatch".to_owned()),
                granted_mode: AccessMode::ViewOnly,
            })
            .await;
        let _ = peer
            .close(
                "proof digest mismatch",
                std::time::Instant::now() + Duration::from_secs(1),
            )
            .await;
        return;
    }
    // 仅 digest 有效的证明才进入断言序列，错误凭据字节不能假绿。
    observation.proofs.lock().unwrap().push(proof.method);
    let reply = replies
        .pop_front()
        .unwrap_or_else(|| AuthReply::new(false, Some("unexpected extra authentication proof")));
    if peer
        .send_control(&ControlMessage::AuthResult {
            accepted: reply.accepted,
            reason: reply.reason,
            granted_mode: AccessMode::FullControl,
        })
        .await
        .is_err()
        || !reply.accepted
    {
        let _ = peer
            .close(
                "auth rejected",
                std::time::Instant::now() + Duration::from_secs(1),
            )
            .await;
        return;
    }

    if !complete_negotiation(peer.as_ref()).await {
        return;
    }
    tokio::spawn(async move {
        while let Ok(Some(message)) = peer.recv_control().await {
            if let ControlMessage::Ping { seq, client_ts_us } = message {
                let _ = peer
                    .send_control(&ControlMessage::Pong {
                        seq,
                        client_ts_us,
                        host_rx_us: client_ts_us,
                    })
                    .await;
            }
        }
    });
}

/// 消费可选的重连声明直到 UpdateProfile，再返回完整流协商，避免测试桩自身破坏握手顺序。
async fn complete_negotiation(peer: &dyn PeerTransport) -> bool {
    loop {
        match tokio::time::timeout(Duration::from_secs(4), peer.recv_control()).await {
            Ok(Ok(Some(ControlMessage::UpdateProfile(_)))) => break,
            Ok(Ok(Some(ControlMessage::SessionReconnectClaim { .. }))) => continue,
            Ok(Ok(Some(ControlMessage::PeerCapabilitiesExt { .. }))) => continue,
            _ => return false,
        }
    }
    let messages = [
        ControlMessage::DisplayTopology(vec![DisplayDescriptor::default()]),
        ControlMessage::HostInfo {
            host_os: DeviceOs::Windows,
            host_name: "Auth-Fallback-Host".to_owned(),
            capabilities: HostPlatformCapabilities::default(),
        },
        ControlMessage::NegotiateStream(StreamNegotiation {
            selected_codec: VideoCodecKind::Hevc,
            chroma: ChromaSubsampling::Yuv420,
            color_depth: ColorDepth::Bit8,
            width: 1920,
            height: 1080,
            target_fps: 60,
            initial_bitrate_kbps: 4_000,
            display_id: 0,
            audio_enabled: false,
            true_opus_enabled: true,
            adjustment_reasons: Vec::new(),
        }),
    ];
    for message in &messages {
        if peer.send_control(message).await.is_err() {
            return false;
        }
    }
    true
}

/// 创建独立运行时目录，避免测试间设备簿和最近连接状态互相污染。
pub fn create_runtime(dir: &TempDir) -> Arc<MobileCoreRuntime> {
    MobileCoreRuntime::create(
        MobileRuntimeConfig {
            files_dir: dir.path().join("files").to_string_lossy().into_owned(),
            cache_dir: dir.path().join("cache").to_string_lossy().into_owned(),
            device_name: "Auth-Fallback-Test".to_owned(),
            client_os: Some("ios".to_owned()),
        },
        Arc::new(InMemoryKeychainMock::default()),
    )
    .expect("create runtime")
}

/// 构造显式允许智能协商的 6 位数字凭据请求；明确 PIN-only 测试会关闭该标志。
pub fn connect_request(ticket: String, credential: &str) -> MobileConnectRequest {
    MobileConnectRequest {
        ticket_or_endpoint: ticket,
        device_id: None,
        direct_addrs: Vec::new(),
        relay_url: None,
        auth_kind: MobileAuthKind::TemporaryPin,
        credential: credential.to_owned(),
        initial_interaction_mode: MobileInteractionMode::MousePointer,
        quality_preset: MobileQualityPreset::Auto,
        target_fps: 60,
        audio_enabled: false,
        max_screen_fps: 60,
        allow_unattended_fallback: true,
        force_takeover: false,
    }
}

/// 在独立当前线程 Runtime 中驱动公开连接入口，符合现有移动端集成测试模式。
pub fn block_on<F: std::future::Future>(future: F) -> F::Output {
    tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .unwrap()
        .block_on(future)
}
