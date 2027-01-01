//! 增量状态快照（`StateDiff`）与跨层微内核事件契约。

use serde::{Deserialize, Serialize};

use crate::command::AutoAction;
use crate::vehicle::{
    AcState, DoorHoodState, GearPosition, MediaTrackState, PowerMode, TirePressureState,
    TurnSignalState, VehicleState,
};

/// 跨 JNI 向 Android UI 推送的合并增量状态快照（仅序列化发生变化的脏字段）。
#[derive(Debug, Default, Clone, PartialEq, Serialize, Deserialize)]
pub struct StateDiff {
    /// 车速变化值。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub speed_kmh: Option<f64>,
    /// 挡位变化值。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub gear: Option<GearPosition>,
    /// 电量 SOC 变化值。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub soc_percent: Option<f64>,
    /// 纯电续航变化值。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub ev_range_km: Option<u32>,
    /// 综合续航变化值。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub total_range_km: Option<u32>,
    /// 四轮胎压变化值。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub tire_pressure: Option<TirePressureState>,
    /// 车内温度变化值。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub cabin_temp_c: Option<f64>,
    /// 车外温度变化值。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub outside_temp_c: Option<f64>,
    /// 空调状态变化值。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub ac_state: Option<AcState>,
    /// 转向灯状态变化值。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub turn_signal: Option<TurnSignalState>,
    /// 车门与舱盖变化值。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub doors: Option<DoorHoodState>,
    /// 电源/休眠状态变化值。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub power_mode: Option<PowerMode>,
    /// 媒体歌词卡片变化值。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub media: Option<MediaTrackState>,
    /// 本次增量快照生成时间戳（ms）。
    pub timestamp_ms: u64,
}

impl StateDiff {
    /// 对比前后两个车辆状态树快照，仅提取发生实质变化的脏字段。
    /// 若全部业务字段均相等，则返回 `None` 以彻底杜绝冗余跨 JNI UI 刷新。
    pub fn between(prev: &VehicleState, curr: &VehicleState, emit_ts_ms: u64) -> Option<Self> {
        let diff = Self {
            speed_kmh: ((prev.speed_kmh - curr.speed_kmh).abs() > 1e-4).then_some(curr.speed_kmh),
            gear: (prev.gear != curr.gear).then_some(curr.gear),
            soc_percent: ((prev.soc_percent - curr.soc_percent).abs() > 1e-4)
                .then_some(curr.soc_percent),
            ev_range_km: (prev.ev_range_km != curr.ev_range_km).then_some(curr.ev_range_km),
            total_range_km: (prev.total_range_km != curr.total_range_km)
                .then_some(curr.total_range_km),
            tire_pressure: (prev.tire_pressure != curr.tire_pressure).then_some(curr.tire_pressure),
            cabin_temp_c: ((prev.cabin_temp_c - curr.cabin_temp_c).abs() > 1e-4)
                .then_some(curr.cabin_temp_c),
            outside_temp_c: ((prev.outside_temp_c - curr.outside_temp_c).abs() > 1e-4)
                .then_some(curr.outside_temp_c),
            ac_state: (prev.ac_state != curr.ac_state).then(|| curr.ac_state.clone()),
            turn_signal: (prev.turn_signal != curr.turn_signal).then_some(curr.turn_signal),
            doors: (prev.doors != curr.doors).then_some(curr.doors),
            power_mode: (prev.power_mode != curr.power_mode).then_some(curr.power_mode),
            media: (prev.media != curr.media).then(|| curr.media.clone()),
            timestamp_ms: emit_ts_ms,
        };

        if diff.is_empty() {
            None
        } else {
            Some(diff)
        }
    }

    /// 判断当前增量快照是否为空（即无任何业务字段发生变更）。
    pub fn is_empty(&self) -> bool {
        self.speed_kmh.is_none()
            && self.gear.is_none()
            && self.soc_percent.is_none()
            && self.ev_range_km.is_none()
            && self.total_range_km.is_none()
            && self.tire_pressure.is_none()
            && self.cabin_temp_c.is_none()
            && self.outside_temp_c.is_none()
            && self.ac_state.is_none()
            && self.turn_signal.is_none()
            && self.doors.is_none()
            && self.power_mode.is_none()
            && self.media.is_none()
    }
}

/// 跨层传递的微内核复合事件帧（同时携带合并后的增量状态与自动化联动指令列表）。
#[derive(Debug, Default, Clone, PartialEq, Serialize, Deserialize)]
pub struct KernelEvent {
    /// 可选的合并增量车况快照。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub state_diff: Option<StateDiff>,
    /// 本周期触发的自动化联动动作序列。
    pub actions: Vec<AutoAction>,
    /// 当前是否处于零待机功耗挂起状态。
    pub standby_suspended: bool,
}

#[cfg(test)]
#[path = "protocol_tests.rs"]
mod tests;
