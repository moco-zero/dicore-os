//! `dicore-adb`：纯 Rust 本机 `127.0.0.1:5555` ADB 协议栈与一键特权自授权门面。
//!
//! 严格遵循极简门面（Facade-Only）架构规范：本文件仅做子模块声明与对外重导出，严禁编写业务逻辑或单元测试。

#![deny(clippy::unwrap_used)]

pub mod authorize;
pub mod client;
pub mod protocol;

pub use authorize::{
    build_default_dicore_authorize_script, build_one_click_authorize_script,
    build_toggle_wireless_adb_script, DICORE_PACKAGE_NAME,
};
pub use client::{
    ensure_loopback_adb_addr, parse_loopback_adb_addr, probe_local_adb_port, verify_local_adb_auth,
    AdbExecResult, AdbTokenSigner, LocalAdbClient, NoAuthSigner, DEFAULT_LOCAL_ADB_ADDR,
};
pub use protocol::{
    build_sha1_digest_info, payload_checksum, AdbPacket, ADB_MAX_PAYLOAD, ADB_PROTOCOL_VERSION,
    CMD_AUTH, CMD_CLSE, CMD_CNXN, CMD_OKAY, CMD_OPEN, CMD_WRTE,
};
