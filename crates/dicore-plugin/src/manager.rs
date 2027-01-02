//! 对齐原版 `PluginManager.java` 的热重载插件生命周期管理、内置插件解包、原子写入与乐观锁更新引擎。

use std::collections::BTreeMap;
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::{Mutex, MutexGuard};

use dicore_protocol::DiCoreError;
use serde_json::{json, Value};

use crate::backup::{
    count_snapshots, create_backup_snapshot, list_flat_files, list_snapshots_json,
    rollback_snapshot, write_text_atomic,
};
use crate::gateway::CapabilityGateway;
use crate::manifest::{
    has_reserved_core_prefix, is_bundled_core_plugin, is_reserved_system_subject,
    sanitize_plugin_id, validate_flat_plugin_filename, validate_non_reserved_plugin_id,
};

/// 热重载桌面插件文件系统管理器（工作于 `<filesDir>/plugins/`，内置 `manifest.json` 权限声明内存缓存）。
#[derive(Debug)]
pub struct PluginManager {
    plugins_root: PathBuf,
    snapshot_seq: u64,
    declared_perms_cache: Mutex<BTreeMap<String, Vec<String>>>,
}

impl Clone for PluginManager {
    fn clone(&self) -> Self {
        let cloned_cache = lock_perms_cache(&self.declared_perms_cache).clone();
        Self {
            plugins_root: self.plugins_root.clone(),
            snapshot_seq: self.snapshot_seq,
            declared_perms_cache: Mutex::new(cloned_cache),
        }
    }
}

impl PluginManager {
    /// 以指定可写插件根目录（如 `<filesDir>/plugins`）初始化插件管理器。
    pub fn new(plugins_root: impl Into<PathBuf>) -> Self {
        Self {
            plugins_root: plugins_root.into(),
            snapshot_seq: 1,
            declared_perms_cache: Mutex::new(BTreeMap::new()),
        }
    }

    /// 获取可写插件根目录路径。
    pub fn plugins_root(&self) -> &Path {
        &self.plugins_root
    }

    /// 读取指定插件 `manifest.json` 声明的权限域列表（命中内存缓存时 `0` 磁盘 I/O；插件变更时自动失效刷新）。
    pub fn declared_permissions(&self, plugin_id: &str) -> Vec<String> {
        let Ok(safe_id) = sanitize_plugin_id(plugin_id) else {
            return Vec::new();
        };
        {
            let cache = lock_perms_cache(&self.declared_perms_cache);
            if let Some(cached) = cache.get(&safe_id) {
                return cached.clone();
            }
        }
        let perms = self
            .read_file(&safe_id, "manifest.json")
            .ok()
            .and_then(|raw| serde_json::from_str::<Value>(&raw).ok())
            .map(|val| extract_manifest_permissions(&val))
            .unwrap_or_default();
        lock_perms_cache(&self.declared_perms_cache).insert(safe_id, perms.clone());
        perms
    }

    /// 使指定插件的权限声明内存缓存立即失效。
    pub fn invalidate_permissions_cache(&self, plugin_id: &str) {
        let mut cache = lock_perms_cache(&self.declared_perms_cache);
        cache.remove(plugin_id.trim());
        if let Ok(safe_id) = sanitize_plugin_id(plugin_id) {
            cache.remove(&safe_id);
        }
    }

    /// 清空全部插件权限声明内存缓存。
    pub fn clear_permissions_cache(&self) {
        lock_perms_cache(&self.declared_perms_cache).clear();
    }

    /// 返回当前已缓存权限声明的插件条目数（供 L1 缓存命中与失效一致性单测断言）。
    pub fn cached_permissions_count(&self) -> usize {
        lock_perms_cache(&self.declared_perms_cache).len()
    }

