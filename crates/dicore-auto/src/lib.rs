//! `dicore-auto`：虚拟时钟条件联动状态机、写特征白名单防火墙、LRC 逐行歌词解析与方控按键规则门面。
//!
//! 严格遵循极简门面（Facade-Only）架构规范：本文件仅做子模块声明与对外重导出，严禁编写业务逻辑或单元测试。

#![deny(clippy::unwrap_used)]

pub mod cabin_assist;
pub mod clock;
pub mod engine;
pub mod lrc_parser;
pub mod rule;
pub mod steering_keys;
pub mod turn_signal;

pub use cabin_assist::{
    CabinAssistProcessor, DmICabinLinkageAction, DmICabinLinkageInput, DmICabinLinkageTracker,
    SeasonalSeatMode,
};
pub use clock::{Clock, SystemClock, VirtualClock};
pub use dicore_protocol::DICORE_PROTOCOL_VERSION;
pub use engine::{validate_whitelisted_write, AutomationEngine};
pub use lrc_parser::{
    clean_track_title, compute_playback_position_ms, lyric_window_at, parse_lrc, LrcLine,
    LyricWindow,
};
pub use rule::AutomationConfig;
pub use steering_keys::{
    has_any_bound_action, resolve_bound_action, resolve_byd_steering_key, SteeringKeyMatch,
    SteeringKeySlot, BYD_VOLUME_ROLLER_PRESS_KEYCODE, DEFAULT_BYD_VOICE_KEYCODE,
    STEERING_DOUBLE_CLICK_MS, STEERING_LONG_PRESS_MS,
};
pub use turn_signal::TurnSignalBlindSpotFsm;
