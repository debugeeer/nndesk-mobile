//! 远控会话生命周期内聚实现：安全媒体句柄表、非阻塞输入发送泵、快照镜像聚合、退场修饰键释放与自适应虚拟屏清理。
//! 重连与服务接管状态机拆入同级 `reconnect.rs`，保持单文件 <= 500 行。
//!
//! @author kongweiguang

use std::{
    collections::BTreeMap,
    sync::{
        Arc, LazyLock, RwLock, Weak,
        atomic::{AtomicI64, Ordering},
    },
    time::{Duration, Instant},
};

use nndesk_application::{
    ShutdownDeadline, ViewerConnectRequest, ViewerSessionOrchestrator,
    ports::transport::PeerTransport,
};
use nndesk_domain::{EndpointIdentity, SessionGeneration, SessionPhase};
use nndesk_protocol::{ControlMessage, ReliableInputEvent, RemotePowerAction};
use tokio::sync::mpsc;
use tokio_util::sync::CancellationToken;

pub use super::reconnect::{SERVICE_TAKEOVER_PENDING_TTL, is_service_takeover_deadline_active};
use crate::{
    error::MobileError,
    media::SessionMediaEngine,
    runtime::control_rpc::{
        launch_remote_app_over_transport, query_remote_apps_over_transport,
        query_remote_apps_v2_over_transport,
    },
    session::{
        MobileRemoteSession, adaptive::AdaptiveDisplayState, viewport_fit::MobileWindowFitState,
    },
    types::{
        MobileCursorSnapshot, MobileDeviceOs, MobileDisplayItem, MobileHostCapabilities,
        MobileInteractionMode, MobileQualityPreset, MobileRemoteAppItem, MobileSessionPhase,
        MobileSessionSnapshot, MobileTelemetry, MobileTransportPath, format_codec_label,
        is_full_control,
    },
};

pub(crate) static NEXT_SESSION_HANDLE: AtomicI64 = AtomicI64::new(1);
pub(crate) static SESSION_MEDIA_REGISTRY: LazyLock<
    RwLock<BTreeMap<i64, Weak<SessionMediaEngine>>>,
> = LazyLock::new(|| RwLock::new(BTreeMap::new()));

/// 在全局弱引用注册表中登记会话媒体引擎并返回单调递增正整数句柄。
pub fn register_session_media_engine(engine: &Arc<SessionMediaEngine>) -> i64 {
    let handle = NEXT_SESSION_HANDLE.fetch_add(1, Ordering::Relaxed);
    SESSION_MEDIA_REGISTRY
        .write()
        .unwrap_or_else(|p| p.into_inner())
        .insert(handle, Arc::downgrade(engine));
    handle
}

/// 从全局弱引用注册表移除指定会话媒体句柄。
pub fn unregister_session_media_engine(handle: i64) {
    SESSION_MEDIA_REGISTRY
        .write()
        .unwrap_or_else(|p| p.into_inner())
        .remove(&handle);
}

/// 根据整数句柄从全局弱引用表安全查找会话媒体引擎（绝不裸指针强转，免疫悬垂指针 UAF）。
pub fn lookup_session_media_engine(handle: i64) -> Option<Arc<SessionMediaEngine>> {
    SESSION_MEDIA_REGISTRY
        .read()
        .unwrap_or_else(|p| p.into_inner())
        .get(&handle)
        .and_then(Weak::upgrade)
}

impl Drop for MobileRemoteSession {
    fn drop(&mut self) {
        self.media_engine.detach_surface();
        self.session_closed_cancel.cancel();
        self.rpc_hub.fail_all("远控会话对象已释放");
        if let Some(cancel) = self
            .mirror
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .pump_cancel
            .take()
        {
            cancel.cancel();
        }
        unregister_session_media_engine(self.handle_id);
    }
}

/// 被控端扬声器静音的单飞状态机。每个连接最多一个已发送且待 ACK 的请求；
/// 在途期间的连续点击只更新 `target`，由当前 ACK 或一次有界失败重试触发后续发送。
#[derive(Clone, Debug, Eq, PartialEq)]
pub(crate) struct HostAudioMuteTracker {
    confirmed: bool,
    in_flight: Option<bool>,
    /// 仅保存比当前 in_flight 更新的用户点击；后续发送前会转移为 in_flight。
    target: Option<bool>,
    generation: u64,
    /// 标记当前请求是否来自 ACK/重连/失败后续发送，用于失败时保留最新意图。
    in_flight_follow_up: bool,
    /// 每个新请求最多只有一次“发送失败后立即重试”，防止死传输无限循环。
    failure_retry_used: bool,
}

