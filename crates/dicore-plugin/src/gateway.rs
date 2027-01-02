//! `CapabilityGateway` 7 域细粒度能力鉴权网关、14 内置插件开箱权限表与用户覆盖矩阵。

use std::collections::{BTreeMap, BTreeSet, HashMap};
use std::fs::{self, File};
use std::io::Write;
use std::path::PathBuf;

use dicore_auto::validate_whitelisted_write;
use dicore_protocol::{ControlCommand, DiCoreError};
use serde_json::{json, Value};

use crate::capability::{required_domain_for_command, CapabilityDomain, ALL_CAPABILITY_DOMAINS};
use crate::manifest::{
    is_bundled_core_plugin, is_trusted_dashboard_subject, sanitize_plugin_id, PluginManifest,
    BUILTIN_CORE_PLUGIN_IDS,
};

/// 判定桌面宿主显式受信主体（`__dashboard__`）默认获授的最小能力集合。
///
/// 架构契约：仅授予车况读取（`byd.read`）、受底盘禁写防火墙约束的常规车控写入/快捷动作（`byd.write`）、
/// 原车只读数据查询（`car.provider`）与受 SSRF 防火墙保护的网络访问（`net.access`）；
/// 严禁默认授予 `sys.control`、`sys.shell` 与 `plugin.manage` 高危权限域。
pub const fn is_trusted_dashboard_domain(domain: CapabilityDomain) -> bool {
    matches!(
        domain,
        CapabilityDomain::BydRead
            | CapabilityDomain::BydWrite
            | CapabilityDomain::CarProvider
            | CapabilityDomain::NetAccess
    )
}

#[derive(Debug, Clone)]
struct RegisteredPlugin {
    manifest: PluginManifest,
    granted_domains: BTreeSet<CapabilityDomain>,
}

/// DiCore 7 域细粒度插件能力权限网关（同时兼容微内核指令鉴权与 `CarOSNative` 权限分发矩阵）。
#[derive(Debug, Default)]
pub struct CapabilityGateway {
    plugins: HashMap<String, RegisteredPlugin>,
    /// 用户在设置页手动设定的权限覆盖表（key 为 `"<pluginId>::<perm>"`，值为 `"allow"` | `"deny"`）。
    overrides: BTreeMap<String, String>,
    overrides_path: Option<PathBuf>,
    rejected_call_count: u64,
}

impl CapabilityGateway {
    /// 创建空的权限网关实例。
    pub fn new() -> Self {
        Self::default()
    }

    /// 创建预置桌面核心卡片及全部 14 个 `core-*` 内置插件默认授权的网关实例。
    pub fn with_builtin_cards() -> Self {
        let mut gw = Self::new();
        let legacy_cards = [
            PluginManifest::new(
                "cc.dicore.card.telemetry",
                "车况与四轮胎压卡片",
                "0.2.0",
                &["byd.read", "car.provider"],
            ),
            PluginManifest::new(
                "cc.dicore.card.media",
                "媒体与实时歌词卡片",
                "0.2.0",
                &["byd.read", "sys.control"],
            ),
            PluginManifest::new(
                "cc.dicore.dock.climate",
                "底部常驻空调控车栏",
                "0.2.0",
                &["byd.read", "byd.write", "sys.control"],
            ),
        ];
        for m in legacy_cards {
            let _ = gw.register_plugin(m);
        }
        for core_id in BUILTIN_CORE_PLUGIN_IDS {
            let perms: &[&str] = if core_id == "core-settings-studio" {
                &[
                    "byd.read",
                    "byd.write",
                    "car.provider",
                    "sys.control",
                    "sys.shell",
                    "net.access",
                    "plugin.manage",
                ]
            } else {
                &[
                    "byd.read",
                    "byd.write",
                    "car.provider",
                    "sys.control",
                    "net.access",
                ]
            };
            let _ = gw.register_plugin(PluginManifest::new(core_id, core_id, "1.0.0", perms));
        }
        gw
    }

