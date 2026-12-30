//! 移动端统一跨语言错误模型（UniFFI `MobileError` -> Kotlin `MobileException`），
//! 集中桥接 `nndesk-domain`、`nndesk-protocol`、`nndesk-application` 与 `nndesk-infrastructure` 错误并保留可读中文原因。
//!
//! @author kongweiguang

use nndesk_application::AppError;
use nndesk_domain::DomainError;
use nndesk_infrastructure::InfraError;
use nndesk_protocol::ProtocolError;

/// 面向 Kotlin / Swift 控制面的结构化异常枚举，避免跨 FFI 边界丢失失败分类。
#[derive(Clone, Debug, Eq, PartialEq, thiserror::Error, uniffi::Error)]
pub enum MobileError {
    #[error("参数无效：{reason}")]
    InvalidArgument { reason: String },

    #[error("认证或准入失败：{reason}")]
    AuthFailed { reason: String },

    #[error("邀请码无效：{reason}")]
    InviteCodeInvalid { reason: String },

    #[error("服务端已关闭注册：{reason}")]
    RegistrationClosed { reason: String },

    #[error("权限受限：{reason}")]
    PermissionDenied { reason: String },

    #[error("未找到目标资源：{reason}")]
    NotFound { reason: String },

    #[error("状态冲突：{reason}")]
    Conflict { reason: String },

    #[error("{reason}")]
    SessionTakeoverConflict {
        holder_name: String,
        takeover_allowed: bool,
        reason: String,
    },

    #[error("网络或传输异常：{reason}")]
    Network { reason: String },

    #[error("协议编解码异常：{reason}")]
    Protocol { reason: String },

    #[error("本地存储或密钥库异常：{reason}")]
    Storage { reason: String },

    #[error("音视频媒体管线异常：{reason}")]
    Media { reason: String },

    #[error("操作超时：{reason}")]
    Timeout { reason: String },

    #[error("操作已取消：{reason}")]
    Cancelled { reason: String },

    #[error("当前环境不支持该操作：{reason}")]
    Unsupported { reason: String },

    #[error("内部状态异常：{reason}")]
    Internal { reason: String },
}

impl MobileError {
    /// 构造参数校验失败错误。
    pub fn invalid_arg(reason: impl Into<String>) -> Self {
        Self::InvalidArgument {
            reason: reason.into(),
        }
    }

    /// 构造网络或远端 HTTP 通信错误。
    pub fn network(reason: impl Into<String>) -> Self {
        Self::Network {
            reason: reason.into(),
        }
    }

    /// 构造本地持久化或加密保险库错误。
    pub fn storage(reason: impl Into<String>) -> Self {
        Self::Storage {
            reason: reason.into(),
        }
    }

    /// 构造媒体编解码或音频管线错误。
    pub fn media(reason: impl Into<String>) -> Self {
        Self::Media {
            reason: reason.into(),
        }
    }

    /// 构造内部运行态错误。
    pub fn internal(reason: impl Into<String>) -> Self {
        Self::Internal {
            reason: reason.into(),
        }
    }
}

impl From<DomainError> for MobileError {
    /// 将纯领域不变量错误映射为对应的移动端跨语言异常分类。
    fn from(err: DomainError) -> Self {
        match err {
            DomainError::InvalidArgument { .. } => Self::InvalidArgument {
                reason: err.to_string(),
            },
            DomainError::PinInvalidOrExpired | DomainError::AuthLockedOut { .. } => {
                Self::AuthFailed {
                    reason: err.to_string(),
                }
            }
            other => Self::Internal {
                reason: other.to_string(),
            },
        }
    }
}

impl From<ProtocolError> for MobileError {
    /// 将线缆帧编解码或边界检查错误映射为 `MobileError::Protocol`。
    fn from(err: ProtocolError) -> Self {
        Self::Protocol {
            reason: err.to_string(),
        }
    }
}

impl From<InfraError> for MobileError {
    /// 将基础设施层 SQLite、TOML 或加密保险库错误映射为 `MobileError::Storage`。
    fn from(err: InfraError) -> Self {
        match err {
            InfraError::InvalidInput { .. } => Self::InvalidArgument {
                reason: err.to_string(),
            },
            other => Self::Storage {
                reason: other.to_string(),
            },
        }
    }
}

impl From<AppError> for MobileError {
    /// 将应用编排层 `AppError` 按精确业务语义无损转换为 `MobileError`。
    fn from(err: AppError) -> Self {
        match err {
            AppError::Domain(domain) => Self::from(domain),
            AppError::Protocol(proto) => Self::from(proto),
            AppError::AuthFailed(reason) => Self::AuthFailed { reason },
            AppError::PermissionDenied(reason) => Self::PermissionDenied { reason },
            AppError::NotFound(reason) => Self::NotFound { reason },
            AppError::Conflict(reason) => Self::Conflict { reason },
            AppError::Transport(reason) => Self::Network { reason },
            AppError::Storage(reason) => Self::Storage { reason },
            AppError::Media(reason) => Self::Media { reason },
            AppError::Timeout(reason) => Self::Timeout { reason },
            AppError::Cancelled(reason) => Self::Cancelled { reason },
            AppError::InvalidState(reason) => Self::InvalidArgument { reason },
            AppError::Internal(reason) => Self::Internal { reason },
        }
    }
}