#[derive(Clone, Copy, Debug, Default, Eq, PartialEq)]
pub(crate) struct HostMuteAckTransition {
    pub(crate) changed: bool,
    pub(crate) follow_up: Option<bool>,
}

impl Default for HostAudioMuteTracker {
    fn default() -> Self {
        Self::new(0)
    }
}

impl HostAudioMuteTracker {
    pub(crate) fn new(generation: u64) -> Self {
        Self {
            confirmed: false,
            in_flight: None,
            target: None,
            generation,
            in_flight_follow_up: false,
            failure_retry_used: false,
        }
    }

    /// 返回当前应展示的静音值（最新用户目标优先，其次是在途值，最后是已确认值）。
    pub(crate) fn displayed(&self) -> bool {
        self.target.or(self.in_flight).unwrap_or(self.confirmed)
    }

    /// 返回需要立即发送的值；已有在途请求时仅合并目标并返回 `None`。
    pub(crate) fn request(&mut self, generation: u64, muted: bool) -> Option<bool> {
        if generation != self.generation {
            return None;
        }
        if self.in_flight.is_some() {
            self.target = Some(muted);
            None
        } else {
            // 新的用户请求重新获得一次失败重试额度，不会继承上一个已耗尽请求的状态。
            self.target = None;
            self.in_flight = Some(muted);
            self.in_flight_follow_up = false;
            self.failure_retry_used = false;
            Some(muted)
        }
    }

    /// 发送失败时保留较新的用户意图，并最多武装一次立即后续发送。
    pub(crate) fn mark_send_failed(&mut self, generation: u64) -> HostMuteAckTransition {
        self.mark_send_failed_with_policy(generation, true)
    }

    /// `allow_follow_up=false` 用于有界循环的最后一次失败，只保留意图而不再武装发送。
    pub(crate) fn mark_send_failed_with_policy(
        &mut self,
        generation: u64,
        allow_follow_up: bool,
    ) -> HostMuteAckTransition {
        if generation != self.generation {
            return HostMuteAckTransition::default();
        }
        let before_confirmed = self.confirmed;
        let before_displayed = self.displayed();
        let was_follow_up = self.in_flight_follow_up;
        let retry_used = self.failure_retry_used;
        let Some(failed) = self.in_flight.take() else {
            return HostMuteAckTransition::default();
        };
        self.in_flight_follow_up = false;

        // target 一定比 failed 更新；若 failed 本身就是后续请求，它也是尚未确认的用户意图。
        let candidate = self
            .target
            .take()
            .or(if was_follow_up { Some(failed) } else { None })
            .filter(|next| *next != self.confirmed);
        let mut follow_up = None;
        if allow_follow_up && !retry_used {
            if let Some(next) = candidate {
                self.failure_retry_used = true;
                self.in_flight = Some(next);
                self.in_flight_follow_up = true;
                follow_up = Some(next);
            }
        } else if let Some(next) = candidate {
            // 不立即重发，但保留给真正的新连接；不会在死传输上形成重试风暴。
            self.target = Some(next);
        }

        HostMuteAckTransition {
            changed: before_confirmed != self.confirmed || before_displayed != self.displayed(),
            follow_up,
        }
    }

    /// 只消费当前连接、当前在途请求的 ACK；有合并目标时返回且仅返回一个后续发送值。
    pub(crate) fn on_ack(&mut self, generation: u64, accepted: bool) -> HostMuteAckTransition {
        if generation != self.generation {
            return HostMuteAckTransition::default();
        }
        let before_confirmed = self.confirmed;
        let before_displayed = self.displayed();
        let Some(requested) = self.in_flight.take() else {
            return HostMuteAckTransition::default();
        };
        self.in_flight_follow_up = false;
        self.failure_retry_used = false;
        if accepted {
            self.confirmed = requested;
        }
        let follow_up = match self.target.take() {
            Some(next) if next != self.confirmed => {
                self.in_flight = Some(next);
                self.in_flight_follow_up = true;
                Some(next)
            }
            _ => None,
        };
        HostMuteAckTransition {
            changed: before_confirmed != self.confirmed || before_displayed != self.displayed(),
            follow_up,
        }
    }

