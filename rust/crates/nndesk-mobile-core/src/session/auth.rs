//! 移动端凭据鉴权方法协商：挑战探测、6 位数字智能选择与严格单次回退。
//!
//! @author kongweiguang

use std::{sync::Arc, time::Duration};

use nndesk_application::{
    AppError, ShutdownDeadline, ViewerConnectOptions, ViewerConnectRequest,
    ViewerSessionOrchestrator, ViewerSessionSnapshot,
    ports::transport::{PeerTransport, TransportEndpoint},
    viewer::handshake::{recv_control_with_deadline, send_control_with_deadline},
};
use nndesk_protocol::{AuthMethod, ControlMessage, HandshakeHello, PROTOCOL_VERSION};

use crate::types::{MobileAuthKind, resolve_auth_wire_credential};

/// 判断是否应按 Desktop 的启动策略推断 6 位 ASCII 数字凭据。
fn is_six_digit_numeric(credential: &str) -> bool {
    let trimmed = credential.trim();
    trimmed.len() == 6 && trimmed.bytes().all(|byte| byte.is_ascii_digit())
}

/// 按主机实际提供的方法选择首个证明；同时提供时保留临时 PIN 优先语义。
fn select_auth_method_for_challenge(
    credential: &str,
    offered_methods: &[AuthMethod],
) -> Option<AuthMethod> {
    if !is_six_digit_numeric(credential) {
        return None;
    }
    if offered_methods.contains(&AuthMethod::TemporaryPin) {
        Some(AuthMethod::TemporaryPin)
    } else if offered_methods.contains(&AuthMethod::UnattendedPassword) {
        Some(AuthMethod::UnattendedPassword)
    } else {
        None
    }
}

/// 仅主机明确的凭据不匹配允许回退；策略拒绝、锁定、限流、取消和网络错误一律不重试。
fn is_retryable_auth_failure(error: &AppError) -> bool {
    matches!(
        error,
        AppError::AuthFailed(reason) if reason == "凭据错误或临时 PIN 已过期"
    )
}

/// 只读取主机 `AuthChallenge.methods` 后主动关闭，绝不发送 `AuthResponse` 或消耗临时 PIN。
async fn probe_offered_auth_methods(
    endpoint: &dyn TransportEndpoint,
    request: &ViewerConnectRequest,
    deadline: ShutdownDeadline,
) -> Result<Vec<AuthMethod>, AppError> {
    let transport: Arc<dyn PeerTransport> = Arc::from(
        endpoint
            .connect(request.target.clone(), deadline.as_instant())
            .await?,
    );
    let result = async {
        send_control_with_deadline(
            &transport,
            &ControlMessage::Hello(HandshakeHello {
                protocol_version: PROTOCOL_VERSION,
                client_name: request.client_name.clone(),
                os: request.client_os,
                capabilities: request.capabilities.clone(),
                requested_mode: request.access_mode,
            }),
            deadline,
        )
        .await?;
        match recv_control_with_deadline(&transport, deadline).await? {
            ControlMessage::AuthChallenge { methods, .. } => Ok(methods),
            ControlMessage::AuthResult {
                accepted: false,
                reason,
                ..
            } => Err(AppError::AuthFailed(
                reason.unwrap_or_else(|| "对端拒绝接入".to_owned()),
            )),
            other => Err(AppError::Transport(format!(
                "鉴权方法探测阶段收到非预期控制消息：{other:?}"
            ))),
        }
    }
    .await;

    // 探测与真实建链共用总截止时间；关闭最多再占用其中剩余的 250ms，避免清理拖长重试预算。
    let close_deadline =
        ShutdownDeadline::from_timeout(deadline.remaining().min(Duration::from_millis(250)));
    let _ = transport
        .close("auth method probe complete", close_deadline.as_instant())
        .await;
    result
}

/// 执行真实建链，并在推断的 6 位数字凭据且主机同时提供两种方法时最多回退一次。
///
/// 返回成功证明对应的完整请求，确保活跃会话后续重连直接使用获胜方法及正确的凭据字节。
pub(crate) async fn connect_with_auth_strategy(
    endpoint: &dyn TransportEndpoint,
    orchestrator: &ViewerSessionOrchestrator,
    mut request: ViewerConnectRequest,
    raw_credential: &str,
    allow_unattended_fallback: bool,
    force_takeover: bool,
    deadline: ShutdownDeadline,
) -> Result<(ViewerSessionSnapshot, ViewerConnectRequest), AppError> {
    let should_probe = allow_unattended_fallback
        && request.auth_method == AuthMethod::TemporaryPin
        && is_six_digit_numeric(raw_credential);
    let mut fallback_method = None;
    if should_probe {
        let offered_methods = probe_offered_auth_methods(endpoint, &request, deadline).await?;
        let Some(selected) = select_auth_method_for_challenge(raw_credential, &offered_methods)
        else {
            return Err(AppError::AuthFailed(
                "被控端未启用可匹配该凭据的鉴权方式".to_owned(),
            ));
        };
        request.auth_method = selected;
        request.credential =
            resolve_auth_wire_credential(MobileAuthKind::from(selected), raw_credential);
        if selected == AuthMethod::TemporaryPin
            && offered_methods.contains(&AuthMethod::UnattendedPassword)
        {
            fallback_method = Some(AuthMethod::UnattendedPassword);
        }
    }

    let first = orchestrator
        .connect_with_options(
            request.clone(),
            ViewerConnectOptions { force_takeover },
            deadline,
        )
        .await;
    match first {
        Ok(snapshot) => Ok((snapshot, request)),
        Err(first_err) => {
            let Some(alt_method) = fallback_method.filter(|method| *method != request.auth_method)
            else {
                return Err(first_err);
            };
            if deadline.is_expired() || !is_retryable_auth_failure(&first_err) {
                return Err(first_err);
            }

            // 与 Desktop 一致：失败握手流已由 orchestrator 关闭，这里用同一截止时间全新 connect 一次。
            let mut retry_request = request;
            retry_request.auth_method = alt_method;
            retry_request.credential =
                resolve_auth_wire_credential(MobileAuthKind::UnattendedPassword, raw_credential);
            match orchestrator.connect(retry_request.clone(), deadline).await {
                Ok(snapshot) => Ok((snapshot, retry_request)),
                Err(AppError::AuthFailed(second_err))
                    if second_err.contains("未启用所选鉴权方式") =>
                {
                    Err(first_err)
                }
                Err(err) => Err(err),
            }
        }
    }
}
