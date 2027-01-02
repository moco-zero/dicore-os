//! `dicore-protocol`：DiCore 微内核跨模块通信契约、45+ 项标准车况模型、控制指令与统一错误门面。
//!
//! 严格遵循极简门面（Facade-Only）架构规范：本文件仅做子模块声明与重导出，严禁编写业务逻辑或单测。

#![deny(clippy::unwrap_used)]

pub mod command;
pub mod error;
pub mod event;
pub mod feature_id;
pub mod real_mask;
pub mod redaction;
pub mod rpc;
pub mod telemetry;
pub mod telemetry_fingerprint;
pub mod vehicle;

pub use command::{
    AutoAction, BlindSpotCloseReason, BlindSpotSide, ControlCommand, VolumeDuckReason,
};
pub use error::{DiCoreError, DICORE_PROTOCOL_VERSION};
pub use event::{KernelEvent, StateDiff};
pub use feature_id::{
    classify_feature_code, BydFeatureId, FeatureSafetyClass, FORBIDDEN_FEATURE_BRAKE_TORQUE,
    FORBIDDEN_FEATURE_POWERTRAIN_REQUEST, FORBIDDEN_FEATURE_STEERING_TORQUE,
};
pub use redaction::{is_sensitive_kv_key, redact_sensitive_text};
pub use rpc::{BydActionResult, FeatureEntry, HardwareWriteOp, RpcResultPayload};
pub use telemetry::{ControlAccessSnapshot, TelemetrySnapshot};
pub use vehicle::{
    AcState, DoorHoodState, GearPosition, MediaTrackState, PowerMode, TirePressureState,
    TurnSignalState, VehicleState,
};