    /// 保留用户尚未确认的意图，只取消旧连接的在途发送；新连接就绪后再重新武装。
    fn preserve_explicit_target(&mut self) {
        let intended = self.target.or(self.in_flight);
        self.in_flight = None;
        self.in_flight_follow_up = false;
        self.target = intended.filter(|next| *next != self.confirmed);
    }

    /// 连接代次变化时丢弃旧 ACK 的消费权，但保留尚未确认的用户静音意图。
    pub(crate) fn reset_for_connection(&mut self, generation: u64) -> bool {
        let before = self.displayed();
        self.generation = generation;
        self.failure_retry_used = false;
        self.preserve_explicit_target();
        before != self.displayed()
    }

    pub(crate) fn clear_pending(&mut self) -> bool {
        let before = self.displayed();
        self.preserve_explicit_target();
        before != self.displayed()
    }

    /// 新控制通道就绪后，最多把一个保留目标重新武装为单飞请求。
    pub(crate) fn rearm_pending_target(&mut self, generation: u64) -> Option<bool> {
        if generation != self.generation || self.in_flight.is_some() {
            return None;
        }
        let next = self.target.take().filter(|next| *next != self.confirmed)?;
        self.in_flight = Some(next);
        self.in_flight_follow_up = true;
        Some(next)
    }

    pub(crate) fn can_send_follow_up(&self, generation: u64, muted: bool) -> bool {
        generation == self.generation && self.in_flight == Some(muted)
    }
}

#[derive(Clone, Debug)]
pub(crate) struct SessionUiMirrorState {
    pub(crate) interaction_mode: MobileInteractionMode,
    pub(crate) quality_preset: MobileQualityPreset,
    pub(crate) adaptive: AdaptiveDisplayState,
    pub(crate) window_fit: MobileWindowFitState,
    pub(crate) mic_passthrough_enabled: bool,
    pub(crate) host_audio_mute: HostAudioMuteTracker,
    pub(crate) privacy_curtain_enabled: bool,
    pub(crate) auto_lock_on_disconnect: bool,
    pub(crate) connect_request: ViewerConnectRequest,
    pub(crate) pump_cancel: Option<CancellationToken>,
    /// 正在被单飞重连替换的旧连接代次，避免重绑关闭旧连接产生的迟到掉线误触发二次重连。
    pub(crate) replacing_generation: Option<SessionGeneration>,
    /// 远端主动发送 `SessionClosing { reason }` 或服务接管重连耗尽时保留的真实错误原因。
    pub(crate) remote_failure: Option<String>,
}

pub(crate) enum NonBlockingInputCmd {
    MouseMove {
        display_id: u16,
        x_norm: u16,
        y_norm: u16,
    },
    MouseRelative {
        dx: i16,
        dy: i16,
    },
    Reliable(ReliableInputEvent),
    ForceReleaseModifiers,
}

/// 启动单会话专用的无锁/非阻塞输入消费任务（会话关闭取消令牌触发时立即退出，零协程残留）。
pub(crate) fn spawn_input_pump(
    rt_handle: &tokio::runtime::Handle,
    orchestrator: Arc<ViewerSessionOrchestrator>,
    mut rx: mpsc::UnboundedReceiver<NonBlockingInputCmd>,
    session_closed: CancellationToken,
) {
    rt_handle.spawn(async move {
        loop {
            let cmd = tokio::select! {
                biased;
                _ = session_closed.cancelled() => break,
                maybe = rx.recv() => match maybe {
                    Some(cmd) => cmd,
                    None => break,
                },
            };
            match cmd {
                NonBlockingInputCmd::MouseMove {
                    display_id,
                    x_norm,
                    y_norm,
                } => {
                    let _ = orchestrator
                        .send_mouse_move(display_id, x_norm, y_norm)
                        .await;
                }
                NonBlockingInputCmd::MouseRelative { dx, dy } => {
                    let _ = orchestrator.send_mouse_relative(dx, dy).await;
                }
                NonBlockingInputCmd::Reliable(ev) => {
                    let _ = orchestrator.send_reliable_input(ev).await;
                }
                NonBlockingInputCmd::ForceReleaseModifiers => {
                    let _ = orchestrator.release_all_modifiers().await;
                }
            }
        }
    });
}

