//! 座舱舒适与安全辅助联动处理器（宋PLUS DM-i 冬夏上车座椅温控、挂 R 挡/开门自动降音、P 挡解带未关窗提醒、STR 休眠待机联动）。

use dicore_protocol::{AutoAction, GearPosition, PowerMode, VehicleState, VolumeDuckReason};
use serde::{Deserialize, Serialize};

use crate::rule::AutomationConfig;

/// 冬夏上车自动座椅温控运行模式。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum SeasonalSeatMode {
    /// 冬季低温（`<= 10℃`）主驾座椅加热模式。
    Heating,
    /// 夏季高温（`>= 30℃`）主驾座椅通风模式。
    Ventilation,
}

/// 宋PLUS DM-i 座舱智能舒适联动单拍输入观测快照。
#[derive(Debug, Clone, PartialEq)]
pub struct DmICabinLinkageInput<'a> {
    /// 当前单调时钟毫秒数。
    pub now_ms: u64,
    /// 是否开启「冬夏上车自动座椅温控」（`linkage.seasonal_seat_auto`）。
    pub seasonal_seat_enabled: bool,
    /// 是否开启「挂 R 挡倒车自动压低音乐音量」（`linkage.r_gear_duck_vol`）。
    pub r_gear_duck_enabled: bool,
    /// 是否开启「挂 P 挡解安全带未关窗提醒」（`linkage.p_window_alert`）。
    pub p_window_alert_enabled: bool,
    /// 真实已观测的车内温度（℃，未读到时为 `None`）。
    pub inner_temp_c: Option<f64>,
    /// 真实已观测的主驾座椅加热挡位（`0..=3`）。
    pub driver_seat_heat: Option<u8>,
    /// 真实已观测的主驾座椅通风挡位（`0..=3`）。
    pub driver_seat_vent: Option<u8>,
    /// 真实已观测的当前挡位字符串（`"P"` / `"R"` / `"N"` / `"D"`）。
    pub gear: Option<&'a str>,
    /// 当前是否存在开门降音激活（若车门开启降音中，退出 R 挡暂不提前拉高音量）。
    pub door_duck_active: bool,
    /// 真实已观测的主驾安全带系紧状态（`true` = 已系，`false` = 未系/解开）。
    pub driver_belt: Option<bool>,
    /// 真实已观测的四窗是否存在任一车窗开度 `> 0`。
    pub any_window_open: Option<bool>,
    /// 当前系统 `STREAM_MUSIC` 媒体音量值。
    pub current_music_vol: i32,
}

/// 宋PLUS DM-i 座舱联动包输出的确定性动作指令。
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub enum DmICabinLinkageAction {
    /// 自动调节主驾座椅加热挡位。
    SetDriverSeatHeat {
        /// 目标挡位（2 挡启动，15 分钟后自动降为 1 挡）。
        level: u8,
        /// 写入 `linkage.logs` 的中文说明。
        log_msg: String,
    },
    /// 自动调节主驾座椅通风挡位。
    SetDriverSeatVent {
        /// 目标挡位（2 挡启动，15 分钟后自动降为 1 挡）。
        level: u8,
        /// 写入 `linkage.logs` 的中文说明。
        log_msg: String,
    },
    /// 自动调节 `STREAM_MUSIC` 媒体音量（倒车压低至 `<= 3` 或退出 R 挡恢复原音量）。
    SetMusicVolume {
        /// 目标系统媒体音量。
        target_vol: i32,
        /// 写入 `linkage.logs` 的中文说明。
        log_msg: String,
    },
    /// 发出 P 挡解安全带未关窗提醒（Toast + TTS 语音播报）。
    AlertUnclosedWindow {
        /// 语音与弹窗提醒文案。
        message: String,
    },
}

