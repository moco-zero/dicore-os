//! 后台遥测轮询增量短路协调器：无语义变更时直接短路返回 `None`，消除主线程 `post`、WebView 注入与重复 JSON 解析。

use dicore_bus::coerce_and_apply;
use dicore_protocol::DiCoreError;
use serde_json::Value;

use crate::runtime::DiCoreRuntime;

/// 单次遥测增量采样判定产出帧。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TelemetryDeltaFrame {
    /// 已序列化的完整标准 `car.telemetry` JSON 字符串。
    pub telemetry_json: String,
    /// 本帧是否同时触发了 `car.peripherals` 低频外设摘要变化。
    pub peripheral_changed: bool,
}

/// 将可选增量遥测帧编码为极简跨 JNI 零二次解析传输格式：
/// - `None`（无语义变化）-> `""`（空字符串，Kotlin 侧直接短路返回 `null`）；
/// - `Some` -> `"1\n<json>"`（外设同时变化）或 `"0\n<json>"`（仅主遥测变化）。
pub fn encode_delta_wire(frame: Option<TelemetryDeltaFrame>) -> String {
    match frame {
        None => String::new(),
        Some(f) => {
            let flag = if f.peripheral_changed { '1' } else { '0' };
            let mut out = String::with_capacity(f.telemetry_json.len() + 2);
            out.push(flag);
            out.push('\n');
            out.push_str(&f.telemetry_json);
            out
        }
    }
}

impl DiCoreRuntime {
    /// 刷新当前快照时间戳与会话秒数，若较上次推送发生语义变化（或 `force == true`）则产出序列化增量帧。
    pub fn poll_telemetry_delta(
        &mut self,
        force: bool,
    ) -> Result<Option<TelemetryDeltaFrame>, DiCoreError> {
        let now = self.now_system_ms();
        let boot = self
            .sim_car
            .snapshot()
            .trip_id
            .parse::<u64>()
            .unwrap_or(now);
        let feat_count = self.feature_index.len();
        {
            let snap = self.sim_car.snapshot_mut();
            snap.ts = now;
            snap.trip_seconds = now.saturating_sub(boot) / 1000;
            snap.feature_count = feat_count;
        }
        self.build_delta_from_current_snapshot(force)
    }

    /// 合并真车 `auto` 服务反射采样补丁并推进会话行程计，仅在发生语义变化（或 `force == true`）时产出增量帧。
    pub fn apply_real_signals_patch_delta(
        &mut self,
        patch: &Value,
        force: bool,
    ) -> Result<Option<TelemetryDeltaFrame>, DiCoreError> {
        self.merge_real_signals_patch(patch);
        self.build_delta_from_current_snapshot(force)
    }

    /// 将真车批量采样 JSON 补丁合并入运行时快照并计算会话里程/电耗/油耗。
    pub(crate) fn merge_real_signals_patch(&mut self, patch: &Value) {
        let now = self.now_system_ms();
        let ev_cap = self
            .kv_store
            .get_kv("car.ev_capacity", "18.3")
            .parse::<f64>()
            .unwrap_or(18.3);
        let fuel_cap = self
            .kv_store
            .get_kv("car.fuel_capacity", "48")
            .parse::<f64>()
            .unwrap_or(48.0);
        let mut has_explicit_channel = false;
        let mut has_explicit_access = false;
        let mut has_explicit_restricted = false;
        if let Some(obj) = patch.as_object() {
            has_explicit_channel = obj.contains_key("controlChannel");
            has_explicit_access = obj.contains_key("controlAccess");
            has_explicit_restricted = obj.contains_key("controlRestricted");
            for (k, v) in obj {
                let snap = self.sim_car.snapshot_mut();
                if coerce_and_apply(snap, k, v) {
                    snap.mark_real_field_observed(k);
                }
            }
        }
        let feat_count = self.feature_index.len();
        let snap = self.sim_car.snapshot_mut();
        snap.byd_sdk = true;
        if !has_explicit_channel {
            snap.control_channel = "SDK".to_string();
        }
        if !has_explicit_access {
            snap.derive_real_control_access();
        }
        if !has_explicit_restricted {
            snap.control_restricted = snap.control_access.is_all_restricted();
        }
        snap.feature_count = feat_count;
        self.trip_meter
            .apply_to_real_snapshot(snap, now, ev_cap, fuel_cap);
    }

    fn build_delta_from_current_snapshot(
        &mut self,
        force: bool,
    ) -> Result<Option<TelemetryDeltaFrame>, DiCoreError> {
        let current = self.sim_car.snapshot();
        if !force {
            if let Some(ref prev) = self.last_pushed_telemetry {
                if prev.semantic_fingerprint() == current.semantic_fingerprint()
                    && prev.semantically_eq(current)
                {
                    return Ok(None);
                }
            }
        }

        let periph_sig = current.peripheral_signature();
        let peripheral_changed = force && self.last_pushed_peripheral_sig.is_empty()
            || periph_sig != self.last_pushed_peripheral_sig;
        if peripheral_changed {
            self.last_pushed_peripheral_sig = periph_sig;
        }

        let json_str = current.to_frontend_json_string()?;
        self.last_pushed_telemetry = Some(current.clone());

        Ok(Some(TelemetryDeltaFrame {
            telemetry_json: json_str,
            peripheral_changed,
        }))
    }
}