impl MobileRemoteSession {
    /// 检查当前是否允许向被控端发送键鼠按下/移动事件（观看模式或非推流阶段严格拦截）。
    pub(crate) fn allows_outgoing_input(&self) -> bool {
        let mode = self
            .mirror
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .interaction_mode;
        if mode == MobileInteractionMode::ViewOnly {
            return false;
        }
        self.allows_input_release()
    }

    /// 检查当前是否允许发送按键/鼠标键抬起释放事件：只要会话处于推流态且服务端已授全控权即放行，
    /// 即使本端刚切入 `ViewOnly` 模式也必须允许补发释放，彻底根除切模式瞬间的远端卡键/卡拖拽。
    pub(crate) fn allows_input_release(&self) -> bool {
        let snap = self.orchestrator.snapshot();
        snap.phase == SessionPhase::Streaming && is_full_control(snap.access_mode)
    }

    /// 检查当前是否允许改变被控端状态（既要求服务端授予完整控制权，也要求本端未处于「观看模式」防误触锁）。
    pub(crate) fn ensure_remote_mutation_permitted(
        &self,
        action_desc: &str,
    ) -> Result<(), MobileError> {
        if !is_full_control(self.orchestrator.snapshot().access_mode) {
            return Err(MobileError::PermissionDenied {
                reason: format!("当前远控会话处于只读观看授权，无法{action_desc}"),
            });
        }
        let mode = self
            .mirror
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .interaction_mode;
        if mode == MobileInteractionMode::ViewOnly {
            return Err(MobileError::PermissionDenied {
                reason: format!("当前处于观看模式，请先解锁操控模式后再{action_desc}"),
            });
        }
        Ok(())
    }

    /// 重连前清空外层光标缓存；新泵会按新代次重新协商，旧形状不得在过渡期继续绘制。
    pub(crate) fn reset_cursor_overlay_for_reconnect(&self) {
        self.listener
            .on_cursor_updated(MobileCursorSnapshot::hidden());
    }

    /// 推送最新会话快照至外层监听器（先在锁外构造快照，严防跨 FFI 重入死锁）。
    pub(crate) fn emit_snapshot_changed(&self) {
        let snap = self.build_snapshot();
        self.listener.on_session_snapshot_changed(snap);
    }