    /// 绑定用户权限覆盖矩阵持久化文件路径（如 `<filesDir>/plugin_permissions.json`）。
    pub fn set_overrides_storage_path(&mut self, path: impl Into<PathBuf>) {
        let p = path.into();
        if let Ok(raw) = fs::read_to_string(&p) {
            if let Ok(loaded) = serde_json::from_str::<BTreeMap<String, String>>(&raw) {
                self.overrides = loaded;
            }
        }
        self.overrides_path = Some(p);
    }

    /// 校验并注册插件清单。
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

    /// 彻底清除已删除第三方插件的网关注册条目与全部用户权限覆盖项（`"<pluginId>::*"`）并同步落盘。
    pub fn purge_deleted_plugin(&mut self, plugin_id: &str) -> Result<usize, DiCoreError> {
        let safe_id = sanitize_plugin_id(plugin_id)?;
        if is_bundled_core_plugin(&safe_id) {
            return Ok(0);
        }
        self.plugins.remove(&safe_id);
        let prefix = format!("{safe_id}::");
        let before = self.overrides.len();
        self.overrides.retain(|k, _| !k.starts_with(&prefix));
        let removed = before.saturating_sub(self.overrides.len());
        if removed > 0 {
            self.save_overrides_if_bound()?;
        }
        Ok(removed)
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
        let id = plugin_id.trim();
        let required = required_domain_for_command(command);
        let override_mode = self.get_override_mode(id, required);
        let has_domain = match override_mode {
            "allow" => true,
            "deny" => false,
            _ if is_trusted_dashboard_subject(id) => is_trusted_dashboard_domain(required),
            _ => self
                .plugins
                .get(id)
                .map(|entry| entry.granted_domains.contains(&required))
                .unwrap_or(false),
        };

        if !has_domain {
            self.rejected_call_count = self.rejected_call_count.saturating_add(1);
            return Err(DiCoreError::PermissionDenied {
                plugin_id: plugin_id.to_string(),
                required_domain: required.as_str().to_string(),
            });
        }

        if let ControlCommand::WriteBydFeature { feature_code, .. } = command {
            if let Err(err) = validate_whitelisted_write(*feature_code) {
                self.rejected_call_count = self.rejected_call_count.saturating_add(1);
                return Err(err);
            }
        }
        Ok(required)
    }

    /// 100% 对齐原版 `PluginCapabilityGateway.resolvePermission` 的纯函数权限判定规则。
    pub fn is_domain_granted(
        &self,
        plugin_id: &str,
        is_bundled_builtin: bool,
        declared_permissions: &[String],
        domain: CapabilityDomain,
    ) -> bool {
        let id = plugin_id.trim();
        match self.get_override_mode(id, domain) {
            "allow" => return true,
            "deny" => return false,
            _ => {}
        }
        let declared = declared_permissions
            .iter()
            .any(|p| p.trim().eq_ignore_ascii_case(domain.as_str()));

        if is_bundled_builtin || is_bundled_core_plugin(id) {
            return match domain {
                CapabilityDomain::SysShell | CapabilityDomain::PluginManage => {
                    id == "core-settings-studio" || declared
                }
                _ => true,
            };
        }

        if is_trusted_dashboard_subject(id) {
            return is_trusted_dashboard_domain(domain);
        }

        if id.is_empty() {
            return matches!(
                domain,
                CapabilityDomain::BydRead | CapabilityDomain::CarProvider
            );
        }

        match domain {
            CapabilityDomain::BydRead | CapabilityDomain::CarProvider => true,
            CapabilityDomain::BydWrite
            | CapabilityDomain::SysControl
            | CapabilityDomain::NetAccess => declared,
            CapabilityDomain::SysShell | CapabilityDomain::PluginManage => false,
        }
    }

    /// 计算插件当前获授的全部能力域字符串列表（供 `pluginsList()` 注入 `grantedPermissions`）。
    pub fn granted_domain_strings(
        &self,
        plugin_id: &str,
        is_bundled_builtin: bool,
        declared_permissions: &[String],
    ) -> Vec<String> {
        ALL_CAPABILITY_DOMAINS
            .into_iter()
            .filter(|&d| {
                self.is_domain_granted(plugin_id, is_bundled_builtin, declared_permissions, d)
            })
            .map(|d| d.as_str().to_string())
            .collect()
    }