/// 宋PLUS DM-i 冬夏座椅温控（15 分钟自动降挡 + 人工干预即退）、倒车降音与 P 挡未关窗提醒状态机。
#[derive(Debug, Default, Clone)]
pub struct DmICabinLinkageTracker {
    /// 本次上车冷启动会话是否已完成首次真实 `innerTemp` 判定。
    initial_temp_evaluated: bool,
    /// 当前激活的冬夏座椅自动温控模式。
    seat_mode: Option<SeasonalSeatMode>,
    /// 自动接管期望的座椅挡位。
    expected_seat_level: u8,
    /// 车机总线是否已回传确认首次自动设定的 2 挡状态。
    seat_echo_confirmed: bool,
    /// 自动座椅温控启动时刻（ms）。
    seat_started_at_ms: u64,
    /// 是否已完成满 15 分钟自动降为 1 挡。
    seat_stepped_down: bool,
    /// 车主是否手动调整过座椅挡位（一旦人工干预立即永久退出本会话自动接管）。
    seat_manual_overridden: bool,
    /// 当前是否处于 R 挡倒车降音生效期。
    r_gear_ducked: bool,
    /// 进入 R 挡前记录的原始 `STREAM_MUSIC` 音量。
    saved_pre_reverse_vol: i32,
    /// 进入 R 挡压低后的目标音量。
    ducked_target_vol: i32,
    /// 上一拍观测到的主驾安全带状态（用于检测 `true -> false` 解带边沿）。
    prev_driver_belt: Option<bool>,
    /// 最近一次发出未关窗语音提醒的单调时间戳（用于 60 秒防重复轰炸冷却）。
    last_window_alert_at_ms: Option<u64>,
}

impl DmICabinLinkageTracker {
    /// 冬夏自动座椅温控 2 挡降为 1 挡的时间窗（15 分钟 = 900,000 ms）。
    pub const SEAT_STEP_DOWN_DURATION_MS: u64 = 15 * 60 * 1_000;
    /// 未关窗提醒防重复轰炸冷却窗口（60 秒 = 60,000 ms）。
    pub const WINDOW_ALERT_COOLDOWN_MS: u64 = 60 * 1_000;
    /// 未关窗标准提醒文案。
    pub const UNCLOSED_WINDOW_ALERT_TEXT: &'static str = "请注意，检测到车窗尚未关严";

    /// 创建全新的宋PLUS DM-i 座舱联动跟踪器（对应一次冷启动上车会话）。
    pub fn new() -> Self {
        Self::default()
    }

    /// 查询当前冬夏座椅自动接管是否因车主手动调节而主动退出。
    pub fn is_seat_manual_overridden(&self) -> bool {
        self.seat_manual_overridden
    }

    /// 推进单拍真车遥测观测并返回触发的联动动作列表。
    pub fn evaluate_tick(
        &mut self,
        input: &DmICabinLinkageInput<'_>,
    ) -> Vec<DmICabinLinkageAction> {
        let mut actions = Vec::new();
        self.evaluate_seasonal_seat(input, &mut actions);
        self.evaluate_reverse_gear_duck(input, &mut actions);
        self.evaluate_park_unclosed_window(input, &mut actions, false);
        self.prev_driver_belt = input.driver_belt.or(self.prev_driver_belt);
        actions
    }

    /// 在整车下电熄火 / 宿主退后台前执行一次驻车未关窗兜底检查。
    pub fn evaluate_before_shutdown(
        &mut self,
        input: &DmICabinLinkageInput<'_>,
    ) -> Vec<DmICabinLinkageAction> {
        let mut actions = Vec::new();
        self.evaluate_park_unclosed_window(input, &mut actions, true);
        actions
    }

