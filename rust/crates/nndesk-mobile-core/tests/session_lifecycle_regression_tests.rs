//! 移动端远控会话生命周期闭环专项回归测试：
//! 1. 验证远端主动发送 `ControlMessage::SessionClosing { reason }`（如 Windows 锁屏 `0x80070005`）时，
//!    会话必须保留 `last_error = Some(reason)`、迁移至 `MobileSessionPhase::Failed` 并回调 `on_session_error`，
//!    绝不静默降级为 `Closed(last_error = None)`；
//! 2. 验证远端先发送 `SystemControlAck { action: HostServiceTakeover, accepted: true }` 再关闭旧连接时，
//!    移动端进入无红框 `Reconnecting` 自动重连至新服务宿主并恢复 `Streaming`，不误报 `on_session_error`；
//! 3. 验证 `request_input_elevation()` 正确发送 `ControlMessage::RequestInputElevation`。
//!
//! @author kongweiguang

use std::{
    sync::{
        Arc, Mutex, Weak,
        atomic::{AtomicBool, AtomicUsize, Ordering},
    },
    time::{Duration, Instant},
};

use nndesk_application::ports::transport::{PeerTransport, TransportEndpoint};
use nndesk_domain::{AccessMode, ChromaSubsampling, ColorDepth, DeviceOs, VideoCodecKind};
use nndesk_mobile_core::{
    MobileAuthKind, MobileConnectRequest, MobileCoreRuntime, MobileCursorSnapshot,
    MobileInteractionMode, MobileMasterKeyProvider, MobileQualityPreset, MobileRemoteSession,
    MobileRuntimeConfig, MobileSessionListener, MobileSessionPhase, MobileSessionSnapshot,
    session::lifecycle::{SERVICE_TAKEOVER_PENDING_TTL, is_service_takeover_deadline_active},
};
use nndesk_protocol::{
    AuthMethod, ControlMessage, DisplayDescriptor, FEAT_TRAVERSAL_V3, FEAT_VIDEO_DELIVERY_FEEDBACK,
    HostPlatformCapabilities, StreamNegotiation, SystemControlKind,
};
use nndesk_transport::{EndpointConfig, IrohTransportEndpoint, build_share_ticket};
use tempfile::tempdir;

#[derive(Default)]
struct SessionTestKeychain {
    key: Mutex<Option<Vec<u8>>>,
}

impl MobileMasterKeyProvider for SessionTestKeychain {
    fn load_master_key(&self) -> Option<Vec<u8>> {
        self.key.lock().unwrap().clone()
    }

    fn store_master_key(&self, key: Vec<u8>) {
        *self.key.lock().unwrap() = Some(key);
    }

    fn delete_master_key(&self) {
        *self.key.lock().unwrap() = None;
    }
}

#[derive(Default)]
struct RecordingSessionListener {
    snapshots: Mutex<Vec<MobileSessionSnapshot>>,
    errors: Mutex<Vec<String>>,
    acks: Mutex<Vec<(String, bool, Option<String>)>>,
}

impl MobileSessionListener for RecordingSessionListener {
    fn on_session_snapshot_changed(&self, snapshot: MobileSessionSnapshot) {
        self.snapshots.lock().unwrap().push(snapshot);
    }

    fn on_video_size_changed(&self, _display_id: i32, _width: i32, _height: i32) {}

    fn on_cursor_updated(&self, _cursor: MobileCursorSnapshot) {}

    fn on_remote_clipboard_text(&self, _text: String) {}

    fn on_system_control_ack(&self, action: String, accepted: bool, detail: Option<String>) {
        self.acks.lock().unwrap().push((action, accepted, detail));
    }

    fn on_session_error(&self, message: String) {
        self.errors.lock().unwrap().push(message);
    }
}

#[test]
fn remote_session_closing_preserves_reason_and_transitions_to_failed() {
    let dir = tempdir().expect("tempdir");
    let rt = MobileCoreRuntime::create(
        MobileRuntimeConfig {
            files_dir: dir.path().join("files").to_string_lossy().into_owned(),
            cache_dir: dir.path().join("cache").to_string_lossy().into_owned(),
            device_name: "iPhone LockTest".to_owned(),
            client_os: Some("ios".to_owned()),
        },
        Arc::new(SessionTestKeychain::default()),
    )
    .expect("create runtime");

    let expected_reason = "DXGI 采集权限不足 (0x80070005)：远端已进入锁屏安全桌面".to_owned();
    let reason_for_host = expected_reason.clone();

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
                let bound = host_ep.current_endpoint().unwrap().bound_sockets();
                addr.direct_addrs = bound.into_iter().map(|s| s.to_string()).collect();
            }
            let ticket =
                build_share_ticket(addr, Some("Win11-Lock".to_owned()), Some(DeviceOs::Windows))
                    .unwrap();
            ready_tx.send(ticket).unwrap();

            if let Ok(Ok(peer_box)) =
                tokio::time::timeout(Duration::from_secs(10), host_ep.accept()).await
            {
                let peer: Arc<dyn PeerTransport> = Arc::from(peer_box);
                complete_handshake(peer.as_ref()).await;
                tokio::time::sleep(Duration::from_millis(60)).await;
                let _ = peer
                    .send_control(&ControlMessage::SessionClosing {
                        reason: reason_for_host,
                    })
                    .await;
                tokio::time::sleep(Duration::from_millis(200)).await;
            }
        });
    });

    let ticket = ready_rx.recv_timeout(Duration::from_secs(10)).unwrap();
    let listener = Arc::new(RecordingSessionListener::default());
    let req = MobileConnectRequest {
        ticket_or_endpoint: ticket,
        device_id: None,
        direct_addrs: Vec::new(),
        relay_url: None,
        auth_kind: MobileAuthKind::TrustedPeer,
        credential: String::new(),
        initial_interaction_mode: MobileInteractionMode::MousePointer,
        quality_preset: MobileQualityPreset::Auto,
        target_fps: 60,
        audio_enabled: false,
        max_screen_fps: 60,
        allow_unattended_fallback: false,
        force_takeover: false,
    };

    block_on_current_thread(async {
        let session = Arc::clone(&rt)
            .connect_session(req, listener.clone())
            .await
            .expect("connect session");

        let deadline = tokio::time::Instant::now() + Duration::from_secs(5);
        while tokio::time::Instant::now() < deadline {
            let snap = session.snapshot();
            if snap.phase == MobileSessionPhase::Failed {
                break;
            }
            tokio::time::sleep(Duration::from_millis(25)).await;
        }

        let final_snap = session.snapshot();
        assert_eq!(
            final_snap.phase,
            MobileSessionPhase::Failed,
            "remote SessionClosing must transition to Failed, never silently Closed"
        );
        assert_eq!(
            final_snap.last_error.as_deref(),
            Some(expected_reason.as_str())
        );

        let errors = listener.errors.lock().unwrap().clone();
        assert!(
            errors.iter().any(|e| e == &expected_reason),
            "on_session_error must be invoked with exact remote reason, got {errors:?}"
        );
    });
}

