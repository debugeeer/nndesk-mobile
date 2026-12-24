//! `MobileCoreRuntime` 内部异步实现与设备目录/账号同步辅助逻辑（地址解析与中继推导拆入 `helpers_addr.rs`）。
//!
//! @author kongweiguang

#[path = "helpers_addr.rs"]
mod helpers_addr;

pub(crate) use self::helpers_addr::parse_device_uuid;
pub use self::helpers_addr::{
    merge_and_prioritize_direct_addrs, resolve_effective_relay_policy_and_hint, urls_contain_relay,
};

use std::{collections::BTreeMap, sync::Arc};

use nndesk_application::ports::storage::{DeviceRepository, SettingsStore};
use nndesk_domain::{
    AccountScope, Device, DeviceDiscoverySource, DeviceStatus, EndpointIdentity, MacAddress,
    WakeOnLanConfig,
};

use crate::{
    error::MobileError,
    runtime::MobileCoreRuntime,
    session::MobileRemoteSession,
    types::{MobileAccountSnapshot, MobileDeviceItem, MobileDeviceSnapshotDto, MobileSettings},
};

impl MobileCoreRuntime {
    /// 在内部多线程 Tokio Reactor 上派发异步任务。
    pub(crate) async fn spawn_on_tokio<F, T>(&self, fut: F) -> Result<T, MobileError>
    where
        F: std::future::Future<Output = Result<T, MobileError>> + Send + 'static,
        T: Send + 'static,
    {
        self.tokio_rt
            .spawn(fut)
            .await
            .map_err(|err| MobileError::internal(format!("异步任务异常中止：{err}")))?
    }

    /// 后台执行 Wi-Fi ↔ 5G 切网端点重绑与活跃远控会话平滑重连。
    pub(crate) fn handle_network_changed_bg(self: Arc<Self>) {
        self.diagnostics.record(
            "network",
            "收到宿主网络切换通知，启动端点重绑与会话平滑重连",
        );
        let rt_clone = Arc::clone(&self);
        self.tokio_rt.spawn(async move {
            rt_clone.lightweight_pool.clear_all().await;
            let (policy, hint) = rt_clone.effective_relay_policy_and_hint();
            if let Err(err) = rt_clone.transport_hub.force_rebind(policy, hint).await {
                rt_clone
                    .diagnostics
                    .record("network", format!("切网重绑端点异常：{err}"));
            }
            for sess in rt_clone.live_sessions() {
                let _ = sess.trigger_network_reconnect().await;
            }
        });
    }

    /// 后台切换局域网被动 mDNS 发现开关。
    pub(crate) fn set_lan_discovery_bg(&self, enabled: bool) {
        let hub = Arc::clone(&self.transport_hub);
        let diag = Arc::clone(&self.diagnostics);
        self.tokio_rt.spawn(async move {
            if let Err(err) = hub.set_lan_discovery_enabled(enabled).await {
                diag.record("mdns", format!("切换局域网发现({enabled})失败：{err}"));
            }
        });
    }

    /// 聚合本地设备簿、自建服账号主机与实时局域网 mDNS 在线状态。
    pub(crate) async fn collect_merged_devices(
        &self,
    ) -> Result<Vec<MobileDeviceItem>, MobileError> {
        let local_ep = self.transport_hub.local_peer_address().endpoint_id;
        let scope = self.account.active_account_scope();
        let saved = match &scope {
            Some(scope) => self.device_repo.list_account_devices(scope).await?,
            None => self.device_repo.list_local_devices().await?,
        };
        let lan_peers = self.transport_hub.discovered_lan_peers().await;
        let mut map: BTreeMap<EndpointIdentity, Device> = BTreeMap::new();
        for dev in saved {
            if dev.endpoint_id != local_ep {
                map.insert(dev.endpoint_id.clone(), dev);
            }
        }
        for peer in lan_peers {
            if peer.endpoint_id == local_ep {
                continue;
            }
            if let Some(existing) = map.get_mut(&peer.endpoint_id) {
                // mDNS 只补充在线与局域网地址，不覆盖服务端拥有的 name/favorite/wol。
                existing.mark_online(peer.addresses, peer.discovered_at);
            } else if let Ok(mut discovered) = Device::new(
                peer.device_name,
                peer.endpoint_id.clone(),
                peer.os,
                peer.discovered_at,
            ) {
                discovered.discovery_source = DeviceDiscoverySource::LanMdns;
                discovered.status = DeviceStatus::Online;
                discovered.lan_addresses = peer.addresses;
                discovered.last_seen_at = Some(peer.discovered_at);
                map.insert(peer.endpoint_id, discovered);
            }
        }
        let mut list: Vec<Device> = map.into_values().collect();
        list.sort_by(|a, b| {
            b.favorite
                .cmp(&a.favorite)
                .then_with(|| {
                    (b.status == DeviceStatus::Online).cmp(&(a.status == DeviceStatus::Online))
                })
                .then_with(|| a.name.to_lowercase().cmp(&b.name.to_lowercase()))
        });
        Ok(list
            .iter()
            .map(|dev| {
                let (hint, trusted) = self.account.lookup_peer_context(dev.endpoint_id.as_str());
                MobileDeviceItem::from_domain(dev, hint.and_then(|h| h.relay_url), trusted)
            })
            .collect())
    }

