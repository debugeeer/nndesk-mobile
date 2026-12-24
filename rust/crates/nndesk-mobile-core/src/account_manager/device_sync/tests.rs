//! 账号同步提交边界、服务端真值映射与会话代次隔离的回归测试。
//!
//! @author kongweiguang

use std::{
    future::Future,
    sync::{
        Arc, Mutex,
        atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering},
    },
};

use chrono::Utc;
use nndesk_application::{
    AppError,
    ports::{
        storage::{DeviceRepository, SecretVault},
        transport::PeerAddress,
    },
};
use nndesk_domain::{
    AccountHostSnapshot, AccountScope, Device, DeviceId, DeviceOs, EndpointIdentity,
    LocalDeviceProvenance, MacAddress,
};

use super::mapping::host_snapshot as map_host_snapshot;
use crate::{
    account_manager::{
        AccountMemoryState, MOBILE_ACCOUNT_VAULT_KEY, MobileAccountManager, StoredMobileAccount,
    },
    security_adapter::DiagnosticLogBuffer,
    server_client::{MobileServerClient, ServerDeviceDto, ServerHealthDto},
};

#[derive(Default)]
struct FakeDeviceRepo {
    devices: Mutex<Vec<Device>>,
    fail_reconcile: AtomicBool,
    reconcile_calls: AtomicUsize,
}

#[async_trait::async_trait]
impl DeviceRepository for FakeDeviceRepo {
    async fn list_devices(&self) -> Result<Vec<Device>, AppError> {
        Ok(self.devices.lock().unwrap().clone())
    }

    async fn get_device(&self, id: DeviceId) -> Result<Option<Device>, AppError> {
        Ok(self
            .devices
            .lock()
            .unwrap()
            .iter()
            .find(|device| device.id == id)
            .cloned())
    }

    async fn find_by_endpoint(
        &self,
        endpoint_id: &EndpointIdentity,
    ) -> Result<Option<Device>, AppError> {
        Ok(self
            .devices
            .lock()
            .unwrap()
            .iter()
            .find(|device| device.endpoint_id == *endpoint_id)
            .cloned())
    }

    async fn save_device(&self, device: &Device) -> Result<(), AppError> {
        let mut devices = self.devices.lock().unwrap();
        if let Some(existing) = devices
            .iter_mut()
            .find(|saved| saved.id == device.id || saved.endpoint_id == device.endpoint_id)
        {
            *existing = device.clone();
        } else {
            devices.push(device.clone());
        }
        Ok(())
    }

    async fn delete_device(&self, id: DeviceId) -> Result<bool, AppError> {
        let mut devices = self.devices.lock().unwrap();
        let before = devices.len();
        devices.retain(|device| device.id != id);
        Ok(before != devices.len())
    }

    async fn reconcile_account_hosts(
        &self,
        _scope: &AccountScope,
        hosts: &[AccountHostSnapshot],
        now: chrono::DateTime<Utc>,
    ) -> Result<Vec<Device>, AppError> {
        self.reconcile_calls.fetch_add(1, Ordering::SeqCst);
        if self.fail_reconcile.load(Ordering::SeqCst) {
            return Err(AppError::Internal("injected reconcile failure".to_owned()));
        }
        let mut devices = self.devices.lock().unwrap();
        for host in hosts {
            if let Some(existing) = devices
                .iter_mut()
                .find(|device| device.endpoint_id == host.endpoint_id)
            {
                existing.name = host.name.clone();
                existing.os = host.os;
                existing.favorite = host.favorite;
                existing.wol = host.wol.clone();
                existing.status = if host.online {
                    nndesk_domain::DeviceStatus::Online
                } else {
                    nndesk_domain::DeviceStatus::Offline
                };
                existing.updated_at = now;
            } else {
                let mut device =
                    Device::new(host.name.clone(), host.endpoint_id.clone(), host.os, now)
                        .map_err(|err| AppError::Internal(err.to_string()))?;
                device.favorite = host.favorite;
                device.wol = host.wol.clone();
                devices.push(device);
            }
        }
        Ok(devices.clone())
    }

