//! `dicore-ffi`：按领域拆分的 JNI 跨语言安全桥接门面（100% 包裹 `catch_unwind` 防崩溃，产出 `libdicore_jni.so`）。
//!
//! 严格遵循极简门面（Facade-Only）架构规范：本文件仅做子模块声明与对外重导出，严禁编写业务逻辑或单元测试。

#![deny(clippy::unwrap_used)]

pub mod adb_keystore_signer;
pub mod guard;
pub mod jni_adb;
pub mod jni_api;
pub mod jni_bus;
pub mod jni_config;
pub mod jni_ota;
pub mod jni_plugin;
pub mod jni_plugin_manage;
pub mod runtime;
pub mod telemetry_delta;

pub use dicore_protocol::DICORE_PROTOCOL_VERSION;
pub use guard::{
    into_jstring, read_jstring, run_guarded_direct_json, run_guarded_json, run_guarded_raw_string,
    trigger_controlled_panic_json, FfiEnvelope,
};
pub use runtime::{with_global_runtime, DiCoreRuntime, KernelInitOptions, PluginCommandEnvelope};
pub use telemetry_delta::{encode_delta_wire, TelemetryDeltaFrame};
