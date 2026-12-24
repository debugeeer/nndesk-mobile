//! 设备改名、收藏、WoL、唤醒与删除实现：所有分支均携带入口账号上下文并双重校验。
//!
//! @author kongweiguang

use nndesk_domain::{MacAddress, WakeOnLanConfig};

use crate::{
    error::MobileError,
    runtime::{MobileCoreRuntime, helpers::parse_device_uuid},
    types::MobileDeviceItem,
};

impl MobileCoreRuntime {
    /// 重命名设备时从入口到提交复用同一账号上下文，本地分支也在双锁校验后才写入。
    pub(crate) async fn rename_device_inner(
        &self,
        device_id: &str,
        new_name: String,
    ) -> Result<MobileDeviceItem, MobileError> {
        let id = parse_device_uuid(device_id)?;
        let context = self.account.capture_operation_context().await;
        let (device, scope) = self.resolve_device_for_mutation(id, &context).await?;
        if scope.is_some() {
            let updated = self
                .account
                .rename_synced_device(device.endpoint_id.as_str(), new_name, &context)
                .await?;
            return Ok(self.device_item_for(&updated, true));
        }
        let _guard = self.account.lock_local_operation(&context).await?;
        let updated = self.directory.rename_device(id, new_name).await?;
        Ok(self.device_item_for(&updated, false))
    }

    /// 收藏写回同样固定原始账号，避免排队期间切换账号后误用新凭据。
    pub(crate) async fn set_device_favorite_inner(
        &self,
        device_id: &str,
        favorite: bool,
    ) -> Result<MobileDeviceItem, MobileError> {
        let id = parse_device_uuid(device_id)?;
        let context = self.account.capture_operation_context().await;
        let (device, scope) = self.resolve_device_for_mutation(id, &context).await?;
        if scope.is_some() {
            let updated = self
                .account
                .set_synced_device_favorite(device.endpoint_id.as_str(), favorite, &context)
                .await?;
            return Ok(self.device_item_for(&updated, true));
        }
        let _guard = self.account.lock_local_operation(&context).await?;
        let updated = self.directory.set_favorite(id, favorite).await?;
        Ok(self.device_item_for(&updated, false))
    }

    /// WoL 配置在参数校验后捕获账号上下文，网络与本地两条路径均再次校验后才执行。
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
                    cfg.broadcast_addr = b.trim().to_string();
                }
                if let Some(p) = port {
                    cfg.port = p as u16;
                }
                cfg.validate()?;
                Some(cfg)
            }
            None => None,
        };
        let context = self.account.capture_operation_context().await;
        let (device, scope) = self.resolve_device_for_mutation(id, &context).await?;
        if scope.is_some() {
            let updated = self
                .account
                .configure_synced_device_wol(device.endpoint_id.as_str(), wol, &context)
                .await?;
            return Ok(self.device_item_for(&updated, true));
        }
        let _guard = self.account.lock_local_operation(&context).await?;
        let updated = self.directory.configure_wol(id, wol).await?;
        Ok(self.device_item_for(&updated, false))
    }

    /// 唤醒包使用解析时同一账号下的 WoL 配置，并在双锁校验通过后才允许发送。
    pub(crate) async fn wake_device_inner(&self, device_id: &str) -> Result<(), MobileError> {
        let id = parse_device_uuid(device_id)?;
        let context = self.account.capture_operation_context().await;
        let (device, scope) = self.resolve_device_for_mutation(id, &context).await?;
        let _guard = self.account.lock_local_operation(&context).await?;
        if scope.is_some() {
            let wol = device.wol.as_ref().ok_or_else(|| {
                MobileError::invalid_arg("该设备尚未配置 Wake-on-LAN MAC 地址".to_string())
            })?;
            self.directory.wake_wol(wol).await?;
        } else {
            self.directory.wake_device(id).await?;
        }
        self.diagnostics
            .record("wol", format!("已发送局域网唤醒魔术包 device_id={id}"));
        Ok(())
    }

    /// 删除操作区分账号关联与本地记录，任何一支都不得在账号切换后降级执行。
    pub(crate) async fn delete_device_inner(&self, device_id: &str) -> Result<bool, MobileError> {
        let id = parse_device_uuid(device_id)?;
        let context = self.account.capture_operation_context().await;
        let (device, scope) = self.resolve_device_for_mutation(id, &context).await?;
        if scope.is_some() {
            return self
                .account
                .delete_synced_device(device.endpoint_id.as_str(), &context)
                .await;
        }
        let _guard = self.account.lock_local_operation(&context).await?;
        Ok(self.directory.delete_device(id).await?)
    }
}