    /// 在 Tokio Reactor 上聚合设备列表与“更多”只读投影，供异步 UniFFI 入口一次性返回一致快照。
    pub(crate) async fn load_device_snapshot_inner(
        &self,
    ) -> Result<MobileDeviceSnapshotDto, MobileError> {
        let devices = self.collect_merged_devices().await?;
        let more_devices = self.list_more_devices();
        Ok(MobileDeviceSnapshotDto {
            devices,
            more_devices,
        })
    }

    /// 解析写回/唤醒目标：已登录时优先按当前账号范围读取服务端权威设备快照，
    /// 避免账号主机名称、收藏、在线态与 WoL 配置被共享设备簿中的旧本地行覆盖。
    pub(crate) async fn resolve_device_for_mutation(
        &self,
        id: nndesk_domain::DeviceId,
    ) -> Result<(Device, Option<AccountScope>), MobileError> {
        if let Some(scope) = self.account.active_account_scope() {
            let device = self
                .device_repo
                .get_account_device(&scope, id)
                .await?
                .ok_or_else(|| MobileError::NotFound {
                    reason: "目标设备已不在当前账号设备列表中，请刷新后重试".to_string(),
                })?;
            return Ok((device, Some(scope)));
        }
        Ok((self.load_local_device(id).await?, None))
    }

    /// 未登录时只解析本机来源设备，避免仅因账号绑定而创建的 `AccountOnly` 行可被离线改名或删除。
    async fn load_local_device(&self, id: nndesk_domain::DeviceId) -> Result<Device, MobileError> {
        self.device_repo
            .list_local_devices()
            .await?
            .into_iter()
            .find(|device| device.id == id)
            .ok_or_else(|| MobileError::NotFound {
                reason: "目标设备不存在".to_owned(),
            })
    }

    fn device_item_for(&self, updated: &Device) -> MobileDeviceItem {
        let (hint, trusted) = self
            .account
            .lookup_peer_context(updated.endpoint_id.as_str());
        MobileDeviceItem::from_domain(updated, hint.and_then(|h| h.relay_url), trusted)
    }

    pub(crate) async fn rename_device_inner(
        &self,
        device_id: &str,
        new_name: String,
    ) -> Result<MobileDeviceItem, MobileError> {
        let id = parse_device_uuid(device_id)?;
        let (device, scope) = self.resolve_device_for_mutation(id).await?;
        if scope.is_some() {
            let updated = self
                .account
                .rename_synced_device(device.endpoint_id.as_str(), new_name)
                .await?;
            return Ok(self.device_item_for(&updated));
        }
        let updated = self.directory.rename_device(id, new_name).await?;
        Ok(self.device_item_for(&updated))
    }

    pub(crate) async fn set_device_favorite_inner(
        &self,
        device_id: &str,
        favorite: bool,
    ) -> Result<MobileDeviceItem, MobileError> {
        let id = parse_device_uuid(device_id)?;
        let (device, scope) = self.resolve_device_for_mutation(id).await?;
        if scope.is_some() {
            let updated = self
                .account
                .set_synced_device_favorite(device.endpoint_id.as_str(), favorite)
                .await?;
            return Ok(self.device_item_for(&updated));
        }
        let updated = self.directory.set_favorite(id, favorite).await?;
        Ok(self.device_item_for(&updated))
    }