    /// 生成对齐原版 `deniedJson` 的权限拒绝标准响应。
    pub fn denied_json(&mut self, plugin_id: &str, domain: CapabilityDomain) -> Value {
        self.rejected_call_count = self.rejected_call_count.saturating_add(1);
        let perm = domain.as_str();
        let label = domain.label();
        json!({
            "ok": false,
            "denied": true,
            "pluginId": plugin_id,
            "permission": perm,
            "error": format!("插件 [{plugin_id}] 未获授「{label}」({perm})权限，请在「系统设置 → 插件权限分发」开启"),
        })
    }

    /// 生成 `CarOSNative.privilegeStatus(pluginId)` (`describePlugin`) 标准 JSON。
    pub fn describe_plugin_json(
        &self,
        plugin_id: &str,
        is_bundled_builtin: bool,
        declared_permissions: &[String],
        privilege_core: &Value,
    ) -> Value {
        let builtin = is_bundled_builtin || is_bundled_core_plugin(plugin_id);
        let granted = self.granted_domain_strings(plugin_id, builtin, declared_permissions);
        let details: Vec<Value> = ALL_CAPABILITY_DOMAINS
            .into_iter()
            .map(|d| {
                let is_decl = declared_permissions
                    .iter()
                    .any(|p| p.trim().eq_ignore_ascii_case(d.as_str()));
                let is_grant = self.is_domain_granted(plugin_id, builtin, declared_permissions, d);
                json!({
                    "id": d.as_str(),
                    "label": d.label(),
                    "desc": d.description(),
                    "risk": d.risk(),
                    "granted": is_grant,
                    "declared": is_decl,
                    "mode": self.get_override_mode(plugin_id, d),
                })
            })
            .collect();
        json!({
            "ok": true,
            "id": plugin_id,
            "pluginId": plugin_id,
            "builtin": builtin,
            "declared": declared_permissions,
            "granted": granted,
            "details": details,
            "privilegeCore": privilege_core,
        })
    }

    /// 生成 `CarOSNative.privilegeMatrix(callerPluginId)` 标准权限矩阵 JSON。
    pub fn list_matrix_json(&self, plugins_list: &[Value], privilege_core: &Value) -> Value {
        let schema: Vec<Value> = ALL_CAPABILITY_DOMAINS
            .into_iter()
            .map(|d| {
                json!({
                    "id": d.as_str(),
                    "label": d.label(),
                    "desc": d.description(),
                    "risk": d.risk(),
                })
            })
            .collect();

        let mut rows = Vec::with_capacity(plugins_list.len());
        for item in plugins_list {
            let id = item.get("id").and_then(Value::as_str).unwrap_or("");
            if id.is_empty() {
                continue;
            }
            let builtin = item
                .get("bundledBuiltin")
                .and_then(Value::as_bool)
                .unwrap_or_else(|| is_bundled_core_plugin(id));
            let declared: Vec<String> = item
                .get("permissions")
                .and_then(Value::as_array)
                .map(|arr| {
                    arr.iter()
                        .filter_map(Value::as_str)
                        .map(ToString::to_string)
                        .collect()
                })
                .unwrap_or_default();
            let mut desc = self.describe_plugin_json(id, builtin, &declared, privilege_core);
            if let Some(obj) = desc.as_object_mut() {
                obj.insert(
                    "name".to_string(),
                    item.get("name").cloned().unwrap_or_else(|| json!(id)),
                );
                obj.insert(
                    "slot".to_string(),
                    item.get("slot")
                        .cloned()
                        .unwrap_or_else(|| json!("extra-cards")),
                );
                obj.insert(
                    "enabled".to_string(),
                    item.get("enabled").cloned().unwrap_or(Value::Bool(true)),
                );
            }
            rows.push(desc);
        }

        json!({
            "ok": true,
            "privilegeCore": privilege_core,
            "schema": schema,
            "plugins": rows,
        })
    }