    /// 确保单个内置插件已解包至 `files/plugins/<id>/`（若已存在 `manifest.json` 则绝不覆盖用户修改）。
    pub fn ensure_builtin_unpacked(
        &mut self,
        plugin_id: &str,
        files: &[(&str, &str)],
    ) -> Result<bool, DiCoreError> {
        let safe_id = validate_non_reserved_plugin_id(plugin_id, false)?;
        let target_dir = self.plugins_root.join(&safe_id);
        if target_dir.join("manifest.json").is_file() {
            return Ok(false);
        }
        fs::create_dir_all(&target_dir).map_err(|e| DiCoreError::IoFailure {
            reason: format!("创建内置插件目录 '{safe_id}' 失败: {e}"),
        })?;
        for (raw_name, content) in files {
            let safe_file = validate_flat_plugin_filename(raw_name)?;
            write_text_atomic(&target_dir.join(safe_file), content)?;
        }
        self.invalidate_permissions_cache(&safe_id);
        Ok(true)
    }

    /// 从本地目录批量同步尚未解包的内置插件（用于宿主测试或本地资源目录同步）。
    pub fn sync_builtins_from_dir(&mut self, stock_root: &Path) -> Result<usize, DiCoreError> {
        let Ok(entries) = fs::read_dir(stock_root) else {
            return Ok(0);
        };
        let mut unpacked_count = 0usize;
        for entry in entries.filter_map(Result::ok) {
            if !entry.file_type().map(|t| t.is_dir()).unwrap_or(false) {
                continue;
            }
            let Ok(id) = entry.file_name().into_string() else {
                continue;
            };
            if id.starts_with('.') {
                continue;
            }
            let src_dir = entry.path();
            if !src_dir.join("manifest.json").is_file() {
                continue;
            }
            let mut file_pairs: Vec<(String, String)> = Vec::new();
            for fname in list_flat_files(&src_dir) {
                if let Ok(content) = fs::read_to_string(src_dir.join(&fname)) {
                    file_pairs.push((fname, content));
                }
            }
            let refs: Vec<(&str, &str)> = file_pairs
                .iter()
                .map(|(k, v)| (k.as_str(), v.as_str()))
                .collect();
            if self.ensure_builtin_unpacked(&id, &refs)? {
                unpacked_count += 1;
            }
        }
        Ok(unpacked_count)
    }

    /// 扫描可写目录并返回与 `CarOSNative.pluginsList()` 100% 兼容的清单 JSON 数组。
    pub fn list_plugins(&self, gateway: &CapabilityGateway) -> Vec<Value> {
        let Ok(entries) = fs::read_dir(&self.plugins_root) else {
            return Vec::new();
        };
        let mut dirs: Vec<(String, PathBuf)> = entries
            .filter_map(Result::ok)
            .filter(|e| e.file_type().map(|t| t.is_dir()).unwrap_or(false))
            .filter_map(|e| {
                let name = e.file_name().into_string().ok()?;
                if name.starts_with('.')
                    || is_reserved_system_subject(&name)
                    || (has_reserved_core_prefix(&name) && !is_bundled_core_plugin(&name))
                {
                    return None;
                }
                let path = e.path();
                if !path.join("manifest.json").is_file() {
                    return None;
                }
                Some((name, path))
            })
            .collect();
        // 核心内置插件（14 个 core-*）始终优先于第三方插件排序与挂载，从根源阻断字母序（如 aaa-*）抢注内置 AI 工具
        dirs.sort_by_key(|(name, _)| (!is_bundled_core_plugin(name), name.to_ascii_lowercase()));

        let mut list = Vec::with_capacity(dirs.len());
        for (dir_id, dir_path) in dirs {
            let Ok(raw_manifest) = fs::read_to_string(dir_path.join("manifest.json")) else {
                continue;
            };
            let Ok(mut val) = serde_json::from_str::<Value>(&raw_manifest) else {
                continue;
            };
            let Some(obj) = val.as_object_mut() else {
                continue;
            };

            let files = list_flat_files(&dir_path);
            let has_dex = files.iter().any(|f| {
                Path::new(f)
                    .extension()
                    .is_some_and(|ext| ext.eq_ignore_ascii_case("dex"))
            });
            let bundled = is_bundled_core_plugin(&dir_id);
            let declared: Vec<String> = obj
                .get("permissions")
                .and_then(Value::as_array)
                .map(|arr| {
                    arr.iter()
                        .filter_map(Value::as_str)
                        .map(ToString::to_string)
                        .collect()
                })
                .unwrap_or_default();
            lock_perms_cache(&self.declared_perms_cache).insert(dir_id.clone(), declared.clone());
            let granted = gateway.granted_domain_strings(&dir_id, bundled, &declared);

            obj.insert("id".to_string(), json!(dir_id));
            obj.entry("version".to_string())
                .or_insert_with(|| json!("1.0.0"));
            obj.entry("entry".to_string())
                .or_insert_with(|| json!("plugin.js"));
            obj.entry("enabled".to_string())
                .or_insert_with(|| json!(true));
            obj.insert("files".to_string(), json!(files));
            obj.insert(
                "backupCount".to_string(),
                json!(count_snapshots(&self.plugins_root, &dir_id)),
            );
            obj.insert("hasDex".to_string(), json!(has_dex));
            obj.insert("builtin".to_string(), json!(bundled));
            obj.insert("bundledBuiltin".to_string(), json!(bundled));
            obj.insert("grantedPermissions".to_string(), json!(granted));
            list.push(val);
        }
        list
    }