/// 服务接管前后的控制泵都必须在流协商后处理能力并回复。
#[test]
fn host_service_takeover_and_request_input_elevation_auto_reconnect_cleanly() {
    let dir = tempdir().expect("tempdir");
    let rt = MobileCoreRuntime::create(
        MobileRuntimeConfig {
            files_dir: dir.path().join("files").to_string_lossy().into_owned(),
            cache_dir: dir.path().join("cache").to_string_lossy().into_owned(),
            device_name: "iPhone TakeoverTest".to_owned(),
            client_os: Some("ios".to_owned()),
        },
        Arc::new(SessionTestKeychain::default()),
    )
    .expect("create runtime");

    let saw_elevation_req = Arc::new(AtomicBool::new(false));
    let saw_elevation_host = Arc::clone(&saw_elevation_req);
    let accepted_count = Arc::new(AtomicUsize::new(0));
    let accepted_host = Arc::clone(&accepted_count);
    let capability_replies = Arc::new(AtomicUsize::new(0));
    let replies_host = Arc::clone(&capability_replies);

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
                let bound = host_ep.current_endpoint().unwrap().bound_sockets();
                addr.direct_addrs = bound.into_iter().map(|s| s.to_string()).collect();
            }
            let ticket = build_share_ticket(
                addr,
                Some("Win11-Takeover".to_owned()),
                Some(DeviceOs::Windows),
            )
            .unwrap();
            ready_tx.send(ticket).unwrap();

            // 第一次连接：收到 RequestInputElevation 后发 HostServiceTakeover + SessionClosing 模拟旧桌面进程移交服务
            if let Ok(Ok(peer_box)) =
                tokio::time::timeout(Duration::from_secs(10), host_ep.accept()).await
            {
                let peer: Arc<dyn PeerTransport> = Arc::from(peer_box);
                complete_handshake(peer.as_ref()).await;
                send_host_capabilities(peer.as_ref()).await;
                accepted_host.fetch_add(1, Ordering::SeqCst);
                while let Ok(Some(msg)) = peer.recv_control().await {
                    if let ControlMessage::PeerCapabilitiesExt { feature_bits, .. } = &msg
                        && feature_bits & (FEAT_TRAVERSAL_V3 | FEAT_VIDEO_DELIVERY_FEEDBACK)
                            == FEAT_TRAVERSAL_V3 | FEAT_VIDEO_DELIVERY_FEEDBACK
                    {
                        replies_host.fetch_add(1, Ordering::SeqCst);
                    }
                    if matches!(msg, ControlMessage::RequestInputElevation) {
                        saw_elevation_host.store(true, Ordering::SeqCst);
                        let _ = peer
                            .send_control(&ControlMessage::SystemControlAck {
                                action: SystemControlKind::HostServiceTakeover,
                                accepted: true,
                                detail: Some("系统服务已就绪，正在自动切换并重连".to_owned()),
                            })
                            .await;
                        let _ = peer
                            .send_control(&ControlMessage::SessionClosing {
                                reason: "移交至后台高权限系统服务".to_owned(),
                            })
                            .await;
                        break;
                    }
                }
            }

            // 第二次连接：模拟高权限系统服务接管成功并保持在线
            if let Ok(Ok(peer_box)) =
                tokio::time::timeout(Duration::from_secs(10), host_ep.accept()).await
            {
                let peer: Arc<dyn PeerTransport> = Arc::from(peer_box);
                complete_handshake(peer.as_ref()).await;
                send_host_capabilities(peer.as_ref()).await;
                accepted_host.fetch_add(1, Ordering::SeqCst);
                while let Ok(Some(msg)) = peer.recv_control().await {
                    if let ControlMessage::PeerCapabilitiesExt { feature_bits, .. } = &msg
                        && feature_bits & (FEAT_TRAVERSAL_V3 | FEAT_VIDEO_DELIVERY_FEEDBACK)
                            == FEAT_TRAVERSAL_V3 | FEAT_VIDEO_DELIVERY_FEEDBACK
                    {
                        replies_host.fetch_add(1, Ordering::SeqCst);
                    }
                    if let ControlMessage::Ping { seq, client_ts_us } = msg {
                        let _ = peer
                            .send_control(&ControlMessage::Pong {
                                seq,
                                client_ts_us,
                                host_rx_us: client_ts_us,
                            })
                            .await;
                    }
                }
            }
        });
    });

    let ticket = ready_rx.recv_timeout(Duration::from_secs(10)).unwrap();
    let listener = Arc::new(RecordingSessionListener::default());
    let req = MobileConnectRequest {
        ticket_or_endpoint: ticket,
        device_id: None,
        direct_addrs: Vec::new(),
        relay_url: None,
        auth_kind: MobileAuthKind::TrustedPeer,
        credential: String::new(),
        initial_interaction_mode: MobileInteractionMode::MousePointer,
        quality_preset: MobileQualityPreset::Auto,
        target_fps: 60,
        audio_enabled: false,
        max_screen_fps: 60,
        allow_unattended_fallback: false,
        force_takeover: false,
    };

    block_on_current_thread(async {
        let session = Arc::clone(&rt)
            .connect_session(req, listener.clone())
            .await
            .expect("connect session");

        let deadline = tokio::time::Instant::now() + Duration::from_secs(5);
        while capability_replies.load(Ordering::SeqCst) < 1
            && tokio::time::Instant::now() < deadline
        {
            tokio::time::sleep(Duration::from_millis(20)).await;
        }
        assert_eq!(
            capability_replies.load(Ordering::SeqCst),
            1,
            "first connection replies after negotiation"
        );
        Arc::clone(&session)
            .request_input_elevation()
            .await
            .expect("send RequestInputElevation");

        let deadline = tokio::time::Instant::now() + Duration::from_secs(8);
        while tokio::time::Instant::now() < deadline {
            if accepted_count.load(Ordering::SeqCst) >= 2
                && capability_replies.load(Ordering::SeqCst) >= 2
                && session.snapshot().phase == MobileSessionPhase::Streaming
            {
                break;
            }
            tokio::time::sleep(Duration::from_millis(40)).await;
        }

        assert!(saw_elevation_req.load(Ordering::SeqCst));
        assert_eq!(accepted_count.load(Ordering::SeqCst), 2);
        assert_eq!(
            capability_replies.load(Ordering::SeqCst),
            2,
            "reconnected session replies after negotiation"
        );
        assert_eq!(session.snapshot().phase, MobileSessionPhase::Streaming);
        assert!(
            listener.errors.lock().unwrap().is_empty(),
            "HostServiceTakeover auto-reconnect must not emit false session errors"
        );
        assert!(
            listener
                .acks
                .lock()
                .unwrap()
                .iter()
                .any(|(action, accepted, _)| action == "HostServiceTakeover" && *accepted)
        );

        Arc::clone(&session)
            .disconnect("test complete".to_owned())
            .await
            .expect("clean disconnect");
    });
}

