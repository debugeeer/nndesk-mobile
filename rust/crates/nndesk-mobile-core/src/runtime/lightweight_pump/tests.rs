//! 连接级控制消息路由与轻量泵的回归测试。
//!
//! @author kongweiguang

use std::{
    collections::HashMap,
    sync::{
        Arc, Mutex,
        atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering},
    },
    time::{Duration, Instant},
};

use nndesk_application::{
    AppError,
    ports::transport::{BulkStream, IncomingVideoFrame, PeerConnectionStats, PeerTransport},
};
use nndesk_domain::{ChromaSubsampling, ColorDepth, EndpointIdentity, VideoCodecKind};
use nndesk_protocol::{
    BulkChannelKind, ControlMessage, DatagramPacket, FEAT_TRAVERSAL_V3,
    FEAT_VIDEO_DELIVERY_FEEDBACK, P2pUpgradeMessage, StreamNegotiation, VideoFrameHeader,
};
use tokio::sync::mpsc;
use tokio_util::sync::CancellationToken;

use super::{LightweightPumpContext, recv_routed_control, spawn_lightweight_control_pump};
use crate::runtime::control_rpc::{ControlRpcHub, PeerProtocolTier};

/// 模拟握手后的有序控制流，并分别跟踪本机与远端强制中继状态。
struct ControlTransport {
    inbound: tokio::sync::Mutex<mpsc::UnboundedReceiver<ControlMessage>>,
    remote_bits: AtomicU64,
    local_force: AtomicBool,
    remote_force: AtomicBool,
    signals: AtomicUsize,
}

impl ControlTransport {
    /// 每条连接独立持有能力和策略，便于检查重连代次隔离。
    fn new() -> (Arc<Self>, mpsc::UnboundedSender<ControlMessage>) {
        let (tx, rx) = mpsc::unbounded_channel();
        (
            Arc::new(Self {
                inbound: tokio::sync::Mutex::new(rx),
                remote_bits: AtomicU64::new(0),
                local_force: AtomicBool::new(false),
                remote_force: AtomicBool::new(false),
                signals: AtomicUsize::new(0),
            }),
            tx,
        )
    }
}

#[async_trait::async_trait]
impl PeerTransport for ControlTransport {
    fn remote_endpoint_id(&self) -> EndpointIdentity {
        EndpointIdentity::parse("1".repeat(32)).unwrap()
    }
    fn stats(&self) -> PeerConnectionStats {
        PeerConnectionStats::default()
    }
    fn set_p2p_force_relay(&self, enabled: bool) {
        self.local_force.store(enabled, Ordering::SeqCst);
    }
    fn set_remote_p2p_force_relay(&self, enabled: bool) {
        self.remote_force.store(enabled, Ordering::SeqCst);
    }
    fn configure_p2p_upgrade(&self, bits: u64) {
        self.remote_bits.store(bits, Ordering::SeqCst);
    }
    fn handle_p2p_upgrade_signal(&self, _message: P2pUpgradeMessage) {
        self.signals.fetch_add(1, Ordering::SeqCst);
    }
    async fn send_control(&self, _message: &ControlMessage) -> Result<(), AppError> {
        Ok(())
    }
    async fn recv_control(&self) -> Result<Option<ControlMessage>, AppError> {
        Ok(self.inbound.lock().await.recv().await)
    }
    async fn send_datagram(&self, _packet: &DatagramPacket) -> Result<(), AppError> {
        Ok(())
    }
    async fn recv_datagram(&self) -> Result<Option<DatagramPacket>, AppError> {
        Ok(None)
    }
    async fn send_video_frame(
        &self,
        _header: &VideoFrameHeader,
        _payload: &[u8],
    ) -> Result<(), AppError> {
        Ok(())
    }
    async fn recv_video_frame(&self) -> Result<Option<IncomingVideoFrame>, AppError> {
        Ok(None)
    }
    async fn open_bulk_stream(
        &self,
        _kind: BulkChannelKind,
    ) -> Result<Box<dyn BulkStream>, AppError> {
        Err(AppError::Transport("unsupported".into()))
    }
    async fn accept_bulk_stream(
        &self,
    ) -> Result<Option<(BulkChannelKind, Box<dyn BulkStream>)>, AppError> {
        Ok(None)
    }
    async fn close(&self, _reason: &str, _deadline: Instant) -> Result<(), AppError> {
        Ok(())
    }
}

/// 模拟常见的握手结尾，能力帧由握手结束后的控制泵接收。
fn negotiation() -> ControlMessage {
    ControlMessage::NegotiateStream(StreamNegotiation {
        selected_codec: VideoCodecKind::H264,
        chroma: ChromaSubsampling::Yuv420,
        color_depth: ColorDepth::Bit8,
        display_id: 0,
        width: 1920,
        height: 1080,
        target_fps: 30,
        initial_bitrate_kbps: 2_000,
        audio_enabled: false,
        true_opus_enabled: true,
        adjustment_reasons: Vec::new(),
    })
}