    async fn list_account_devices(&self, _scope: &AccountScope) -> Result<Vec<Device>, AppError> {
        Ok(self.devices.lock().unwrap().clone())
    }

    async fn list_local_devices(&self) -> Result<Vec<Device>, AppError> {
        Ok(self.devices.lock().unwrap().clone())
    }

    async fn clear_account_scope(&self, _scope: &AccountScope) -> Result<(), AppError> {
        Ok(())
    }

    async fn upsert_single_account_host(
        &self,
        _scope: &AccountScope,
        host: &AccountHostSnapshot,
        now: chrono::DateTime<Utc>,
    ) -> Result<Device, AppError> {
        self.reconcile_account_hosts(_scope, std::slice::from_ref(host), now)
            .await?;
        self.devices
            .lock()
            .unwrap()
            .iter()
            .find(|device| device.endpoint_id == host.endpoint_id)
            .cloned()
            .ok_or_else(|| AppError::Internal("host not found".to_owned()))
    }

    async fn remove_single_account_host(
        &self,
        _scope: &AccountScope,
        _endpoint_id: &EndpointIdentity,
    ) -> Result<bool, AppError> {
        Ok(false)
    }

    async fn set_device_provenance(
        &self,
        _id: DeviceId,
        _provenance: LocalDeviceProvenance,
    ) -> Result<(), AppError> {
        Ok(())
    }

    async fn is_device_in_account_scope(
        &self,
        _scope: &AccountScope,
        endpoint_id: &EndpointIdentity,
    ) -> Result<bool, AppError> {
        Ok(self
            .devices
            .lock()
            .unwrap()
            .iter()
            .any(|device| device.endpoint_id == *endpoint_id))
    }
}

#[derive(Default)]
struct FakeVault {
    value: Mutex<Option<Vec<u8>>>,
    store_calls: AtomicUsize,
    fail_on_store: AtomicUsize,
}

#[async_trait::async_trait]
impl SecretVault for FakeVault {
    async fn store_secret(&self, key: &str, secret: &[u8]) -> Result<(), AppError> {
        assert_eq!(key, MOBILE_ACCOUNT_VAULT_KEY);
        let call = self.store_calls.fetch_add(1, Ordering::SeqCst) + 1;
        if self.fail_on_store.load(Ordering::SeqCst) == call {
            return Err(AppError::Internal(
                "injected Vault write failure".to_owned(),
            ));
        }
        *self.value.lock().unwrap() = Some(secret.to_vec());
        Ok(())
    }

    async fn load_secret(&self, key: &str) -> Result<Option<Vec<u8>>, AppError> {
        assert_eq!(key, MOBILE_ACCOUNT_VAULT_KEY);
        Ok(self.value.lock().unwrap().clone())
    }

    async fn delete_secret(&self, key: &str) -> Result<(), AppError> {
        assert_eq!(key, MOBILE_ACCOUNT_VAULT_KEY);
        *self.value.lock().unwrap() = None;
        Ok(())
    }
}

fn block_on<F: Future>(future: F) -> F::Output {
    tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .unwrap()
        .block_on(future)
}

fn manager_with(repo: Arc<FakeDeviceRepo>, vault: Arc<FakeVault>) -> MobileAccountManager {
    MobileAccountManager {
        api: MobileServerClient::new(&[]).expect("server client"),
        vault,
        device_repo: repo,
        diagnostics: Arc::new(DiagnosticLogBuffer::new()),
        local_endpoint: EndpointIdentity::parse("1".repeat(32)).expect("local endpoint"),
        client_os: "android".to_owned(),
        sync_lock: tokio::sync::Mutex::new(()),
        session_op_lock: tokio::sync::Mutex::new(()),
        session_generation: AtomicU64::new(0),
        state: Mutex::new(AccountMemoryState::default()),
    }
}