    pub(crate) async fn configure_device_wol_inner(
        &self,
        device_id: &str,
        mac_address: Option<String>,
        broadcast_addr: Option<String>,
        port: Option<i32>,
    ) -> Result<MobileDeviceItem, MobileError> {
        let id = parse_device_uuid(device_id)?;
        if let Some(p) = port
            && !(1..=65535).contains(&p)
        {
            return Err(MobileError::invalid_arg(format!(
                "WoL 端口必须在 1 到 65535 之间，当前为 {p}"
            )));
        }
        let wol = match mac_address
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
        {
            Some(raw_mac) => {
                let mac = MacAddress::parse(raw_mac)?;
                let mut cfg = WakeOnLanConfig::new(mac);
                if let Some(b) = broadcast_addr.filter(|s| !s.trim().is_empty()) {
                    cfg.broadcast_addr = b.trim().to_owned();
                }
                if let Some(p) = port {
                    cfg.port = p as u16;
                }
                cfg.validate()?;
                Some(cfg)
            }
            None => None,
        };
        let (device, scope) = self.resolve_device_for_mutation(id).await?;
        if scope.is_some() {
            let updated = self
                .account
                .configure_synced_device_wol(device.endpoint_id.as_str(), wol)
                .await?;
            return Ok(self.device_item_for(&updated));
        }
        let updated = self.directory.configure_wol(id, wol).await?;
        Ok(self.device_item_for(&updated))
    }

    pub(crate) async fn wake_device_inner(&self, device_id: &str) -> Result<(), MobileError> {
        let id = parse_device_uuid(device_id)?;
        let (device, scope) = self.resolve_device_for_mutation(id).await?;
        if scope.is_some() {
            let wol = device.wol.as_ref().ok_or_else(|| {
                MobileError::invalid_arg("该设备尚未配置 Wake-on-LAN MAC 地址".to_owned())
            })?;
            self.directory.wake_wol(wol).await?;
        } else {
            self.directory.wake_device(id).await?;
        }
        self.diagnostics
            .record("wol", format!("已发送局域网唤醒魔术包 device_id={id}"));
        Ok(())
    }

    pub(crate) async fn delete_device_inner(&self, device_id: &str) -> Result<bool, MobileError> {
        let id = parse_device_uuid(device_id)?;
        let (device, scope) = self.resolve_device_for_mutation(id).await?;
        if scope.is_some() {
            return self
                .account
                .delete_synced_device(device.endpoint_id.as_str())
                .await;
        }
        Ok(self.directory.delete_device(id).await?)
    }

    /// 登录自建服账号：健康元数据先暂存，注册、主机同步和 Vault 全部成功后才提交并重绑中继。
    pub(crate) async fn login_account_inner(
        &self,
        server_url: &str,
        username: &str,
        password: &str,
    ) -> Result<MobileAccountSnapshot, MobileError> {
        // 在慢速登录 HTTP 发出前捕获代次；期间发生登出或另一登录会让旧结果在提交前被丢弃。
        let expected_generation = self.account.current_generation();
        let dev_name = self.current_device_name();
        let staged = self
            .account
            .authenticate_login(server_url, username, password, expected_generation)
            .await?;
        let local_addr = self.transport_hub.local_peer_address();
        self.account
            .sync_staged_devices_internal(staged, &dev_name, &local_addr, expected_generation)
            .await?;
        // 只有完整提交成功后才允许新中继影响当前传输；失败路径保留原会话 A 的中继。
        self.reapply_custom_relay_if_needed().await;
        Ok(self.account.snapshot())
    }

    /// 注册自建服新账号：与登录共用同一提交边界，同步和 Vault 成功后才应用新中继。
    pub(crate) async fn register_account_inner(
        &self,
        server_url: &str,
        username: &str,
        password: &str,
        invite_code: Option<&str>,
    ) -> Result<MobileAccountSnapshot, MobileError> {
        let expected_generation = self.account.current_generation();
        let dev_name = self.current_device_name();
        let staged = self
            .account
            .authenticate_register(
                server_url,
                username,
                password,
                invite_code,
                expected_generation,
            )
            .await?;
        let local_addr = self.transport_hub.local_peer_address();
        self.account
            .sync_staged_devices_internal(staged, &dev_name, &local_addr, expected_generation)
            .await?;
        self.reapply_custom_relay_if_needed().await;
        Ok(self.account.snapshot())
    }

