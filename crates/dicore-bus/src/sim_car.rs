//! 100% 兼容原版 `SimCar.java` 的车辆仿真状态机与 `sim_car.json` 原子持久化管理器。

use std::fs::{self, File};
use std::io::Write;
use std::path::{Path, PathBuf};

use dicore_protocol::{DiCoreError, TelemetrySnapshot};
use serde_json::Value;

use crate::coerce::coerce_and_apply;

/// 车辆仿真状态与持久化管理器（跨桌面重启与 `SimDebugReceiver` 广播共享 `files/sim_car.json`）。
#[derive(Debug, Clone)]
pub struct SimCar {
    /// 当前生效的标准全量遥测快照。
    snapshot: TelemetrySnapshot,
    /// 可选磁盘持久化文件路径（如 `<filesDir>/sim_car.json`）。
    storage_path: Option<PathBuf>,
}

impl Default for SimCar {
    fn default() -> Self {
        Self::new()
    }
}

impl SimCar {
    /// 创建纯内存默认仿真车辆实例（45+ 字段默认值与 `SimCar.defaults()` 完全一致）。
    pub fn new() -> Self {
        Self {
            snapshot: TelemetrySnapshot::default(),
            storage_path: None,
        }
    }

    /// 绑定 `sim_car.json` 持久化路径；若文件存在则加载并经 `coerce` 清洗合并，否则使用默认值。
    pub fn load_or_default(path: impl Into<PathBuf>) -> Self {
        let path_buf = path.into();
        let mut car = Self {
            snapshot: TelemetrySnapshot::default(),
            storage_path: Some(path_buf.clone()),
        };
        if let Ok(raw_text) = fs::read_to_string(&path_buf) {
            if let Ok(val) = serde_json::from_str::<Value>(&raw_text) {
                let _ = car.patch_in_memory(&val);
            }
        }
        car
    }

    /// 更新或绑定持久化文件路径。
    pub fn set_storage_path(&mut self, path: impl Into<PathBuf>) {
        let p = path.into();
        if p.is_file() {
            if let Ok(raw_text) = fs::read_to_string(&p) {
                if let Ok(val) = serde_json::from_str::<Value>(&raw_text) {
                    let _ = self.patch_in_memory(&val);
                }
            }
        }
        self.storage_path = Some(p);
    }

    /// 获取当前完整车况快照只读引用。
    pub fn snapshot(&self) -> &TelemetrySnapshot {
        &self.snapshot
    }

    /// 获取当前完整车况快照可变引用。
    pub fn snapshot_mut(&mut self) -> &mut TelemetrySnapshot {
        &mut self.snapshot
    }

    /// 恢复出厂默认仿真状态并立即原子落盘。
    pub fn reset(&mut self) -> Result<(), DiCoreError> {
        let keep_features = self.snapshot.feature_count;
        let keep_trip_id = self.snapshot.trip_id.clone();
        self.snapshot = TelemetrySnapshot::default();
        self.snapshot.feature_count = keep_features;
        self.snapshot.trip_id = keep_trip_id;
        self.save_if_bound()
    }

    /// 批量应用 JSON 补丁对象（如 `SimDebugReceiver --es state '{"speed":68,"gear":"D"}'`）并原子落盘。
    pub fn patch_json(&mut self, patch: &Value) -> Result<usize, DiCoreError> {
        let updated = self.patch_in_memory(patch);
        if updated > 0 {
            self.save_if_bound()?;
        }
        Ok(updated)
    }

    /// 按单字段名与字符串原始值更新仿真状态（如 `SimDebugReceiver --es key speed --es value 80`）。
    pub fn set_key_str(&mut self, key: &str, raw_value: &str) -> Result<bool, DiCoreError> {
        let val = Value::String(raw_value.to_string());
        let ok = coerce_and_apply(&mut self.snapshot, key, &val);
        if ok {
            self.save_if_bound()?;
        }
        Ok(ok)
    }

    /// 将当前仿真车况通过 `.tmp` 临时文件 + `sync_all` + `rename` 原子持久化至磁盘。
    pub fn save_to_path(&self, path: &Path) -> Result<(), DiCoreError> {
        if let Some(parent) = path.parent() {
            fs::create_dir_all(parent).map_err(|e| DiCoreError::IoFailure {
                reason: format!("创建仿真状态目录失败: {e}"),
            })?;
        }
        let tmp_path = path.with_extension("json.tmp");
        let payload =
            serde_json::to_vec_pretty(&self.snapshot).map_err(|e| DiCoreError::InvalidPayload {
                reason: format!("序列化 sim_car.json 失败: {e}"),
            })?;

        let mut file = File::create(&tmp_path).map_err(|e| DiCoreError::IoFailure {
            reason: format!("创建临时文件失败: {e}"),
        })?;
        file.write_all(&payload)
            .and_then(|()| file.sync_all())
            .map_err(|e| DiCoreError::IoFailure {
                reason: format!("写入并同步 sim_car.json.tmp 失败: {e}"),
            })?;
        drop(file);

        if fs::rename(&tmp_path, path).is_err() {
            let _ = fs::remove_file(path);
            fs::rename(&tmp_path, path).map_err(|e| DiCoreError::IoFailure {
                reason: format!("原子替换 sim_car.json 失败: {e}"),
            })?;
        }
        Ok(())
    }

    /// 若已绑定持久化路径则自动原子保存。
    pub fn save_if_bound(&self) -> Result<(), DiCoreError> {
        if let Some(ref p) = self.storage_path {
            self.save_to_path(p)?;
        }
        Ok(())
    }

    fn patch_in_memory(&mut self, patch: &Value) -> usize {
        let Some(obj) = patch.as_object() else {
            return 0;
        };
        let mut count = 0;
        for (k, v) in obj {
            if coerce_and_apply(&mut self.snapshot, k, v) {
                count += 1;
            }
        }
        count
    }
}

#[cfg(test)]
#[path = "telemetry_tests.rs"]
mod telemetry_tests;
