//! 账号同步的 Vault + SQLite 提交边界：先持久化凭据，再原子对账账号主机，失败时恢复 Vault。
//!
//! @author kongweiguang

use chrono::{DateTime, Utc};
use nndesk_domain::{AccountHostSnapshot, AccountScope, EndpointIdentity};

use super::super::{MOBILE_ACCOUNT_VAULT_KEY, MobileAccountManager, StoredMobileAccount};
use crate::error::MobileError;

fn with_rollback_error(primary: MobileError, rollback: MobileError) -> MobileError {
    MobileError::storage(format!("{primary}; 补偿回滚失败：{rollback}"))
}

impl MobileAccountManager {
    /// Vault 先提交，SQLite 单事务对账后失败时恢复旧凭据；Vault 写入失败不触碰设备库。
    pub(super) async fn persist_synced_account(
        &self,
        scope: &AccountScope,
        hosts: &[AccountHostSnapshot],
        updated: &StoredMobileAccount,
        now: DateTime<Utc>,
    ) -> Result<(), MobileError> {
        let encoded = serde_json::to_vec(updated)
            .map_err(|err| MobileError::storage(format!("序列化账号凭据失败：{err}")))?;
        let previous_vault = self.vault.load_secret(MOBILE_ACCOUNT_VAULT_KEY).await?;
        if let Err(err) = self
            .vault
            .store_secret(MOBILE_ACCOUNT_VAULT_KEY, &encoded)
            .await
        {
            return Err(err.into());
        }
        if let Err(err) = self
            .device_repo
            .reconcile_account_hosts(scope, hosts, now)
            .await
        {
            if let Err(rollback) = self.restore_vault(previous_vault.as_deref()).await {
                return Err(with_rollback_error(err.into(), rollback));
            }
            return Err(err.into());
        }
        Ok(())
    }

    /// 删除账号主机时先把更新后的会话（信任端点与主机计数）写入 Vault，再删除 SQLite 账号关联；
    /// SQLite 失败时恢复旧 Vault，确保重启不会复活已删除主机的信任列表或计数。
    pub(crate) async fn persist_deleted_account_host(
        &self,
        scope: &AccountScope,
        endpoint: &EndpointIdentity,
        updated: &StoredMobileAccount,
    ) -> Result<bool, MobileError> {
        let encoded = serde_json::to_vec(updated)
            .map_err(|err| MobileError::storage(format!("序列化删除后账号凭据失败：{err}")))?;
        let previous_vault = self.vault.load_secret(MOBILE_ACCOUNT_VAULT_KEY).await?;
        if let Err(err) = self
            .vault
            .store_secret(MOBILE_ACCOUNT_VAULT_KEY, &encoded)
            .await
        {
            return Err(err.into());
        }
        match self
            .device_repo
            .remove_single_account_host(scope, endpoint)
            .await
        {
            Ok(removed) => Ok(removed),
            Err(err) => {
                let primary: MobileError = err.into();
                if let Err(rollback) = self.restore_vault(previous_vault.as_deref()).await {
                    return Err(with_rollback_error(primary, rollback));
                }
                Err(primary)
            }
        }
    }

    async fn restore_vault(&self, previous: Option<&[u8]>) -> Result<(), MobileError> {
        let result = match previous {
            Some(raw) => self.vault.store_secret(MOBILE_ACCOUNT_VAULT_KEY, raw).await,
            None => self.vault.delete_secret(MOBILE_ACCOUNT_VAULT_KEY).await,
        };
        result.map_err(MobileError::from)
    }
}
