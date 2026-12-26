//! `MobileCoreRuntime` 组合根初始化装配与设置快照映射辅助（与 UniFFI 方法导出表分离以保持结构精炼）。
//!
//! @author kongweiguang

use std::{
    collections::BTreeMap,
    fs,
    path::PathBuf,
    sync::{Arc, Mutex},
};

use nndesk_application::{
    directory::DeviceDirectoryService,
    ports::storage::{SettingsStore, ThemePreference},
    ports::transport::RelayPolicy,
};
use nndesk_infrastructure::{
    DataDirLayout, EncryptedSecretVault, HybridMasterKeyProvider, LocalSealedKeyFileProvider,
    NodeIdentityStore, SqliteDeviceRepository, TomlSettingsStore, UdpWakeOnLanPort,
};

use crate::{
    account_manager::{MobileAccountManager, RuntimeLocalDeviceNameStore},
    assist_parser::RecentPeersStore,
    error::MobileError,
    runtime::{
        MobileCoreRuntime,
        helpers::resolve_effective_relay_policy_and_hint,
        lightweight_pool::{LightweightTransportPool, MobileTransportHub},
    },
    security_adapter::{DiagnosticLogBuffer, ForeignKeystoreMasterKeyAdapter, MobileExtraPrefs},
    server_client::ensure_rustls_ring_provider,
    types::{
        MobileMasterKeyProvider, MobileRelayMode, MobileRuntimeConfig, MobileSettings,
        MobileThemeMode, default_mobile_device_name, resolve_mobile_client_os,
    },
};

