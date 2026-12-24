//! 账号范围的服务器优先写回：PATCH/DELETE 成功后才更新 `account_devices` 与内存提示。
//!
//! @author kongweiguang

use chrono::Utc;
use nndesk_application::ports::transport::PeerAddress;
use nndesk_domain::{AccountScope, Device, EndpointIdentity, WakeOnLanConfig};

use super::{MobileAccountManager, StoredMobileAccount, device_sync::mapping::host_snapshot};
use crate::{
    error::MobileError,
    server_client::{MobileServerClient, PatchMobileDeviceRequest, ServerDeviceDto},
};

struct MutationContext {
    session: StoredMobileAccount,
    scope: AccountScope,
    client: MobileServerClient,
    generation: u64,
}

impl MobileAccountManager {
    /// 重命名账号主机：先 PATCH 服务端，成功后再增量更新账号设备行。
    pub async fn rename_synced_device(
        &self,
        endpoint_id: &str,
        new_name: String,
    ) -> Result<Device, MobileError> {
        let endpoint = EndpointIdentity::parse(endpoint_id)?;
        let _sync = self.sync_lock.lock().await;
        let ctx = self.begin_mutation()?;
        let request = PatchMobileDeviceRequest {
            name: Some(new_name),
            ..PatchMobileDeviceRequest::default()
        };
        let dto = self.patch_remote(&ctx, &endpoint, &request).await?;
        self.commit_patched_host(&ctx, &endpoint, &dto).await
    }

    /// 切换收藏置顶：收藏状态始终以服务端返回值为唯一真值。
    pub async fn set_synced_device_favorite(
        &self,
        endpoint_id: &str,
        favorite: bool,
    ) -> Result<Device, MobileError> {
        let endpoint = EndpointIdentity::parse(endpoint_id)?;
        let _sync = self.sync_lock.lock().await;
        let ctx = self.begin_mutation()?;
        let request = PatchMobileDeviceRequest {
            favorite: Some(favorite),
            ..PatchMobileDeviceRequest::default()
        };
        let dto = self.patch_remote(&ctx, &endpoint, &request).await?;
        self.commit_patched_host(&ctx, &endpoint, &dto).await
    }

    /// 配置或清除主机 WoL：清除时显式发送 JSON `null`，成功后才更新账号设备行。
    pub async fn configure_synced_device_wol(
        &self,
        endpoint_id: &str,
        wol: Option<WakeOnLanConfig>,
    ) -> Result<Device, MobileError> {
        let endpoint = EndpointIdentity::parse(endpoint_id)?;
        let _sync = self.sync_lock.lock().await;
        let ctx = self.begin_mutation()?;
        let request = match &wol {
            Some(config) => PatchMobileDeviceRequest {
                wol_mac: Some(Some(config.mac_address.to_string())),
                wol_broadcast: Some(Some(config.broadcast_addr.clone())),
                wol_port: Some(Some(config.port)),
                ..PatchMobileDeviceRequest::default()
            },
            None => PatchMobileDeviceRequest {
                wol_mac: Some(None),
                wol_broadcast: Some(None),
                wol_port: Some(None),
                ..PatchMobileDeviceRequest::default()
            },
        };
        let dto = self.patch_remote(&ctx, &endpoint, &request).await?;
        self.commit_patched_host(&ctx, &endpoint, &dto).await
    }

    /// 兼容命名入口：删除账号主机并同步持久化 Vault 信任端点与计数。
    pub async fn delete_host_device(&self, endpoint_id: &str) -> Result<bool, MobileError> {
        self.delete_synced_device(endpoint_id).await
    }

