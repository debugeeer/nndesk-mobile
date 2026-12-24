//! 本机移动设备名称的服务端优先写回与本地持久化协调：
//! - 已登录时先 `PATCH /api/v1/devices/{local_endpoint}`，仅成功后落盘本地 `settings.device_name`；
//! - 注册/同步返回服务端权威名称时只单向拉回本地设置，不反向触发注册或同步形成回写环。
//!
//! @author kongweiguang

use std::sync::{Arc, Mutex};

use nndesk_application::{
    AppError, is_placeholder_device_name,
    ports::storage::{AppSettings, SettingsStore},
};
use nndesk_infrastructure::TomlSettingsStore;

use super::MobileAccountManager;
use crate::{error::MobileError, server_client::PatchMobileDeviceRequest};

/// 本地设备名称持久化端口：隔离账号层与 `MobileCoreRuntime` 的 TOML 设置缓存，便于测试注入。
#[async_trait::async_trait]
pub(crate) trait LocalDeviceNameStore: Send + Sync {
    /// 将已经过规范化校验的本机名称原子写入设置并刷新运行时缓存，不触发任何服务端回写。
    async fn persist_local_device_name(&self, name: &str) -> Result<(), MobileError>;
}

/// 运行时设置存储适配器：通过乐观 `revision` CAS 仅更新 `settings.device_name` 并同步内存缓存。
pub(crate) struct RuntimeLocalDeviceNameStore {
    settings_store: Arc<TomlSettingsStore>,
    cached_settings: Arc<Mutex<AppSettings>>,
}

impl RuntimeLocalDeviceNameStore {
    /// 绑定共享的 TOML 设置存储与运行时设置缓存。
    pub(crate) fn new(
        settings_store: Arc<TomlSettingsStore>,
        cached_settings: Arc<Mutex<AppSettings>>,
    ) -> Self {
        Self {
            settings_store,
            cached_settings,
        }
    }
}

#[async_trait::async_trait]
impl LocalDeviceNameStore for RuntimeLocalDeviceNameStore {
    /// 仅修改设备名并原子保存；遇到其他设置并发保存导致的版本冲突时重读重试，避免覆盖他人偏好。
    async fn persist_local_device_name(&self, name: &str) -> Result<(), MobileError> {
        let clean = normalize_required_local_device_name(name)?;
        for attempt in 0..3 {
            let mut current = match self.settings_store.load().await {
                Ok(settings) => settings,
                Err(_) => self
                    .cached_settings
                    .lock()
                    .unwrap_or_else(|p| p.into_inner())
                    .clone(),
            };
            if current.device_name == clean {
                *self
                    .cached_settings
                    .lock()
                    .unwrap_or_else(|p| p.into_inner()) = current;
                return Ok(());
            }
            let expected_revision = current.revision;
            current.device_name = clean.clone();
            match self
                .settings_store
                .save_if_revision_matches(&current, expected_revision)
                .await
            {
                Ok(saved) => {
                    *self
                        .cached_settings
                        .lock()
                        .unwrap_or_else(|p| p.into_inner()) = saved;
                    return Ok(());
                }
                Err(AppError::Conflict(_)) if attempt < 2 => continue,
                Err(err) => return Err(err.into()),
            }
        }
        Err(MobileError::Conflict {
            reason: "本机设备名称保存时设置版本持续冲突，请稍后重试".to_owned(),
        })
    }
}

/// 校验显式重命名的本机设备名：去除首尾空白、拒绝空串并截断至 64 字符上限。
pub(crate) fn normalize_required_local_device_name(raw: &str) -> Result<String, MobileError> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Err(MobileError::invalid_arg("本机设备名称不能为空"));
    }
    Ok(trimmed.chars().take(64).collect())
}

/// 服务端权威名称仅在非空且非占位名（UUID/短码/默认占位）时允许回拉，防止占位值污染本地设置。
pub(super) fn authoritative_pulled_device_name(raw: &str) -> Option<String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() || is_placeholder_device_name(trimmed) {
        return None;
    }
    Some(trimmed.chars().take(64).collect())
}