    /// 构造完整的跨语言 `MobileSessionSnapshot`（优先取 `SessionMediaEngine` 已观测到的真实解码尺寸）。
    pub(crate) fn build_snapshot(&self) -> MobileSessionSnapshot {
        let core = self.orchestrator.snapshot();
        let mirror = self
            .mirror
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .clone();
        let closed_by_user = self.closed_by_user.load(Ordering::Acquire);
        let takeover_reconnecting =
            self.service_takeover_reconnecting.load(Ordering::Acquire) && !closed_by_user;
        let network_reconnecting =
            self.network_reconnecting.load(Ordering::Acquire) && !closed_by_user;
        let (phase, reconnect_attempt, last_error) = if takeover_reconnecting {
            (
                MobileSessionPhase::Reconnecting,
                self.service_takeover_attempt.load(Ordering::Acquire).max(1) as i32,
                None,
            )
        } else if network_reconnecting {
            (
                MobileSessionPhase::Reconnecting,
                self.network_reconnect_attempt
                    .load(Ordering::Acquire)
                    .max(1) as i32,
                None,
            )
        } else if !closed_by_user && let Some(remote_err) = mirror.remote_failure.clone() {
            (MobileSessionPhase::Failed, 0, Some(remote_err))
        } else {
            let attempt = match core.phase {
                SessionPhase::Reconnecting { attempt } => attempt as i32,
                _ => 0,
            };
            (
                MobileSessionPhase::from(core.phase),
                attempt,
                core.last_error,
            )
        };
        let (media_w, media_h, media_codec, _) = self.media_engine.video_telemetry_meta();
        let (video_recovery_stage, active_decoder_name, video_stall_warning) =
            self.media_engine.video_recovery_status(Instant::now());
        let (video_width, video_height, adjustment_reasons) = match &core.negotiated {
            Some(neg) => {
                let w = if media_codec.is_some() && media_w > 0 {
                    media_w
                } else {
                    neg.width
                };
                let h = if media_codec.is_some() && media_h > 0 {
                    media_h
                } else {
                    neg.height
                };
                (w as i32, h as i32, neg.adjustment_reasons.clone())
            }
            None => (media_w as i32, media_h as i32, Vec::new()),
        };
        let host_label = core
            .remote_host_name
            .unwrap_or_else(|| core.target_endpoint.short_label());
        let mut capabilities = core
            .remote_capabilities
            .as_ref()
            .map(MobileHostCapabilities::from)
            .unwrap_or_default();
        capabilities.supports_mobile_viewport_fit = self.peer_supports_mobile_viewport_fit();
        let frame_delay = core.telemetry.frame_delay_ms();
        let telemetry = MobileTelemetry {
            path_kind: MobileTransportPath::from(core.telemetry.path_kind),
            rtt_ms: core.telemetry.rtt_ms as i32,
            fps: core.telemetry.fps,
            bitrate_kbps: core.telemetry.bitrate_kbps as i32,
            encode_ms: core.telemetry.encode_ms,
            decode_ms: core.telemetry.decode_ms,
            frame_delay_ms: frame_delay,
            packet_loss_pct: core.telemetry.packet_loss_pct,
            codec_name: format_codec_label(
                core.telemetry
                    .codec
                    .or(media_codec)
                    .or_else(|| core.negotiated.as_ref().map(|n| n.selected_codec)),
            ),
            hw_accelerated: core.telemetry.hw_accelerated,
            remote_addr: core.telemetry.remote_addr,
            local_addr: core.telemetry.local_addr,
            jitter_ms: core.telemetry.jitter_ms as i32,
            tx_bitrate_kbps: core.telemetry.tx_bitrate_kbps as i32,
            host_hw_encode: core.telemetry.host_hw_encode,
            capture_backend: core.telemetry.capture_backend,
        };

        MobileSessionSnapshot {
            session_id: core.session_id.to_string(),
            phase,
            reconnect_attempt,
            target_endpoint: core.target_endpoint.as_str().to_owned(),
            remote_host_name: host_label,
            remote_os: core
                .remote_os
                .map(MobileDeviceOs::from)
                .unwrap_or(MobileDeviceOs::Unknown),
            granted_full_control: is_full_control(core.access_mode),
            interaction_mode: if is_full_control(core.access_mode) {
                mirror.interaction_mode
            } else {
                MobileInteractionMode::ViewOnly
            },
            quality_preset: mirror.quality_preset,
            target_fps: i32::from(core.profile.target_fps),
            video_width,
            video_height,
            active_display_id: core.active_display_id.map(i32::from).unwrap_or(0),
            displays: core.displays.iter().map(MobileDisplayItem::from).collect(),
            adaptive_display_enabled: mirror.adaptive.enabled,
            adaptive_virtual_display_id: mirror.adaptive.virtual_display_id.map(i32::from),
            adaptive_display_exclusive: mirror.adaptive.exclusive,
            adaptive_display_pending: mirror.adaptive.is_pending(),
            force_relay: core.force_relay,
            local_audio_muted: self.media_engine.audio().is_local_muted(),
            mic_passthrough_enabled: mirror.mic_passthrough_enabled,
            host_audio_muted: mirror.host_audio_mute.displayed(),
            privacy_curtain_enabled: mirror.privacy_curtain_enabled,
            auto_lock_on_disconnect: mirror.auto_lock_on_disconnect,
            capabilities,
            telemetry,
            adjustment_reasons,
            last_error,
            mobile_window_fit_enabled: mirror.window_fit.enabled,
            mobile_window_fit_active: mirror.window_fit.active,
            mobile_window_fit_user_overridden: mirror.window_fit.user_overridden,
            mobile_window_fit_detail: mirror.window_fit.detail,
            remote_font_zoom_steps: mirror.window_fit.font_zoom_steps,
            video_recovery_stage,
            active_decoder_name,
            video_stall_warning,
            auth_kind: mirror.connect_request.auth_method.into(),
        }
    }

