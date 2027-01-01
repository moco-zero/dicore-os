//! `dicore-bus`：比亚迪车况特征信号总线子系统门面。
//!
//! 本文件严格遵循极简门面（Facade-Only）原则，仅包含模块挂载与公共类型重导出。

#![deny(clippy::unwrap_used)]
#![cfg_attr(not(test), deny(clippy::expect_used))]

pub use dicore_protocol::DICORE_PROTOCOL_VERSION;
