//! `dicore-bus`：比亚迪车况特征信号总线子系统门面。
//!
//! 本文件严格遵循极简门面（Facade-Only）原则，仅包含子模块声明与对外公共类型重导出。

#![deny(clippy::unwrap_used)]
#![cfg_attr(not(test), deny(clippy::expect_used))]

pub mod mock_engine;
pub mod sanitizer;
pub mod source;
pub mod state_tree;
pub mod throttler;

pub use dicore_protocol::DICORE_PROTOCOL_VERSION;
pub use mock_engine::MockVehicleEngine;
pub use sanitizer::{
    BydSignalSanitizer, CachedSignalKind, SanitizedValue, BYD_SENTINEL_INVALID,
    BYD_SENTINEL_TYPE_MISMATCH, BYD_SENTINEL_UNINSTALLED,
};
pub use source::{RawBusProbe, SignalSource};
pub use state_tree::VehicleStateTree;
pub use throttler::{CoalescedThrottler, VehicleBus, DEFAULT_THROTTLE_WINDOW_MS};