    /// 处理当前连接的 `SystemControlAck(MuteHostAudio)`，返回状态变化及最多一个合并后续请求。
    pub(crate) fn apply_host_audio_mute_ack(
        &self,
        accepted: bool,
        generation: u64,
    ) -> HostMuteAckTransition {
        let mut guard = self.mirror.lock().unwrap_or_else(|p| p.into_inner());
        guard.host_audio_mute.on_ack(generation, accepted)
    }

    /// 发送任意 Plane 0 控制消息。
    pub(crate) async fn send_raw_control(&self, msg: ControlMessage) -> Result<(), MobileError> {
        let transport = self
            .orchestrator
            .active_transport()
            .ok_or_else(|| MobileError::network("会话传输连接尚未就绪或已断开"))?;
        Ok(transport.send_control(&msg).await?)
    }

    /// 在活跃远控会话上枚举远端电脑已安装桌面应用。
    pub(crate) async fn list_remote_apps_inner(
        &self,
    ) -> Result<Vec<MobileRemoteAppItem>, MobileError> {
        let transport = self
            .orchestrator
            .active_transport()
            .ok_or_else(|| MobileError::network("会话传输连接尚未就绪或已断开"))?;
        query_remote_apps_over_transport(transport.as_ref(), &self.rpc_hub).await
    }

    /// 在活跃远控会话上枚举增强应用目录 V2（对旧版被控端自动平滑降级 V1）。
    pub(crate) async fn list_remote_apps_v2_inner(
        &self,
    ) -> Result<Vec<MobileRemoteAppItem>, MobileError> {
        let transport = self
            .orchestrator
            .active_transport()
            .ok_or_else(|| MobileError::network("会话传输连接尚未就绪或已断开"))?;
        query_remote_apps_v2_over_transport(transport.as_ref(), &self.rpc_hub).await
    }

    /// 在活跃远控会话上一键拉起远端电脑指定桌面应用（要求拥有完整控制权限且非观看模式）。
    pub(crate) async fn launch_remote_app_inner(
        &self,
        app: MobileRemoteAppItem,
    ) -> Result<(), MobileError> {
        self.ensure_remote_mutation_permitted("启动远端电脑应用")?;
        let transport = self
            .orchestrator
            .active_transport()
            .ok_or_else(|| MobileError::network("会话传输连接尚未就绪或已断开"))?;
        launch_remote_app_over_transport(transport.as_ref(), &self.rpc_hub, app).await
    }

    /// 返回当前会话三平面数据泵绑定的取消令牌克隆（供生命周期诊断与外置回归测试观测，不导出至 UniFFI）。
    pub fn active_pump_cancel_token(&self) -> Option<CancellationToken> {
        self.mirror
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .pump_cancel
            .clone()
    }

    /// 返回当前会话编排器的连接代次数值（供生命周期诊断与外置回归测试观测，不导出至 UniFFI）。
    #[doc(hidden)]
    pub fn connection_generation(&self) -> u64 {
        self.orchestrator.snapshot().generation.0
    }

    /// 返回网络自动重连状态或单飞后台循环是否仍处于活跃态（仅供外置回归测试观测，不导出至 UniFFI）。
    #[doc(hidden)]
    pub fn is_network_reconnect_active(&self) -> bool {
        self.network_reconnecting.load(Ordering::Acquire)
            || self.network_reconnect_in_flight.load(Ordering::SeqCst)
    }

    /// 返回高权限服务接管自动重连标志（仅供外置回归测试观测，不导出至 UniFFI）。
    #[doc(hidden)]
    pub fn is_service_takeover_reconnecting(&self) -> bool {
        self.service_takeover_reconnecting.load(Ordering::Acquire)
    }

    /// 直接标记会话已由用户关闭并取消关闭与当前泵令牌，不主动发送快照（仅供外置回归测试模拟恢复期并发关闭，不导出至 UniFFI）。
    #[doc(hidden)]
    pub fn mark_closed_for_test(&self) {
        self.closed_by_user.store(true, Ordering::Release);
        self.session_closed_cancel.cancel();
        if let Some(cancel) = self
            .mirror
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .pump_cancel
            .take()
        {
            cancel.cancel();
        }
    }

