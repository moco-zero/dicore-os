//! `dicore-auto`：虚拟时钟驱动的零 GC 条件联动状态机子系统门面。
//!
//! 本文件严格遵循极简门面（Facade-Only）原则，仅包含子模块声明与对外公共类型重导出。

#![deny(clippy::unwrap_used)]
#![cfg_attr(not(test), deny(clippy::expect_used))]

pub mod cabin_assist;
pub mod clock;
pub mod engine;
pub mod rule;
pub mod turn_signal;

pub use cabin_assist::CabinAssistProcessor;
pub use clock::{Clock, SystemClock, VirtualClock};
pub use dicore_protocol::DICORE_PROTOCOL_VERSION;
pub use engine::{validate_whitelisted_write, AutomationEngine};
pub use rule::AutomationConfig;
pub use turn_signal::TurnSignalBlindSpotFsm;
