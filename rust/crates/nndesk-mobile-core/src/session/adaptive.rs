//! 「自适应手机比例虚拟屏」状态机与会话侧执行动作：
//! - `AdaptiveDisplayState` 为纯状态机（可宿主单测），统一管理扩展/独占模式、待挂载、虚拟屏 ID、
//!   原物理屏、退出独占反向恢复与重连重挂；
//! - 会话侧负责把状态机给出的 `AdaptiveTopologyAction` 落实为切屏（先 `notify_display_switching`）或重新挂载。
//!
//! @author kongweiguang

use std::time::{Duration, Instant};

use nndesk_application::AUTO_VIRTUAL_DISPLAY_SLOT;
use nndesk_domain::{DeviceOs, VirtualDisplayMode};
use nndesk_protocol::DisplayDescriptor;

use crate::{
    error::MobileError,
    session::{MobileRemoteSession, controls::compute_adaptive_mobile_virtual_resolution},
};

/// 独占超级屏（`SuperScreenExclusive`）协议约定的固定槽位（主仓仅对 slot 0 启用物理屏屏蔽）。
pub const EXCLUSIVE_VIRTUAL_DISPLAY_SLOT: u8 = 0;

/// 过渡态（等待挂载或等待物理屏恢复）的最大有效时长，超时自动解锁 UI 防止永久卡死。
pub const ADAPTIVE_PENDING_TTL: Duration = Duration::from_secs(10);

/// 一次自适应虚拟屏挂载请求的参数（重连后重挂沿用）。
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct AdaptiveDisplayRequest {
    pub width: u32,
    pub height: u32,
    pub refresh_hz: u32,
    pub exclusive: bool,
}

/// 收到显示器拓扑后应执行的动作。
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum AdaptiveTopologyAction {
    None,
    /// 切换观看到指定显示器（调用方必须先 `notify_display_switching`）。
    SwitchTo(u16),
    /// 虚拟屏在重连/服务接管后已消失，按原参数重新挂载。
    Reattach(AdaptiveDisplayRequest),
}

/// 自适应虚拟屏纯状态机（支持扩展副屏与 Windows 独占超级屏）。
#[derive(Clone, Debug, Default, Eq, PartialEq)]
pub struct AdaptiveDisplayState {
    pub enabled: bool,
    pub exclusive: bool,
    pub virtual_display_id: Option<u16>,
    pub pending_attach: bool,
    /// 退出独占模式已发送 `detach` 后，等待物理显示器重新上线并自动切回原物理屏。
    pub pending_restore_physical: bool,
    /// 过渡态自动解锁截止时间，防止丢拓扑或无头主机导致过渡态永久锁死 UI。
    pub pending_deadline: Option<Instant>,
    pub resync_pending: bool,
    pub request: Option<AdaptiveDisplayRequest>,
    pub previous_physical_display_id: Option<u16>,
    /// 发起挂载时已存在的虚拟屏 ID，用于在多块虚拟屏中精确识别新建的那块。
    pub known_virtual_ids: Vec<u16>,
}

impl AdaptiveDisplayState {
    /// 以连接时的活跃显示器初始化（只记录原物理屏，不开启自适应）。
    pub fn with_previous_display(previous: Option<u16>) -> Self {
        Self {
            previous_physical_display_id: previous,
            ..Self::default()
        }
    }

    /// 指定时刻下是否处于等待被控端拓扑确认的过渡态（挂载中或退出独占恢复物理屏中）。
    pub fn is_pending_at(&self, now: Instant) -> bool {
        (self.pending_attach || self.pending_restore_physical)
            && self.pending_deadline.is_none_or(|deadline| now < deadline)
    }

    /// 是否处于等待被控端拓扑确认的过渡态（超过 TTL 自动解锁 UI）。
    pub fn is_pending(&self) -> bool {
        self.is_pending_at(Instant::now())
    }