    /// 执行有界优雅断开全套清理：停硬解 -> 停输入泵与应答等待 -> 释放修饰键 -> 分离自适应虚拟屏 -> 可选自动锁屏 -> 关闭传输。
    pub(crate) async fn disconnect_inner(
        self: &Arc<Self>,
        reason: &str,
    ) -> Result<(), MobileError> {
        self.closed_by_user.store(true, Ordering::Release);
        self.clear_service_takeover_deadline();
        self.service_takeover_reconnecting
            .store(false, Ordering::Release);
        self.service_takeover_attempt.store(0, Ordering::Release);
        self.network_reconnecting.store(false, Ordering::Release);
        self.network_reconnect_attempt.store(0, Ordering::Release);
        self.media_engine.detach_surface();
        self.session_closed_cancel.cancel();
        self.rpc_hub.fail_all(reason);
        // 推进操作代次而不阻塞等待 adaptive_op_lock，避免对端卡死时优雅断连被出站发送拖住。
        self.next_adaptive_op_generation();
        let (maybe_cancel, maybe_vid, maybe_fit_restore, auto_lock) = {
            let mut guard = self.mirror.lock().unwrap_or_else(|p| p.into_inner());
            let (vid, _) = guard.adaptive.disable();
            let fit_restore = guard.window_fit.take_teardown_restore_params();
            guard.remote_failure = None;
            (
                guard.pump_cancel.take(),
                vid,
                fit_restore,
                guard.auto_lock_on_disconnect,
            )
        };
        if let Some(cancel) = maybe_cancel {
            cancel.cancel();
        }

        if let Some(transport) = self.orchestrator.active_transport() {
            let step_budget = Duration::from_millis(600);
            let _ = tokio::time::timeout(
                step_budget,
                transport.send_control(&ControlMessage::InputReliable(
                    ReliableInputEvent::ReleaseAllModifiers,
                )),
            )
            .await;
            if self.peer_supports_mobile_viewport_fit()
                && let Some(fit_params) = maybe_fit_restore
                && is_full_control(self.orchestrator.snapshot().access_mode)
            {
                let _ = tokio::time::timeout(
                    step_budget,
                    transport.send_control(&fit_params.to_message()),
                )
                .await;
            }
            if let Some(vid) = maybe_vid {
                let _ = tokio::time::timeout(
                    step_budget,
                    transport
                        .send_control(&ControlMessage::DetachVirtualDisplay { display_id: vid }),
                )
                .await;
            }
            if auto_lock && is_full_control(self.orchestrator.snapshot().access_mode) {
                let _ = tokio::time::timeout(
                    step_budget,
                    transport
                        .send_control(&ControlMessage::PowerAction(RemotePowerAction::LockScreen)),
                )
                .await;
            }
        }

        let target_ep = self.target_endpoint();
        self.runtime
            .transport_hub
            .current_transport()
            .set_force_relay(false);
        let deadline = ShutdownDeadline::from_timeout(Duration::from_secs(2));
        let _ = self.orchestrator.disconnect(reason, deadline).await;
        // 视频会话关闭会扰动底层 Magicsock 对同一节点的路径表，必须同步驱逐轻量池缓存迫使下次工具连接全新握手
        self.runtime.lightweight_pool.evict(&target_ep).await;
        self.runtime.unregister_live_session(self.handle_id);
        unregister_session_media_engine(self.handle_id);
        self.emit_snapshot_changed();
        Ok(())
    }

    /// 返回当前会话已激活的底层 QUIC 传输连接（供终端、文件传输与端口映射多路复用）。
    pub(crate) fn active_transport(&self) -> Option<Arc<dyn PeerTransport>> {
        self.orchestrator.active_transport()
    }

    /// 返回当前会话的目标节点公钥标识。
    pub(crate) fn target_endpoint(&self) -> EndpointIdentity {
        self.orchestrator.snapshot().target_endpoint
    }
}

#[cfg(test)]
mod tests {
    use super::HostAudioMuteTracker;