    /// 读取指定插件内的单层文本文件内容（对应 `pluginRead` / `readPluginAsync`）。
    pub fn read_file(&self, plugin_id: &str, file_name: &str) -> Result<String, DiCoreError> {
        let safe_id = sanitize_plugin_id(plugin_id)?;
        let safe_file = validate_flat_plugin_filename(file_name)?;
        let target = self.plugins_root.join(&safe_id).join(&safe_file);
        fs::read_to_string(&target).map_err(|e| DiCoreError::IoFailure {
            reason: format!("读取插件文件 '{safe_id}/{safe_file}' 失败: {e}"),
        })
    }

    /// 原子写入插件文件并在覆盖前自动创建 `.backups/<id>/<ts>` 快照（最多保留 8 份）。
    pub fn write_file(
        &mut self,
        plugin_id: &str,
        file_name: &str,
        content: &str,
        now_ms: u64,
    ) -> Result<Value, DiCoreError> {
        let safe_id = validate_non_reserved_plugin_id(plugin_id, false)?;
        let safe_file = validate_flat_plugin_filename(file_name)?;

        if safe_file == "manifest.json" {
            let parsed: Value =
                serde_json::from_str(content).map_err(|e| DiCoreError::InvalidPayload {
                    reason: format!("manifest.json 格式无效: {e}"),
                })?;
            let manifest_id = parsed.get("id").and_then(Value::as_str).unwrap_or("");
            if manifest_id != safe_id {
                return Err(DiCoreError::InvalidPayload {
                    reason: "清单 ID 必须和插件目录一致".to_string(),
                });
            }
        }

        let dir = self.plugins_root.join(&safe_id);
        let target = dir.join(&safe_file);
        if target.exists() || dir.join("manifest.json").exists() {
            let seq = self.next_seq();
            create_backup_snapshot(&self.plugins_root, &safe_id, now_ms, seq)?;
        }

        write_text_atomic(&target, content)?;
        self.invalidate_permissions_cache(&safe_id);
        let backups = count_snapshots(&self.plugins_root, &safe_id);
        Ok(json!({
            "ok": true,
            "id": safe_id,
            "file": safe_file,
            "bytes": content.len(),
            "backupCount": backups,
        }))
    }

    /// 带乐观锁并发保护的文件替换（Studio `save` 操作专用：若磁盘内容与 `original` 不一致则拒绝覆盖）。
    pub fn replace_if_current(
        &mut self,
        plugin_id: &str,
        file_name: &str,
        original: &str,
        updated: &str,
        now_ms: u64,
    ) -> Result<Value, DiCoreError> {
        let current = self.read_file(plugin_id, file_name)?;
        if current != original {
            return Err(DiCoreError::Conflict {
                reason: "源文件已改变，请重新读取后合并修改".to_string(),
            });
        }
        if original == updated {
            return Err(DiCoreError::Conflict {
                reason: "内容没有变化".to_string(),
            });
        }
        self.write_file(plugin_id, file_name, updated, now_ms)
    }