    /// 开始一次挂载请求：记录参数、原物理屏与已存在虚拟屏，等待拓扑回报新屏。
    pub fn begin_request(
        &mut self,
        request: AdaptiveDisplayRequest,
        current_active: Option<u16>,
        displays: &[DisplayDescriptor],
    ) {
        self.enabled = true;
        self.exclusive = request.exclusive;
        self.virtual_display_id = None;
        self.pending_attach = true;
        self.pending_restore_physical = false;
        self.pending_deadline = Some(Instant::now() + ADAPTIVE_PENDING_TTL);
        self.resync_pending = false;
        self.request = Some(request);
        // 仅记录非虚拟的物理显示器作为恢复目标，避免从扩展虚拟屏切换至独占时误记旧虚拟屏 ID。
        if self.previous_physical_display_id.is_none() {
            let active_is_physical =
                current_active.filter(|id| displays.iter().any(|d| d.id == *id && !d.is_virtual));
            self.previous_physical_display_id = active_is_physical.or_else(|| {
                displays
                    .iter()
                    .find(|d| !d.is_virtual && d.is_primary)
                    .or_else(|| displays.iter().find(|d| !d.is_virtual))
                    .map(|d| d.id)
            });
        }
        self.known_virtual_ids = displays
            .iter()
            .filter(|d| d.is_virtual)
            .map(|d| d.id)
            .collect();
    }

    /// 处理显示器拓扑更新，返回需要执行的动作。
    ///
    /// 设计原因：
    /// - 退出独占恢复期：等待物理显示器重新上线，优先切回原物理屏（或主物理屏）；
    /// - 独占挂载等待期：要求拓扑中已屏蔽物理屏或出现全新虚拟屏，避免被切换前的旧扩展屏拓扑误判；
    /// - 扩展挂载等待期：优先选“发起请求后新出现”的虚拟屏；
    /// - 重连后若原虚拟屏仍在则重新切过去同步视口，消失则按原参数重挂；稳态下虚拟屏被远端拔掉时清空状态。
    pub fn on_topology(&mut self, displays: &[DisplayDescriptor]) -> AdaptiveTopologyAction {
        if self.pending_restore_physical && !self.enabled {
            let physical: Vec<&DisplayDescriptor> =
                displays.iter().filter(|d| !d.is_virtual).collect();
            if !physical.is_empty() {
                self.pending_restore_physical = false;
                self.pending_deadline = None;
                let preferred = self
                    .previous_physical_display_id
                    .take()
                    .filter(|id| physical.iter().any(|d| d.id == *id));
                let target = preferred.unwrap_or_else(|| {
                    physical
                        .iter()
                        .find(|d| d.is_primary)
                        .copied()
                        .unwrap_or(physical[0])
                        .id
                });
                return AdaptiveTopologyAction::SwitchTo(target);
            }
            // 无头宿主机退出独占后不会出现物理屏：一旦独占虚拟屏已从拓扑移除即结束恢复等待。
            let exclusive_still_present = displays
                .iter()
                .any(|d| d.is_virtual && d.id == u16::from(EXCLUSIVE_VIRTUAL_DISPLAY_SLOT));
            if !exclusive_still_present {
                self.pending_restore_physical = false;
                self.pending_deadline = None;
            }
            return AdaptiveTopologyAction::None;
        }
        if !self.enabled {
            return AdaptiveTopologyAction::None;
        }
        let virtual_ids: Vec<u16> = displays
            .iter()
            .filter(|d| d.is_virtual)
            .map(|d| d.id)
            .collect();
        let has_physical = displays.iter().any(|d| !d.is_virtual);

        if self.pending_attach {
            let fresh = if self.exclusive {
                if virtual_ids.is_empty() {
                    None
                } else if !has_physical {
                    // 独占确认：所有在线显示器均为虚拟屏（物理屏已屏蔽）。
                    virtual_ids
                        .iter()
                        .copied()
                        .find(|id| *id == u16::from(EXCLUSIVE_VIRTUAL_DISPLAY_SLOT))
                        .or_else(|| virtual_ids.last().copied())
                } else {
                    // 兼容未屏蔽物理屏的场景：仅接受新出现的虚拟屏，不被旧扩展屏误触发。
                    virtual_ids
                        .iter()
                        .rev()
                        .find(|id| !self.known_virtual_ids.contains(id))
                        .copied()
                }
            } else {
                virtual_ids
                    .iter()
                    .rev()
                    .find(|id| !self.known_virtual_ids.contains(id))
                    .or_else(|| {
                        self.known_virtual_ids
                            .is_empty()
                            .then(|| virtual_ids.last())
                            .flatten()
                    })
                    .copied()
            };
            if let Some(found) = fresh {
                self.virtual_display_id = Some(found);
                self.pending_attach = false;
                self.pending_deadline = None;
                self.resync_pending = false;
                return AdaptiveTopologyAction::SwitchTo(found);
            }
            return AdaptiveTopologyAction::None;
        }
        if self.resync_pending {
            self.resync_pending = false;
            if let Some(vid) = self.virtual_display_id
                && virtual_ids.contains(&vid)
            {
                return AdaptiveTopologyAction::SwitchTo(vid);
            }
            self.virtual_display_id = None;
            return match self.request {
                Some(req) => {
                    self.pending_attach = true;
                    self.pending_deadline = Some(Instant::now() + ADAPTIVE_PENDING_TTL);
                    self.known_virtual_ids = virtual_ids;
                    AdaptiveTopologyAction::Reattach(req)
                }
                None => {
                    self.enabled = false;
                    self.exclusive = false;
                    self.pending_deadline = None;
                    AdaptiveTopologyAction::None
                }
            };
        }
        match self.virtual_display_id {
            Some(vid) if !virtual_ids.contains(&vid) => {
                self.virtual_display_id = None;
                if self.exclusive && has_physical {
                    // 被控端已退出独占并恢复物理显示器，同步清空移动端独占态。
                    self.enabled = false;
                    self.exclusive = false;
                    self.request = None;
                }
            }
            None => self.virtual_display_id = virtual_ids.last().copied(),
            Some(_) => {}
        }
        AdaptiveTopologyAction::None
    }