#[test]
fn service_takeover_pending_deadline_expires_after_15s_ttl() {
    assert_eq!(SERVICE_TAKEOVER_PENDING_TTL, Duration::from_secs(15));
    let armed_at = Instant::now();
    let deadline = Some(armed_at + SERVICE_TAKEOVER_PENDING_TTL);

    assert!(!is_service_takeover_deadline_active(None, armed_at));
    assert!(is_service_takeover_deadline_active(deadline, armed_at));
    assert!(is_service_takeover_deadline_active(
        deadline,
        armed_at + SERVICE_TAKEOVER_PENDING_TTL
    ));
    assert!(
        !is_service_takeover_deadline_active(
            deadline,
            armed_at + SERVICE_TAKEOVER_PENDING_TTL + Duration::from_millis(1)
        ),
        "unfulfilled HostServiceTakeover notice must expire after 15s TTL"
    );
}

#[test]
fn network_switch_burst_auto_reconnects_without_session_error() {
    let dir = tempdir().expect("tempdir");
    let rt = MobileCoreRuntime::create(
        MobileRuntimeConfig {
            files_dir: dir.path().join("files").to_string_lossy().into_owned(),
            cache_dir: dir.path().join("cache").to_string_lossy().into_owned(),
            device_name: "Android NetSwitchTest".to_owned(),
            client_os: Some("android".to_owned()),
        },
        Arc::new(SessionTestKeychain::default()),
    )
    .expect("create runtime");

    let accepted_count = Arc::new(AtomicUsize::new(0));
    let accepted_host = Arc::clone(&accepted_count);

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
                let bound = host_ep.current_endpoint().unwrap().bound_sockets();
                addr.direct_addrs = bound.into_iter().map(|s| s.to_string()).collect();
            }
            let ticket = build_share_ticket(
                addr,
                Some("Win11-NetSwitch".to_owned()),
                Some(DeviceOs::Windows),
            )
            .unwrap();
            ready_tx.send(ticket).unwrap();

            // 接受首次连接以及切网单飞重绑后的重连，保持每条连接在线响应 Ping。
            for _ in 0..4 {
                let Ok(Ok(peer_box)) =
                    tokio::time::timeout(Duration::from_secs(12), host_ep.accept()).await
                else {
                    break;
                };
                let accepted_inner = Arc::clone(&accepted_host);
                tokio::spawn(async move {
                    let peer: Arc<dyn PeerTransport> = Arc::from(peer_box);
                    complete_handshake(peer.as_ref()).await;
                    accepted_inner.fetch_add(1, Ordering::SeqCst);
                    while let Ok(Some(msg)) = peer.recv_control().await {
                        if let ControlMessage::Ping { seq, client_ts_us } = msg {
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
        });
    });

    let ticket = ready_rx.recv_timeout(Duration::from_secs(10)).unwrap();
    let listener = Arc::new(RecordingSessionListener::default());
    let req = MobileConnectRequest {
        ticket_or_endpoint: ticket,
        device_id: None,
        direct_addrs: Vec::new(),
        relay_url: None,
        auth_kind: MobileAuthKind::TrustedPeer,
        credential: String::new(),
        initial_interaction_mode: MobileInteractionMode::MousePointer,
        quality_preset: MobileQualityPreset::Auto,
        target_fps: 60,
        audio_enabled: false,
        max_screen_fps: 60,
        allow_unattended_fallback: false,
        force_takeover: false,
    };

    block_on_current_thread(async {
        let session = Arc::clone(&rt)
            .connect_session(req, listener.clone())
            .await
            .expect("connect session");

        // 模拟切网瞬间连续到达的多次网络拓扑变更通知，验证单飞合并与无红框平滑重连。
        for _ in 0..3 {
            Arc::clone(&rt).notify_network_changed();
            tokio::time::sleep(Duration::from_millis(20)).await;
        }

        let deadline = tokio::time::Instant::now() + Duration::from_secs(10);
        while tokio::time::Instant::now() < deadline {
            if accepted_count.load(Ordering::SeqCst) >= 2
                && session.snapshot().phase == MobileSessionPhase::Streaming
                && !session.is_network_reconnect_active()
                && !rt.is_network_change_in_flight()
            {
                break;
            }
            tokio::time::sleep(Duration::from_millis(40)).await;
        }

        let recovered_count = accepted_count.load(Ordering::SeqCst);
        let recovered_gen = session.connection_generation();
        assert!(
            recovered_count >= 2,
            "host should accept reconnected session after network switch burst, got {recovered_count}"
        );
        assert_eq!(session.snapshot().phase, MobileSessionPhase::Streaming);
        assert!(!session.is_network_reconnect_active());
        assert!(!rt.is_network_change_in_flight());

        // 稳态观测窗口：确保单飞合并后不再出现冗余二次重连或代次跳变。
        tokio::time::sleep(Duration::from_millis(500)).await;
        assert_eq!(
            accepted_count.load(Ordering::SeqCst),
            recovered_count,
            "accepted connection count must remain stable after recovery"
        );
        assert_eq!(
            session.connection_generation(),
            recovered_gen,
            "session generation must remain stable after recovery"
        );
        assert_eq!(session.snapshot().phase, MobileSessionPhase::Streaming);
        assert!(
            listener.errors.lock().unwrap().is_empty(),
            "network switch auto-reconnect must not emit blocking session errors, got {:?}",
            listener.errors.lock().unwrap()
        );
        assert!(
            listener
                .snapshots
                .lock()
                .unwrap()
                .iter()
                .any(|s| s.phase == MobileSessionPhase::Reconnecting),
            "network switch auto-reconnect should surface non-blocking Reconnecting phase"
        );

        Arc::clone(&session)
            .disconnect("test complete".to_owned())
            .await
            .expect("clean disconnect");
    });
}