    /// AI Studio 精确单点补丁替换（要求 `before` 片段在目标文件中精确唯一出现一次）。
    pub fn patch_file_once(
        &mut self,
        plugin_id: &str,
        file_name: &str,
        before: &str,
        after: &str,
        now_ms: u64,
    ) -> Result<Value, DiCoreError> {
        if before.is_empty() {
            return Err(DiCoreError::InvalidPayload {
                reason: "补丁目标片段 before 不能为空".to_string(),
            });
        }
        let current = self.read_file(plugin_id, file_name)?;
        let mut matches = current.match_indices(before);
        let Some((pos, _)) = matches.next() else {
            return Err(DiCoreError::Conflict {
                reason: "未在插件文件中找到匹配的 before 代码片段".to_string(),
            });
        };
        if matches.next().is_some() {
            return Err(DiCoreError::Conflict {
                reason: "before 代码片段出现多次，请扩大上下文确保唯一匹配".to_string(),
            });
        }
        let mut updated = String::with_capacity(current.len() - before.len() + after.len());
        updated.push_str(&current[..pos]);
        updated.push_str(after);
        updated.push_str(&current[pos + before.len()..]);
        self.write_file(plugin_id, file_name, &updated, now_ms)
    }

    /// 创建全新的第三方自定义插件（对应 `pluginCreate(specJson)`，硬拦截 `__*` 保留主体与 `core-*` 前缀抢注）。
    pub fn create_plugin(&mut self, spec: &Value, _now_ms: u64) -> Result<Value, DiCoreError> {
        let raw_id = spec.get("id").and_then(Value::as_str).unwrap_or("");
        let safe_id = validate_non_reserved_plugin_id(raw_id, true)?;
        let dir = self.plugins_root.join(&safe_id);
        if dir.exists() {
            return Err(DiCoreError::Conflict {
                reason: format!("插件 '{safe_id}' 已存在"),
            });
        }
        let name = spec
            .get("name")
            .and_then(Value::as_str)
            .filter(|s| !s.trim().is_empty())
            .unwrap_or(&safe_id);
        let slot = spec
            .get("slot")
            .and_then(Value::as_str)
            .filter(|s| !s.trim().is_empty())
            .unwrap_or("extra-cards");
        let desc = spec
            .get("description")
            .and_then(Value::as_str)
            .unwrap_or("自定义扩展卡片插件");
        let code = spec
            .get("code")
            .and_then(Value::as_str)
            .unwrap_or("export function mount(ctx) { ctx.root.textContent = 'Hello DiCore'; }");

        let manifest = json!({
            "id": safe_id,
            "name": name,
            "version": "1.0.0",
            "slot": slot,
            "enabled": true,
            "builtin": false,
            "entry": "plugin.js",
            "description": desc,
        });
        let manifest_str =
            serde_json::to_string_pretty(&manifest).map_err(|e| DiCoreError::InvalidPayload {
                reason: format!("生成清单失败: {e}"),
            })?;
        write_text_atomic(&dir.join("manifest.json"), &manifest_str)?;
        write_text_atomic(&dir.join("plugin.js"), code)?;
        self.invalidate_permissions_cache(&safe_id);

        Ok(json!({
            "ok": true,
            "id": safe_id,
            "manifest": manifest,
        }))
    }

    /// 启用或停用指定插件（对应 `pluginSetEnabled` / Studio `toggle`）。
    pub fn set_enabled(
        &mut self,
        plugin_id: &str,
        enabled: bool,
        now_ms: u64,
    ) -> Result<Value, DiCoreError> {
        let raw = self.read_file(plugin_id, "manifest.json")?;
        let mut manifest: Value =
            serde_json::from_str(&raw).map_err(|e| DiCoreError::InvalidPayload {
                reason: format!("解析插件清单失败: {e}"),
            })?;
        if let Some(obj) = manifest.as_object_mut() {
            obj.insert("enabled".to_string(), Value::Bool(enabled));
        }
        let encoded =
            serde_json::to_string_pretty(&manifest).map_err(|e| DiCoreError::InvalidPayload {
                reason: format!("序列化插件清单失败: {e}"),
            })?;
        self.write_file(plugin_id, "manifest.json", &encoded, now_ms)?;
        Ok(json!({
            "ok": true,
            "id": sanitize_plugin_id(plugin_id)?,
            "enabled": enabled,
        }))
    }

    /// 一键回滚插件至最近一次（或指定名称）备份快照（自动失效权限声明缓存）。
    pub fn rollback(
        &mut self,
        plugin_id: &str,
        snapshot_name: Option<&str>,
    ) -> Result<Value, DiCoreError> {
        let res = rollback_snapshot(&self.plugins_root, plugin_id, snapshot_name)?;
        self.invalidate_permissions_cache(plugin_id);
        Ok(res)
    }