    /// 被控端拒绝挂载虚拟屏时回滚；返回是否确实发生了回滚（仅在等待挂载期间生效）。
    pub fn on_attach_rejected(&mut self) -> bool {
        if !self.pending_attach {
            return false;
        }
        self.enabled = false;
        self.exclusive = false;
        self.pending_attach = false;
        self.pending_restore_physical = false;
        self.pending_deadline = None;
        self.resync_pending = false;
        self.request = None;
        self.known_virtual_ids.clear();
        true
    }

    /// 被控端拒绝卸载独占虚拟屏时清除恢复等待态，防止过渡态锁死 UI。
    pub fn on_detach_rejected(&mut self) -> bool {
        if !self.pending_restore_physical {
            return false;
        }
        self.pending_restore_physical = false;
        self.pending_deadline = None;
        true
    }

    /// 重连或服务接管成功后调用：旧连接上的在途挂载已作废，下次拓扑结算时统一重新切换或重挂自适应视口。
    pub fn arm_resync(&mut self) {
        if self.enabled {
            self.pending_attach = false;
            self.pending_deadline = None;
            self.resync_pending = true;
        }
    }

    /// 退出独占模式且 `detach_virtual_display` 成功后调用：
    /// 保留 `previous_physical_display_id` 并进入等待物理拓扑恢复态，待物理屏上线后自动切回。
    pub fn mark_exclusive_detached_for_restore(&mut self) {
        self.enabled = false;
        self.exclusive = false;
        self.pending_attach = false;
        self.resync_pending = false;
        self.request = None;
        self.virtual_display_id = None;
        self.known_virtual_ids.clear();
        self.pending_restore_physical = true;
        self.pending_deadline = Some(Instant::now() + ADAPTIVE_PENDING_TTL);
    }

    /// 关闭自适应（扩展模式或断开会话清理），返回 `(待拔除虚拟屏, 待切回原物理屏)`。
    pub fn disable(&mut self) -> (Option<u16>, Option<u16>) {
        let vid = self.virtual_display_id.take().or_else(|| {
            (self.enabled && self.exclusive).then_some(u16::from(EXCLUSIVE_VIRTUAL_DISPLAY_SLOT))
        });
        self.enabled = false;
        self.exclusive = false;
        self.pending_attach = false;
        self.pending_restore_physical = false;
        self.pending_deadline = None;
        self.resync_pending = false;
        self.request = None;
        self.known_virtual_ids.clear();
        (vid, self.previous_physical_display_id.take())
    }

