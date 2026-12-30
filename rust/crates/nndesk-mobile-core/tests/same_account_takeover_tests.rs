//! 同账号会话接管核心回归测试：
//! 1. 验证 `force_takeover: false` 遇到被控端 `SessionTakeoverConflict { takeover_allowed: true }` 返回结构化错误，
//!    随后 `force_takeover: true` 发送 `SessionTakeoverRequest { force_replace_desktop: true }` 并成功进入 `Streaming`；
//! 2. 验证策略拒绝（`takeover_allowed: false`）原样返回结构化 `MobileError::SessionTakeoverConflict`；
//! 3. 验证 6 位数字凭据开启 `allow_unattended_fallback: true` 触发单次密码回退时，不透传 `force_takeover`；
//! 4. 验证被控端发送 `SessionTakenOver` 后立刻关闭传输并与断流回调并发竞态时，旧端稳定收敛至 `Failed`、
//!    保留被接管原因且彻底抑制网络与服务自动重连。
//!
//! @author kongweiguang

use std::{
    sync::{
        Arc, Mutex,
        atomic::{AtomicBool, AtomicUsize, Ordering},
    },
    time::{Duration, Instant},
};

use nndesk_application::ports::transport::{PeerTransport, TransportEndpoint};
use nndesk_domain::{AccessMode, ChromaSubsampling, ColorDepth, DeviceOs, VideoCodecKind};
use nndesk_mobile_core::{
    MobileAuthKind, MobileConnectRequest, MobileCoreRuntime, MobileCursorSnapshot, MobileError,
    MobileInteractionMode, MobileMasterKeyProvider, MobileQualityPreset, MobileRuntimeConfig,
    MobileSessionListener, MobileSessionPhase, MobileSessionSnapshot,
};
use nndesk_protocol::{
    AuthMethod, ControlMessage, DisplayDescriptor, HostPlatformCapabilities,
    SessionTakeoverConflict, StreamNegotiation, compute_auth_proof_digest,
};
use nndesk_transport::{EndpointConfig, IrohTransportEndpoint, build_share_ticket};
use tempfile::{TempDir, tempdir};
use tokio::sync::Notify;

const SERVER_NONCE: [u8; 32] = [0x6B; 32];

/// 内存密钥库测试替身，确保每个用例拥有隔离的运行时状态。
#[derive(Default)]
struct InMemoryKeychain {
    key: Mutex<Option<Vec<u8>>>,
}

impl MobileMasterKeyProvider for InMemoryKeychain {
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

/// 记录快照与错误回调的事件监听器，使用 `Notify` 避免盲等轮询。
#[derive(Default)]
struct TakeoverTestListener {
    errors: Mutex<Vec<String>>,
    failed_notify: Notify,
    error_notify: Notify,
}

impl MobileSessionListener for TakeoverTestListener {
    fn on_session_snapshot_changed(&self, snapshot: MobileSessionSnapshot) {
        if snapshot.phase == MobileSessionPhase::Failed {
            self.failed_notify.notify_one();
        }
    }

    fn on_video_size_changed(&self, _display_id: i32, _width: i32, _height: i32) {}

    fn on_cursor_updated(&self, _cursor: MobileCursorSnapshot) {}

    fn on_remote_clipboard_text(&self, _text: String) {}

    fn on_system_control_ack(&self, _action: String, _accepted: bool, _detail: Option<String>) {}

    fn on_session_error(&self, message: String) {
        self.errors.lock().unwrap().push(message);
        self.error_notify.notify_one();
    }
}

/// 在独立当前线程 Tokio 运行时执行异步测试体，隔离测试线程上下文。
fn block_on_test<F: std::future::Future>(future: F) -> F::Output {
    tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .unwrap()
        .block_on(future)
}

/// 创建目录隔离的移动端核心运行时，避免设备簿与缓存跨用例串味。
fn create_test_runtime(device_name: &str) -> (TempDir, Arc<MobileCoreRuntime>) {
    let dir = tempdir().expect("create tempdir");
    let runtime = MobileCoreRuntime::create(
        MobileRuntimeConfig {
            files_dir: dir.path().join("files").to_string_lossy().into_owned(),
            cache_dir: dir.path().join("cache").to_string_lossy().into_owned(),
            device_name: device_name.to_owned(),
            client_os: Some("android".to_owned()),
        },
        Arc::new(InMemoryKeychain::default()),
    )
    .expect("create mobile core runtime");
    (dir, runtime)
}

/// 绑定仅监听回环地址的 Iroh QUIC 模拟被控端，并生成标准分享票据供客户端拨号。
async fn bind_loopback_host(host_name: &str) -> (Arc<IrohTransportEndpoint>, String) {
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
    let ticket =
        build_share_ticket(addr, Some(host_name.to_owned()), Some(DeviceOs::Windows)).unwrap();
    (host_ep, ticket)
}

/// 构造默认免密连接请求，调用方可按用例覆写 `force_takeover` 或鉴权参数。
fn trusted_connect_request(ticket: String, force_takeover: bool) -> MobileConnectRequest {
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
        force_takeover,
    }
}