    fn evaluate_seasonal_seat(
        &mut self,
        input: &DmICabinLinkageInput<'_>,
        out: &mut Vec<DmICabinLinkageAction>,
    ) {
        if !input.seasonal_seat_enabled {
            return;
        }
        if !self.initial_temp_evaluated {
            if let Some(temp_c) = input.inner_temp_c {
                self.initial_temp_evaluated = true;
                if temp_c <= 10.0 {
                    self.seat_mode = Some(SeasonalSeatMode::Heating);
                    self.expected_seat_level = 2;
                    self.seat_echo_confirmed = input.driver_seat_heat == Some(2);
                    self.seat_started_at_ms = input.now_ms;
                    out.push(DmICabinLinkageAction::SetDriverSeatHeat {
                        level: 2,
                        log_msg: format!(
                            "冬夏温控 · 车内 {:.1}℃ (<=10℃)，自动开启主驾座椅加热 2 挡",
                            temp_c
                        ),
                    });
                } else if temp_c >= 30.0 {
                    self.seat_mode = Some(SeasonalSeatMode::Ventilation);
                    self.expected_seat_level = 2;
                    self.seat_echo_confirmed = input.driver_seat_vent == Some(2);
                    self.seat_started_at_ms = input.now_ms;
                    out.push(DmICabinLinkageAction::SetDriverSeatVent {
                        level: 2,
                        log_msg: format!(
                            "冬夏温控 · 车内 {:.1}℃ (>=30℃)，自动开启主驾座椅通风 2 挡",
                            temp_c
                        ),
                    });
                }
            }
            return;
        }

        if self.seat_manual_overridden || self.seat_stepped_down {
            return;
        }
        let Some(mode) = self.seat_mode else {
            return;
        };

        let observed_level = match mode {
            SeasonalSeatMode::Heating => input.driver_seat_heat,
            SeasonalSeatMode::Ventilation => input.driver_seat_vent,
        };
        if let Some(cur_lv) = observed_level {
            if cur_lv == self.expected_seat_level {
                self.seat_echo_confirmed = true;
            } else if self.seat_echo_confirmed
                || input.now_ms.saturating_sub(self.seat_started_at_ms) >= 3_000
            {
                // 车主手动修改了座椅挡位：立即退出自动接管，绝不违背人工意愿强行改挡
                self.seat_manual_overridden = true;
                self.seat_mode = None;
                return;
            }
        }

        if input.now_ms.saturating_sub(self.seat_started_at_ms) >= Self::SEAT_STEP_DOWN_DURATION_MS
        {
            self.seat_stepped_down = true;
            self.expected_seat_level = 1;
            match mode {
                SeasonalSeatMode::Heating => out.push(DmICabinLinkageAction::SetDriverSeatHeat {
                    level: 1,
                    log_msg: "冬夏温控 · 主驾座椅加热运行满 15 分钟，自动降为 1 挡".to_string(),
                }),
                SeasonalSeatMode::Ventilation => {
                    out.push(DmICabinLinkageAction::SetDriverSeatVent {
                        level: 1,
                        log_msg: "冬夏温控 · 主驾座椅通风运行满 15 分钟，自动降为 1 挡".to_string(),
                    })
                }
            }
        }
    }

    fn evaluate_reverse_gear_duck(
        &mut self,
        input: &DmICabinLinkageInput<'_>,
        out: &mut Vec<DmICabinLinkageAction>,
    ) {
        let Some(gear_raw) = input.gear else {
            return;
        };
        let gear = gear_raw.trim();
        if gear.is_empty() {
            return;
        }

        if gear.eq_ignore_ascii_case("R") {
            if input.r_gear_duck_enabled && !self.r_gear_ducked && input.current_music_vol > 0 {
                let target = input.current_music_vol.min(3);
                self.saved_pre_reverse_vol = input.current_music_vol;
                self.ducked_target_vol = target;
                self.r_gear_ducked = true;
                if target < input.current_music_vol {
                    out.push(DmICabinLinkageAction::SetMusicVolume {
                        target_vol: target,
                        log_msg: format!(
                            "倒车降音 · 挂入 R 挡压低媒体音量 ({} → {})",
                            input.current_music_vol, target
                        ),
                    });
                }
            }
        } else if self.r_gear_ducked && !input.door_duck_active {
            self.r_gear_ducked = false;
            let restore = self.saved_pre_reverse_vol;
            if restore > self.ducked_target_vol && input.current_music_vol == self.ducked_target_vol
            {
                out.push(DmICabinLinkageAction::SetMusicVolume {
                    target_vol: restore,
                    log_msg: format!("倒车降音 · 离开 R 挡平滑恢复媒体音量 ({})", restore),
                });
            }
        }
    }

    fn evaluate_park_unclosed_window(
        &mut self,
        input: &DmICabinLinkageInput<'_>,
        out: &mut Vec<DmICabinLinkageAction>,
        is_shutdown_edge: bool,
    ) {
        if !input.p_window_alert_enabled {
            return;
        }
        let is_park = input
            .gear
            .map(|g| g.trim().eq_ignore_ascii_case("P"))
            .unwrap_or(false);
        if !is_park || input.any_window_open != Some(true) {
            return;
        }
        let unbuckled_edge =
            self.prev_driver_belt == Some(true) && input.driver_belt == Some(false);
        if !unbuckled_edge && !is_shutdown_edge {
            return;
        }
        if let Some(last_ms) = self.last_window_alert_at_ms {
            if input.now_ms.saturating_sub(last_ms) < Self::WINDOW_ALERT_COOLDOWN_MS {
                return;
            }
        }
        self.last_window_alert_at_ms = Some(input.now_ms);
        out.push(DmICabinLinkageAction::AlertUnclosedWindow {
            message: Self::UNCLOSED_WINDOW_ALERT_TEXT.to_string(),
        });
    }
}

/// 座舱辅助联动状态跟踪器（原版 `VehicleState` 状态树引擎组件）。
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
