//! Wave B 运行时回归：预登录代次隔离、本机名称服务端优先与权威回拉、删除主机持久化及 401 会话失效。
//!
//! @author kongweiguang

use std::{
    sync::{Arc, Mutex},
    time::Duration,
};

use nndesk_mobile_core::{
    MobileCoreRuntime, MobileError, MobileMasterKeyProvider, MobileRuntimeConfig,
};
use tempfile::tempdir;
use tokio::{
    io::{AsyncReadExt, AsyncWriteExt},
    net::TcpListener,
    sync::oneshot,
};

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

fn runtime_config(dir: &tempfile::TempDir, device_name: &str) -> MobileRuntimeConfig {
    MobileRuntimeConfig {
        files_dir: dir.path().join("files").to_string_lossy().into_owned(),
        cache_dir: dir.path().join("cache").to_string_lossy().into_owned(),
        device_name: device_name.to_string(),
        client_os: Some("android".to_string()),
    }
}

fn block_on<F: std::future::Future>(future: F) -> F::Output {
    tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .unwrap()
        .block_on(future)
}

fn auth_json(token: &str, user_id: &str, username: &str) -> String {
    format!(
        r#"{{"token":"{token}","expires_at":"2030-01-01T00:00:00Z","user":{{"id":"{user_id}","username":"{username}"}}}}"#
    )
}

fn health_json() -> String {
    r#"{"status":"ok","version":"0.2.0","relay_url":null,"relay_quic_port":null,"relay_quic_cert_pem":null,"embedded_relay_enabled":false,"registration_mode":"open"}"#.to_string()
}

fn device_json(endpoint: &str, name: &str, os: &str, role: &str, favorite: bool) -> String {
    format!(
        r#"{{"endpoint_id":"{endpoint}","name":"{name}","os":"{os}","role":"{role}","favorite":{favorite},"wol_mac":null,"wol_broadcast":null,"wol_port":null,"relay_url":null,"direct_addrs":[],"last_seen_at":"2030-01-01T00:00:00Z","online":true}}"#
    )
}

fn host_json(endpoint: &str, name: &str, favorite: bool) -> String {
    device_json(endpoint, name, "windows", "host", favorite)
}

struct TestServer {
    base_url: String,
    requests: Arc<Mutex<Vec<String>>>,
    stop: Option<oneshot::Sender<()>>,
    handle: Option<tokio::task::JoinHandle<()>>,
}

impl TestServer {
    async fn stop(mut self) {
        if let Some(stop) = self.stop.take() {
            let _ = stop.send(());
        }
        if let Some(handle) = self.handle.take() {
            let _ = handle.await;
        }
    }
}

async fn start_server<F, Fut>(handler: F) -> TestServer
where
    F: Fn(String) -> Fut + Send + Sync + 'static,
    Fut: std::future::Future<Output = (u16, String)> + Send + 'static,
{
    let listener = TcpListener::bind("127.0.0.1:0").await.expect("bind");
    let addr = listener.local_addr().expect("addr");
    let requests = Arc::new(Mutex::new(Vec::new()));
    let requests_task = Arc::clone(&requests);
    let handler = Arc::new(handler);
    let (stop_tx, mut stop_rx) = oneshot::channel::<()>();
    let handle = tokio::spawn(async move {
        loop {
            tokio::select! {
                _ = &mut stop_rx => break,
                accepted = listener.accept() => {
                    let Ok((mut socket, _)) = accepted else { break; };
                    let requests = Arc::clone(&requests_task);
                    let handler = Arc::clone(&handler);
                    tokio::spawn(async move {
                        let mut buf = Vec::new();
                        let mut chunk = [0u8; 4096];
                        loop {
                            let n = match tokio::time::timeout(
                                Duration::from_secs(2),
                                socket.read(&mut chunk),
                            )
                            .await
                            {
                                Ok(Ok(0)) | Ok(Err(_)) | Err(_) => break,
                                Ok(Ok(n)) => n,
                            };
                            buf.extend_from_slice(&chunk[..n]);
                            let text = String::from_utf8_lossy(&buf);
                            if let Some(header_end) = text.find("\r\n\r\n") {
                                let content_length = text[..header_end]
                                    .lines()
                                    .find_map(|line| {
                                        let (name, value) = line.split_once(':')?;
                                        name.trim()
                                            .eq_ignore_ascii_case("content-length")
                                            .then(|| value.trim().parse::<usize>().ok())
                                            .flatten()
                                    })
                                    .unwrap_or(0);
                                if buf.len() >= header_end + 4 + content_length {
                                    break;
                                }
                            }
                        }
                        let request = String::from_utf8_lossy(&buf).into_owned();
                        requests.lock().unwrap().push(request.clone());
                        let (status, body) = handler(request).await;
                        let reason = match status {
                            200 => "OK",
                            400 => "Bad Request",
                            401 => "Unauthorized",
                            403 => "Forbidden",
                            404 => "Not Found",
                            422 => "Unprocessable Entity",
                            500 => "Internal Server Error",
                            _ => "OK",
                        };
                        let response = format!(
                            "HTTP/1.1 {status} {reason}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
                            body.len()
                        );
                        let _ = socket.write_all(response.as_bytes()).await;
                    });
                }
            }
        }
    });
    TestServer {
        base_url: format!("http://{addr}"),
        requests,
        stop: Some(stop_tx),
        handle: Some(handle),
    }
}