/// 读取握手后至 `UpdateProfile` 前的所有控制帧，并返回是否观测到 `SessionTakeoverRequest`。
async fn recv_until_update_profile(peer: &dyn PeerTransport) -> Option<bool> {
    let mut takeover_flag = None;
    loop {
        match tokio::time::timeout(Duration::from_secs(4), peer.recv_control()).await {
            Ok(Ok(Some(ControlMessage::SessionTakeoverRequest {
                force_replace_desktop,
            }))) => {
                takeover_flag = Some(force_replace_desktop);
            }
            Ok(Ok(Some(ControlMessage::UpdateProfile(_)))) => return takeover_flag,
            Ok(Ok(Some(ControlMessage::SessionReconnectClaim { .. }))) => continue,
            Ok(Ok(Some(ControlMessage::PeerCapabilitiesExt { .. }))) => continue,
            other => panic!("expected UpdateProfile during handshake, got {other:?}"),
        }
    }
}

/// 向客户端下发标准拓扑、主机信息与流协商帧以完成入流。
async fn send_stream_bootstrap(peer: &dyn PeerTransport, host_name: &str) {
    peer.send_control(&ControlMessage::DisplayTopology(vec![
        DisplayDescriptor::default(),
    ]))
    .await
    .unwrap();
    peer.send_control(&ControlMessage::HostInfo {
        host_os: DeviceOs::Windows,
        host_name: host_name.to_owned(),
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

/// 完成一次免密鉴权握手（不含流协商），返回已认证对端用于后续冲突或建流分支。
async fn complete_trusted_auth(peer: &dyn PeerTransport) {
    let Some(ControlMessage::Hello(_)) = peer.recv_control().await.unwrap() else {
        panic!("expected Hello");
    };
    peer.send_control(&ControlMessage::AuthChallenge {
        nonce: SERVER_NONCE,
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
}

/// 验证首次建链遇允许接管冲突返回结构化错误，随后显式 `force_takeover: true` 发送接管帧并成功入流。
#[test]
fn takeover_conflict_then_explicit_force_takeover_succeeds() {
    let (_dir, runtime) = create_test_runtime("Android TakeoverFlowTest");
    let conn1_takeover = Arc::new(Mutex::new(None::<Option<bool>>));
    let conn2_takeover = Arc::new(Mutex::new(None::<Option<bool>>));
    let conn1_obs = Arc::clone(&conn1_takeover);
    let conn2_obs = Arc::clone(&conn2_takeover);

    let (ready_tx, ready_rx) = std::sync::mpsc::channel();
    std::thread::spawn(move || {
        let host_rt = tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .enable_all()
            .build()
            .unwrap();
        host_rt.block_on(async move {
            let (host_ep, ticket) = bind_loopback_host("Win11-TakeoverFlow").await;
            ready_tx.send(ticket).unwrap();

            // 第一次连接（force_takeover = false）：返回允许接管的结构化冲突。
            if let Ok(Ok(peer_box)) =
                tokio::time::timeout(Duration::from_secs(10), host_ep.accept()).await
            {
                let peer: Arc<dyn PeerTransport> = Arc::from(peer_box);
                complete_trusted_auth(peer.as_ref()).await;
                let observed = recv_until_update_profile(peer.as_ref()).await;
                *conn1_obs.lock().unwrap() = Some(observed);
                peer.send_control(&ControlMessage::SessionTakeoverConflict(
                    SessionTakeoverConflict {
                        holder_name: "Office-PC".to_owned(),
                        takeover_allowed: true,
                        reason: "当前会话正由 Office-PC 占用，确认后可接管".to_owned(),
                    },
                ))
                .await
                .unwrap();
                let _ = peer
                    .close("takeover conflict", Instant::now() + Duration::from_secs(2))
                    .await;
            }

            // 第二次连接（force_takeover = true）：必须先收到 SessionTakeoverRequest 再完成流协商。
            if let Ok(Ok(peer_box)) =
                tokio::time::timeout(Duration::from_secs(10), host_ep.accept()).await
            {
                let peer: Arc<dyn PeerTransport> = Arc::from(peer_box);
                complete_trusted_auth(peer.as_ref()).await;
                let observed = recv_until_update_profile(peer.as_ref()).await;
                *conn2_obs.lock().unwrap() = Some(observed);
                send_stream_bootstrap(peer.as_ref(), "Win11-TakeoverFlow").await;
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
        });
    });

    let ticket = ready_rx.recv_timeout(Duration::from_secs(10)).unwrap();

    block_on_test(async {
        let first_err = match Arc::clone(&runtime)
            .connect_session(
                trusted_connect_request(ticket.clone(), false),
                Arc::new(TakeoverTestListener::default()),
            )
            .await
        {
            Ok(_) => panic!("first connect without force_takeover must fail with conflict"),
            Err(err) => err,
        };

        assert_eq!(
            first_err,
            MobileError::SessionTakeoverConflict {
                holder_name: "Office-PC".to_owned(),
                takeover_allowed: true,
                reason: "当前会话正由 Office-PC 占用，确认后可接管".to_owned(),
            }
        );

        let session = Arc::clone(&runtime)
            .connect_session(
                trusted_connect_request(ticket, true),
                Arc::new(TakeoverTestListener::default()),
            )
            .await
            .expect("explicit force_takeover reconnect must succeed");
        assert_eq!(session.snapshot().phase, MobileSessionPhase::Streaming);
        assert_eq!(*conn1_takeover.lock().unwrap(), Some(None));
        assert_eq!(*conn2_takeover.lock().unwrap(), Some(Some(true)));

        Arc::clone(&session)
            .disconnect("test complete".to_owned())
            .await
            .expect("clean disconnect");
    });
}

/// 验证被控端策略禁止接管时，精准透传 `takeover_allowed: false` 与原始策略原因，供 UI 禁止展示接管按钮。
#[test]
fn takeover_conflict_policy_denied_returns_takeover_allowed_false() {
    let (_dir, runtime) = create_test_runtime("Android TakeoverDeniedTest");
    let expected_reason = "当前占用交互桌面的会话不属于同账号受信任设备，禁止抢占".to_owned();
    let host_reason = expected_reason.clone();

    let (ready_tx, ready_rx) = std::sync::mpsc::channel();
    std::thread::spawn(move || {
        let host_rt = tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .enable_all()
            .build()
            .unwrap();
        host_rt.block_on(async move {
            let (host_ep, ticket) = bind_loopback_host("Win11-TakeoverDenied").await;
            ready_tx.send(ticket).unwrap();

            if let Ok(Ok(peer_box)) =
                tokio::time::timeout(Duration::from_secs(10), host_ep.accept()).await
            {
                let peer: Arc<dyn PeerTransport> = Arc::from(peer_box);
                complete_trusted_auth(peer.as_ref()).await;
                let observed = recv_until_update_profile(peer.as_ref()).await;
                assert_eq!(observed, None);
                peer.send_control(&ControlMessage::SessionTakeoverConflict(
                    SessionTakeoverConflict {
                        holder_name: "Guest-Laptop".to_owned(),
                        takeover_allowed: false,
                        reason: host_reason,
                    },
                ))
                .await
                .unwrap();
                let _ = peer
                    .close(
                        "takeover policy denied",
                        Instant::now() + Duration::from_secs(2),
                    )
                    .await;
            }
        });
    });

    let ticket = ready_rx.recv_timeout(Duration::from_secs(10)).unwrap();

    block_on_test(async {
        let err = match Arc::clone(&runtime)
            .connect_session(
                trusted_connect_request(ticket, false),
                Arc::new(TakeoverTestListener::default()),
            )
            .await
        {
            Ok(_) => panic!("policy-denied conflict must fail"),
            Err(err) => err,
        };

        assert_eq!(
            err,
            MobileError::SessionTakeoverConflict {
                holder_name: "Guest-Laptop".to_owned(),
                takeover_allowed: false,
                reason: expected_reason,
            }
        );
    });
}

/// 验证 6 位凭据首次 PIN 认证失败并自动回退至无人值守密码时，回退连接绝不透传 `force_takeover`。
///
/// 设计原因：自动认证回退并非用户再次确认接管，保持 `force_takeover = false` 可避免静默抢占其他设备会话。
#[test]
fn auth_fallback_does_not_forward_force_takeover_request() {
    let (_dir, runtime) = create_test_runtime("Android FallbackNoTakeoverTest");
    let probes = Arc::new(AtomicUsize::new(0));
    let proofs = Arc::new(Mutex::new(Vec::<AuthMethod>::new()));
    let fallback_saw_takeover = Arc::new(AtomicBool::new(false));

    let probes_host = Arc::clone(&probes);
    let proofs_host = Arc::clone(&proofs);
    let takeover_host = Arc::clone(&fallback_saw_takeover);

    let (ready_tx, ready_rx) = std::sync::mpsc::channel();
    std::thread::spawn(move || {
        let host_rt = tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .enable_all()
            .build()
            .unwrap();
        host_rt.block_on(async move {
            let (host_ep, ticket) = bind_loopback_host("Win11-FallbackNoTakeover").await;
            ready_tx.send(ticket).unwrap();

            let offered = vec![AuthMethod::TemporaryPin, AuthMethod::UnattendedPassword];
            for _ in 0..3 {
                let Ok(Ok(peer_box)) =
                    tokio::time::timeout(Duration::from_secs(10), host_ep.accept()).await
                else {
                    break;
                };
                let peer: Arc<dyn PeerTransport> = Arc::from(peer_box);
                let Ok(Ok(Some(ControlMessage::Hello(_)))) =
                    tokio::time::timeout(Duration::from_secs(4), peer.recv_control()).await
                else {
                    continue;
                };
                peer.send_control(&ControlMessage::AuthChallenge {
                    nonce: SERVER_NONCE,
                    methods: offered.clone(),
                })
                .await
                .unwrap();

                let next = tokio::time::timeout(Duration::from_secs(3), peer.recv_control()).await;
                let Ok(Ok(Some(ControlMessage::AuthResponse(proof)))) = next else {
                    probes_host.fetch_add(1, Ordering::SeqCst);
                    let _ = peer
                        .close("probe complete", Instant::now() + Duration::from_secs(1))
                        .await;
                    continue;
                };

                let expected_digest =
                    compute_auth_proof_digest(&SERVER_NONCE, &proof.client_nonce, b"123456");
                assert_eq!(proof.proof_bytes, expected_digest);
                proofs_host.lock().unwrap().push(proof.method);

                if proof.method == AuthMethod::TemporaryPin {
                    peer.send_control(&ControlMessage::AuthResult {
                        accepted: false,
                        reason: Some("凭据错误或临时 PIN 已过期".to_owned()),
                        granted_mode: AccessMode::ViewOnly,
                    })
                    .await
                    .unwrap();
                    let _ = peer
                        .close("pin rejected", Instant::now() + Duration::from_secs(1))
                        .await;
                    continue;
                }

                peer.send_control(&ControlMessage::AuthResult {
                    accepted: true,
                    reason: None,
                    granted_mode: AccessMode::FullControl,
                })
                .await
                .unwrap();
                if recv_until_update_profile(peer.as_ref()).await.is_some() {
                    takeover_host.store(true, Ordering::SeqCst);
                }
                send_stream_bootstrap(peer.as_ref(), "Win11-FallbackNoTakeover").await;
                tokio::spawn(async move {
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
    let req = MobileConnectRequest {
        ticket_or_endpoint: ticket,
        device_id: None,
        direct_addrs: Vec::new(),
        relay_url: None,
        auth_kind: MobileAuthKind::TemporaryPin,
        credential: "123456".to_owned(),
        initial_interaction_mode: MobileInteractionMode::MousePointer,
        quality_preset: MobileQualityPreset::Auto,
        target_fps: 60,
        audio_enabled: false,
        max_screen_fps: 60,
        allow_unattended_fallback: true,
        force_takeover: true,
    };

    block_on_test(async {
        let session = Arc::clone(&runtime)
            .connect_session(req, Arc::new(TakeoverTestListener::default()))
            .await
            .expect("unattended password fallback must succeed");

        assert_eq!(session.snapshot().phase, MobileSessionPhase::Streaming);
        assert_eq!(
            session.snapshot().auth_kind,
            MobileAuthKind::UnattendedPassword
        );
        assert_eq!(probes.load(Ordering::SeqCst), 1);
        assert_eq!(
            *proofs.lock().unwrap(),
            vec![AuthMethod::TemporaryPin, AuthMethod::UnattendedPassword]
        );
        assert!(
            !fallback_saw_takeover.load(Ordering::SeqCst),
            "认证回退路径绝不能透传 SessionTakeoverRequest"
        );

        Arc::clone(&session)
            .disconnect("test complete".to_owned())
            .await
            .expect("clean disconnect");
    });
}

/// 验证被控端下发 `SessionTakenOver` 后立刻关闭传输且与断流回调并发竞态时，
/// 旧端稳定收敛为 `Failed`、保留被接管文案且绝不触发网络或服务自动重连。
#[test]
fn session_taken_over_with_immediate_close_and_drop_race_suppresses_reconnect() {
    let (_dir, runtime) = create_test_runtime("Android TakeoverRaceTest");
    let expected_reason = "会话已被您的另一台设备（MacBook-Pro）接管".to_owned();
    let host_reason = expected_reason.clone();
    let accepted_count = Arc::new(AtomicUsize::new(0));
    let accepted_host = Arc::clone(&accepted_count);

    let (ready_tx, ready_rx) = std::sync::mpsc::channel();
    let (stream_ready_tx, stream_ready_rx) = std::sync::mpsc::channel::<()>();
    let host_handle = std::thread::spawn(move || {
        let host_rt = tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .enable_all()
            .build()
            .unwrap();
        host_rt.block_on(async move {
            let (host_ep, ticket) = bind_loopback_host("Win11-TakeoverRace").await;
            ready_tx.send(ticket).unwrap();

            if let Ok(Ok(peer_box)) =
                tokio::time::timeout(Duration::from_secs(10), host_ep.accept()).await
            {
                accepted_host.fetch_add(1, Ordering::SeqCst);
                let peer: Arc<dyn PeerTransport> = Arc::from(peer_box);
                complete_trusted_auth(peer.as_ref()).await;
                let _ = recv_until_update_profile(peer.as_ref()).await;
                send_stream_bootstrap(peer.as_ref(), "Win11-TakeoverRace").await;

                // 等待客户端确认已入流后，模拟真实被控端：发 SessionTakenOver 后立刻关闭传输。
                let _ = stream_ready_rx.recv_timeout(Duration::from_secs(5));
                let _ = peer
                    .send_control(&ControlMessage::SessionTakenOver {
                        by_client_name: "MacBook-Pro".to_owned(),
                        reason: host_reason,
                    })
                    .await;
                let _ = peer
                    .close(
                        "taken over by same-account trusted device",
                        Instant::now() + Duration::from_secs(2),
                    )
                    .await;
                drop(peer);
            }

            // 留出短暂观测窗口以捕获任何误触发的自动重连拨号。
            if let Ok(Ok(_unexpected_reconnect)) =
                tokio::time::timeout(Duration::from_millis(600), host_ep.accept()).await
            {
                accepted_host.fetch_add(1, Ordering::SeqCst);
            }
        });
    });

    let ticket = ready_rx.recv_timeout(Duration::from_secs(10)).unwrap();
    let listener = Arc::new(TakeoverTestListener::default());

    block_on_test(async {
        let session = Arc::clone(&runtime)
            .connect_session(trusted_connect_request(ticket, false), listener.clone())
            .await
            .expect("connect initial session");
        assert_eq!(session.snapshot().phase, MobileSessionPhase::Streaming);

        let generation = session.connection_generation();
        let failed_notified = listener.failed_notify.notified();
        let listener_for_drop = Arc::clone(&listener);
        let session_for_drop = Arc::clone(&session);
        let drop_race_task = tokio::spawn(async move {
            listener_for_drop.error_notify.notified().await;
            session_for_drop
                .notify_transport_dropped_for_test(generation, "控制通道并发中断")
                .await;
        });

        stream_ready_tx.send(()).unwrap();
        tokio::time::timeout(Duration::from_secs(5), failed_notified)
            .await
            .expect("session must converge to Failed after SessionTakenOver");
        tokio::time::timeout(Duration::from_secs(2), drop_race_task)
            .await
            .expect("concurrent drop race task must finish")
            .unwrap();

        // 额外再触发一次同代次迟到掉线，确认终态后依然绝不拉起自动重连。
        Arc::clone(&session)
            .notify_transport_dropped_for_test(generation, "迟到断流回调")
            .await;

        let snap = session.snapshot();
        assert_eq!(snap.phase, MobileSessionPhase::Failed);
        assert_eq!(snap.last_error.as_deref(), Some(expected_reason.as_str()));
        assert!(!session.is_network_reconnect_active());
        assert!(!session.is_service_takeover_reconnecting());

        let errors = listener.errors.lock().unwrap().clone();
        assert!(
            errors.iter().any(|e| e == &expected_reason),
            "on_session_error must surface exact takeover reason, got {errors:?}"
        );
    });

    host_handle.join().expect("host thread must finish cleanly");
    assert_eq!(
        accepted_count.load(Ordering::SeqCst),
        1,
        "victim session must never dial an automatic reconnect after SessionTakenOver"
    );
}
