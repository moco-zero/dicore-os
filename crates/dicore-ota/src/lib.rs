//! `dicore-ota`：纯手动主动在线升级（OTA）清单校验、Ed25519 验签、防降级选包与驻车 P 挡安全联锁门面。
//!
//! 严格遵循极简门面（Facade-Only）架构规范：本文件仅包含模块注释、子模块声明与对外重导出。

#![deny(clippy::unwrap_used)]

pub mod manifest;
pub mod state_machine;
pub mod verifier;

pub use manifest::{
    evaluate_verified_manifest, parse_ota_manifest, select_package_variant,
    verify_upgrade_version_gate, OtaManifest, OtaManifestEvaluation, OtaPackageAsset,
    OtaPackageSet, OtaPackageVariant, OTA_CANONICAL_PREFIX, OTA_MANIFEST_SCHEMA_VERSION,
};
pub use state_machine::{
    evaluate_park_gear_gate, OtaInstallGateState, OtaParkGateDecision, OtaPhase, OtaStateMachine,
    MAX_PARKED_SPEED_KMH,
};
pub use verifier::{
    active_ota_pubkey_hex, compute_sha256_hex, constant_time_eq_bytes, verify_apk_file_digest,
    verify_manifest_signature, verify_manifest_signature_with_key, verify_sha256_hex_constant_time,
    DEFAULT_OTA_PUBKEY_HEX,
};
