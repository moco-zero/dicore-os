//! `dicore-bus`：比亚迪车况特征信号清洗解码、45+ 字段仿真持久化、特征索引检索、快捷车控与合并节流总线门面。
//!
//! 严格遵循极简门面（Facade-Only）架构规范：本文件仅做子模块声明与对外重导出，严禁编写业务逻辑或单元测试。

#![deny(clippy::unwrap_used)]

pub mod action_comfort;
pub mod actions;
pub mod coerce;
pub mod feature_index;
pub mod mock_engine;
pub mod sanitizer;
pub mod signals;
pub mod sim_car;
pub mod source;
pub mod state_tree;
pub mod throttler;
pub mod trip_meter;

pub use actions::execute_quick_action;
pub use coerce::coerce_and_apply;
pub use dicore_protocol::DICORE_PROTOCOL_VERSION;
pub use feature_index::FeatureIndex;
pub use mock_engine::MockVehicleEngine;
pub use sanitizer::{
    BydSignalSanitizer, CachedSignalKind, SanitizedValue, BYD_SENTINEL_INVALID,
    BYD_SENTINEL_TYPE_MISMATCH, BYD_SENTINEL_UNINSTALLED,
};
pub use signals::{
    adapt_odometer, decode_float_signal, decode_int_signal, decode_wiper_state, encode_wind_mode,
    format_tyre_bar, is_signal_valid, is_valid_steering_angle, sanitize_steering_angle,
    AC_WIND_MODES,
};
pub use sim_car::SimCar;
pub use source::{RawBusProbe, SignalSource};
pub use state_tree::VehicleStateTree;
pub use throttler::{CoalescedThrottler, VehicleBus, DEFAULT_THROTTLE_WINDOW_MS};
pub use trip_meter::SessionTripMeter;