    #[test]
    fn host_audio_mute_ack_rejection_rolls_back_and_send_failure_restores_previous_value() {
        let mut tracker = HostAudioMuteTracker::new(7);
        assert_eq!(tracker.request(7, true), Some(true));
        assert!(tracker.displayed());
        let rejected = tracker.on_ack(7, false);
        assert!(rejected.changed);
        assert_eq!(rejected.follow_up, None);
        assert!(!tracker.displayed());

        assert_eq!(tracker.request(7, true), Some(true));
        let failed = tracker.mark_send_failed(7);
        assert!(failed.changed);
        assert_eq!(failed.follow_up, None);
        assert!(!tracker.displayed());
        let duplicate = tracker.mark_send_failed(7);
        assert!(!duplicate.changed);
        assert_eq!(duplicate.follow_up, None);
    }

    #[test]
    fn mute_taps_coalesce_into_one_follow_up_and_stale_generations_are_ignored() {
        let mut tracker = HostAudioMuteTracker::new(7);
        assert_eq!(tracker.request(7, true), Some(true));
        assert_eq!(tracker.request(7, false), None);
        assert_eq!(tracker.request(7, false), None);
        assert!(!tracker.displayed());

        let first = tracker.on_ack(7, true);
        assert!(first.changed);
        assert_eq!(first.follow_up, Some(false));
        assert!(tracker.confirmed);
        assert!(tracker.can_send_follow_up(7, false));
        assert!(!tracker.can_send_follow_up(8, false));

        let second = tracker.on_ack(7, false);
        assert!(second.changed);
        assert_eq!(second.follow_up, None);
        assert!(tracker.displayed());
        assert_eq!(tracker.on_ack(8, true), Default::default());

        assert_eq!(tracker.request(8, true), None);
        assert!(!tracker.reset_for_connection(8));
        assert_eq!(tracker.request(8, false), Some(false));
        assert!(!tracker.reset_for_connection(9));
        assert_eq!(tracker.rearm_pending_target(9), Some(false));
        assert_eq!(tracker.rearm_pending_target(9), None);
        assert_eq!(tracker.on_ack(8, true), Default::default());
        let reconnected_ack = tracker.on_ack(9, true);
        assert_eq!(reconnected_ack.follow_up, None);
        assert!(!tracker.displayed());
    }

    #[test]
    fn rapid_taps_survive_send_failure_with_only_one_bounded_retry() {
        let mut tracker = HostAudioMuteTracker::new(7);
        assert_eq!(tracker.request(7, true), Some(true));
        assert_eq!(tracker.on_ack(7, true).follow_up, None);
        assert!(tracker.confirmed);

        // 模拟 send_raw_control(true) 返回 Err，且失败前用户已快速点击 false。
        assert_eq!(tracker.request(7, true), Some(true));
        assert_eq!(tracker.request(7, false), None);
        let first = tracker.mark_send_failed(7);
        assert_eq!(first.follow_up, Some(false));
        assert!(tracker.can_send_follow_up(7, false));
        assert!(tracker.confirmed);
        assert!(!tracker.displayed());

        // 有界循环的最后一次失败不再武装发送，但保留目标供新连接重臂。
        let second = tracker.mark_send_failed_with_policy(7, false);
        assert_eq!(second.follow_up, None);
        assert!(!tracker.can_send_follow_up(7, false));
        assert!(tracker.confirmed);
        assert!(!tracker.displayed());
        assert_eq!(tracker.target, Some(false));
        assert_eq!(tracker.rearm_pending_target(7), Some(false));
        assert_eq!(tracker.rearm_pending_target(7), None);
        let third = tracker.mark_send_failed_with_policy(7, false);
        assert_eq!(third.follow_up, None);
    }

    #[test]
    fn reconnect_preserves_lost_ack_intent_and_rearms_only_one_send() {
        let mut tracker = HostAudioMuteTracker::new(3);
        assert_eq!(tracker.request(3, true), Some(true));
        assert!(!tracker.clear_pending());
        assert!(tracker.displayed());

        assert!(!tracker.reset_for_connection(4));
        assert_eq!(tracker.rearm_pending_target(4), Some(true));
        assert_eq!(tracker.rearm_pending_target(4), None);
        assert_eq!(tracker.on_ack(3, true), Default::default());
        let accepted = tracker.on_ack(4, true);
        assert_eq!(accepted.follow_up, None);
        assert!(tracker.displayed());
    }
}