fn account() -> StoredMobileAccount {
    StoredMobileAccount {
        server_url: "https://a.example".to_owned(),
        user_id: Some("u-a".to_owned()),
        username: "kong".to_owned(),
        token: "token-a".to_owned(),
        relay_url: Some("https://relay-a.example".to_owned()),
        relay_quic_port: Some(7842),
        relay_stun_ports: Some([3478, 3479]),
        relay_quic_cert_pem: None,
        legacy_server_mode: false,
        synced_host_count: 0,
        last_synced_unix_secs: None,
        trusted_host_endpoints: Vec::new(),
    }
}

fn device(channel: char, name: &str) -> Device {
    Device::new(
        name,
        EndpointIdentity::parse(channel.to_string().repeat(32)).expect("endpoint"),
        DeviceOs::Windows,
        Utc::now(),
    )
    .expect("device")
}

fn host_snapshot(name: &str, channel: char, favorite: bool) -> AccountHostSnapshot {
    let endpoint = EndpointIdentity::parse(channel.to_string().repeat(32)).expect("endpoint");
    AccountHostSnapshot {
        endpoint_id: endpoint,
        name: name.to_owned(),
        os: DeviceOs::Windows,
        favorite,
        wol: None,
        relay_url: None,
        direct_addrs: Vec::new(),
        online: true,
        last_seen_at: Some(Utc::now()),
    }
}

fn health(relay_url: &str, port: u16) -> ServerHealthDto {
    ServerHealthDto {
        status: "ok".to_owned(),
        version: "0.2.0".to_owned(),
        relay_url: Some(relay_url.to_owned()),
        embedded_relay_enabled: true,
        registration_mode: "open".to_owned(),
        relay_quic_port: Some(port),
        relay_stun_ports: Some([3478, 3479]),
        relay_quic_cert_pem: None,
    }
}

fn server_dto(name: &str, channel: char, favorite: bool) -> ServerDeviceDto {
    ServerDeviceDto {
        endpoint_id: channel.to_string().repeat(32),
        name: name.to_owned(),
        os: "windows".to_owned(),
        role: None,
        favorite,
        wol_mac: None,
        wol_broadcast: None,
        wol_port: None,
        relay_url: None,
        direct_addrs: Vec::new(),
        last_seen_at: Utc::now().to_rfc3339(),
        online: true,
        host_endpoint_id: None,
        client_kind: None,
    }
}

#[test]
fn vault_write_failure_never_touches_account_devices() {
    let repo = Arc::new(FakeDeviceRepo::default());
    let vault = Arc::new(FakeVault::default());
    *vault.value.lock().unwrap() = Some(b"old-vault".to_vec());
    vault.fail_on_store.store(1, Ordering::SeqCst);
    let manager = manager_with(repo.clone(), vault.clone());
    let hosts = vec![host_snapshot("first", '2', false)];

    let err = block_on(manager.persist_synced_account(
        &AccountScope::new("https://a.example", "u-a"),
        &hosts,
        &account(),
        Utc::now(),
    ))
    .expect_err("Vault failure must fail the whole sync");
    assert!(err.to_string().contains("Vault"));
    assert!(repo.devices.lock().unwrap().is_empty());
    assert_eq!(repo.reconcile_calls.load(Ordering::SeqCst), 0);
    assert_eq!(
        vault.value.lock().unwrap().as_deref(),
        Some(&b"old-vault"[..])
    );
}

#[test]
fn reconcile_failure_restores_previous_vault() {
    let repo = Arc::new(FakeDeviceRepo::default());
    repo.fail_reconcile.store(true, Ordering::SeqCst);
    let vault = Arc::new(FakeVault::default());
    *vault.value.lock().unwrap() = Some(b"old-vault".to_vec());
    let manager = manager_with(repo.clone(), vault.clone());

    let err = block_on(manager.persist_synced_account(
        &AccountScope::new("https://a.example", "u-a"),
        &[host_snapshot("first", '2', false)],
        &account(),
        Utc::now(),
    ))
    .expect_err("reconcile failure must fail the whole sync");
    assert!(err.to_string().contains("reconcile"));
    assert_eq!(
        vault.value.lock().unwrap().as_deref(),
        Some(&b"old-vault"[..])
    );
}

