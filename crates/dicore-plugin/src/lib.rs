//! `dicore-plugin`：7 域细粒度插件能力权限网关、热重载插件文件/快照回滚管理器与挂载诊断门面。
//!
//! 严格遵循极简门面（Facade-Only）架构规范：本文件仅做子模块声明与对外重导出，严禁编写业务逻辑或单元测试。

#![deny(clippy::unwrap_used)]

pub mod backup;
pub mod capability;
pub mod diagnostics;
pub mod gateway;
pub mod manager;
pub mod manifest;

pub use backup::{
    count_snapshots, create_backup_snapshot, list_flat_files, list_snapshots_json,
    rollback_snapshot, write_text_atomic, MAX_BACKUPS_PER_PLUGIN,
};
pub use capability::{required_domain_for_command, CapabilityDomain, ALL_CAPABILITY_DOMAINS};
pub use diagnostics::{
    ConsoleLogEntry, PluginErrorEntry, PluginMountRecord, StudioDiagnostics, MAX_CONSOLE_ENTRIES,
    MAX_ERROR_ENTRIES,
};
pub use dicore_protocol::DICORE_PROTOCOL_VERSION;
pub use gateway::{is_trusted_dashboard_domain, CapabilityGateway};
pub use manager::PluginManager;
pub use manifest::{
    has_reserved_core_prefix, is_bundled_core_plugin, is_reserved_system_subject,
    is_trusted_dashboard_subject, sanitize_plugin_id, validate_flat_plugin_filename,
    validate_non_reserved_plugin_id, PluginManifest, RuntimeManifest, BUILTIN_CORE_PLUGIN_IDS,
    TRUSTED_DASHBOARD_SUBJECT_ID,
};
