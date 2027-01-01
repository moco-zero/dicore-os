//! 座舱舒适与安全辅助联动处理器（挂 R 挡/开门自动降音、高温座椅通风、STR 休眠待机联动）。

use dicore_protocol::{AutoAction, GearPosition, PowerMode, VehicleState, VolumeDuckReason};

use crate::rule::AutomationConfig;

/// 座舱辅助联动状态跟踪器。
#[derive(Debug, Default, Clone)]
pub struct CabinAssistProcessor {
    /// 当前媒体音量是否处于临时压低状态。
    volume_ducked: bool,
    /// 当前自动座椅通风是否已激活。
    auto_vent_active: bool,
    /// 当前是否已发出 STR 低功耗待机挂起动作。
    in_str_standby: bool,
}

impl CabinAssistProcessor {
    /// 创建全新的座舱辅助处理器实例。
    pub fn new() -> Self {
        Self::default()
    }

    /// 根据当前车辆状态演进座舱联动规则，将触发动作写入 `out_actions`。
    pub fn evaluate(
        &mut self,
        state: &VehicleState,
        cfg: &AutomationConfig,
        out_actions: &mut Vec<AutoAction>,
    ) {
        // 1. STR 浅休眠生命周期联动：一旦进入 StrSleep 立即发出待机挂起动作并归位恢复状态
        if state.power_mode == PowerMode::StrSleep {
            if self.volume_ducked {
                self.volume_ducked = false;
                out_actions.push(AutoAction::RestoreMediaVolume);
            }
            if !self.in_str_standby {
                self.in_str_standby = true;
                out_actions.push(AutoAction::EnterLowPowerStandby);
            }
            return;
        }
        self.in_str_standby = false;

        // 2. 挂 R 倒车挡或开启车门时自动压低媒体音量，退出 R 挡且车门全关时恢复音量
        let duck_reason = if state.gear == GearPosition::Reverse {
            Some(VolumeDuckReason::ReverseGearEngaged)
        } else if state.doors.any_open() {
            Some(VolumeDuckReason::DoorOpened)
        } else {
            None
        };

        match duck_reason {
            Some(reason) if !self.volume_ducked => {
                self.volume_ducked = true;
                out_actions.push(AutoAction::DuckMediaVolume {
                    target_percent: cfg.duck_media_volume_percent,
                    reason,
                });
            }
            None if self.volume_ducked => {
                self.volume_ducked = false;
                out_actions.push(AutoAction::RestoreMediaVolume);
            }
            _ => {}
        }

        // 3. 高温座舱自动开启主驾座椅通风（仅在正常上电且温度高于阈值时触发一次）
        if state.power_mode == PowerMode::On {
            if !self.auto_vent_active && state.cabin_temp_c >= cfg.auto_seat_vent_cabin_temp_c {
                self.auto_vent_active = true;
                out_actions.push(AutoAction::SetSeatVentilation { level: 2 });
            } else if self.auto_vent_active
                && state.cabin_temp_c <= (cfg.auto_seat_vent_cabin_temp_c - 3.0)
            {
                self.auto_vent_active = false;
                out_actions.push(AutoAction::SetSeatVentilation { level: 0 });
            }
        }
    }
}
