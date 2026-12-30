//! 自适应虚拟屏会话级并发串行化、预置恢复与 TTL 解锁/迟到拓扑收敛回归测试集：
//! 1. 验证并发 `set_adaptive_mobile_display_mode` / `remove_virtual_display` 在 `adaptive_op_lock` 下无损串行；
//! 2. 验证独占手动 `remove_virtual_display`（含在途 slot 0）与开关关闭在快速物理恢复拓扑下仍能切回原物理屏；
//! 3. 验证零拓扑事件下 `ADAPTIVE_PENDING_TTL` 到期自动解锁 UI 并推送快照；
//! 4. 验证 UI 解锁后迟到的虚拟屏挂载、物理屏恢复与两段式重挂卸载完成拓扑仍能正确收敛。
//!
//! @author kongweiguang

use std::{
    sync::{Arc, Mutex},
    time::Duration,
};

use nndesk_application::ports::transport::{PeerTransport, TransportEndpoint};
use nndesk_domain::{AccessMode, ChromaSubsampling, ColorDepth, DeviceOs, VideoCodecKind};
use nndesk_mobile_core::{
    MobileAuthKind, MobileConnectRequest, MobileCoreRuntime, MobileCursorSnapshot,
    MobileInteractionMode, MobileMasterKeyProvider, MobileQualityPreset, MobileRemoteSession,
    MobileRuntimeConfig, MobileSessionListener, MobileSessionSnapshot,
};
use nndesk_protocol::{
    AuthMethod, ControlMessage, DisplayDescriptor, HostPlatformCapabilities, StreamNegotiation,
};
use nndesk_transport::{EndpointConfig, IrohTransportEndpoint, build_share_ticket};
use tempfile::tempdir;
use tokio::sync::mpsc;

#[derive(Default)]
struct TestKeychain {
    key: Mutex<Option<Vec<u8>>>,
}

impl MobileMasterKeyProvider for TestKeychain {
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
struct SnapshotRecorder {
    snapshots: Mutex<Vec<MobileSessionSnapshot>>,
}

impl SnapshotRecorder {
    fn len(&self) -> usize {
        self.snapshots.lock().unwrap().len()
    }

    fn has_new_since(
        &self,
        baseline: usize,
        pred: impl Fn(&MobileSessionSnapshot) -> bool,
    ) -> bool {
        self.snapshots.lock().unwrap()[baseline..].iter().any(pred)
    }
}

impl MobileSessionListener for SnapshotRecorder {
    fn on_session_snapshot_changed(&self, snapshot: MobileSessionSnapshot) {
        self.snapshots.lock().unwrap().push(snapshot);
    }

    fn on_video_size_changed(&self, _display_id: i32, _width: i32, _height: i32) {}

    fn on_cursor_updated(&self, _cursor: MobileCursorSnapshot) {}

    fn on_remote_clipboard_text(&self, _text: String) {}

    fn on_system_control_ack(&self, _action: String, _accepted: bool, _detail: Option<String>) {}

    fn on_session_error(&self, _message: String) {}
}

struct MockHostHarness {
    _rt: Arc<MobileCoreRuntime>,
    session: Arc<MobileRemoteSession>,
    listener: Arc<SnapshotRecorder>,
    to_host_rx: mpsc::UnboundedReceiver<ControlMessage>,
    from_host_tx: mpsc::UnboundedSender<ControlMessage>,
    _dir: tempfile::TempDir,
}

fn make_display(
    id: u16,
    is_virtual: bool,
    is_primary: bool,
    width: u32,
    height: u32,
) -> DisplayDescriptor {
    DisplayDescriptor {
        id,
        name: format!("Display-{id}"),
        model_name: None,
        width,
        height,
        refresh_hz: 60,
        x: 0,
        y: 0,
        is_primary,
        is_virtual,
        scale_percent: 100,
        dpi_scale_percent: 100,
    }
}

/// 建立真实 loopback Iroh 会话并提供双向控制消息通道，供测试精确控制拓扑到达时机。
/// 须在外层 Tokio runtime 外创建 `MobileCoreRuntime`，避免其内部构造/初始化时嵌套 runtime。
fn start_windows_vdd_session(
    initial_displays: Vec<DisplayDescriptor>,
    initial_active_display: u16,
    auto_reply_fast_restore_on_detach: bool,
) -> MockHostHarness {
    let dir = tempdir().expect("tempdir");
    let rt = MobileCoreRuntime::create(
        MobileRuntimeConfig {
            files_dir: dir.path().join("files").to_string_lossy().into_owned(),
            cache_dir: dir.path().join("cache").to_string_lossy().into_owned(),
            device_name: "Adaptive Test Phone".to_owned(),
            client_os: Some("android".to_owned()),
        },
        Arc::new(TestKeychain::default()),
    )
    .expect("create runtime");

    let (ready_tx, ready_rx) = std::sync::mpsc::channel();
    let (to_host_tx, to_host_rx) = mpsc::unbounded_channel();
    let (from_host_tx, mut from_host_rx) = mpsc::unbounded_channel::<ControlMessage>();
    let restore_displays = initial_displays.clone();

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
                Some("Win11-AdaptiveHost".to_owned()),
                Some(DeviceOs::Windows),
            )
            .unwrap();
            ready_tx.send(ticket).unwrap();

