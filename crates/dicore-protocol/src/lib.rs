//! `dicore-protocol`：DiCore 跨语言领域模型与核心契约门面。
//!
//! 本文件严格遵循极简门面（Facade-Only）原则，仅包含子模块声明与对外公共类型重导出。

#![deny(clippy::unwrap_used)]
#![cfg_attr(not(test), deny(clippy::expect_used))]

pub mod command;
pub mod error;
pub mod event;
pub mod feature_id;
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
pub use vehicle::{
    AcState, DoorHoodState, GearPosition, MediaTrackState, PowerMode, TirePressureState,
    TurnSignalState, VehicleState,
};
