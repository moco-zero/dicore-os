//! 车况条件联动规则参数、转向灯脉冲防抖时间窗与车速安全阈值定义。

use serde::{Deserialize, Serialize};

/// 自动化联动状态机核心阈值与时间窗口配置。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct AutomationConfig {
    /// 比亚迪转向灯闪烁脉冲防抖保持窗口（ms）。
    /// 比亚迪转向灯在点亮期间以约 400ms 周期在 `2/0` 或 `4/0` 之间跳变，
    /// 设定 1200ms 保持窗口可彻底消除 360 全景盲区画面反复开关抽搐。
    pub turn_signal_debounce_ms: u64,

    /// 允许触发与维持低速 360 盲区侧视影像的最高安全车速阈值（km/h，默认 35.0）。
    pub blind_spot_max_speed_kmh: f64,

    /// 超速自动解除盲区侧视后，允许重新激活的车速回滞下限（km/h，默认 32.0）。
    pub blind_spot_rearm_speed_kmh: f64,

    /// 挂 R 倒车挡或开启车门时临时压低媒体音量的目标百分比（0 ~ 100，默认 20%）。
    pub duck_media_volume_percent: u8,

    /// 自动触发主驾座椅通风辅助的座舱高温阈值（℃，默认 30.0℃）。
    pub auto_seat_vent_cabin_temp_c: f64,
}

impl Default for AutomationConfig {
    fn default() -> Self {
        Self {
            turn_signal_debounce_ms: 1_200,
            blind_spot_max_speed_kmh: 35.0,
            blind_spot_rearm_speed_kmh: 32.0,
            duck_media_volume_percent: 20,
            auto_seat_vent_cabin_temp_c: 30.0,
        }
    }
}
