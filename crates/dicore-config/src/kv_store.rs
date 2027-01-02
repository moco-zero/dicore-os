//! 高性能原子持久化 KV 存储引擎（支撑 `CarOSNative.getKv/setKv` 及默认主题 `theme.slot="5"` 等开箱配置）。

use std::collections::BTreeMap;
use std::fs;
use std::path::PathBuf;
use std::sync::Arc;

use dicore_protocol::DiCoreError;

use crate::api_rules::{is_sensitive_kv_key, redact_sensitive_text};
use crate::kv_flusher::{KvWriteBehindFlusher, DEFAULT_KV_DEBOUNCE_MS};

/// 预置原版前端开箱即用默认 KV 键值表（当调用方传入空默认值或首次读取时兜底）。
const BUILTIN_KV_DEFAULTS: &[(&str, &str)] = &[
    ("theme.slot", "5"),
    ("ui.force_land", "true"),
    ("ui.auto_rotate_portrait_apps", "false"),
    ("ui.virtual_navbar", "1"),
    ("ui.anim_on", "true"),
    ("ui.light_delay", "true"),
    ("ui.compact_controls", "false"),
    ("overlay.global_capsule", "true"),
    ("launcher.boot", "false"),
    ("nav.auto_pip", "true"),
    ("music.auto_resume_boot", "false"),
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

/// 持久化 KV 键值存储管理器（内存 `0ms` 即时读写 + 后台 `800ms` 防抖合并原子落盘）。
#[derive(Debug, Clone)]
pub struct KvStore {
    entries: BTreeMap<String, String>,
    storage_path: Option<PathBuf>,
    flusher: Arc<KvWriteBehindFlusher>,
}

impl Default for KvStore {
    fn default() -> Self {
        Self::new()
    }
}

impl KvStore {
    /// 创建注入了默认主题与车况参数的内存 KV 存储实例（默认 `800ms` 异步防抖窗口）。
    pub fn new() -> Self {
        Self::with_debounce_ms(DEFAULT_KV_DEBOUNCE_MS)
    }

    /// 创建指定后台防抖落盘窗口毫秒数的 KV 存储实例。
    pub fn with_debounce_ms(debounce_ms: u64) -> Self {
        let mut entries = BTreeMap::new();
        for (k, v) in BUILTIN_KV_DEFAULTS {
            entries.insert((*k).to_string(), (*v).to_string());
        }
        Self {
            entries,
            storage_path: None,
            flusher: Arc::new(KvWriteBehindFlusher::new(debounce_ms)),
        }
    }

    /// 绑定磁盘 JSON 文件并加载用户已保存的键值覆盖默认项。
    pub fn load_or_default(path: impl Into<PathBuf>) -> Self {
        let p = path.into();
        let mut store = Self::new();
        store.set_storage_path(p);
        store
    }

    /// 设置持久化文件路径并合并磁盘已有数据（若此前已绑定旧路径则先同步刷盘旧挂起数据）。
    pub fn set_storage_path(&mut self, path: impl Into<PathBuf>) {
        let _ = self.flush_now();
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

    /// 写入指定键值：内存 `BTreeMap` 立即 `0ms` 更新生效，并交由后台单线程按 `800ms` 窗口防抖合并原子落盘。
    pub fn set_kv(&mut self, key: &str, value: &str) -> Result<(), DiCoreError> {
        let k = key.trim();
        if k.is_empty() {
            return Ok(());
        }
        self.entries.insert(k.to_string(), value.to_string());
        if let Some(ref path) = self.storage_path {
            self.flusher
                .schedule_flush(path.clone(), self.entries.clone())?;
        }
        Ok(())
    }

    /// 立即同步将所有挂起的防抖修改原子刷入磁盘（供 `MainActivity.onStop()` / `onDestroy()` 兜底调用）。
    pub fn flush_now(&self) -> Result<(), DiCoreError> {
        self.flusher.flush_now()
    }

    /// 返回当前落盘器累计执行磁盘原子写入的次数（供单元测试断言防抖合并效果）。
    pub fn flush_count(&self) -> u64 {
        self.flusher.flush_count()
    }

    /// 查询是否存在尚未完成磁盘写入的挂起 KV 变更。
    pub fn has_pending_flush(&self) -> bool {
        self.flusher.has_pending()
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
