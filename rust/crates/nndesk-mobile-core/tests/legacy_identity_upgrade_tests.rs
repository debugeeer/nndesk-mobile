//! v0.1.23 旧 Vault 与旧设备库行的联合升级回归。
//!
//! @author kongweiguang

use std::{
    fs,
    sync::{Arc, Mutex},
};

use nndesk_application::ports::storage::{DeviceRepository, SecretVault};
use nndesk_domain::{Device, DeviceOs, EndpointIdentity, LocalDeviceProvenance};
use nndesk_infrastructure::{
    DataDirLayout, EncryptedSecretVault, HybridMasterKeyProvider, LocalSealedKeyFileProvider,
    SqliteDeviceRepository,
};
use nndesk_mobile_core::{
    MobileCoreRuntime, MobileError, MobileMasterKeyProvider, MobileRuntimeConfig,
    security_adapter::ForeignKeystoreMasterKeyAdapter,
};
use tempfile::tempdir;

#[derive(Default)]
struct MemoryKeystoreMock {
    slot: Mutex<Option<Vec<u8>>>,
}

impl MobileMasterKeyProvider for MemoryKeystoreMock {
    fn load_master_key(&self) -> Option<Vec<u8>> {
        self.slot.lock().unwrap().clone()
    }

    fn store_master_key(&self, key: Vec<u8>) {
        *self.slot.lock().unwrap() = Some(key);
    }

    fn delete_master_key(&self) {
        *self.slot.lock().unwrap() = None;
    }
}

fn pollster_block_on<F: std::future::Future>(future: F) -> F::Output {
    tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .unwrap()
        .block_on(future)
}

/// 联合使用无 user_id 的旧 Vault 和 legacy_unknown 旧库行，验证读可保留、写删必须阻断。
#[test]
fn legacy_vault_without_user_id_and_legacy_db_row_never_fall_back_to_local_mutations() {
    let dir = tempdir().expect("tempdir");
    let layout = DataDirLayout::from_root(dir.path().join("files")).expect("data layout");
    fs::create_dir_all(layout.root()).expect("create data dir");
    let keystore = Arc::new(MemoryKeystoreMock::default());
    let offline_listener = std::net::TcpListener::bind("127.0.0.1:0").expect("offline addr");
    let offline_addr = offline_listener.local_addr().expect("offline addr");
    drop(offline_listener);

    // v0.1.23 Vault 没有 user_id；旧库行使用迁移后的 legacy_unknown 来源标记，保留用户本地资料。
    let old_vault_json = format!(
        r#"{{"server_url":"http://{offline_addr}","username":"legacy","token":"legacy-token","relay_url":null}}"#
    );
    let primary = Arc::new(ForeignKeystoreMasterKeyAdapter::new(keystore.clone()));
    let fallback = Arc::new(LocalSealedKeyFileProvider::new(
        layout.local_vault_key_path(),
    ));
    let vault = EncryptedSecretVault::new(
        layout.vault_path(),
        Arc::new(HybridMasterKeyProvider::new(primary, fallback)),
    );
    pollster_block_on(vault.store_secret(
        "nndesk/mobile/account/session/v1",
        old_vault_json.as_bytes(),
    ))
    .expect("write legacy vault");
    let legacy = Device::new(
        "Legacy Local PC",
        EndpointIdentity::parse("ab".repeat(32)).expect("legacy endpoint"),
        DeviceOs::Windows,
        chrono::Utc::now(),
    )
    .expect("legacy device");
    let legacy_id = legacy.id;
    {
        let repo = SqliteDeviceRepository::open(layout.devices_db_path()).expect("open legacy db");
        pollster_block_on(repo.save_device(&legacy)).expect("save legacy db row");
        pollster_block_on(
            repo.set_device_provenance(legacy_id, LocalDeviceProvenance::LegacyUnknown),
        )
        .expect("mark migrated legacy row");
    }

    let rt = MobileCoreRuntime::create(
        MobileRuntimeConfig {
            files_dir: layout.root().to_string_lossy().into_owned(),
            cache_dir: dir.path().join("cache").to_string_lossy().into_owned(),
            device_name: "Legacy iPhone".to_string(),
            client_os: Some("ios".to_string()),
        },
        keystore,
    )
    .expect("upgrade legacy runtime");
    let snapshot = rt.account_snapshot();
    assert!(snapshot.signed_in);
    assert!(snapshot.sync_summary.contains("正在联网确认账号身份"));
    let devices = rt
        .list_devices()
        .expect("pending identity may read local-only rows");
    assert_eq!(devices.len(), 1);
    assert_eq!(devices[0].name, "Legacy Local PC");
    assert!(!devices[0].account_owned);

    let rename_error = pollster_block_on(
        Arc::clone(&rt).rename_device(legacy_id.to_string(), "Must Not Persist".to_string()),
    )
    .expect_err("pending identity must reject rename");
    assert!(matches!(rename_error, MobileError::Conflict { .. }));
    let delete_error = pollster_block_on(Arc::clone(&rt).delete_device(legacy_id.to_string()))
        .expect_err("pending identity must reject delete");
    assert!(matches!(delete_error, MobileError::Conflict { .. }));
    drop(rt);

    let repo = SqliteDeviceRepository::open(layout.devices_db_path()).expect("verify legacy db");
    let preserved = pollster_block_on(repo.get_device(legacy_id))
        .expect("read preserved legacy row")
        .expect("legacy row must remain");
    assert_eq!(preserved.name, "Legacy Local PC");
}