impl MobileCoreRuntime {
    /// 组装移动端核心运行时全部基础设施端口、纯主控 QUIC 传输端点与后台账号恢复任务。
    pub(crate) fn bootstrap_instance(
        config: MobileRuntimeConfig,
        key_provider: Arc<dyn MobileMasterKeyProvider>,
    ) -> Result<Arc<Self>, MobileError> {
        ensure_rustls_ring_provider();
        let layout = DataDirLayout::from_root(config.files_dir.trim())?;
        fs::create_dir_all(layout.root())
            .map_err(|err| MobileError::storage(format!("创建应用数据目录失败：{err}")))?;
        let cache_dir = PathBuf::from(config.cache_dir.trim());
        if !cache_dir.as_os_str().is_empty() {
            let _ = fs::create_dir_all(&cache_dir);
        }

        let tokio_rt = Arc::new(
            tokio::runtime::Builder::new_multi_thread()
                .worker_threads(4)
                .enable_all()
                .thread_name("nndesk-mobile")
                .build()
                .map_err(|err| MobileError::internal(format!("创建 Tokio 运行时失败：{err}")))?,
        );

        let keystore_primary = Arc::new(ForeignKeystoreMasterKeyAdapter::new(key_provider));
        let file_fallback = Arc::new(LocalSealedKeyFileProvider::new(
            layout.local_vault_key_path(),
        ));
        let hybrid_provider = Arc::new(HybridMasterKeyProvider::new(
            keystore_primary,
            file_fallback,
        ));
        let vault = Arc::new(EncryptedSecretVault::new(
            layout.vault_path(),
            hybrid_provider,
        ));
        let identity_store = NodeIdentityStore::new(vault.clone());
        let settings_store = Arc::new(TomlSettingsStore::from_layout(&layout));
        let device_repo = Arc::new(SqliteDeviceRepository::open(layout.devices_db_path())?);
        let wol_port = Arc::new(UdpWakeOnLanPort::new());
        let directory = Arc::new(DeviceDirectoryService::new(
            device_repo.clone(),
            None,
            Some(wol_port),
        ));
        let recent_peers = Arc::new(RecentPeersStore::open(layout.root()));
        let diagnostics = Arc::new(DiagnosticLogBuffer::new());
        let extra_prefs = MobileExtraPrefs::load(layout.root());

        let client_os = resolve_mobile_client_os(config.client_os.as_deref()).to_owned();
        let (app_settings, cached_settings, transport_hub, account) = tokio_rt.block_on(async {
            let seed = identity_store.load_or_create_seed().await?;
            let mut settings = settings_store.load().await.unwrap_or_default();
            if settings.revision == 0 {
                let trimmed = config.device_name.trim();
                settings.device_name = if trimmed.is_empty() {
                    default_mobile_device_name(&client_os).to_owned()
                } else {
                    trimmed.chars().take(64).collect()
                };
            }
            settings.access_policy.allow_incoming = false;
            settings.access_policy.allow_unattended = false;

            let (cached_relay_url, cached_relay_hint) =
                MobileAccountManager::load_cached_relay_from_vault(&vault).await;
            let (initial_policy, initial_hint) = resolve_effective_relay_policy_and_hint(
                settings.relay_policy.clone(),
                cached_relay_url,
                cached_relay_hint,
            );
            let hub = MobileTransportHub::bind_initial(*seed, initial_policy, initial_hint).await?;
            let cached_settings = Arc::new(Mutex::new(settings.clone()));
            let local_name_store = Arc::new(RuntimeLocalDeviceNameStore::new(
                settings_store.clone(),
                Arc::clone(&cached_settings),
            ));
            let acct = Arc::new(
                MobileAccountManager::new(
                    vault.clone(),
                    device_repo.clone(),
                    diagnostics.clone(),
                    hub.local_peer_address().endpoint_id,
                    client_os.clone(),
                )?
                .with_local_device_name_store(local_name_store),
            );
            // 同步预热加密 Vault 中上次已验证的账号态与同账号免密白名单（纯本地 I/O），
            // 消除冷启动首屏竞态与启动瞬间弱网/局域网场景下的免密误判。
            let _ = acct.hydrate_cached_session_from_vault().await;
            Ok::<_, MobileError>((settings, cached_settings, hub, acct))
        })?;

        diagnostics.record(
            "runtime",
            format!(
                "移动端内核已启动，节点短标识={}",
                transport_hub.local_peer_address().endpoint_id.short_label()
            ),
        );

        let runtime = Arc::new(Self {
            tokio_rt: Arc::clone(&tokio_rt),
            layout,
            cache_dir,
            client_os,
            settings_store,
            cached_settings,
            extra_prefs: Mutex::new(extra_prefs),
            device_repo,
            directory,
            recent_peers,
            diagnostics,
            transport_hub: Arc::clone(&transport_hub),
            account: Arc::clone(&account),
            lightweight_pool: Arc::new(LightweightTransportPool::new()),
            active_sessions: Mutex::new(BTreeMap::new()),
            network_change_epoch: std::sync::atomic::AtomicU64::new(0),
            network_rebound_epoch: std::sync::atomic::AtomicU64::new(0),
            network_change_in_flight: std::sync::atomic::AtomicBool::new(false),
            network_ready_notify: Arc::new(tokio::sync::Notify::new()),
        });

        let bg_rt = Arc::clone(&runtime);
        let dev_name = app_settings.device_name;
        tokio_rt.spawn(async move {
            // 恢复旧会话也纳入同一生命周期串行边界，避免启动任务与用户登录/登出交叉注册。
            let _lifecycle = bg_rt.account.lifecycle_lock.lock().await;
            if bg_rt.account.restore_and_verify_saved_session().await {
                bg_rt.reapply_custom_relay_if_needed().await;
                let local_addr = bg_rt.transport_hub.local_peer_address();
                if bg_rt
                    .account
                    .sync_devices_internal(&dev_name, &local_addr)
                    .await
                    .is_ok()
                {
                    bg_rt
                        .diagnostics
                        .record("account", "已恢复自建服务器登录态并完成设备同步");
                }
            }
        });

        Ok(runtime)
    }

    /// 从内存缓存组装跨语言偏好设置快照。
    pub(crate) fn load_settings_snapshot(&self) -> MobileSettings {
        let app = self
            .cached_settings
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .clone();
        let extra = self
            .extra_prefs
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .clone();
        let (relay_mode, urls) = match &app.relay_policy {
            RelayPolicy::DefaultN0 => (
                MobileRelayMode::DefaultPublic,
                extra.custom_relay_urls.clone(),
            ),
            RelayPolicy::Disabled => (MobileRelayMode::DirectOnly, extra.custom_relay_urls.clone()),
            RelayPolicy::Custom(u) => (MobileRelayMode::CustomServer, u.clone()),
        };
        MobileSettings {
            device_name: app.device_name,
            theme_mode: match app.theme {
                ThemePreference::Light => MobileThemeMode::Light,
                ThemePreference::Dark => MobileThemeMode::Dark,
                ThemePreference::System => MobileThemeMode::System,
            },
            default_interaction_mode: extra.interaction_mode(),
            default_quality_preset: extra.quality_preset(),
            default_target_fps: i32::from(app.default_profile.target_fps),
            default_landscape: extra.default_landscape,
            audio_enabled: app.default_profile.audio_enabled,
            clipboard_sync_enabled: app.default_profile.clipboard_sync,
            auto_read_clipboard_assist: extra.auto_read_clipboard_assist,
            relay_mode,
            custom_relay_urls: urls,
        }
    }
}
