//! 转向灯闪烁脉冲防抖与低速 360 盲区侧视浮窗状态机。

use dicore_protocol::{
    AutoAction, BlindSpotCloseReason, BlindSpotSide, GearPosition, PowerMode, TurnSignalState,
    VehicleState,
};

use crate::rule::AutomationConfig;

/// 低速转向盲区侧视状态机（零堆分配确定性演进）。
#[derive(Debug, Default, Clone)]
pub struct TurnSignalBlindSpotFsm {
    /// 当前正在显示的盲区摄像头方向（`None` 表示未激活）。
    active_side: Option<BlindSpotSide>,
    /// 最近一次检测到有效左/右转向灯高电平脉冲的时间戳（ms）。
    last_pulse_ms: Option<u64>,
    /// 是否因超速已被安全锁抑制（需车速回落至回滞下限或转向灯彻底结束后才解除）。
    speed_suppressed: bool,
}

impl TurnSignalBlindSpotFsm {
    /// 创建全新的转向盲区状态机实例。
    pub fn new() -> Self {
        Self::default()
    }

    /// 查询当前是否处于盲区侧视激活状态。
    pub fn active_side(&self) -> Option<BlindSpotSide> {
        self.active_side
    }

    /// 根据当前车况快照与虚拟/物理时间戳演进状态机，输出需要执行的动作。
    pub fn evaluate(
        &mut self,
        state: &VehicleState,
        now_ms: u64,
        cfg: &AutomationConfig,
        out_actions: &mut Vec<AutoAction>,
    ) {
        // 1. 驻车 P 挡、R 倒车挡（已有原生倒车影像）或 STR 休眠/下电时，立即退出侧视浮窗
        if matches!(state.power_mode, PowerMode::Off | PowerMode::StrSleep)
            || matches!(state.gear, GearPosition::Park | GearPosition::Reverse)
        {
            if self.active_side.take().is_some() {
                self.last_pulse_ms = None;
                self.speed_suppressed = false;
                out_actions.push(AutoAction::CloseBlindSpotCamera {
                    reason: BlindSpotCloseReason::VehicleParkedOrSleeping,
                });
            }
            return;
        }

        // 2. 车速超过安全上限（> 35.0 km/h）：零延迟强制解除盲区弹窗并置超速抑制锁
        if state.speed_kmh > cfg.blind_spot_max_speed_kmh {
            self.speed_suppressed = true;
            if self.active_side.take().is_some() {
                self.last_pulse_ms = None;
                out_actions.push(AutoAction::CloseBlindSpotCamera {
                    reason: BlindSpotCloseReason::SpeedExceededThreshold,
                });
            }
            return;
        }

        // 车速回落到回滞阈值以下时解除超速抑制锁
        if self.speed_suppressed && state.speed_kmh <= cfg.blind_spot_rearm_speed_kmh {
            self.speed_suppressed = false;
        }

        // 3. 解析当前转向灯脉冲信号
        let requested_side = match state.turn_signal {
            TurnSignalState::Left => Some(BlindSpotSide::Left),
            TurnSignalState::Right => Some(BlindSpotSide::Right),
            TurnSignalState::Off | TurnSignalState::Hazard => None,
        };

        match requested_side {
            Some(side) if !self.speed_suppressed => {
                // 收到有效转向高电平脉冲：刷新防抖基准时间戳
                self.last_pulse_ms = Some(now_ms);
                if self.active_side != Some(side) {
                    self.active_side = Some(side);
                    out_actions.push(AutoAction::OpenBlindSpotCamera { side });
                }
            }
            _ => {
                // 信号处于脉冲低电平间隙（0）或双闪：仅当持续静默 >= turn_signal_debounce_ms 才关闭
                if self.active_side.is_some() {
                    let expired = self
                        .last_pulse_ms
                        .map(|last| now_ms.saturating_sub(last) >= cfg.turn_signal_debounce_ms)
                        .unwrap_or(true);
                    if expired {
                        self.active_side = None;
                        self.last_pulse_ms = None;
                        out_actions.push(AutoAction::CloseBlindSpotCamera {
                            reason: BlindSpotCloseReason::TurnSignalEnded,
                        });
                    }
                }
            }
        }
    }
}