    /// 更新用户权限覆盖项（`mode`: `"allow"` | `"deny"` | `"default"`）并持久化。
    ///
    /// 安全约束：
    /// 1. 强制经 `sanitize_plugin_id` 校验目标主体，硬拒绝空串、`__dashboard__` 与一切 `__*` 系统保留主体；
    /// 2. 硬拒绝将 `core-settings-studio` 的 `plugin.manage` 设为 `"deny"`，防止权限管理面板永久自锁。
    pub fn set_override(
        &mut self,
        target_plugin_id: &str,
        perm: &str,
        mode: &str,
        is_bundled_builtin: bool,
        declared_permissions: &[String],
    ) -> Result<Value, DiCoreError> {
        let safe_target = sanitize_plugin_id(target_plugin_id)?;
        let domain = CapabilityDomain::parse_strict(perm)?;
        let normalized_mode = match mode.trim().to_ascii_lowercase().as_str() {
            "allow" => "allow",
            "deny" => "deny",
            "default" | "" => "default",
            other => {
                return Err(DiCoreError::InvalidPayload {
                    reason: format!("不支持的权限覆盖模式: '{other}'"),
                });
            }
        };
        if safe_target == "core-settings-studio"
            && domain == CapabilityDomain::PluginManage
            && normalized_mode == "deny"
        {
            return Err(DiCoreError::PermissionDenied {
                plugin_id: safe_target,
                required_domain: "plugin.manage.self_lock_guard".to_string(),
            });
        }
        let key = override_key(&safe_target, domain);
        if normalized_mode == "default" {
            self.overrides.remove(&key);
        } else {
            self.overrides.insert(key, normalized_mode.to_string());
        }
        self.save_overrides_if_bound()?;
        let granted = self.is_domain_granted(
            &safe_target,
            is_bundled_builtin,
            declared_permissions,
            domain,
        );
        Ok(json!({
            "ok": true,
            "id": safe_target,
            "permission": domain.as_str(),
            "mode": normalized_mode,
            "granted": granted,
        }))
    }

    fn get_override_mode(&self, plugin_id: &str, domain: CapabilityDomain) -> &str {
        self.overrides
            .get(&override_key(plugin_id, domain))
            .map(String::as_str)
            .unwrap_or("default")
    }

    fn save_overrides_if_bound(&self) -> Result<(), DiCoreError> {
        let Some(ref path) = self.overrides_path else {
            return Ok(());
        };
        if let Some(parent) = path.parent() {
            fs::create_dir_all(parent).map_err(|e| DiCoreError::IoFailure {
                reason: format!("创建权限矩阵目录失败: {e}"),
            })?;
        }
        let tmp = path.with_extension("json.tmp");
        let bytes = serde_json::to_vec_pretty(&self.overrides).map_err(|e| {
            DiCoreError::InvalidPayload {
                reason: format!("序列化权限覆盖表失败: {e}"),
            }
        })?;
        let mut f = File::create(&tmp).map_err(|e| DiCoreError::IoFailure {
            reason: format!("写入权限临时文件失败: {e}"),
        })?;
        f.write_all(&bytes)
            .and_then(|()| f.sync_all())
            .map_err(|e| DiCoreError::IoFailure {
                reason: format!("同步权限文件失败: {e}"),
            })?;
        drop(f);
        if fs::rename(&tmp, path).is_err() {
            let _ = fs::remove_file(path);
            fs::rename(&tmp, path).map_err(|e| DiCoreError::IoFailure {
                reason: format!("替换权限覆盖表失败: {e}"),
            })?;
        }
        Ok(())
    }
}

fn override_key(plugin_id: &str, domain: CapabilityDomain) -> String {
    format!("{}::{}", plugin_id.trim(), domain.as_str())
}

#[cfg(test)]
#[path = "plugin_tests.rs"]
mod tests;