            let Ok(Ok(peer_box)) =
                tokio::time::timeout(Duration::from_secs(10), host_ep.accept()).await
            else {
                return;
            };
            let peer: Arc<dyn PeerTransport> = Arc::from(peer_box);
            complete_vdd_handshake(peer.as_ref(), &initial_displays, initial_active_display).await;

            let peer_send = Arc::clone(&peer);
            let writer = tokio::spawn(async move {
                while let Some(msg) = from_host_rx.recv().await {
                    if peer_send.send_control(&msg).await.is_err() {
                        break;
                    }
                }
            });

            while let Ok(Some(msg)) = peer.recv_control().await {
                match &msg {
                    ControlMessage::Ping { seq, client_ts_us } => {
                        let _ = peer
                            .send_control(&ControlMessage::Pong {
                                seq: *seq,
                                client_ts_us: *client_ts_us,
                                host_rx_us: *client_ts_us,
                            })
                            .await;
                    }
                    ControlMessage::DetachVirtualDisplay { .. }
                        if auto_reply_fast_restore_on_detach =>
                    {
                        let _ = peer
                            .send_control(&ControlMessage::DisplayTopology(
                                restore_displays.clone(),
                            ))
                            .await;
                        let _ = to_host_tx.send(msg);
                    }
                    _ => {
                        let _ = to_host_tx.send(msg);
                    }
                }
            }
            writer.abort();
        });
    });

    let ticket = ready_rx.recv_timeout(Duration::from_secs(10)).unwrap();
    let listener = Arc::new(SnapshotRecorder::default());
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
    let session = block_on_current_thread(async {
        Arc::clone(&rt)
            .connect_session(req, listener.clone())
            .await
            .expect("connect session")
    });
    MockHostHarness {
        _rt: rt,
        session,
        listener,
        to_host_rx,
        from_host_tx,
        _dir: dir,
    }
}