#[test]
fn server_favorite_false_and_missing_wol_clear_local_values() {
    let repo = Arc::new(FakeDeviceRepo::default());
    let mut previous = device('2', "old-name");
    previous.favorite = true;
    previous.wol = Some(nndesk_domain::WakeOnLanConfig::new(
        MacAddress::parse("aa:bb:cc:dd:ee:ff").unwrap(),
    ));
    repo.devices.lock().unwrap().push(previous);
    let vault = Arc::new(FakeVault::default());
    let manager = manager_with(repo.clone(), vault);

    block_on(manager.persist_synced_account(
        &AccountScope::new("https://a.example", "u-a"),
        &[host_snapshot("server-name", '2', false)],
        &account(),
        Utc::now(),
    ))
    .expect("sync should commit exact server truth");

    let devices = repo.devices.lock().unwrap();
    assert_eq!(devices.len(), 1);
    assert!(!devices[0].favorite);
    assert!(devices[0].wol.is_none());
    assert_eq!(devices[0].name, "server-name");
}

#[test]
fn custom_wol_port_round_trips_from_server_snapshot() {
    let dto = ServerDeviceDto {
        wol_mac: Some("aa:bb:cc:dd:ee:ff".to_owned()),
        wol_broadcast: Some("192.168.1.255".to_owned()),
        wol_port: Some(7),
        ..server_dto("studio", '2', false)
    };
    let endpoint = EndpointIdentity::parse(&dto.endpoint_id).unwrap();
    let snapshot = map_host_snapshot(&dto, endpoint);
    let wol = snapshot.wol.expect("wol should parse");
    assert_eq!(wol.port, 7);
    assert_eq!(wol.broadcast_addr, "192.168.1.255");

    let cleared = map_host_snapshot(
        &server_dto("studio", '2', false),
        EndpointIdentity::parse("2".repeat(32)).unwrap(),
    );
    assert!(cleared.wol.is_none());
}

#[test]
fn stale_health_generation_cannot_restore_state_after_logout() {
    let repo = Arc::new(FakeDeviceRepo::default());
    let vault = Arc::new(FakeVault::default());
    let manager = manager_with(repo, vault);
    {
        let mut guard = manager.state.lock().unwrap();
        guard.session = Some(account());
        guard.discovered_server_url = Some("https://a.example".to_owned());
        guard.discovered_relay_url = Some("https://relay-a.example".to_owned());
        guard.cloud_controllers.clear();
    }
    let stale_generation = manager.current_generation();
    assert!(block_on(
        manager.expire_session_if_token_matches(stale_generation, "token-a")
    ));
    assert!(manager.state.lock().unwrap().session.is_none());
    assert!(manager.current_generation() > stale_generation);

    block_on(manager.record_health_metadata_and_persist(
        &health("https://relay-a.example", 7842),
        Some("https://a.example"),
        Some(stale_generation),
    ));
    let guard = manager.state.lock().unwrap();
    assert!(guard.session.is_none());
    assert!(guard.discovered_server_url.is_none());
    assert!(guard.discovered_relay_url.is_none());
}

