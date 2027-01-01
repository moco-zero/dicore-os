//! 车辆实时状态树存储与纯净字段级更新子模块。

use dicore_protocol::{BydFeatureId, MediaTrackState, VehicleState};

use crate::sanitizer::SanitizedValue;

/// 封装车辆实时全量状态树与累计有效变更修订号。
#[derive(Debug, Clone)]
pub struct VehicleStateTree {
    /// 当前最新清洗后的车况状态。
    current: VehicleState,
    /// 状态树累计有效修订代数（仅在字段发生真实改变时递增）。
    revision: u64,
}

impl Default for VehicleStateTree {
    fn default() -> Self {
        Self::new()
    }
}

impl VehicleStateTree {
    /// 创建默认初始车况状态树。
    pub fn new() -> Self {
        Self {
            current: VehicleState::default(),
            revision: 0,
        }
    }

    /// 获取当前车辆状态只读引用。
    pub fn snapshot(&self) -> &VehicleState {
        &self.current
    }

    /// 获取状态树累计发生有效变更的代数。
    pub fn revision(&self) -> u64 {
        self.revision
    }

    /// 更新桌面右侧卡片的媒体曲目与同步歌词状态。
    pub fn apply_media_track(&mut self, media: MediaTrackState, now_ms: u64) -> bool {
        if self.current.media == media {
            return false;
        }
        self.current.media = media;
        self.current.timestamp_ms = now_ms;
        self.revision = self.revision.saturating_add(1);
        true
    }

    /// 将经 [`crate::sanitizer::BydSignalSanitizer`] 清洗后的强类型值写入对应字段。
    /// 返回该字段是否发生了实质性数值变化。
    pub fn apply_sanitized(
        &mut self,
        feature: BydFeatureId,
        value: SanitizedValue,
        now_ms: u64,
    ) -> bool {
        let before = self.current.clone();
        match (feature, value) {
            (BydFeatureId::VehicleSpeed, SanitizedValue::SpeedKmh(v)) => {
                self.current.speed_kmh = v;
            }
            (BydFeatureId::GearboxLevel, SanitizedValue::Gear(g)) => {
                self.current.gear = g;
            }
            (BydFeatureId::BatterySoc, SanitizedValue::SocPercent(s)) => {
                self.current.soc_percent = s;
            }
            (BydFeatureId::EvRangeKm, SanitizedValue::RangeKm(r)) => {
                self.current.ev_range_km = r;
            }
            (BydFeatureId::TotalRangeKm, SanitizedValue::RangeKm(r)) => {
                self.current.total_range_km = r;
            }
            (BydFeatureId::TirePressureFrontLeft, SanitizedValue::TirePressureKpa(p)) => {
                self.current.tire_pressure.front_left_kpa = p;
            }
            (BydFeatureId::TirePressureFrontRight, SanitizedValue::TirePressureKpa(p)) => {
                self.current.tire_pressure.front_right_kpa = p;
            }
            (BydFeatureId::TirePressureRearLeft, SanitizedValue::TirePressureKpa(p)) => {
                self.current.tire_pressure.rear_left_kpa = p;
            }
            (BydFeatureId::TirePressureRearRight, SanitizedValue::TirePressureKpa(p)) => {
                self.current.tire_pressure.rear_right_kpa = p;
            }
            (BydFeatureId::CabinTemp, SanitizedValue::TemperatureC(t)) => {
                self.current.cabin_temp_c = t;
            }
            (BydFeatureId::OutsideTemp, SanitizedValue::TemperatureC(t)) => {
                self.current.outside_temp_c = t;
            }
            (BydFeatureId::AcPowerSwitch, SanitizedValue::Switch(on)) => {
                self.current.ac_state.power_on = on;
            }
            (BydFeatureId::AcTargetTemp, SanitizedValue::TemperatureC(t)) => {
                self.current.ac_state.target_temp_c = t;
            }
            (BydFeatureId::AcFanLevel, SanitizedValue::FanLevel(lvl)) => {
                self.current.ac_state.fan_level = lvl;
            }
            (BydFeatureId::AcAutoMode, SanitizedValue::Switch(auto_on)) => {
                self.current.ac_state.auto_mode = auto_on;
            }
            (BydFeatureId::TurnIndicator, SanitizedValue::TurnSignal(sig)) => {
                self.current.turn_signal = sig;
            }
            (BydFeatureId::DoorFrontLeft, SanitizedValue::Switch(open)) => {
                self.current.doors.front_left_open = open;
            }
            (BydFeatureId::DoorFrontRight, SanitizedValue::Switch(open)) => {
                self.current.doors.front_right_open = open;
            }
            (BydFeatureId::DoorRearLeft, SanitizedValue::Switch(open)) => {
                self.current.doors.rear_left_open = open;
            }
            (BydFeatureId::DoorRearRight, SanitizedValue::Switch(open)) => {
                self.current.doors.rear_right_open = open;
            }
            (BydFeatureId::TrunkDoor, SanitizedValue::Switch(open)) => {
                self.current.doors.trunk_open = open;
            }
            (BydFeatureId::HoodDoor, SanitizedValue::Switch(open)) => {
                self.current.doors.hood_open = open;
            }
            (BydFeatureId::PowerLifecycle, SanitizedValue::Power(mode)) => {
                self.current.power_mode = mode;
            }
            (_, SanitizedValue::AssistAck) => {}
            _ => return false,
        }

        self.current.timestamp_ms = now_ms;
        let changed = before != self.current;
        if changed {
            self.revision = self.revision.saturating_add(1);
        }
        changed
    }
}