/// 两项能力同时声明，才能观察穿透升级与视频反馈的远端门禁。
fn capabilities(bits: u64) -> ControlMessage {
    ControlMessage::PeerCapabilitiesExt {
        feature_bits: bits,
        hw_encode: true,
        capture_backend: "test".to_owned(),
    }
}

/// 常见握手和重连都必须把后到能力路由给对应传输，并保留应用层可见性。
#[tokio::test]
async fn post_negotiation_capabilities_route_per_connection_and_consume_signals_once() {
    let bits = FEAT_TRAVERSAL_V3 | FEAT_VIDEO_DELIVERY_FEEDBACK;
    let (old, old_tx) = ControlTransport::new();
    old_tx.send(negotiation()).unwrap();
    old_tx.send(capabilities(bits)).unwrap();
    assert!(matches!(
        old.recv_control().await.unwrap(),
        Some(ControlMessage::NegotiateStream(_))
    ));
    assert!(
        matches!(recv_routed_control(old.as_ref()).await.unwrap(), Some(ControlMessage::PeerCapabilitiesExt { feature_bits, .. }) if feature_bits == bits)
    );
    assert_eq!(old.remote_bits.load(Ordering::SeqCst), bits);

    let (reconnected, tx) = ControlTransport::new();
    reconnected.set_p2p_force_relay(true);
    tx.send(negotiation()).unwrap();
    tx.send(capabilities(bits)).unwrap();
    tx.send(ControlMessage::SetForceRelay { enabled: true })
        .unwrap();
    tx.send(ControlMessage::SetForceRelay { enabled: false })
        .unwrap();
    tx.send(ControlMessage::P2pUpgradeSignal(P2pUpgradeMessage::Ready {
        session_nonce: 1,
    }))
    .unwrap();
    tx.send(ControlMessage::Ping {
        seq: 9,
        client_ts_us: 1,
    })
    .unwrap();
    assert!(matches!(
        reconnected.recv_control().await.unwrap(),
        Some(ControlMessage::NegotiateStream(_))
    ));
    assert!(
        matches!(recv_routed_control(reconnected.as_ref()).await.unwrap(), Some(ControlMessage::PeerCapabilitiesExt { feature_bits, .. }) if feature_bits == bits)
    );
    assert_eq!(reconnected.remote_bits.load(Ordering::SeqCst), bits);
    assert!(matches!(
        recv_routed_control(reconnected.as_ref()).await.unwrap(),
        Some(ControlMessage::SetForceRelay { enabled: true })
    ));
    assert!(reconnected.remote_force.load(Ordering::SeqCst));
    assert!(matches!(
        recv_routed_control(reconnected.as_ref()).await.unwrap(),
        Some(ControlMessage::SetForceRelay { enabled: false })
    ));
    assert!(!reconnected.remote_force.load(Ordering::SeqCst));
    assert!(reconnected.local_force.load(Ordering::SeqCst));
    assert!(matches!(
        recv_routed_control(reconnected.as_ref()).await.unwrap(),
        Some(ControlMessage::Ping { seq: 9, .. })
    ));
    assert_eq!(reconnected.signals.load(Ordering::SeqCst), 1);
    assert_eq!(old.signals.load(Ordering::SeqCst), 0);
}

/// 轻量连接的真实接收泵必须同时配置传输并向 RPC 缓存交付能力帧。
#[tokio::test]
async fn lightweight_pump_routes_capabilities_before_caching_them() {
    let bits = FEAT_TRAVERSAL_V3 | FEAT_VIDEO_DELIVERY_FEEDBACK;
    let (transport, tx) = ControlTransport::new();
    let endpoint_id = transport.remote_endpoint_id();
    let tiers = Arc::new(Mutex::new(HashMap::new()));
    let hub = Arc::new(ControlRpcHub::new());
    let cancel = CancellationToken::new();
    spawn_lightweight_control_pump(
        &tokio::runtime::Handle::current(),
        LightweightPumpContext {
            entries: Arc::new(Mutex::new(HashMap::new())),
            peer_tiers: tiers.clone(),
            endpoint_id: endpoint_id.clone(),
            generation: 1,
            transport: transport.clone(),
            rpc_hub: hub.clone(),
            cancel: cancel.clone(),
        },
    );
    tx.send(capabilities(bits)).unwrap();
    let ext = hub
        .wait_peer_capabilities_ext(Duration::from_secs(1))
        .await
        .expect("capabilities delivered");
    assert_eq!(ext.feature_bits, bits);
    assert_eq!(transport.remote_bits.load(Ordering::SeqCst), bits);
    assert!(
        matches!(tiers.lock().unwrap().get(&endpoint_id), Some(PeerProtocolTier::ConfirmedV3(info)) if info.feature_bits == bits)
    );
    cancel.cancel();
}