#[test]
fn network_auto_reconnect_fast_fails_on_auth_rejection() {
    let dir = tempdir().expect("tempdir");
    let rt = MobileCoreRuntime::create(
        MobileRuntimeConfig {
            files_dir: dir.path().join("files").to_string_lossy().into_owned(),
            cache_dir: dir.path().join("cache").to_string_lossy().into_owned(),
            device_name: "Android AuthRejectTest".to_owned(),
            client_os: Some("android".to_owned()),
        },
        Arc::new(SessionTestKeychain::default()),
    )
    .expect("create runtime");

    let reject_reason = "远端已撤销信任凭据，请重新验证".to_owned();
    let reject_reason_host = reject_reason.clone();
    let accepted_count = Arc::new(AtomicUsize::new(0));
    let accepted_host = Arc::clone(&accepted_count);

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
                let bound = host_ep.current_endpoint().unwrap().bound_sockets();
                addr.direct_addrs = bound.into_iter().map(|s| s.to_string()).collect();
            }
            let ticket = build_share_ticket(
                addr,
                Some("Win11-AuthReject".to_owned()),
                Some(DeviceOs::Windows),
            )
            .unwrap();
            ready_tx.send(ticket).unwrap();

            // 第一次连接正常完成握手；随后重连时拒绝鉴权，验证快速失败而不反复退避重试。
            if let Ok(Ok(peer_box)) =
                tokio::time::timeout(Duration::from_secs(10), host_ep.accept()).await
            {
                let peer: Arc<dyn PeerTransport> = Arc::from(peer_box);
                complete_handshake(peer.as_ref()).await;
                accepted_host.fetch_add(1, Ordering::SeqCst);
                tokio::time::sleep(Duration::from_millis(80)).await;
                drop(peer);
            }

            if let Ok(Ok(peer_box)) =
                tokio::time::timeout(Duration::from_secs(10), host_ep.accept()).await
            {
                let peer: Arc<dyn PeerTransport> = Arc::from(peer_box);
                accepted_host.fetch_add(1, Ordering::SeqCst);
                let _ = peer.recv_control().await;
                let _ = peer
                    .send_control(&ControlMessage::AuthChallenge {
                        nonce: [0x55; 32],
                        methods: vec![AuthMethod::TrustedPeerKey],
                    })
                    .await;
                let _ = peer.recv_control().await;
                let _ = peer
                    .send_control(&ControlMessage::AuthResult {
                        accepted: false,
                        reason: Some(reject_reason_host),
                        granted_mode: AccessMode::ViewOnly,
                    })
                    .await;
                tokio::time::sleep(Duration::from_millis(200)).await;
            }
        });
    });

    let ticket = ready_rx.recv_timeout(Duration::from_secs(10)).unwrap();
    let listener = Arc::new(RecordingSessionListener::default());
    let req = MobileConnectRequest {
        ticket_or_endpoint: ticket,
        device_id: None,
        direct_addrs: Vec::new(),
        relay_url: None,
        auth_kind: MobileAuthKind::TrustedPeer,
        credential: String::new(),
        initial_interaction_mode: MobileInteractionMode::MousePointer,
        quality_preset: MobileQualityPreset::Auto,
        target_fps: 60,
        audio_enabled: false,
        max_screen_fps: 60,
        allow_unattended_fallback: false,
        force_takeover: false,
    };

    block_on_current_thread(async {
        let session = Arc::clone(&rt)
            .connect_session(req, listener.clone())
            .await
            .expect("connect session");

        let started = Instant::now();
        let deadline = tokio::time::Instant::now() + Duration::from_secs(6);
        while tokio::time::Instant::now() < deadline {
            if session.snapshot().phase == MobileSessionPhase::Failed {
                break;
            }
            tokio::time::sleep(Duration::from_millis(30)).await;
        }

        assert_eq!(
            session.snapshot().phase,
            MobileSessionPhase::Failed,
            "AuthFailed during auto-reconnect must transition to Failed"
        );
        assert!(
            started.elapsed() < Duration::from_secs(5),
            "AuthFailed must fast-fail without exhausting all 6 backoff rounds"
        );
        assert_eq!(accepted_count.load(Ordering::SeqCst), 2);
        let errors = listener.errors.lock().unwrap().clone();
        assert!(
            errors.iter().any(|e| e.contains(&reject_reason)),
            "on_session_error must surface auth rejection reason, got {errors:?}"
        );
    });
}

