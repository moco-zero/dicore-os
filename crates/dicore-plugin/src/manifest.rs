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
        if is_reserved_system_subject(id) {
            return Err(DiCoreError::PermissionDenied {
                plugin_id: id.to_string(),
                required_domain: "plugin.id.reserved_subject".to_string(),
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

/// 全部 14 个原版核心内置插件标准 ID 清单。
pub const BUILTIN_CORE_PLUGIN_IDS: [&str; 14] = [
    "core-ai-voice",
    "core-energy-trip",
    "core-music-card",
    "core-quick-seats",
    "core-settings-studio",
    "core-soc-card",
    "core-speed-rpm",
    "core-steering-keys",
    "core-time-weather",
    "core-top-bar",
    "core-trip-reports",
    "core-tyre-compass",
    "core-virtual-navbar",
    "core-wiper-linkage",
];

/// 桌面顶层宿主显式受信主体固定标识（仅用于宿主自身页面及受控桥接，非可安装插件）。
pub const TRUSTED_DASHBOARD_SUBJECT_ID: &str = "__dashboard__";

/// 判断指定主体标识是否为桌面宿主显式受信主体（`__dashboard__`）。
pub fn is_trusted_dashboard_subject(id: &str) -> bool {
    id.trim() == TRUSTED_DASHBOARD_SUBJECT_ID
}

/// 判断指定标识是否属于系统保留主体（`__dashboard__` 或任何 `"__"` 双下划线前缀内部保留主体）。
pub fn is_reserved_system_subject(id: &str) -> bool {
    let trimmed = id.trim();
    is_trusted_dashboard_subject(trimmed) || trimmed.starts_with("__")
}

/// 判断指定插件 ID 是否携带受保护的核心内置前缀 `"core-"`（不区分大小写）。
pub fn has_reserved_core_prefix(id: &str) -> bool {
    id.trim().to_ascii_lowercase().starts_with("core-")
}

/// 判断指定插件 ID 是否属于随 APK 打包的 14 个核心内置插件。
pub fn is_bundled_core_plugin(id: &str) -> bool {
    BUILTIN_CORE_PLUGIN_IDS.contains(&id.trim())
}

/// 校验插件写盘/创建目标 ID，全链路硬拦截 `__dashboard__` / `__*` 系统保留主体与伪造 `core-*` 前缀抢注：
/// - `forbid_all_core_prefix == true`（`create_plugin` 第三方新建路径）：无条件拒绝一切 `__*` 与不区分大小写的 `core-*` 前缀；
/// - `forbid_all_core_prefix == false`（`write_file` / `ensure_builtin_unpacked` 路径）：无条件拒绝一切 `__*` 保留主体，
///   同时拒绝非 14 个内置白名单的伪造 `core-*` / `CORE-*` 变体，仅允许合法内置插件与普通第三方插件。
pub fn validate_non_reserved_plugin_id(
    raw: &str,
    forbid_all_core_prefix: bool,
) -> Result<String, DiCoreError> {
    let safe_id = sanitize_plugin_id(raw)?;
    if is_reserved_system_subject(&safe_id) {
        return Err(DiCoreError::PermissionDenied {
            plugin_id: safe_id,
            required_domain: "plugin.id.reserved_subject".to_string(),
        });
    }
    if has_reserved_core_prefix(&safe_id)
        && (forbid_all_core_prefix || !is_bundled_core_plugin(&safe_id))
    {
        return Err(DiCoreError::PermissionDenied {
            plugin_id: safe_id,
            required_domain: "plugin.id.reserved_core_prefix".to_string(),
        });
    }
    Ok(safe_id)
}

/// 严格清洗并校验插件目录/快照 ID（仅允许 `[A-Za-z0-9_-][A-Za-z0-9._-]*`，严禁路径穿越与 `__*` 保留系统主体命名空间）。
pub fn sanitize_plugin_id(raw: &str) -> Result<String, DiCoreError> {
    let s = raw.trim();
    if s.is_empty() || s.len() > 120 || s.contains("..") {
        return Err(DiCoreError::InvalidPayload {
            reason: format!("非法插件或快照标识: '{raw}'"),
        });
    }
    if is_reserved_system_subject(s) {
        return Err(DiCoreError::PermissionDenied {
            plugin_id: s.to_string(),
            required_domain: "plugin.id.reserved_subject".to_string(),
        });
    }
    let mut chars = s.chars();
    let Some(first) = chars.next() else {
        return Err(DiCoreError::InvalidPayload {
            reason: "插件标识不能为空".to_string(),
        });
    };
    if !(first.is_ascii_alphanumeric() || first == '_' || first == '-') {
        return Err(DiCoreError::InvalidPayload {
            reason: format!("插件标识首字符非法: '{s}'"),
        });
    }
    if !chars.all(|c| c.is_ascii_alphanumeric() || matches!(c, '.' | '_' | '-')) {
        return Err(DiCoreError::InvalidPayload {
            reason: format!("插件标识包含非法字符: '{s}'"),
        });
    }
    Ok(s.to_string())
}

/// 校验插件内部单层平坦文件名（拒绝空字符串、`..`、`/`、`\`）。
pub fn validate_flat_plugin_filename(raw: &str) -> Result<String, DiCoreError> {
    let name = raw.trim();
    if name.is_empty()
        || name.len() > 120
        || name == "."
        || name.contains("..")
        || name.contains('/')
        || name.contains('\\')
    {
        return Err(DiCoreError::InvalidPayload {
            reason: format!("非法插件文件名(禁止子目录或路径穿越): '{raw}'"),
        });
    }
    Ok(name.to_string())
}

/// 1:1 对齐原版 `assets/builtin_plugins/*/manifest.json` 的运行时清单模型。
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct RuntimeManifest {
    /// 插件目录同名唯一 ID（如 `"core-music-card"`）。
    pub id: String,
    /// 插件展示名称。
    #[serde(default)]
    pub name: String,
    /// 插件版本号（默认 `"1.0.0"`）。
    #[serde(default = "default_runtime_version")]
    pub version: String,
    /// 挂载槽位（如 `"top-bar"`, `"right-music"`, `"bottom-1"`, `"overlay"`, `"background"`）。
    #[serde(default = "default_runtime_slot")]
    pub slot: String,
    /// 是否启用挂载。
    #[serde(default = "default_true")]
    pub enabled: bool,
    /// 是否标记为内置插件。
    #[serde(default)]
    pub builtin: bool,
    /// 入口 JS 文件名（默认 `"plugin.js"`）。
    #[serde(default = "default_entry_js")]
    pub entry: String,
    /// 可选 CSS 样式文件名。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub style: Option<String>,
    /// 插件功能简介。
    #[serde(default)]
    pub description: String,
    /// 第三方插件可选声明申请的能力域数组。
    #[serde(default)]
    pub permissions: Vec<String>,
}

fn default_runtime_version() -> String {
    "1.0.0".to_string()
}

fn default_runtime_slot() -> String {
    "extra-cards".to_string()
}

fn default_entry_js() -> String {
    "plugin.js".to_string()
}

fn default_true() -> bool {
    true
}
