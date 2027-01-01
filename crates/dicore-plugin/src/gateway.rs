//! `CapabilityGateway` 运行时细粒度能力鉴权网关与危险底盘特征硬拦截防火墙。

use std::collections::{BTreeSet, HashMap};

use dicore_auto::validate_whitelisted_write;
use dicore_protocol::{ControlCommand, DiCoreError};

use crate::capability::{required_domain_for_command, CapabilityDomain};
use crate::manifest::PluginManifest;

/// 已在网关完成校验与注册的插件运行时档案。
#[derive(Debug, Clone)]
struct RegisteredPlugin {
    /// 原始校验通过的插件清单。
    manifest: PluginManifest,
    /// 已授予的能力权限域集合。
    granted_domains: BTreeSet<CapabilityDomain>,
}

/// DiCore 7 域细粒度插件能力权限网关。
#[derive(Debug, Default)]
pub struct CapabilityGateway {
    /// 已注册插件权限表（key 为 `plugin_id`）。
    plugins: HashMap<String, RegisteredPlugin>,
    /// 累计拦截的越权或危险调用计数。
    rejected_call_count: u64,
}

impl CapabilityGateway {
    /// 创建空的权限网关实例。
    pub fn new() -> Self {
        Self::default()
    }

    /// 创建预置桌面内置核心卡片（车况胎压卡、媒体歌词卡、常驻空调 Dock）的默认网关。
    pub fn with_builtin_cards() -> Self {
        let mut gw = Self::new();
        let builtins = [
            PluginManifest::new(
                "cc.dicore.card.telemetry",
                "车况与四轮胎压卡片",
                "0.1.0",
                &["byd.read", "car.provider"],
            ),
            PluginManifest::new(
                "cc.dicore.card.media",
                "媒体与实时歌词卡片",
                "0.1.0",
                &["byd.read", "sys.control"],
            ),
            PluginManifest::new(
                "cc.dicore.dock.climate",
                "底部常驻空调控车栏",
                "0.1.0",
                &["byd.read", "byd.write", "sys.control"],
            ),
        ];
        for manifest in builtins {
            let _ = gw.register_plugin(manifest);
        }
        gw
    }

    /// 校验并注册（或热重载覆盖更新）插件清单。
    pub fn register_plugin(&mut self, manifest: PluginManifest) -> Result<(), DiCoreError> {
        let granted_domains = manifest.validate_and_extract_domains()?;
        let id = manifest.plugin_id.trim().to_string();
        self.plugins.insert(
            id,
            RegisteredPlugin {
                manifest,
                granted_domains,
            },
        );
        Ok(())
    }

    /// 卸载已注册的插件并立即吊销其全部权限。
    pub fn unregister_plugin(&mut self, plugin_id: &str) -> bool {
        self.plugins.remove(plugin_id).is_some()
    }

    /// 查询已注册插件数量。
    pub fn registered_count(&self) -> usize {
        self.plugins.len()
    }

    /// 查询指定插件已注册的清单只读引用。
    pub fn get_manifest(&self, plugin_id: &str) -> Option<&PluginManifest> {
        self.plugins.get(plugin_id).map(|p| &p.manifest)
    }

    /// 获取累计被网关拒绝的越权或危险请求总次数。
    pub fn rejected_call_count(&self) -> u64 {
        self.rejected_call_count
    }

    /// 对插件发起的 [`ControlCommand`] 执行 7 域权限校验 + 底盘安全白名单双重鉴权。
    pub fn authorize(
        &mut self,
        plugin_id: &str,
        command: &ControlCommand,
    ) -> Result<CapabilityDomain, DiCoreError> {
        let required = required_domain_for_command(command);

        let has_domain = self
            .plugins
            .get(plugin_id)
            .map(|entry| entry.granted_domains.contains(&required))
            .unwrap_or(false);

        if !has_domain {
            self.rejected_call_count = self.rejected_call_count.saturating_add(1);
            return Err(DiCoreError::PermissionDenied {
                plugin_id: plugin_id.to_string(),
                required_domain: required.as_str().to_string(),
            });
        }

        // 二次安全防火墙：即使插件拥有 `byd.write` 权限，任何非白名单或底盘危险特征写入仍 100% 硬拦截！
        if let ControlCommand::WriteBydFeature { feature_code, .. } = command {
            if let Err(err) = validate_whitelisted_write(*feature_code) {
                self.rejected_call_count = self.rejected_call_count.saturating_add(1);
                return Err(err);
            }
        }

        Ok(required)
    }
}

#[cfg(test)]
#[path = "plugin_tests.rs"]
mod tests;