/// 模拟主机在流协商结束后才通告能力，覆盖初连和服务接管重连。
async fn send_host_capabilities(peer: &dyn PeerTransport) {
    peer.send_control(&ControlMessage::PeerCapabilitiesExt {
        feature_bits: FEAT_TRAVERSAL_V3 | FEAT_VIDEO_DELIVERY_FEEDBACK,
        hw_encode: true,
        capture_backend: "test".to_owned(),
    })
    .await
    .expect("send host capabilities");
}

async fn complete_handshake(peer: &dyn PeerTransport) {
    let Some(ControlMessage::Hello(_)) = peer.recv_control().await.unwrap() else {
        panic!("expected Hello");
    };
    peer.send_control(&ControlMessage::AuthChallenge {
        nonce: [0x44; 32],
        methods: vec![AuthMethod::TrustedPeerKey],
    })
    .await
    .unwrap();
    let Some(ControlMessage::AuthResponse(_)) = peer.recv_control().await.unwrap() else {
        panic!("expected AuthResponse");
    };
    peer.send_control(&ControlMessage::AuthResult {
        accepted: true,
        reason: None,
        granted_mode: AccessMode::FullControl,
    })
    .await
    .unwrap();
    let _ = peer.recv_control().await.unwrap();
    peer.send_control(&ControlMessage::DisplayTopology(vec![
        DisplayDescriptor::default(),
    ]))
    .await
    .unwrap();
    peer.send_control(&ControlMessage::HostInfo {
        host_os: DeviceOs::Windows,
        host_name: "Win11-Test".to_owned(),
        capabilities: HostPlatformCapabilities::default(),
    })
    .await
    .unwrap();
    peer.send_control(&ControlMessage::NegotiateStream(StreamNegotiation {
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
    }))
    .await
    .unwrap();
}

fn block_on_current_thread<F: std::future::Future>(fut: F) -> F::Output {
    let rt = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .unwrap();
    rt.block_on(fut)
}

fn create_test_runtime(device_name: &str) -> (tempfile::TempDir, Arc<MobileCoreRuntime>) {
    let dir = tempdir().expect("tempdir");
    let rt = MobileCoreRuntime::create(
        MobileRuntimeConfig {
            files_dir: dir.path().join("files").to_string_lossy().into_owned(),
            cache_dir: dir.path().join("cache").to_string_lossy().into_owned(),
            device_name: device_name.to_owned(),
            client_os: Some("android".to_owned()),
        },
        Arc::new(SessionTestKeychain::default()),
    )
    .expect("create runtime");
    (dir, rt)
}

fn default_connect_request(ticket: String) -> MobileConnectRequest {
    MobileConnectRequest {
        ticket_or_endpoint: ticket,
        device_id: None,
        direct_addrs: Vec::new(),
        relay_url: None,
        auth_kind: MobileAuthKind::TrustedPeer,
        credential: String::new(),
        initial_interaction_mode: MobileInteractionMode::MousePointer,
        quality_preset: MobileQualityPreset::Auto,
        target_fps: 60,
        audio_enabled: false,
        max_screen_fps: 60,
        allow_unattended_fallback: false,
        force_takeover: false,
    }
}

async fn bind_loopback_host(host_name: &str) -> (Arc<IrohTransportEndpoint>, String) {
    let mut cfg = EndpointConfig::loopback();
    cfg.bind_loopback_only = true;
    let host_ep = Arc::new(IrohTransportEndpoint::bind(cfg).await.unwrap());
    let mut addr = host_ep.local_peer_address().unwrap();
    if addr.direct_addrs.is_empty() {
        let bound = host_ep.current_endpoint().unwrap().bound_sockets();
        addr.direct_addrs = bound.into_iter().map(|s| s.to_string()).collect();
    }
    let ticket =
        build_share_ticket(addr, Some(host_name.to_owned()), Some(DeviceOs::Windows)).unwrap();
    (host_ep, ticket)
}

async fn keep_alive_ping_pong(peer: Arc<dyn PeerTransport>) {
    while let Ok(Some(msg)) = peer.recv_control().await {
        if let ControlMessage::Ping { seq, client_ts_us } = msg {
            let _ = peer
                .send_control(&ControlMessage::Pong {
                    seq,
                    client_ts_us,
                    host_rx_us: client_ts_us,
                })
                .await;
        }
    }
}

async fn complete_handshake_with_pause(
    peer: &dyn PeerTransport,
    pause: Option<(
        tokio::sync::oneshot::Sender<()>,
        tokio::sync::oneshot::Receiver<()>,
    )>,
) {
    let Some(ControlMessage::Hello(_)) = peer.recv_control().await.unwrap() else {
        panic!("expected Hello");
    };
    peer.send_control(&ControlMessage::AuthChallenge {
        nonce: [0x44; 32],
        methods: vec![AuthMethod::TrustedPeerKey],
    })
    .await
    .unwrap();
    let Some(ControlMessage::AuthResponse(_)) = peer.recv_control().await.unwrap() else {
        panic!("expected AuthResponse");
    };
    peer.send_control(&ControlMessage::AuthResult {
        accepted: true,
        reason: None,
        granted_mode: AccessMode::FullControl,
    })
    .await
    .unwrap();
    let _ = peer.recv_control().await.unwrap();
    peer.send_control(&ControlMessage::DisplayTopology(vec![
        DisplayDescriptor::default(),
    ]))
    .await
    .unwrap();
    peer.send_control(&ControlMessage::HostInfo {
        host_os: DeviceOs::Windows,
        host_name: "Win11-Test".to_owned(),
        capabilities: HostPlatformCapabilities::default(),
    })
    .await
    .unwrap();
    if let Some((paused_tx, resume_rx)) = pause {
        let _ = paused_tx.send(());
        let _ = resume_rx.await;
    }
    peer.send_control(&ControlMessage::NegotiateStream(StreamNegotiation {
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
    }))
    .await
    .unwrap();
}