#[test]
fn cross_server_health_metadata_cannot_replace_active_session_relay() {
    let repo = Arc::new(FakeDeviceRepo::default());
    let vault = Arc::new(FakeVault::default());
    let manager = manager_with(repo, vault.clone());
    {
        let mut guard = manager.state.lock().unwrap();
        guard.session = Some(account());
        guard.discovered_server_url = Some("https://a.example".to_owned());
        guard.discovered_relay_url = Some("https://relay-a.example".to_owned());
        guard.discovered_quic_port = Some(7842);
        guard.discovered_stun_ports = Some([3478, 3479]);
    }

    block_on(manager.record_health_metadata_and_persist(
        &health("https://relay-b.example", 9999),
        Some("https://b.example"),
        None,
    ));

    let guard = manager.state.lock().unwrap();
    assert_eq!(
        guard.discovered_server_url.as_deref(),
        Some("https://a.example")
    );
    assert_eq!(
        guard.discovered_relay_url.as_deref(),
        Some("https://relay-a.example")
    );
    assert_eq!(guard.discovered_quic_port, Some(7842));
    assert_eq!(
        guard
            .session
            .as_ref()
            .and_then(|session| session.relay_url.as_deref()),
        Some("https://relay-a.example")
    );
    drop(guard);
    assert_eq!(vault.store_calls.load(Ordering::SeqCst), 0);
    assert_eq!(
        manager.advertised_custom_relay().0.as_deref(),
        Some("https://relay-a.example")
    );
    assert_eq!(
        manager.snapshot().advertised_relay_url.as_deref(),
        Some("https://relay-a.example")
    );
    assert_eq!(
        manager.staged_health_fallback("https://b.example"),
        (None, None, None, None)
    );

    let staged_b = StoredMobileAccount {
        server_url: "https://b.example".to_owned(),
        relay_url: None,
        relay_quic_port: None,
        relay_stun_ports: None,
        relay_quic_cert_pem: None,
        ..account()
    };
    let local_a = PeerAddress {
        endpoint_id: EndpointIdentity::parse("1".repeat(32)).expect("endpoint"),
        direct_addrs: Vec::new(),
        relay_url: Some("https://relay-a.example".to_owned()),
    };
    assert_eq!(manager.registration_relay_url(&staged_b, &local_a), None);
}

#[test]
fn delayed_account_a_sync_cannot_overwrite_after_logout() {
    use std::{
        io::{Read, Write},
        time::{Duration, Instant},
    };

    let listener = std::net::TcpListener::bind("127.0.0.1:0").expect("bind");
    listener.set_nonblocking(true).unwrap();
    let addr = listener.local_addr().expect("addr");
    let desktop_ep = "3".repeat(32);
    let server = std::thread::spawn(move || {
        let deadline = Instant::now() + Duration::from_secs(5);
        let mut handled = 0;
        while Instant::now() < deadline && handled < 4 {
            match listener.accept() {
                Ok((mut socket, _)) => {
                    handled += 1;
                    socket
                        .set_read_timeout(Some(Duration::from_millis(500)))
                        .unwrap();
                    let mut buffer = [0u8; 8192];
                    let read = socket.read(&mut buffer).unwrap_or(0);
                    let request = String::from_utf8_lossy(&buffer[..read]).into_owned();
                    let first = request.lines().next().unwrap_or("");
                    let body = if first.starts_with("GET /api/v1/devices") {
                        format!(
                            r#"{{"devices":[{{"endpoint_id":"{desktop_ep}","name":"A-Host","os":"windows","favorite":true,"last_seen_at":"2030-01-01T00:00:00Z","online":true}}]}}"#
                        )
                    } else {
                        "{}".to_owned()
                    };
                    if first.starts_with("POST /api/v1/devices/register") {
                        std::thread::sleep(Duration::from_millis(250));
                    }
                    let response = format!(
                        "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
                        body.len()
                    );
                    let _ = socket.write_all(response.as_bytes());
                }
                Err(err) if err.kind() == std::io::ErrorKind::WouldBlock => {
                    std::thread::sleep(Duration::from_millis(5));
                }
                Err(_) => break,
            }
        }
    });

    let repo = Arc::new(FakeDeviceRepo::default());
    let vault = Arc::new(FakeVault::default());
    let manager = Arc::new(manager_with(repo.clone(), vault));
    let mut stored = account();
    stored.server_url = format!("http://{addr}");
    {
        let mut guard = manager.state.lock().unwrap();
        guard.session = Some(stored);
    }
    let local_addr = PeerAddress {
        endpoint_id: EndpointIdentity::parse("1".repeat(32)).unwrap(),
        direct_addrs: Vec::new(),
        relay_url: None,
    };
    let runtime = tokio::runtime::Builder::new_multi_thread()
        .worker_threads(2)
        .enable_all()
        .build()
        .unwrap();
    let (sync_result, logout_result) = runtime.block_on(async {
        let sync = manager.sync_devices_internal("Phone", &local_addr);
        let logout = async {
            tokio::time::sleep(std::time::Duration::from_millis(50)).await;
            manager.logout().await
        };
        tokio::join!(sync, logout)
    });
    server.join().expect("server thread");
    logout_result.expect("logout should finish");
    assert!(matches!(
        sync_result,
        Err(crate::error::MobileError::Cancelled { .. })
    ));
    assert!(manager.state.lock().unwrap().session.is_none());
    assert!(repo.devices.lock().unwrap().is_empty());
    assert_eq!(repo.reconcile_calls.load(Ordering::SeqCst), 0);
}