    /// 删除账号主机：服务端 DELETE 成功后才移除账号关联并清理信任与寻址提示。
    pub async fn delete_synced_device(&self, endpoint_id: &str) -> Result<bool, MobileError> {
        let endpoint = EndpointIdentity::parse(endpoint_id)?;
        let _sync = self.sync_lock.lock().await;
        let ctx = self.begin_mutation()?;
        if let Err(err) = ctx
            .client
            .delete_host_device(
                &ctx.session.server_url,
                &ctx.session.token,
                endpoint.as_str(),
            )
            .await
        {
            self.expire_if_auth_failed(&ctx, &err).await;
            return Err(err);
        }
        let _op = self.session_op_lock.lock().await;
        if self.current_generation() != ctx.generation {
            return Err(MobileError::Cancelled {
                reason: "账号会话已切换或退出，已丢弃过期删除结果".to_owned(),
            });
        }
        // 删除前先基于最新内存会话与仓储归属判定该主机是否在账号范围内，供持久化计数同步扣减。
        let (mut updated_session, scope) = {
            let guard = self.state.lock().unwrap_or_else(|p| p.into_inner());
            let Some(session) = guard.session.clone() else {
                return Err(MobileError::Cancelled {
                    reason: "账号会话已失效，已丢弃过期删除结果".to_owned(),
                });
            };
            let scope = session
                .user_id
                .as_deref()
                .filter(|id| !id.trim().is_empty())
                .map(|id| AccountScope::new(session.server_url.clone(), id))
                .unwrap_or_else(|| ctx.scope.clone());
            (session, scope)
        };
        let existed_in_scope = self
            .device_repo
            .is_device_in_account_scope(&scope, &endpoint)
            .await
            .unwrap_or(false);
        let matched_trusted = updated_session
            .trusted_host_endpoints
            .iter()
            .any(|candidate| candidate.eq_ignore_ascii_case(endpoint.as_str()));
        updated_session
            .trusted_host_endpoints
            .retain(|candidate| !candidate.eq_ignore_ascii_case(endpoint.as_str()));
        if matched_trusted || existed_in_scope {
            updated_session.synced_host_count = updated_session.synced_host_count.saturating_sub(1);
        }
        let removed = self
            .persist_deleted_account_host(&scope, &endpoint, &updated_session)
            .await?;
        {
            let mut guard = self.state.lock().unwrap_or_else(|p| p.into_inner());
            guard.session = Some(updated_session);
            guard.synced_host_count = guard
                .session
                .as_ref()
                .map(|session| session.synced_host_count)
                .unwrap_or(0);
            guard.trusted_host_endpoints.remove(endpoint.as_str());
            guard.peer_hints.remove(endpoint.as_str());
            guard
                .cloud_host_endpoints
                .retain(|candidate| candidate != &endpoint);
        }
        Ok(removed)
    }

    fn begin_mutation(&self) -> Result<MutationContext, MobileError> {
        let guard = self.state.lock().unwrap_or_else(|p| p.into_inner());
        let session = guard
            .session
            .clone()
            .ok_or_else(|| MobileError::AuthFailed {
                reason: "尚未登录自建服务器账号".to_owned(),
            })?;
        let user_id = session
            .user_id
            .clone()
            .filter(|id| !id.trim().is_empty())
            .ok_or_else(|| MobileError::AuthFailed {
                reason: "当前账号缺少用户标识，请重新登录".to_owned(),
            })?;
        let scope = AccountScope::new(session.server_url.clone(), user_id);
        let generation = self.current_generation();
        drop(guard);
        let client = self.client_for_stored_account(&session);
        Ok(MutationContext {
            session,
            scope,
            client,
            generation,
        })
    }

    async fn patch_remote(
        &self,
        ctx: &MutationContext,
        endpoint: &EndpointIdentity,
        request: &PatchMobileDeviceRequest,
    ) -> Result<ServerDeviceDto, MobileError> {
        match ctx
            .client
            .patch_device(
                &ctx.session.server_url,
                &ctx.session.token,
                endpoint.as_str(),
                request,
            )
            .await
        {
            Ok(dto) => Ok(dto),
            Err(err) => {
                self.expire_if_auth_failed(ctx, &err).await;
                Err(err)
            }
        }
    }

    async fn expire_if_auth_failed(&self, ctx: &MutationContext, err: &MobileError) {
        if matches!(err, MobileError::AuthFailed { .. }) {
            self.expire_session_if_token_matches(ctx.generation, &ctx.session.token)
                .await;
        }
    }

    async fn commit_patched_host(
        &self,
        ctx: &MutationContext,
        endpoint: &EndpointIdentity,
        dto: &ServerDeviceDto,
    ) -> Result<Device, MobileError> {
        let response_endpoint = EndpointIdentity::parse(&dto.endpoint_id)?;
        if response_endpoint != *endpoint {
            return Err(MobileError::Protocol {
                reason: "服务端返回的设备标识与写回目标不一致".to_owned(),
            });
        }
        let host = host_snapshot(dto, endpoint.clone());
        let _op = self.session_op_lock.lock().await;
        if self.current_generation() != ctx.generation {
            return Err(MobileError::Cancelled {
                reason: "账号会话已切换或退出，已丢弃过期写回结果".to_owned(),
            });
        }
        let now = Utc::now();
        let device = self
            .device_repo
            .upsert_single_account_host(&ctx.scope, &host, now)
            .await?;
        let mut guard = self.state.lock().unwrap_or_else(|p| p.into_inner());
        let endpoint_key = endpoint.as_str().to_owned();
        guard.peer_hints.insert(
            endpoint_key.clone(),
            PeerAddress {
                endpoint_id: endpoint.clone(),
                direct_addrs: host.direct_addrs,
                relay_url: host.relay_url.or_else(|| ctx.session.relay_url.clone()),
            },
        );
        if !guard.legacy_server_mode {
            guard.trusted_host_endpoints.insert(endpoint_key);
        }
        if !guard
            .cloud_host_endpoints
            .iter()
            .any(|candidate| candidate == endpoint)
        {
            guard.cloud_host_endpoints.push(endpoint.clone());
        }
        Ok(device)
    }
}