#[test]
fn rebind_swap_shutdown_and_notify_triggers_single_recovery() {
    let (_dir, rt) = create_test_runtime("Android SingleRebindTest");
    let accepted_count = Arc::new(AtomicUsize::new(0));
    let accepted_host = Arc::clone(&accepted_count);

    let (ready_tx, ready_rx) = std::sync::mpsc::channel();
    std::thread::spawn(move || {
        let host_rt = tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .enable_all()
            .build()
            .unwrap();
        host_rt.block_on(async move {
            let (host_ep, ticket) = bind_loopback_host("Win11-SingleRebind").await;
            ready_tx.send(ticket).unwrap();
            for _ in 0..4 {
                let Ok(Ok(peer_box)) =
                    tokio::time::timeout(Duration::from_secs(10), host_ep.accept()).await
                else {
                    break;
                };
                let accepted_inner = Arc::clone(&accepted_host);
                tokio::spawn(async move {
                    let peer: Arc<dyn PeerTransport> = Arc::from(peer_box);
                    complete_handshake(peer.as_ref()).await;
                    accepted_inner.fetch_add(1, Ordering::SeqCst);
                    keep_alive_ping_pong(peer).await;
                });
            }
        });
    });

    let ticket = ready_rx.recv_timeout(Duration::from_secs(10)).unwrap();
    let listener = Arc::new(RecordingSessionListener::default());

    block_on_current_thread(async {
        let session = Arc::clone(&rt)
            .connect_session(default_connect_request(ticket), listener.clone())
            .await
            .expect("connect session");
        assert_eq!(rt.transport_endpoint_generation(), 0);

        Arc::clone(&rt).notify_network_changed();

        let deadline = tokio::time::Instant::now() + Duration::from_secs(8);
        while tokio::time::Instant::now() < deadline {
            if accepted_count.load(Ordering::SeqCst) >= 2
                && session.snapshot().phase == MobileSessionPhase::Streaming
                && !session.is_network_reconnect_active()
                && !rt.is_network_change_in_flight()
            {
                break;
            }
            tokio::time::sleep(Duration::from_millis(30)).await;
        }

        let recovered_gen = session.connection_generation();
        assert_eq!(rt.transport_endpoint_generation(), 1);
        assert_eq!(accepted_count.load(Ordering::SeqCst), 2);
        assert_eq!(session.snapshot().phase, MobileSessionPhase::Streaming);

        tokio::time::sleep(Duration::from_millis(500)).await;
        assert_eq!(
            accepted_count.load(Ordering::SeqCst),
            2,
            "single force_rebind + shutdown + session notify must recover exactly once"
        );
        assert_eq!(session.connection_generation(), recovered_gen);
        assert!(listener.errors.lock().unwrap().is_empty());

        Arc::clone(&session)
            .disconnect("test complete".to_owned())
            .await
            .expect("clean disconnect");
    });
}

fn assert_event_during_dial_loops_once_more(advance_endpoint_gen: bool) {
    let (_dir, rt) = create_test_runtime("Android DialRaceTest");
    let accepted_count = Arc::new(AtomicUsize::new(0));
    let accepted_host = Arc::clone(&accepted_count);

    let (ready_tx, ready_rx) = std::sync::mpsc::channel();
    let (dial2_paused_tx, dial2_paused_rx) = tokio::sync::oneshot::channel();
    let (dial2_resume_tx, dial2_resume_rx) = tokio::sync::oneshot::channel();

    std::thread::spawn(move || {
        let host_rt = tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .enable_all()
            .build()
            .unwrap();
        host_rt.block_on(async move {
            let (host_ep, ticket) = bind_loopback_host("Win11-DialRace").await;
            ready_tx.send(ticket).unwrap();
            let mut pause = Some((dial2_paused_tx, dial2_resume_rx));

            for conn_idx in 1..=5 {
                let Ok(Ok(peer_box)) =
                    tokio::time::timeout(Duration::from_secs(10), host_ep.accept()).await
                else {
                    break;
                };
                let accepted_inner = Arc::clone(&accepted_host);
                let conn_pause = if conn_idx == 2 { pause.take() } else { None };
                tokio::spawn(async move {
                    let peer: Arc<dyn PeerTransport> = Arc::from(peer_box);
                    accepted_inner.fetch_add(1, Ordering::SeqCst);
                    complete_handshake_with_pause(peer.as_ref(), conn_pause).await;
                    keep_alive_ping_pong(peer).await;
                });
            }
        });
    });

    let ticket = ready_rx.recv_timeout(Duration::from_secs(10)).unwrap();
    let listener = Arc::new(RecordingSessionListener::default());

    block_on_current_thread(async {
        let session = Arc::clone(&rt)
            .connect_session(default_connect_request(ticket), listener.clone())
            .await
            .expect("connect session");
        let initial_gen = session.connection_generation();
        session
            .notify_transport_dropped_for_test(initial_gen, "initial drop")
            .await;

        tokio::time::timeout(Duration::from_secs(8), dial2_paused_rx)
            .await
            .expect("second connection must reach mid-handshake pause")
            .unwrap();

        if advance_endpoint_gen {
            rt.rebind_transport_for_test()
                .await
                .expect("rebind endpoint during dial");
        } else {
            // 握手期间 orchestrator 已切到新代次，触发该新代次掉线以验证退出判定会再重连一轮。
            let in_progress_gen = session.connection_generation();
            assert!(in_progress_gen > initial_gen);
            session
                .notify_transport_dropped_for_test(in_progress_gen, "drop during dial")
                .await;
        }
        let _ = dial2_resume_tx.send(());

        let deadline = tokio::time::Instant::now() + Duration::from_secs(8);
        while tokio::time::Instant::now() < deadline {
            if accepted_count.load(Ordering::SeqCst) >= 3
                && session.snapshot().phase == MobileSessionPhase::Streaming
                && !session.is_network_reconnect_active()
            {
                break;
            }
            tokio::time::sleep(Duration::from_millis(30)).await;
        }

        let stable_gen = session.connection_generation();
        assert_eq!(
            accepted_count.load(Ordering::SeqCst),
            3,
            "event advancing during dial must trigger exactly one additional reconnect"
        );
        assert_eq!(session.snapshot().phase, MobileSessionPhase::Streaming);

        tokio::time::sleep(Duration::from_millis(500)).await;
        assert_eq!(accepted_count.load(Ordering::SeqCst), 3);
        assert_eq!(session.connection_generation(), stable_gen);
        assert!(listener.errors.lock().unwrap().is_empty());

        Arc::clone(&session)
            .disconnect("test complete".to_owned())
            .await
            .expect("clean disconnect");
    });
}