#[test]
fn pre_auth_logout_during_slow_login_discards_stale_result_without_writing_vault() {
    let dir = tempdir().expect("tempdir");
    let cfg = runtime_config(&dir, "Old Local");
    let keystore: Arc<dyn MobileMasterKeyProvider> = Arc::new(MemoryKeystoreMock::default());
    let core = MobileCoreRuntime::create(cfg.clone(), Arc::clone(&keystore)).expect("create");
    let test_rt = tokio::runtime::Builder::new_multi_thread()
        .worker_threads(4)
        .enable_all()
        .build()
        .unwrap();
    test_rt.block_on(async {
        let server = start_server(|req| async move {
            if req.starts_with("POST /api/v1/auth/login") {
                tokio::time::sleep(Duration::from_millis(400)).await;
                (200, auth_json("tok_slow", "u_slow", "slow"))
            } else if req.starts_with("GET /api/v1/health") {
                (200, health_json())
            } else if req.starts_with("GET /api/v1/auth/me") {
                (200, r#"{"id":"u_slow","username":"slow"}"#.to_string())
            } else {
                (200, "{}".to_string())
            }
        })
        .await;
        let login_core = Arc::clone(&core);
        let base_url = server.base_url.clone();
        let login_task = tokio::spawn(async move {
            login_core
                .login_account(base_url, "slow".to_string(), "pw".to_string())
                .await
        });
        tokio::time::sleep(Duration::from_millis(80)).await;
        Arc::clone(&core)
            .logout_account()
            .await
            .expect("logout should succeed");
        let login_result = login_task.await.expect("login task join");
        assert!(
            matches!(login_result, Err(MobileError::Cancelled { .. })),
            "stale slow login must be cancelled, got {login_result:?}"
        );
        assert!(!core.account_snapshot().signed_in);
        server.stop().await;
    });
    drop(core);
    let reopened = MobileCoreRuntime::create(cfg, keystore).expect("reopen");
    std::thread::sleep(Duration::from_millis(100));
    assert!(!reopened.account_snapshot().signed_in);
}

#[test]
fn pre_auth_newer_login_wins_and_stale_slow_login_cannot_overwrite_vault() {
    let dir = tempdir().expect("tempdir");
    let cfg = runtime_config(&dir, "Old Local");
    let keystore: Arc<dyn MobileMasterKeyProvider> = Arc::new(MemoryKeystoreMock::default());
    let core = MobileCoreRuntime::create(cfg.clone(), Arc::clone(&keystore)).expect("create");
    let test_rt = tokio::runtime::Builder::new_multi_thread()
        .worker_threads(4)
        .enable_all()
        .build()
        .unwrap();
    test_rt.block_on(async {
        let server = start_server(|req| async move {
            if req.starts_with("POST /api/v1/auth/login") {
                if req.contains(r#""username":"slow""#) {
                    tokio::time::sleep(Duration::from_millis(400)).await;
                    (200, auth_json("tok_slow", "u_slow", "slow"))
                } else {
                    (200, auth_json("tok_fast", "u_fast", "fast"))
                }
            } else if req.starts_with("GET /api/v1/health") {
                (200, health_json())
            } else if req.starts_with("POST /api/v1/devices/register") {
                (200, "{}".to_string())
            } else if req.starts_with("GET /api/v1/devices") {
                (
                    200,
                    r#"{"devices":[],"controller_endpoint_ids":[]}"#.to_string(),
                )
            } else if req.starts_with("GET /api/v1/auth/me") {
                if req.contains("tok_fast") {
                    (200, r#"{"id":"u_fast","username":"fast"}"#.to_string())
                } else {
                    (200, r#"{"id":"u_slow","username":"slow"}"#.to_string())
                }
            } else {
                (200, "{}".to_string())
            }
        })
        .await;
        let slow_core = Arc::clone(&core);
        let slow_base = server.base_url.clone();
        let slow_task = tokio::spawn(async move {
            slow_core
                .login_account(slow_base, "slow".to_string(), "pw".to_string())
                .await
        });
        tokio::time::sleep(Duration::from_millis(80)).await;
        let fast = Arc::clone(&core)
            .login_account(
                server.base_url.clone(),
                "fast".to_string(),
                "pw".to_string(),
            )
            .await
            .expect("newer login should succeed");
        assert!(fast.signed_in);
        assert_eq!(fast.username.as_deref(), Some("fast"));
        let slow_result = slow_task.await.expect("slow task join");
        assert!(
            matches!(slow_result, Err(MobileError::Cancelled { .. })),
            "stale slow login must be cancelled, got {slow_result:?}"
        );
        let snapshot = core.account_snapshot();
        assert_eq!(snapshot.username.as_deref(), Some("fast"));
        server.stop().await;
    });
    drop(core);
    let reopened = MobileCoreRuntime::create(cfg, keystore).expect("reopen");
    let snapshot = reopened.account_snapshot();
    assert!(snapshot.signed_in);
    assert_eq!(snapshot.username.as_deref(), Some("fast"));
}

#[test]
fn signed_out_rename_local_device_persists_across_runtime_restart() {
    let dir = tempdir().expect("tempdir");
    let cfg = runtime_config(&dir, "Initial Local");
    let keystore: Arc<dyn MobileMasterKeyProvider> = Arc::new(MemoryKeystoreMock::default());
    let core = MobileCoreRuntime::create(cfg.clone(), Arc::clone(&keystore)).expect("create");
    let renamed = block_on(Arc::clone(&core).rename_local_device("  Pocket Phone  ".to_string()))
        .expect("signed-out rename");
    assert_eq!(renamed, "Pocket Phone");
    assert_eq!(core.load_settings().device_name, "Pocket Phone");
    drop(core);
    let reopened = MobileCoreRuntime::create(cfg, keystore).expect("reopen");
    assert_eq!(reopened.load_settings().device_name, "Pocket Phone");
}

#[test]
fn signed_in_rename_local_device_is_server_first_and_pullback_does_not_loop() {
    let dir = tempdir().expect("tempdir");
    let cfg = runtime_config(&dir, "Old Local");
    let keystore: Arc<dyn MobileMasterKeyProvider> = Arc::new(MemoryKeystoreMock::default());
    let core = MobileCoreRuntime::create(cfg, Arc::clone(&keystore)).expect("create");
    let local_ep = core.local_endpoint_id();
    let test_rt = tokio::runtime::Builder::new_multi_thread()
        .worker_threads(4)
        .enable_all()
        .build()
        .unwrap();
    test_rt.block_on(async {
        let local_ep_server = local_ep.clone();
        let server = start_server(move |req| {
            let local_ep = local_ep_server.clone();
            async move {
                let first = req.lines().next().unwrap_or("");
                if first.starts_with("POST /api/v1/auth/login") {
                    (200, auth_json("tok_a", "u_a", "kong"))
                } else if first.starts_with("GET /api/v1/health") {
                    (200, health_json())
                } else if first.starts_with("POST /api/v1/devices/register") {
                    (
                        200,
                        device_json(
                            &local_ep,
                            "Authoritative From Register",
                            "android",
                            "controller",
                            false,
                        ),
                    )
                } else if first.starts_with("GET /api/v1/devices") {
                    (
                        200,
                        r#"{"devices":[],"controller_endpoint_ids":[]}"#.to_string(),
                    )
                } else if first.starts_with("PATCH /api/v1/devices/") {
                    assert!(req.contains(r#""name":"Requested""#));
                    (
                        200,
                        device_json(
                            &local_ep,
                            "Server Canonical",
                            "android",
                            "controller",
                            false,
                        ),
                    )
                } else if first.starts_with("GET /api/v1/auth/me") {
                    (200, r#"{"id":"u_a","username":"kong"}"#.to_string())
                } else {
                    (200, "{}".to_string())
                }
            }
        })
        .await;
        let snapshot = Arc::clone(&core)
            .login_account(
                server.base_url.clone(),
                "kong".to_string(),
                "pw".to_string(),
            )
            .await
            .expect("login");
        assert!(snapshot.signed_in);
        assert_eq!(
            core.load_settings().device_name,
            "Authoritative From Register"
        );
        let canonical = Arc::clone(&core)
            .rename_local_device("  Requested  ".to_string())
            .await
            .expect("signed-in rename");
        assert_eq!(canonical, "Server Canonical");
        assert_eq!(core.load_settings().device_name, "Server Canonical");
        let requests = server.requests.lock().unwrap().clone();
        let register_count = requests
            .iter()
            .filter(|req| req.starts_with("POST /api/v1/devices/register"))
            .count();
        assert_eq!(
            register_count, 1,
            "pullback must not trigger a writeback sync loop"
        );
        let patch = requests
            .iter()
            .find(|req| req.starts_with("PATCH /api/v1/devices/"))
            .expect("PATCH request");
        assert!(patch.starts_with(&format!("PATCH /api/v1/devices/{local_ep}")));
        assert!(patch.contains(r#""name":"Requested""#));
        server.stop().await;
    });
}

#[test]
fn signed_in_rename_failure_keeps_local_name_and_401_expires_session() {
    let dir = tempdir().expect("tempdir");
    let cfg = runtime_config(&dir, "Keep Me");
    let keystore: Arc<dyn MobileMasterKeyProvider> = Arc::new(MemoryKeystoreMock::default());
    let core = MobileCoreRuntime::create(cfg.clone(), Arc::clone(&keystore)).expect("create");
    let local_ep = core.local_endpoint_id();
    let test_rt = tokio::runtime::Builder::new_multi_thread()
        .worker_threads(4)
        .enable_all()
        .build()
        .unwrap();
    test_rt.block_on(async {
        let local_ep_server = local_ep.clone();
        let server = start_server(move |req| {
            let local_ep = local_ep_server.clone();
            async move {
                let first = req.lines().next().unwrap_or("");
                if first.starts_with("POST /api/v1/auth/login") {
                    (200, auth_json("tok_a", "u_a", "kong"))
                } else if first.starts_with("GET /api/v1/health") {
                    (200, health_json())
                } else if first.starts_with("POST /api/v1/devices/register") {
                    (
                        200,
                        device_json(&local_ep, "Keep Me", "android", "controller", false),
                    )
                } else if first.starts_with("GET /api/v1/devices") {
                    (
                        200,
                        r#"{"devices":[],"controller_endpoint_ids":[]}"#.to_string(),
                    )
                } else if first.starts_with("PATCH /api/v1/devices/") {
                    if req.contains("Trigger401") {
                        (
                            401,
                            r#"{"error":{"code":"unauthorized","message":"expired"}}"#.to_string(),
                        )
                    } else {
                        (
                            500,
                            r#"{"error":{"code":"internal","message":"boom"}}"#.to_string(),
                        )
                    }
                } else if first.starts_with("GET /api/v1/auth/me") {
                    (200, r#"{"id":"u_a","username":"kong"}"#.to_string())
                } else {
                    (200, "{}".to_string())
                }
            }
        })
        .await;
        Arc::clone(&core)
            .login_account(
                server.base_url.clone(),
                "kong".to_string(),
                "pw".to_string(),
            )
            .await
            .expect("login");
        assert_eq!(core.load_settings().device_name, "Keep Me");
        let err = Arc::clone(&core)
            .rename_local_device("Rejected".to_string())
            .await
            .expect_err("server failure must surface");
        assert!(matches!(err, MobileError::Network { .. }));
        assert_eq!(core.load_settings().device_name, "Keep Me");
        assert!(core.account_snapshot().signed_in);
        let err = Arc::clone(&core)
            .rename_local_device("Trigger401".to_string())
            .await
            .expect_err("401 must surface as auth failure");
        assert!(matches!(err, MobileError::AuthFailed { .. }));
        assert_eq!(core.load_settings().device_name, "Keep Me");
        assert!(!core.account_snapshot().signed_in);
        server.stop().await;
    });
    drop(core);
    let reopened = MobileCoreRuntime::create(cfg, keystore).expect("reopen");
    std::thread::sleep(Duration::from_millis(100));
    assert!(!reopened.account_snapshot().signed_in);
}

#[test]
fn delete_device_persists_trimmed_trusted_hosts_across_runtime_restart() {
    let dir = tempdir().expect("tempdir");
    let cfg = runtime_config(&dir, "Phone");
    let keystore: Arc<dyn MobileMasterKeyProvider> = Arc::new(MemoryKeystoreMock::default());
    let core = MobileCoreRuntime::create(cfg.clone(), Arc::clone(&keystore)).expect("create");
    let local_ep = core.local_endpoint_id();
    let host_a_ep = "a".repeat(32);
    let host_b_ep = "b".repeat(32);
    let test_rt = tokio::runtime::Builder::new_multi_thread()
        .worker_threads(4)
        .enable_all()
        .build()
        .unwrap();
    test_rt.block_on(async {
        let local_ep_server = local_ep.clone();
        let host_a_server = host_a_ep.clone();
        let host_b_server = host_b_ep.clone();
        let server = start_server(move |req| {
            let local_ep = local_ep_server.clone();
            let host_a = host_a_server.clone();
            let host_b = host_b_server.clone();
            async move {
                let first = req.lines().next().unwrap_or("");
                if first.starts_with("POST /api/v1/auth/login") {
                    (200, auth_json("tok_del", "u_del", "kong"))
                } else if first.starts_with("GET /api/v1/health") {
                    (200, health_json())
                } else if first.starts_with("POST /api/v1/devices/register") {
                    (
                        200,
                        device_json(&local_ep, "Phone", "android", "controller", false),
                    )
                } else if first.starts_with("GET /api/v1/devices") {
                    (
                        200,
                        format!(
                            r#"{{"devices":[{},{}],"controller_endpoint_ids":[]}}"#,
                            host_json(&host_a, "Host A", true),
                            host_json(&host_b, "Host B", false)
                        ),
                    )
                } else if first.starts_with("DELETE /api/v1/devices/") {
                    assert!(req.starts_with(&format!("DELETE /api/v1/devices/{host_a}")));
                    (200, "{}".to_string())
                } else if first.starts_with("GET /api/v1/auth/me") {
                    (200, r#"{"id":"u_del","username":"kong"}"#.to_string())
                } else {
                    (200, "{}".to_string())
                }
            }
        })
        .await;
        let snapshot = Arc::clone(&core)
            .login_account(
                server.base_url.clone(),
                "kong".to_string(),
                "pw".to_string(),
            )
            .await
            .expect("login");
        assert_eq!(snapshot.synced_host_count, 2);
        let devices = Arc::clone(&core)
            .load_device_snapshot_async()
            .await
            .expect("devices")
            .devices;
        assert_eq!(devices.len(), 2);
        let host_a_card = devices
            .iter()
            .find(|item| item.name == "Host A")
            .expect("Host A card");
        let deleted = Arc::clone(&core)
            .delete_device(host_a_card.device_id.clone())
            .await
            .expect("delete host");
        assert!(deleted);
        assert_eq!(core.account_snapshot().synced_host_count, 1);
        let remaining = Arc::clone(&core)
            .load_device_snapshot_async()
            .await
            .expect("remaining devices")
            .devices;
        assert_eq!(remaining.len(), 1);
        assert_eq!(remaining[0].endpoint_id, host_b_ep);
        server.stop().await;
    });
    drop(core);
    let reopened = MobileCoreRuntime::create(cfg, keystore).expect("reopen");
    let snapshot = reopened.account_snapshot();
    assert!(snapshot.signed_in);
    assert_eq!(snapshot.synced_host_count, 1);
    let remaining = reopened
        .list_devices()
        .expect("remaining devices after restart");
    assert_eq!(remaining.len(), 1);
    assert_eq!(remaining[0].endpoint_id, host_b_ep);
    assert!(remaining[0].same_account_trusted);
}