impl MobileAccountManager {
    /// 统一持久化本机设备名；未注入设置存储（如轻量单元测试）时保持无副作用成功。
    pub(crate) async fn persist_local_device_name(&self, name: &str) -> Result<(), MobileError> {
        let Some(store) = self.local_name_store.as_ref() else {
            return Ok(());
        };
        store.persist_local_device_name(name).await
    }

    /// 将服务端在注册/设备列表中返回的权威本机名称单向写回本地设置，失败只记诊断不破坏账号同步。
    pub(crate) async fn persist_pulled_local_device_name(&self, name: &str) {
        if let Err(err) = self.persist_local_device_name(name).await {
            self.diagnostics
                .record("account", format!("回写服务端权威本机设备名失败：{err}"));
        }
    }

    /// 重命名本机移动设备：已登录时严格服务端优先，成功且会话代次未变后才更新本地设置。
    ///
    /// 设计原因与约束：
    /// - 在 `sync_lock` 内捕获会话与代次，PATCH 期间若发生登出或新登录则丢弃过期结果，绝不写入本地设置；
    /// - 401 立即触发会话失效清理，其他错误（含旧版服务端不支持主控 PATCH 的 404）原样返回且保留旧本地名称；
    /// - 未登录时仅持久化本地名称，不伪造服务端状态。
    pub async fn rename_local_device(&self, new_name: String) -> Result<String, MobileError> {
        let clean_name = normalize_required_local_device_name(&new_name)?;
        let _sync = self.sync_lock.lock().await;
        let generation = self.current_generation();
        let session = {
            let guard = self.state.lock().unwrap_or_else(|p| p.into_inner());
            guard.session.clone()
        };
        if let Some(session) = session {
            let client = self.client_for_stored_account(&session);
            let request = PatchMobileDeviceRequest {
                name: Some(clean_name.clone()),
                ..PatchMobileDeviceRequest::default()
            };
            let dto = match client
                .patch_device(
                    &session.server_url,
                    &session.token,
                    self.local_endpoint.as_str(),
                    &request,
                )
                .await
            {
                Ok(dto) => dto,
                Err(err) => {
                    if matches!(err, MobileError::AuthFailed { .. }) {
                        self.expire_session_if_token_matches(generation, &session.token)
                            .await;
                    }
                    return Err(err);
                }
            };
            let _op = self.session_op_lock.lock().await;
            if self.current_generation() != generation {
                return Err(MobileError::Cancelled {
                    reason: "账号会话已切换或退出，已丢弃过期本机重命名结果".to_owned(),
                });
            }
            let canonical = {
                let server_name = dto.name.trim();
                if server_name.is_empty() {
                    clean_name
                } else {
                    server_name.chars().take(64).collect()
                }
            };
            self.persist_local_device_name(&canonical).await?;
            return Ok(canonical);
        }
        let _op = self.session_op_lock.lock().await;
        if self.current_generation() != generation {
            return Err(MobileError::Cancelled {
                reason: "账号会话已切换，已丢弃过期本机重命名结果".to_owned(),
            });
        }
        self.persist_local_device_name(&clean_name).await?;
        Ok(clean_name)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn normalize_required_name_trims_rejects_blank_and_truncates_to_64_chars() {
        assert_eq!(
            normalize_required_local_device_name("  My Phone  ").unwrap(),
            "My Phone"
        );
        assert!(matches!(
            normalize_required_local_device_name("   "),
            Err(MobileError::InvalidArgument { .. })
        ));
        let long = "机".repeat(80);
        let normalized = normalize_required_local_device_name(&long).unwrap();
        assert_eq!(normalized.chars().count(), 64);
    }

    #[test]
    fn authoritative_pullback_skips_blank_placeholder_and_truncates() {
        assert_eq!(
            authoritative_pulled_device_name("  Studio Phone "),
            Some("Studio Phone".to_owned())
        );
        assert_eq!(authoritative_pulled_device_name("   "), None);
        assert_eq!(authoritative_pulled_device_name("NNDesk-Host"), None);
        assert_eq!(authoritative_pulled_device_name("未命名设备"), None);
        assert!(!authoritative_pulled_device_name(&"a".repeat(32)).is_some());
        assert_eq!(
            authoritative_pulled_device_name(&"名".repeat(80))
                .unwrap()
                .chars()
                .count(),
            64
        );
    }
}