#[test]
fn endpoint_generation_advancing_during_dial_loops_once_more() {
    assert_event_during_dial_loops_once_more(true);
}

#[test]
fn transport_drop_advancing_during_dial_loops_once_more() {
    assert_event_during_dial_loops_once_more(false);
}

#[test]
fn network_auto_reconnect_yields_to_service_takeover_while_waiting_for_mutex() {
    let (_dir, rt) = create_test_runtime("Android TakeoverPreemptTest");
    let accepted_count = Arc::new(AtomicUsize::new(0));
    let accepted_host = Arc::clone(&accepted_count);

    let (ready_tx, ready_rx) = std::sync::mpsc::channel();
    std::thread::spawn(move || {
        let host_rt = tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .enable_all()
            .build()
            .unwrap();
        host_rt.block_on(async move {
            let (host_ep, ticket) = bind_loopback_host("Win11-TakeoverYield").await;
            ready_tx.send(ticket).unwrap();
            for _ in 0..3 {
                let Ok(Ok(peer_box)) =
                    tokio::time::timeout(Duration::from_secs(10), host_ep.accept()).await
                else {
                    break;
                };
                let accepted_inner = Arc::clone(&accepted_host);
                tokio::spawn(async move {
                    let peer: Arc<dyn PeerTransport> = Arc::from(peer_box);
                    complete_handshake(peer.as_ref()).await;
                    accepted_inner.fetch_add(1, Ordering::SeqCst);
                    keep_alive_ping_pong(peer).await;
                });
            }
        });
    });

    let ticket = ready_rx.recv_timeout(Duration::from_secs(10)).unwrap();
    let listener = Arc::new(RecordingSessionListener::default());

    block_on_current_thread(async {
        let session = Arc::clone(&rt)
            .connect_session(default_connect_request(ticket), listener.clone())
            .await
            .expect("connect session");
        let initial_gen = session.connection_generation();
        let initial_pump = session
            .active_pump_cancel_token()
            .expect("active pump cancel token");
        let snaps_before = listener.snapshots.lock().unwrap().len();

        let mutex_guard = session.lock_reconnect_mutex_for_test().await;
        let waiting_session = Arc::clone(&session);
        let waiter = tokio::spawn(async move {
            waiting_session
                .run_network_auto_reconnect_once_for_test(Some(initial_gen))
                .await
        });

        tokio::time::sleep(Duration::from_millis(50)).await;
        session.set_service_takeover_reconnecting_for_test(true);
        drop(mutex_guard);

        let ran_reconnect = waiter.await.expect("join waiter").expect("yield cleanly");
        assert!(
            !ran_reconnect,
            "NetworkAuto must yield cleanly when service takeover becomes active before acquiring reconnect_mutex"
        );
        assert_eq!(accepted_count.load(Ordering::SeqCst), 1);
        assert_eq!(session.connection_generation(), initial_gen);
        assert!(!initial_pump.is_cancelled());
        assert!(session.is_service_takeover_reconnecting());
        // 既有存活会话后台可能继续推送遥测 Streaming 快照，但礼让的 NetworkAuto 不得发出任何 Reconnecting 快照。
        let new_snaps = listener.snapshots.lock().unwrap()[snaps_before..].to_vec();
        assert!(
            new_snaps
                .iter()
                .all(|s| s.phase == MobileSessionPhase::Streaming),
            "yielding NetworkAuto must not emit Reconnecting or Failed snapshots, got {:?}",
            new_snaps.iter().map(|s| s.phase).collect::<Vec<_>>()
        );
        assert!(listener.errors.lock().unwrap().is_empty());

        session.set_service_takeover_reconnecting_for_test(false);
        Arc::clone(&session)
            .disconnect("test complete".to_owned())
            .await
            .expect("clean disconnect");
    });
}