#[test]
fn server_first_rename_failure_leaves_account_device_untouched() {
    let repo = Arc::new(FakeDeviceRepo::default());
    let vault = Arc::new(FakeVault::default());
    let manager = manager_with(repo.clone(), vault);
    let mut stored = account();
    stored.server_url = "http://127.0.0.1:1".to_owned();
    {
        let mut guard = manager.state.lock().unwrap();
        guard.session = Some(stored);
    }
    let existing = device('2', "old-name");
    repo.devices.lock().unwrap().push(existing.clone());

    let err = block_on(
        manager.rename_synced_device(existing.endpoint_id.as_str(), "new-name".to_owned()),
    )
    .expect_err("network failure must surface");
    assert!(matches!(err, crate::error::MobileError::Network { .. }));
    let devices = repo.devices.lock().unwrap();
    assert_eq!(devices.len(), 1);
    assert_eq!(devices[0].name, "old-name");
}

#[test]
fn server_first_rename_success_updates_account_device_from_response() {
    use std::io::{Read, Write};

    let listener = std::net::TcpListener::bind("127.0.0.1:0").expect("bind");
    let addr = listener.local_addr().expect("addr");
    let endpoint_id = "2".repeat(32);
    let response_endpoint = endpoint_id.clone();
    let server = std::thread::spawn(move || {
        let (mut socket, _) = listener.accept().expect("accept");
        let mut buffer = [0u8; 4096];
        let read = socket.read(&mut buffer).unwrap_or(0);
        let request = String::from_utf8_lossy(&buffer[..read]).into_owned();
        assert!(request.starts_with("PATCH /api/v1/devices/"));
        assert!(request.contains("\"name\":\"Renamed\""));
        let body = format!(
            r#"{{"endpoint_id":"{response_endpoint}","name":"Renamed","os":"windows","favorite":true,"last_seen_at":"2030-01-01T00:00:00Z","online":true}}"#
        );
        let response = format!(
            "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
            body.len()
        );
        let _ = socket.write_all(response.as_bytes());
    });

    let repo = Arc::new(FakeDeviceRepo::default());
    let vault = Arc::new(FakeVault::default());
    let manager = manager_with(repo.clone(), vault);
    let mut stored = account();
    stored.server_url = format!("http://{addr}");
    {
        let mut guard = manager.state.lock().unwrap();
        guard.session = Some(stored);
    }
    let existing = device('2', "old-name");
    repo.devices.lock().unwrap().push(existing.clone());

    let updated =
        block_on(manager.rename_synced_device(existing.endpoint_id.as_str(), "Renamed".to_owned()))
            .expect("successful PATCH should commit");
    server.join().expect("server thread");
    assert_eq!(updated.name, "Renamed");
    assert!(updated.favorite);
    let devices = repo.devices.lock().unwrap();
    assert_eq!(devices.len(), 1);
    assert_eq!(devices[0].name, "Renamed");
    assert!(devices[0].favorite);
}