    /// 手动移除的虚拟屏恰好是自适应屏时同步关闭自适应状态；若为独占屏则转入物理屏恢复等待。
    pub fn forget_if_matches(&mut self, display_id: u16) {
        let matches_active = self.virtual_display_id == Some(display_id)
            || (self.enabled
                && self.exclusive
                && self.virtual_display_id.is_none()
                && display_id == u16::from(EXCLUSIVE_VIRTUAL_DISPLAY_SLOT));
        if matches_active {
            if self.exclusive {
                self.mark_exclusive_detached_for_restore();
            } else {
                self.enabled = false;
                self.exclusive = false;
                self.pending_attach = false;
                self.pending_deadline = None;
                self.virtual_display_id = None;
                self.resync_pending = false;
                self.request = None;
            }
        }
    }
}

impl MobileRemoteSession {
    /// 一键开关自适应虚拟屏（支持扩展副屏与 Windows 独占超级屏）的内部实现。
    pub(crate) async fn apply_adaptive_display_inner(
        &self,
        enabled: bool,
        exclusive: bool,
        phone_width_px: i32,
        phone_height_px: i32,
        refresh_hz: i32,
    ) -> Result<(), MobileError> {
        if enabled {
            let snap = self.orchestrator.snapshot();
            if exclusive {
                if snap.remote_os != Some(DeviceOs::Windows) {
                    return Err(MobileError::Unsupported {
                        reason: "当前仅 Windows 被控端支持独占虚拟屏模式（关闭物理显示器）"
                            .to_owned(),
                    });
                }
                let supports_vdd = snap
                    .remote_capabilities
                    .as_ref()
                    .is_some_and(|c| c.supports_virtual_display);
                if !supports_vdd {
                    return Err(MobileError::Unsupported {
                        reason: "被控端未启用虚拟显示器驱动，暂不支持独占虚拟屏".to_owned(),
                    });
                }
            }

            let (width, height) =
                compute_adaptive_mobile_virtual_resolution(phone_width_px, phone_height_px);
            let request = AdaptiveDisplayRequest {
                width,
                height,
                refresh_hz: refresh_hz.clamp(30, 120) as u32,
                exclusive,
            };

            let already_active_same_request = self.with_adaptive(|state| {
                state.enabled
                    && state.exclusive == exclusive
                    && state.virtual_display_id.is_some()
                    && !state.pending_attach
                    && !state.pending_restore_physical
                    && state.request == Some(request)
            });
            if already_active_same_request {
                return Ok(());
            }

            // 若当前处于独占模式并切换回扩展模式，必须先卸载独占屏以恢复物理屏，再挂载扩展虚拟屏；
            // 若扩展模式下发生折叠屏/转屏分辨率重同步，也先卸载旧扩展虚拟屏避免在被控端遗留孤立屏。
            let (prev_exclusive_vid, prev_extend_vid) = self.with_adaptive(|state| {
                if state.enabled && state.exclusive && !exclusive {
                    (
                        Some(
                            state
                                .virtual_display_id
                                .unwrap_or(u16::from(EXCLUSIVE_VIRTUAL_DISPLAY_SLOT)),
                        ),
                        None,
                    )
                } else if state.enabled && !state.exclusive && !exclusive {
                    (None, state.virtual_display_id)
                } else {
                    (None, None)
                }
            });
            if let Some(vid) = prev_exclusive_vid {
                self.orchestrator.detach_virtual_display(vid).await?;
            } else if let Some(vid) = prev_extend_vid {
                let _ = self.orchestrator.detach_virtual_display(vid).await;
            }
            let snap = if prev_exclusive_vid.is_some() || prev_extend_vid.is_some() {
                self.orchestrator.snapshot()
            } else {
                snap
            };

            self.with_adaptive(|state| {
                state.begin_request(request, snap.active_display_id, &snap.displays);
            });
            self.emit_snapshot_changed();
            if let Err(err) = self.send_adaptive_attach(request).await {
                if prev_exclusive_vid.is_some() {
                    self.with_adaptive(AdaptiveDisplayState::mark_exclusive_detached_for_restore);
                } else {
                    self.with_adaptive(|state| state.on_attach_rejected());
                }
                self.emit_snapshot_changed();
                return Err(err);
            }
        } else {
            let exclusive_detach_vid = self.with_adaptive(|state| {
                if state.exclusive {
                    Some(
                        state
                            .virtual_display_id
                            .unwrap_or(u16::from(EXCLUSIVE_VIRTUAL_DISPLAY_SLOT)),
                    )
                } else {
                    None
                }
            });
            if let Some(vid) = exclusive_detach_vid {
                // 独占模式退出必须采用反向顺序：先 detach 等待物理屏拓扑恢复后再自动切回，
                // 绝不向离线物理屏发送 switch_display；若 detach 失败则保留状态允许用户重试。
                self.orchestrator.detach_virtual_display(vid).await?;
                self.with_adaptive(AdaptiveDisplayState::mark_exclusive_detached_for_restore);
            } else {
                let (maybe_vid, maybe_prev) = self.with_adaptive(AdaptiveDisplayState::disable);
                if let Some(prev) = maybe_prev {
                    self.media_engine.notify_display_switching();
                    let _ = self.orchestrator.switch_display(prev).await;
                }
                if let Some(vid) = maybe_vid {
                    let _ = self.orchestrator.detach_virtual_display(vid).await;
                }
            }
        }
        self.emit_snapshot_changed();
        Ok(())
    }