    /// 退出自建服账号并重置底层中继策略：先吊销服务端主控信任与本地凭据，
    /// 再立即调用 `reapply_custom_relay_if_needed` 解除端点对已退出服务器中继及 QAD 证书的绑定。
    pub(crate) async fn logout_account_inner(&self) -> Result<(), MobileError> {
        self.account.logout().await?;
        self.reapply_custom_relay_if_needed().await;
        Ok(())
    }

    /// 刷新已登录账号设备列表：先尝试刷新健康证书元数据并热重绑自定义中继，
    /// 再采样重绑后的最新 UDP 端口与 QAD 地址上报服务端，避免上报旧套接字端口。
    pub(crate) async fn sync_account_devices_inner(
        &self,
    ) -> Result<Vec<MobileDeviceItem>, MobileError> {
        let dev_name = self.current_device_name();
        self.account.refresh_health_metadata_if_signed_in().await;
        self.reapply_custom_relay_if_needed().await;
        let local_addr = self.transport_hub.local_peer_address();
        self.account
            .sync_devices_internal(&dev_name, &local_addr)
            .await?;
        self.collect_merged_devices().await
    }

    pub(crate) fn save_settings_inner(
        self: Arc<Self>,
        settings: MobileSettings,
    ) -> Result<MobileSettings, MobileError> {
        let mut next_extra = self
            .extra_prefs
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .clone();
        next_extra.set_interaction_mode(settings.default_interaction_mode);
        next_extra.set_quality_preset(settings.default_quality_preset);
        next_extra.default_landscape = settings.default_landscape;
        next_extra.auto_read_clipboard_assist = settings.auto_read_clipboard_assist;
        next_extra.custom_relay_urls = settings.custom_relay_urls.clone();
        next_extra.save(self.layout.root())?;
        *self.extra_prefs.lock().unwrap_or_else(|p| p.into_inner()) = next_extra;

        let rt = Arc::clone(&self);
        self.tokio_rt.block_on(async move {
            let mut current = rt.settings_store.load().await.unwrap_or_else(|_| {
                rt.cached_settings
                    .lock()
                    .unwrap_or_else(|p| p.into_inner())
                    .clone()
            });
            let expected_rev = current.revision;
            // 普通偏好保存只更新外观/串流/中继等设置，设备名只允许由本机重命名或服务端权威回拉修改。
            let authoritative_device_name = rt.current_device_name();
            settings.apply_to_app_settings(&mut current, &rt.client_os);
            current.device_name = authoritative_device_name;
            let saved = rt
                .settings_store
                .save_if_revision_matches(&current, expected_rev)
                .await?;
            *rt.cached_settings.lock().unwrap_or_else(|p| p.into_inner()) = saved;
            let (policy, hint) = rt.effective_relay_policy_and_hint();
            let _ = rt
                .transport_hub
                .current_transport()
                .apply_relay_policy_with_hint(policy, hint)
                .await;
            Ok::<_, MobileError>(())
        })?;
        Ok(self.load_settings())
    }

    pub(crate) fn current_device_name(&self) -> String {
        self.cached_settings
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .device_name
            .clone()
    }

    pub(crate) fn register_live_session(&self, handle: i64, session: &Arc<MobileRemoteSession>) {
        let mut guard = self
            .active_sessions
            .lock()
            .unwrap_or_else(|p| p.into_inner());
        guard.retain(|_, weak| weak.strong_count() > 0);
        guard.insert(handle, Arc::downgrade(session));
    }

    pub(crate) fn unregister_live_session(&self, handle: i64) {
        self.active_sessions
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .remove(&handle);
    }

    pub(crate) fn live_sessions(&self) -> Vec<Arc<MobileRemoteSession>> {
        let mut guard = self
            .active_sessions
            .lock()
            .unwrap_or_else(|p| p.into_inner());
        let mut out = Vec::new();
        guard.retain(|_, weak| {
            if let Some(strong) = weak.upgrade() {
                out.push(strong);
                true
            } else {
                false
            }
        });
        out
    }
}
