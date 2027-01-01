//! 热重载桌面卡片与扩展插件清单模型及静态合法性校验器。

use std::collections::BTreeSet;

use dicore_protocol::DiCoreError;
use serde::{Deserialize, Serialize};

use crate::capability::CapabilityDomain;

/// 桌面插件清单描述模型（对应 `manifest.json`）。
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct PluginManifest {
    /// 插件全局唯一反向域名标识（如 `"cc.dicore.card.music"`）。
    pub plugin_id: String,
    /// 插件可读中文/英文展示名称。
    pub display_name: String,
    /// 语义化版本号（如 `"0.1.0"`）。
    pub version: String,
    /// 插件申请的权限域字符串列表（仅限 7 大标准权限域子集）。
    pub permissions: Vec<String>,
}

impl PluginManifest {
    /// 便捷构造内存插件清单实例。
    pub fn new(plugin_id: &str, display_name: &str, version: &str, permissions: &[&str]) -> Self {
        Self {
            plugin_id: plugin_id.to_string(),
            display_name: display_name.to_string(),
            version: version.to_string(),
            permissions: permissions.iter().map(|s| (*s).to_string()).collect(),
        }
    }

    /// 校验插件清单字段完整性并将权限字符串解析为去重权限集合。
    pub fn validate_and_extract_domains(&self) -> Result<BTreeSet<CapabilityDomain>, DiCoreError> {
        let id = self.plugin_id.trim();
        if id.is_empty() || id.len() > 128 || id.contains(char::is_whitespace) {
            return Err(DiCoreError::InvalidPayload {
                reason: format!("非法插件 ID: '{}'", self.plugin_id),
            });
        }

        if self.display_name.trim().is_empty() {
            return Err(DiCoreError::InvalidPayload {
                reason: format!("插件 '{id}' 缺少展示名称"),
            });
        }

        let ver_parts: Vec<&str> = self.version.trim().split('.').collect();
        if ver_parts.len() != 3 || ver_parts.iter().any(|p| p.parse::<u32>().is_err()) {
            return Err(DiCoreError::InvalidPayload {
                reason: format!(
                    "插件 '{id}' 版本号必须符合 x.y.z 语义化格式: '{}'",
                    self.version
                ),
            });
        }

        let mut granted = BTreeSet::new();
        for raw_perm in &self.permissions {
            let domain = CapabilityDomain::parse_strict(raw_perm)?;
            granted.insert(domain);
        }
        Ok(granted)
    }

    /// 从 JSON 文本解析并同步完成清单合法性校验。
    pub fn from_json_checked(raw_json: &str) -> Result<Self, DiCoreError> {
        let manifest: Self =
            serde_json::from_str(raw_json).map_err(|e| DiCoreError::InvalidPayload {
                reason: format!("插件清单 JSON 解析失败: {e}"),
            })?;
        let _ = manifest.validate_and_extract_domains()?;
        Ok(manifest)
    }
}