async fn complete_vdd_handshake(
    peer: &dyn PeerTransport,
    displays: &[DisplayDescriptor],
    active_display: u16,
) {
    let Some(ControlMessage::Hello(_)) = peer.recv_control().await.unwrap() else {
        panic!("expected Hello");
    };
    peer.send_control(&ControlMessage::AuthChallenge {
        nonce: [0x22; 32],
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
    peer.send_control(&ControlMessage::DisplayTopology(displays.to_vec()))
        .await
        .unwrap();
    peer.send_control(&ControlMessage::HostInfo {
        host_os: DeviceOs::Windows,
        host_name: "Win11-AdaptiveHost".to_owned(),
        capabilities: HostPlatformCapabilities {
            supports_virtual_display: true,
            ..HostPlatformCapabilities::default()
        },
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
        display_id: active_display,
        audio_enabled: false,
        true_opus_enabled: true,
        adjustment_reasons: Vec::new(),
    }))
    .await
    .unwrap();
}

async fn wait_for_control(
    rx: &mut mpsc::UnboundedReceiver<ControlMessage>,
    pred: impl Fn(&ControlMessage) -> bool,
    timeout_msg: &str,
) -> ControlMessage {
    let deadline = tokio::time::Instant::now() + Duration::from_secs(4);
    loop {
        let remaining = deadline.saturating_duration_since(tokio::time::Instant::now());
        assert!(!remaining.is_zero(), "{timeout_msg}");
        match tokio::time::timeout(remaining, rx.recv()).await {
            Ok(Some(msg)) if pred(&msg) => return msg,
            Ok(Some(_)) => continue,
            _ => panic!("{timeout_msg}"),
        }
    }
}

async fn wait_for_snapshot(
    session: &MobileRemoteSession,
    pred: impl Fn(&MobileSessionSnapshot) -> bool,
    timeout_msg: &str,
) {
    let deadline = tokio::time::Instant::now() + Duration::from_secs(4);
    while tokio::time::Instant::now() < deadline {
        if pred(&session.snapshot()) {
            return;
        }
        tokio::time::sleep(Duration::from_millis(15)).await;
    }
    panic!("{timeout_msg}; last={:?}", session.snapshot());
}

fn block_on_current_thread<F: std::future::Future>(fut: F) -> F::Output {
    let rt = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .unwrap();
    rt.block_on(fut)
}

#[test]
fn concurrent_adaptive_mutations_serialize_without_corrupting_state() {
    let physical = make_display(1, false, true, 1920, 1080);
    let mut harness = start_windows_vdd_session(vec![physical.clone()], 1, false);
    block_on_current_thread(async {
        let s1 = Arc::clone(&harness.session);
        let s2 = Arc::clone(&harness.session);
        let s3 = Arc::clone(&harness.session);
        let s4 = Arc::clone(&harness.session);

        let (r1, r2, r3, r4) = tokio::join!(
            tokio::spawn(async move {
                s1.set_adaptive_mobile_display_mode(true, true, 1080, 2400, 60)
                    .await
            }),
            tokio::spawn(async move {
                s2.set_adaptive_mobile_display_mode(true, false, 1080, 2400, 60)
                    .await
            }),
            tokio::spawn(async move { s3.remove_virtual_display(0).await }),
            tokio::spawn(async move {
                s4.set_adaptive_mobile_display_mode(false, false, 1080, 2400, 60)
                    .await
            }),
        );
        assert!(r1.unwrap().is_ok());
        assert!(r2.unwrap().is_ok());
        assert!(r3.unwrap().is_ok());
        assert!(r4.unwrap().is_ok());

        let snap = harness.session.snapshot();
        assert!(
            snap.adaptive_display_enabled || !snap.adaptive_display_exclusive,
            "disabled adaptive state must never retain exclusive=true: {snap:?}"
        );
        assert!(
            harness.to_host_rx.try_recv().is_ok()
                || snap.adaptive_display_enabled
                || !snap.adaptive_display_pending,
            "concurrent adaptive ops must produce coherent state and outbound control"
        );

        let _ = harness.session.disconnect("test complete".to_owned()).await;
    });
}

#[test]
fn fast_physical_restore_switches_back_for_manual_remove_inflight_and_toggle_off() {
    let physical = make_display(1, false, true, 1920, 1080);
    let mut h1 = start_windows_vdd_session(vec![physical.clone()], 1, true);
    let mut h2 = start_windows_vdd_session(vec![physical.clone()], 1, true);
    let mut h3 = start_windows_vdd_session(vec![physical], 1, true);
    block_on_current_thread(async {
        // 场景 1：稳态独占虚拟屏 0 手动 remove_virtual_display(0) 时宿主立刻回传物理屏 1。
        Arc::clone(&h1.session)
            .set_adaptive_mobile_display_mode(true, true, 1080, 2400, 60)
            .await
            .unwrap();
        let _ = wait_for_control(
            &mut h1.to_host_rx,
            |m| matches!(m, ControlMessage::AttachVirtualDisplay { slot: 0, .. }),
            "expected exclusive attach slot 0",
        )
        .await;
        h1.from_host_tx
            .send(ControlMessage::DisplayTopology(vec![make_display(
                0, true, true, 1080, 2400,
            )]))
            .unwrap();
        let _ = wait_for_control(
            &mut h1.to_host_rx,
            |m| matches!(m, ControlMessage::SwitchDisplay { display_id: 0 }),
            "expected switch to exclusive display 0",
        )
        .await;
        wait_for_snapshot(
            &h1.session,
            |s| {
                s.adaptive_display_enabled
                    && s.adaptive_display_exclusive
                    && s.adaptive_virtual_display_id == Some(0)
                    && !s.adaptive_display_pending
            },
            "expected active exclusive display 0 snapshot",
        )
        .await;

        Arc::clone(&h1.session)
            .remove_virtual_display(0)
            .await
            .unwrap();
        let _ = wait_for_control(
            &mut h1.to_host_rx,
            |m| matches!(m, ControlMessage::DetachVirtualDisplay { display_id: 0 }),
            "expected detach display 0",
        )
        .await;
        let _ = wait_for_control(
            &mut h1.to_host_rx,
            |m| matches!(m, ControlMessage::SwitchDisplay { display_id: 1 }),
            "fast physical restore after manual remove_virtual_display must switch back to display 1",
        )
        .await;
        wait_for_snapshot(
            &h1.session,
            |s| {
                !s.adaptive_display_enabled
                    && !s.adaptive_display_exclusive
                    && !s.adaptive_display_pending
                    && s.active_display_id == 1
            },
            "expected restored physical display 1 after manual remove",
        )
        .await;
        let _ = h1.session.disconnect("done".to_owned()).await;

        // 场景 2：在途独占 slot 0（virtual_display_id 仍为 None）手动 remove_virtual_display(0)。
        Arc::clone(&h2.session)
            .set_adaptive_mobile_display_mode(true, true, 1080, 2400, 60)
            .await
            .unwrap();
        let _ = wait_for_control(
            &mut h2.to_host_rx,
            |m| matches!(m, ControlMessage::AttachVirtualDisplay { slot: 0, .. }),
            "expected inflight exclusive attach slot 0",
        )
        .await;
        assert_eq!(h2.session.snapshot().adaptive_virtual_display_id, None);
        Arc::clone(&h2.session)
            .remove_virtual_display(0)
            .await
            .unwrap();
        let _ = wait_for_control(
            &mut h2.to_host_rx,
            |m| matches!(m, ControlMessage::SwitchDisplay { display_id: 1 }),
            "fast physical restore after inflight slot-0 remove must switch back to display 1",
        )
        .await;
        let _ = h2.session.disconnect("done".to_owned()).await;

        // 场景 3：通过开关关闭独占模式（exclusive_detach_vid 分支）时宿主立刻回传物理屏 1。
        Arc::clone(&h3.session)
            .set_adaptive_mobile_display_mode(true, true, 1080, 2400, 60)
            .await
            .unwrap();
        let _ = wait_for_control(
            &mut h3.to_host_rx,
            |m| matches!(m, ControlMessage::AttachVirtualDisplay { slot: 0, .. }),
            "expected exclusive attach slot 0 for toggle off",
        )
        .await;
        h3.from_host_tx
            .send(ControlMessage::DisplayTopology(vec![make_display(
                0, true, true, 1080, 2400,
            )]))
            .unwrap();
        let _ = wait_for_control(
            &mut h3.to_host_rx,
            |m| matches!(m, ControlMessage::SwitchDisplay { display_id: 0 }),
            "expected switch to display 0 before toggle off",
        )
        .await;
        Arc::clone(&h3.session)
            .set_adaptive_mobile_display_mode(false, false, 1080, 2400, 60)
            .await
            .unwrap();
        let _ = wait_for_control(
            &mut h3.to_host_rx,
            |m| matches!(m, ControlMessage::SwitchDisplay { display_id: 1 }),
            "fast physical restore after exclusive toggle off must switch back to display 1",
        )
        .await;
        wait_for_snapshot(
            &h3.session,
            |s| {
                !s.adaptive_display_enabled
                    && !s.adaptive_display_pending
                    && s.active_display_id == 1
            },
            "expected restored physical display 1 after toggle off",
        )
        .await;
        let _ = h3.session.disconnect("done".to_owned()).await;
    });
}

#[test]
fn pending_ttl_expiry_unlocks_ui_and_emits_snapshot_without_any_topology() {
    let physical = make_display(1, false, true, 1920, 1080);
    let harness = start_windows_vdd_session(vec![physical], 1, false);
    block_on_current_thread(async {
        harness
            .session
            .set_adaptive_pending_ttl_for_test(Duration::from_millis(80));
        let baseline = harness.listener.len();

        Arc::clone(&harness.session)
            .set_adaptive_mobile_display_mode(true, true, 1080, 2400, 60)
            .await
            .unwrap();
        assert!(harness.session.snapshot().adaptive_display_pending);
        let after_start = harness.listener.len();

        let deadline = tokio::time::Instant::now() + Duration::from_secs(2);
        while tokio::time::Instant::now() < deadline {
            if !harness.session.snapshot().adaptive_display_pending
                && harness
                    .listener
                    .has_new_since(after_start.max(baseline), |s| !s.adaptive_display_pending)
            {
                break;
            }
            tokio::time::sleep(Duration::from_millis(15)).await;
        }
        assert!(
            !harness.session.snapshot().adaptive_display_pending,
            "UI pending flag must expire cleanly with zero topology events"
        );
        assert!(
            harness
                .listener
                .has_new_since(after_start.max(baseline), |s| !s.adaptive_display_pending),
            "TTL expiry must emit an unlock snapshot to the session listener"
        );
        let _ = harness.session.disconnect("done".to_owned()).await;
    });
}

#[test]
fn late_topologies_after_ui_ttl_expiry_still_reconcile_attach_restore_and_reattach() {
    let physical = make_display(1, false, true, 1920, 1080);
    let mut h_attach = start_windows_vdd_session(vec![physical.clone()], 1, false);
    let mut h_restore = start_windows_vdd_session(vec![physical.clone()], 1, false);
    let mut h_reattach = start_windows_vdd_session(vec![physical.clone()], 1, false);
    block_on_current_thread(async {
        // 1. 迟到扩展虚拟屏挂载：UI 已超时解锁，晚到的虚拟屏拓扑仍触发 SwitchTo(2)。
        h_attach
            .session
            .set_adaptive_pending_ttl_for_test(Duration::from_millis(80));
        Arc::clone(&h_attach.session)
            .set_adaptive_mobile_display_mode(true, false, 1080, 2400, 60)
            .await
            .unwrap();
        wait_for_snapshot(
            &h_attach.session,
            |s| !s.adaptive_display_pending,
            "extend pending should unlock UI after TTL",
        )
        .await;
        h_attach
            .from_host_tx
            .send(ControlMessage::DisplayTopology(vec![
                physical.clone(),
                make_display(2, true, false, 1080, 2400),
            ]))
            .unwrap();
        let _ = wait_for_control(
            &mut h_attach.to_host_rx,
            |m| matches!(m, ControlMessage::SwitchDisplay { display_id: 2 }),
            "late virtual attach topology after TTL expiry must still switch to display 2",
        )
        .await;
        wait_for_snapshot(
            &h_attach.session,
            |s| s.adaptive_display_enabled && s.adaptive_virtual_display_id == Some(2),
            "late virtual attach must bind virtual_display_id=2",
        )
        .await;
        let _ = h_attach.session.disconnect("done".to_owned()).await;

        // 2. 迟到物理屏恢复：UI 已超时解锁，晚到的物理屏拓扑仍触发 SwitchTo(1)。
        Arc::clone(&h_restore.session)
            .set_adaptive_mobile_display_mode(true, true, 1080, 2400, 60)
            .await
            .unwrap();
        let _ = wait_for_control(
            &mut h_restore.to_host_rx,
            |m| matches!(m, ControlMessage::AttachVirtualDisplay { slot: 0, .. }),
            "expected exclusive attach",
        )
        .await;
        h_restore
            .from_host_tx
            .send(ControlMessage::DisplayTopology(vec![make_display(
                0, true, true, 1080, 2400,
            )]))
            .unwrap();
        let _ = wait_for_control(
            &mut h_restore.to_host_rx,
            |m| matches!(m, ControlMessage::SwitchDisplay { display_id: 0 }),
            "expected switch to display 0",
        )
        .await;
        h_restore
            .session
            .set_adaptive_pending_ttl_for_test(Duration::from_millis(80));
        Arc::clone(&h_restore.session)
            .remove_virtual_display(0)
            .await
            .unwrap();
        wait_for_snapshot(
            &h_restore.session,
            |s| !s.adaptive_display_pending,
            "restore pending should unlock UI after TTL",
        )
        .await;
        h_restore
            .from_host_tx
            .send(ControlMessage::DisplayTopology(vec![physical.clone()]))
            .unwrap();
        let _ = wait_for_control(
            &mut h_restore.to_host_rx,
            |m| matches!(m, ControlMessage::SwitchDisplay { display_id: 1 }),
            "late physical restore topology after TTL expiry must still switch back to display 1",
        )
        .await;
        wait_for_snapshot(
            &h_restore.session,
            |s| !s.adaptive_display_enabled && s.active_display_id == 1,
            "late physical restore must converge active_display_id=1",
        )
        .await;
        let _ = h_restore.session.disconnect("done".to_owned()).await;

        // 3. 迟到两段式重挂卸载完成（Exclusive -> Extend）：UI 已超时解锁，旧独占屏消失后仍发出新扩展屏 Attach 并最终切屏。
        Arc::clone(&h_reattach.session)
            .set_adaptive_mobile_display_mode(true, true, 1080, 2400, 60)
            .await
            .unwrap();
        let _ = wait_for_control(
            &mut h_reattach.to_host_rx,
            |m| matches!(m, ControlMessage::AttachVirtualDisplay { slot: 0, .. }),
            "expected initial exclusive attach",
        )
        .await;
        h_reattach
            .from_host_tx
            .send(ControlMessage::DisplayTopology(vec![make_display(
                0, true, true, 1080, 2400,
            )]))
            .unwrap();
        let _ = wait_for_control(
            &mut h_reattach.to_host_rx,
            |m| matches!(m, ControlMessage::SwitchDisplay { display_id: 0 }),
            "expected initial switch to display 0",
        )
        .await;

        h_reattach
            .session
            .set_adaptive_pending_ttl_for_test(Duration::from_millis(80));
        Arc::clone(&h_reattach.session)
            .set_adaptive_mobile_display_mode(true, false, 2160, 2400, 60)
            .await
            .unwrap();
        let _ = wait_for_control(
            &mut h_reattach.to_host_rx,
            |m| matches!(m, ControlMessage::DetachVirtualDisplay { display_id: 0 }),
            "expected reattach detach display 0",
        )
        .await;
        wait_for_snapshot(
            &h_reattach.session,
            |s| !s.adaptive_display_pending,
            "reattach pending should unlock UI after TTL",
        )
        .await;
        h_reattach
            .from_host_tx
            .send(ControlMessage::DisplayTopology(vec![physical.clone()]))
            .unwrap();
        let msg = wait_for_control(
            &mut h_reattach.to_host_rx,
            |m| matches!(m, ControlMessage::AttachVirtualDisplay { .. }),
            "late detach completion after TTL expiry must still dispatch Reattach",
        )
        .await;
        let ControlMessage::AttachVirtualDisplay { width, height, .. } = msg else {
            unreachable!();
        };
        assert!(
            width > 1200,
            "reattached display should reflect unfolded width: {width}x{height}"
        );
        h_reattach
            .from_host_tx
            .send(ControlMessage::DisplayTopology(vec![
                physical,
                make_display(2, true, false, width, height),
            ]))
            .unwrap();
        let _ = wait_for_control(
            &mut h_reattach.to_host_rx,
            |m| matches!(m, ControlMessage::SwitchDisplay { display_id: 2 }),
            "expected switch to reattached extend display 2",
        )
        .await;
        let _ = h_reattach.session.disconnect("done".to_owned()).await;
    });
}

#[test]
fn exclusive_in_place_resize_skips_detach_reconciles_late_topology_and_recovers_on_reject() {
    let physical = make_display(1, false, true, 1920, 1080);
    let mut h = start_windows_vdd_session(vec![physical], 1, false);
    block_on_current_thread(async {
        // 1. 首次挂载独占虚拟屏（外屏竖屏）
        Arc::clone(&h.session)
            .set_adaptive_mobile_display_mode(true, true, 1080, 2400, 60)
            .await
            .unwrap();
        let init_msg = wait_for_control(
            &mut h.to_host_rx,
            |m| matches!(m, ControlMessage::AttachVirtualDisplay { slot: 0, .. }),
            "expected initial exclusive attach on slot 0",
        )
        .await;
        let ControlMessage::AttachVirtualDisplay {
            width: old_w,
            height: old_h,
            ..
        } = init_msg
        else {
            unreachable!();
        };
        h.from_host_tx
            .send(ControlMessage::DisplayTopology(vec![make_display(
                0, true, true, old_w, old_h,
            )]))
            .unwrap();
        let _ = wait_for_control(
            &mut h.to_host_rx,
            |m| matches!(m, ControlMessage::SwitchDisplay { display_id: 0 }),
            "expected initial switch to display 0",
        )
        .await;
        wait_for_snapshot(
            &h.session,
            |s| {
                s.adaptive_display_enabled
                    && s.adaptive_display_exclusive
                    && !s.adaptive_display_pending
            },
            "initial exclusive attach should settle",
        )
        .await;

        // 2. Exclusive -> Exclusive 原地改分辨率：不发 Detach，直接发 AttachVirtualDisplay(slot=0)
        h.session
            .set_adaptive_pending_ttl_for_test(Duration::from_millis(80));
        Arc::clone(&h.session)
            .set_adaptive_mobile_display_mode(true, true, 2160, 2400, 60)
            .await
            .unwrap();
        let resize_msg = wait_for_control(
            &mut h.to_host_rx,
            |m| {
                assert!(
                    !matches!(m, ControlMessage::DetachVirtualDisplay { .. }),
                    "Exclusive -> Exclusive in-place resize must not send DetachVirtualDisplay"
                );
                matches!(m, ControlMessage::AttachVirtualDisplay { slot: 0, .. })
            },
            "expected direct in-place AttachVirtualDisplay on slot 0",
        )
        .await;
        let ControlMessage::AttachVirtualDisplay {
            width: new_w,
            height: new_h,
            ..
        } = resize_msg
        else {
            unreachable!();
        };
        assert_ne!((old_w, old_h), (new_w, new_h));

        // 3. 旧分辨率拓扑不得提前确认完成
        h.from_host_tx
            .send(ControlMessage::DisplayTopology(vec![make_display(
                0, true, true, old_w, old_h,
            )]))
            .unwrap();
        // UI TTL 超时解锁后，迟到的新分辨率拓扑仍应触发 SwitchDisplay(0) 收敛
        wait_for_snapshot(
            &h.session,
            |s| !s.adaptive_display_pending,
            "in-place resize UI pending should unlock after TTL",
        )
        .await;
        h.from_host_tx
            .send(ControlMessage::DisplayTopology(vec![make_display(
                0, true, true, new_w, new_h,
            )]))
            .unwrap();
        let _ = wait_for_control(
            &mut h.to_host_rx,
            |m| matches!(m, ControlMessage::SwitchDisplay { display_id: 0 }),
            "late new-resolution topology after TTL must still switch to display 0",
        )
        .await;

        // 4. 再次发起 Exclusive -> Exclusive 原地改分辨率并收到异步拒绝：必须保留原独占屏状态而不清空
        Arc::clone(&h.session)
            .set_adaptive_mobile_display_mode(true, true, 1080, 2400, 60)
            .await
            .unwrap();
        let _ = wait_for_control(
            &mut h.to_host_rx,
            |m| matches!(m, ControlMessage::AttachVirtualDisplay { slot: 0, .. }),
            "expected second in-place resize attach",
        )
        .await;
        h.from_host_tx
            .send(ControlMessage::SystemControlAck {
                action: nndesk_protocol::SystemControlKind::AttachVirtualDisplay,
                accepted: false,
                detail: Some("mock resize rejected".to_owned()),
            })
            .unwrap();
        wait_for_snapshot(
            &h.session,
            |s| {
                s.adaptive_display_enabled
                    && s.adaptive_display_exclusive
                    && !s.adaptive_display_pending
            },
            "rejected in-place resize must preserve previously confirmed exclusive display",
        )
        .await;
        let _ = h.session.disconnect("done".to_owned()).await;
    });
}