    /// 列出指定插件的历史快照清单。
    pub fn list_snapshots(&self, plugin_id: &str) -> Result<Value, DiCoreError> {
        list_snapshots_json(&self.plugins_root, plugin_id)
    }

    /// 将内置插件恢复为 APK 出厂原始版本（恢复前自动为当前修改留存快照；非 14 个核心内置插件一律硬拒绝）。
    pub fn reset_builtin(
        &mut self,
        plugin_id: &str,
        stock_files: &[(&str, &str)],
        now_ms: u64,
    ) -> Result<Value, DiCoreError> {
        let safe_id = sanitize_plugin_id(plugin_id)?;
        if !is_bundled_core_plugin(&safe_id) {
            return Err(DiCoreError::PermissionDenied {
                plugin_id: safe_id,
                required_domain: "core.builtin.only".to_string(),
            });
        }
        if stock_files.is_empty() {
            return Err(DiCoreError::InvalidPayload {
                reason: format!("插件 '{safe_id}' 不是可恢复出厂的内置插件"),
            });
        }
        let dir = self.plugins_root.join(&safe_id);
        if dir.exists() {
            let seq = self.next_seq();
            create_backup_snapshot(&self.plugins_root, &safe_id, now_ms, seq)?;
            fs::remove_dir_all(&dir).map_err(|e| DiCoreError::IoFailure {
                reason: format!("清理旧内置插件目录失败: {e}"),
            })?;
        }
        fs::create_dir_all(&dir).map_err(|e| DiCoreError::IoFailure {
            reason: format!("创建内置插件目录失败: {e}"),
        })?;
        for (raw_name, content) in stock_files {
            let safe_file = validate_flat_plugin_filename(raw_name)?;
            write_text_atomic(&dir.join(safe_file), content)?;
        }
        self.invalidate_permissions_cache(&safe_id);
        Ok(json!({
            "ok": true,
            "id": safe_id,
        }))
    }

    /// 删除第三方插件（严禁删除 14 个核心内置插件；删除前自动留存一份备份快照）。
    pub fn delete_plugin(&mut self, plugin_id: &str, now_ms: u64) -> Result<Value, DiCoreError> {
        let safe_id = sanitize_plugin_id(plugin_id)?;
        if is_bundled_core_plugin(&safe_id) {
            return Err(DiCoreError::PermissionDenied {
                plugin_id: safe_id,
                required_domain: "core.builtin.protected".to_string(),
            });
        }
        let dir = self.plugins_root.join(&safe_id);
        if !dir.exists() {
            return Err(DiCoreError::InvalidPayload {
                reason: format!("插件 '{safe_id}' 不存在"),
            });
        }
        let seq = self.next_seq();
        create_backup_snapshot(&self.plugins_root, &safe_id, now_ms, seq)?;
        fs::remove_dir_all(&dir).map_err(|e| DiCoreError::IoFailure {
            reason: format!("删除插件 '{safe_id}' 失败: {e}"),
        })?;
        self.invalidate_permissions_cache(&safe_id);
        Ok(json!({
            "ok": true,
            "id": safe_id,
        }))
    }

    fn next_seq(&mut self) -> u64 {
        let cur = self.snapshot_seq;
        self.snapshot_seq = self.snapshot_seq.wrapping_add(1);
        cur
    }
}

fn extract_manifest_permissions(val: &Value) -> Vec<String> {
    val.get("permissions")
        .and_then(Value::as_array)
        .map(|arr| {
            arr.iter()
                .filter_map(Value::as_str)
                .map(ToString::to_string)
                .collect()
        })
        .unwrap_or_default()
}

fn lock_perms_cache(
    mutex: &Mutex<BTreeMap<String, Vec<String>>>,
) -> MutexGuard<'_, BTreeMap<String, Vec<String>>> {
    match mutex.lock() {
        Ok(guard) => guard,
        Err(poisoned) => poisoned.into_inner(),
    }
}

#[cfg(test)]
#[path = "manager_tests.rs"]
mod manager_tests;
