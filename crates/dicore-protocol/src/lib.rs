//! `dicore-protocol`：DiCore 跨语言领域模型与核心契约门面。
//!
//! 本文件严格遵循极简门面（Facade-Only）原则，仅包含模块挂载与公共类型重导出。

#![deny(clippy::unwrap_used)]
#![cfg_attr(not(test), deny(clippy::expect_used))]

pub mod error;

pub use error::{DiCoreError, DICORE_PROTOCOL_VERSION};
