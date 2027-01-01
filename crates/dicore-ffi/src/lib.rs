//! `dicore-ffi`：Android JNI 唯一跨语言安全出口门面（产出 `libdicore_jni.so`）。
//!
//! 本文件严格遵循极简门面（Facade-Only）原则，仅包含子模块声明与对外公共类型重导出。

#![deny(clippy::unwrap_used)]
#![cfg_attr(not(test), deny(clippy::expect_used))]

pub mod guard;
pub mod jni_api;
pub mod runtime;

pub use dicore_protocol::DICORE_PROTOCOL_VERSION;
pub use guard::{run_guarded_json, trigger_controlled_panic_json, FfiEnvelope};
pub use runtime::{DiCoreRuntime, KernelInitOptions, PluginCommandEnvelope};
