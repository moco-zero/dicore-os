//! 高性能原子持久化 KV 存储引擎（支撑 `CarOSNative.getKv/setKv` 及默认主题 `theme.slot="5"` 等开箱配置）。

use std::collections::BTreeMap;
use std::fs;
use std::path::PathBuf;

use dicore_protocol::DiCoreError;

use crate::api_rules::{is_sensitive_kv_key, redact_sensitive_text};
use crate::core_config::save_atomic_json;

/// 预置原版前端开箱即用默认 KV 键值表（当调用方传入空默认值或首次读取时兜底）。
const BUILTIN_KV_DEFAULTS: &[(&str, &str)] = &[
    ("theme.slot", "5"),
    ("ui.force_land", "true"),
    ("ui.virtual_navbar", "1"),
    ("ui.anim_on", "true"),
    ("ui.light_delay", "true"),
    ("ui.compact_controls", "false"),
    ("launcher.boot", "false"),
    ("nav.auto_pip", "true"),
    ("nav.intercept_oem_home", "true"),
    ("car.energy_type", "hev"),
    ("car.ev_capacity", "18.3"),
    ("car.fuel_capacity", "48"),
    ("car.seat_levels", "2"),
    ("car.support_heat", "true"),
    ("car.show_tyre", "true"),
    ("weather.city", "西安"),
    ("keys.master_enabled", "true"),
    ("keys.vol_click_play", "true"),
    ("linkage.wiper_mirror", "true"),
    ("linkage.r_drop_half", "true"),
    ("linkage.restore_media_vol", "12"),
    ("linkage.restore_nav_vol", "6"),
    ("sim.tsrOn", "false"),
    ("sim.screenOn", "true"),
    ("sim.windows", "[0,0,0,0]"),
];

/// 持久化 KV 键值存储管理器。
#[derive(Debug, Clone)]
pub struct KvStore {
    entries: BTreeMap<String, String>,
    storage_path: Option<PathBuf>,
}

impl Default for KvStore {
    fn default() -> Self {
        Self::new()
    }
}

impl KvStore {
    /// 创建注入了默认主题与车况参数的内存 KV 存储实例。
    pub fn new() -> Self {
        let mut entries = BTreeMap::new();
        for (k, v) in BUILTIN_KV_DEFAULTS {
            entries.insert((*k).to_string(), (*v).to_string());
        }
        Self {
            entries,
            storage_path: None,
        }
    }

    /// 绑定磁盘 JSON 文件并加载用户已保存的键值覆盖默认项。
    pub fn load_or_default(path: impl Into<PathBuf>) -> Self {
        let p = path.into();
        let mut store = Self::new();
        store.set_storage_path(p);
        store
    }

    /// 设置持久化文件路径并合并磁盘已有数据。
    pub fn set_storage_path(&mut self, path: impl Into<PathBuf>) {
        let p = path.into();
        if let Ok(raw) = fs::read_to_string(&p) {
            if let Ok(disk_map) = serde_json::from_str::<BTreeMap<String, String>>(&raw) {
                for (k, v) in disk_map {
                    self.entries.insert(k, v);
                }
            }
        }
        self.storage_path = Some(p);
    }

    /// 读取指定键值；若未显式写入则返回调用方提供的 `def_val`。
    pub fn get_kv(&self, key: &str, def_val: &str) -> String {
        self.entries
            .get(key)
            .cloned()
            .unwrap_or_else(|| def_val.to_string())
    }

    /// 写入指定键值并立即原子落盘。
    pub fn set_kv(&mut self, key: &str, value: &str) -> Result<(), DiCoreError> {
        let k = key.trim();
        if k.is_empty() {
            return Ok(());
        }
        self.entries.insert(k.to_string(), value.to_string());
        if let Some(ref path) = self.storage_path {
            save_atomic_json(path, &self.entries)?;
        }
        Ok(())
    }

    /// 供 Studio AI 诊断工具安全读取 KV（自动拦截包含 `key/token/secret/password` 的键并对值做脱敏）。
    pub fn get_studio_safe_kv(&self, key: &str) -> Result<String, DiCoreError> {
        if is_sensitive_kv_key(key) {
            return Err(DiCoreError::PermissionDenied {
                plugin_id: "studio".to_string(),
                required_domain: "secret.redacted".to_string(),
            });
        }
        let val = self.get_kv(key, "");
        Ok(redact_sensitive_text(&val, &[]))
    }
}

#[cfg(test)]
#[path = "config_tests.rs"]
mod config_tests;