#[test]
fn close_during_successful_recovery_skips_recovered_snapshot_emit() {
    struct CloseOnRecoveredStreamingListener {
        session: Mutex<Option<Weak<MobileRemoteSession>>>,
        saw_reconnecting: AtomicBool,
        closed_on_recovery: AtomicBool,
        snapshots_at_close: AtomicUsize,
        phases: Mutex<Vec<MobileSessionPhase>>,
    }

    impl MobileSessionListener for CloseOnRecoveredStreamingListener {
        fn on_session_snapshot_changed(&self, snapshot: MobileSessionSnapshot) {
            let count = {
                let mut phases = self.phases.lock().unwrap();
                phases.push(snapshot.phase);
                phases.len()
            };
            if snapshot.phase == MobileSessionPhase::Reconnecting {
                self.saw_reconnecting.store(true, Ordering::SeqCst);
                return;
            }
            if snapshot.phase == MobileSessionPhase::Streaming
                && self.saw_reconnecting.load(Ordering::SeqCst)
                && !self.closed_on_recovery.swap(true, Ordering::SeqCst)
            {
                self.snapshots_at_close.store(count, Ordering::SeqCst);
                if let Some(session) = self
                    .session
                    .lock()
                    .unwrap()
                    .as_ref()
                    .and_then(Weak::upgrade)
                {
                    session.mark_closed_for_test();
                }
            }
        }

        fn on_video_size_changed(&self, _display_id: i32, _width: i32, _height: i32) {}

        fn on_cursor_updated(&self, _cursor: MobileCursorSnapshot) {}

        fn on_remote_clipboard_text(&self, _text: String) {}

        fn on_system_control_ack(&self, _action: String, _accepted: bool, _detail: Option<String>) {
        }

        fn on_session_error(&self, _message: String) {}
    }

    let (_dir, rt) = create_test_runtime("Android CloseRecoveryTest");
    let accepted_count = Arc::new(AtomicUsize::new(0));
    let accepted_host = Arc::clone(&accepted_count);

    let (ready_tx, ready_rx) = std::sync::mpsc::channel();
    std::thread::spawn(move || {
        let host_rt = tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .enable_all()
            .build()
            .unwrap();
        host_rt.block_on(async move {
            let (host_ep, ticket) = bind_loopback_host("Win11-CloseRecovery").await;
            ready_tx.send(ticket).unwrap();
            for _ in 0..4 {
                let Ok(Ok(peer_box)) =
                    tokio::time::timeout(Duration::from_secs(10), host_ep.accept()).await
                else {
                    break;
                };
                let accepted_inner = Arc::clone(&accepted_host);
                tokio::spawn(async move {
                    let peer: Arc<dyn PeerTransport> = Arc::from(peer_box);
                    complete_handshake(peer.as_ref()).await;
                    accepted_inner.fetch_add(1, Ordering::SeqCst);
                    keep_alive_ping_pong(peer).await;
                });
            }
        });
    });

    let ticket = ready_rx.recv_timeout(Duration::from_secs(10)).unwrap();
    let listener = Arc::new(CloseOnRecoveredStreamingListener {
        session: Mutex::new(None),
        saw_reconnecting: AtomicBool::new(false),
        closed_on_recovery: AtomicBool::new(false),
        snapshots_at_close: AtomicUsize::new(0),
        phases: Mutex::new(Vec::new()),
    });

    block_on_current_thread(async {
        let session = Arc::clone(&rt)
            .connect_session(default_connect_request(ticket), listener.clone())
            .await
            .expect("connect session");
        *listener.session.lock().unwrap() = Some(Arc::downgrade(&session));

        let initial_gen = session.connection_generation();
        session
            .notify_transport_dropped_for_test(initial_gen, "trigger recovery")
            .await;

        let deadline = tokio::time::Instant::now() + Duration::from_secs(8);
        while tokio::time::Instant::now() < deadline {
            if listener.closed_on_recovery.load(Ordering::SeqCst)
                && !session.is_network_reconnect_active()
            {
                break;
            }
            tokio::time::sleep(Duration::from_millis(25)).await;
        }

        assert!(listener.closed_on_recovery.load(Ordering::SeqCst));
        assert!(!session.is_network_reconnect_active());
        tokio::time::sleep(Duration::from_millis(200)).await;
        let phases = listener.phases.lock().unwrap().clone();
        assert_eq!(
            phases.len(),
            listener.snapshots_at_close.load(Ordering::SeqCst),
            "closing during successful recovery must skip the trailing recovered emit_snapshot_changed, got phases={phases:?}"
        );
    });
}

#[test]
fn session_taken_over_advertises_capability_and_suppresses_auto_reconnect() {
    use nndesk_mobile_core::runtime::diagnostics::{
        mobile_session_capabilities_ext, mobile_viewer_capabilities_ext,
    };
    use nndesk_protocol::FEAT_SAME_ACCOUNT_TAKEOVER;

    assert_ne!(
        mobile_session_capabilities_ext().feature_bits & FEAT_SAME_ACCOUNT_TAKEOVER,
        0,
        "活跃远控会话必须宣告 FEAT_SAME_ACCOUNT_TAKEOVER"
    );
    assert_eq!(
        mobile_viewer_capabilities_ext().feature_bits & FEAT_SAME_ACCOUNT_TAKEOVER,
        0,
        "轻量免视频 RPC 连接不应宣告桌面接管位"
    );

    let (_dir, rt) = create_test_runtime("Android TakeoverVictimTest");
    let (ready_tx, ready_rx) = std::sync::mpsc::channel();
    std::thread::spawn(move || {
        let host_rt = tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .enable_all()
            .build()
            .unwrap();
        host_rt.block_on(async move {
            let (host_ep, ticket) = bind_loopback_host("Win11-TakeoverVictim").await;
            ready_tx.send(ticket).unwrap();
            let Ok(Ok(peer_box)) =
                tokio::time::timeout(Duration::from_secs(10), host_ep.accept()).await
            else {
                return;
            };
            let peer: Arc<dyn PeerTransport> = Arc::from(peer_box);
            complete_handshake(peer.as_ref()).await;
            tokio::time::sleep(Duration::from_millis(80)).await;
            let _ = peer
                .send_control(&ControlMessage::SessionTakenOver {
                    by_client_name: "Office-PC".to_owned(),
                    reason: "会话已被您的另一台设备（Office-PC）接管".to_owned(),
                })
                .await;
            tokio::time::sleep(Duration::from_millis(300)).await;
        });
    });

    let ticket = ready_rx.recv_timeout(Duration::from_secs(10)).unwrap();
    let listener = Arc::new(RecordingSessionListener::default());

    block_on_current_thread(async {
        let session = Arc::clone(&rt)
            .connect_session(default_connect_request(ticket), listener.clone())
            .await
            .expect("connect session");

        let deadline = tokio::time::Instant::now() + Duration::from_secs(5);
        while tokio::time::Instant::now() < deadline {
            if session.snapshot().phase == MobileSessionPhase::Failed {
                break;
            }
            tokio::time::sleep(Duration::from_millis(25)).await;
        }

        let snap = session.snapshot();
        assert_eq!(snap.phase, MobileSessionPhase::Failed);
        assert!(
            snap.last_error
                .as_deref()
                .is_some_and(|e| e.contains("Office-PC") && e.contains("接管")),
            "被接管原因必须原样保留在 snapshot.last_error，实际：{:?}",
            snap.last_error
        );
        assert!(
            !session.is_network_reconnect_active() && !session.is_service_takeover_reconnecting(),
            "收到 SessionTakenOver 后必须彻底抑制网络与服务自动重连"
        );
        let errors = listener.errors.lock().unwrap();
        assert!(
            errors.iter().any(|e| e.contains("Office-PC")),
            "listener 必须收到被接管错误通知：{errors:?}"
        );
    });
}