    /// 执行状态机给出的拓扑动作；切屏前必须先让解码器进入等待新流 IDR 状态。
    pub(crate) async fn run_adaptive_topology_action(&self, action: AdaptiveTopologyAction) {
        match action {
            AdaptiveTopologyAction::None => {}
            AdaptiveTopologyAction::SwitchTo(vid) => {
                self.media_engine.notify_display_switching();
                let _ = self.orchestrator.switch_display(vid).await;
            }
            AdaptiveTopologyAction::Reattach(request) => {
                if self.send_adaptive_attach(request).await.is_err() {
                    self.with_adaptive(|state| state.on_attach_rejected());
                }
            }
        }
    }

    /// 重连或服务接管成功后：先用重连快照里的拓扑立即同步，拓扑尚未到达时留给控制泵处理。
    pub(crate) async fn resync_adaptive_after_reconnect(&self, displays: &[DisplayDescriptor]) {
        let action = self.with_adaptive(|state| {
            state.arm_resync();
            if (state.resync_pending || state.pending_restore_physical) && !displays.is_empty() {
                state.on_topology(displays)
            } else {
                AdaptiveTopologyAction::None
            }
        });
        self.run_adaptive_topology_action(action).await;
    }

    /// 在镜像状态锁内操作自适应状态机（闭包内禁止跨 await 与回调宿主）。
    pub(crate) fn with_adaptive<R>(&self, f: impl FnOnce(&mut AdaptiveDisplayState) -> R) -> R {
        let mut guard = self.mirror.lock().unwrap_or_else(|p| p.into_inner());
        f(&mut guard.adaptive)
    }

    /// 按扩展/独占模式发送挂载请求：扩展用自动槽位允许并存，独占固定使用 `slot = 0`。
    async fn send_adaptive_attach(
        &self,
        request: AdaptiveDisplayRequest,
    ) -> Result<(), MobileError> {
        let (slot, mode) = if request.exclusive {
            (
                EXCLUSIVE_VIRTUAL_DISPLAY_SLOT,
                VirtualDisplayMode::SuperScreenExclusive,
            )
        } else {
            (AUTO_VIRTUAL_DISPLAY_SLOT, VirtualDisplayMode::Extend)
        };
        self.orchestrator
            .attach_virtual_display(
                slot,
                request.width,
                request.height,
                request.refresh_hz,
                mode,
            )
            .await?;
        Ok(())
    }
}
