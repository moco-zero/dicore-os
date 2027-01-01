//! `dicore-plugin`：7 域细粒度插件能力权限网关（Capability Broker）门面。
//!
//! 本文件严格遵循极简门面（Facade-Only）原则，仅包含子模块声明与对外公共类型重导出。

#![deny(clippy::unwrap_used)]
#![cfg_attr(not(test), deny(clippy::expect_used))]

pub mod capability;
pub mod gateway;
pub mod manifest;

pub use capability::{required_domain_for_command, CapabilityDomain, ALL_CAPABILITY_DOMAINS};
pub use dicore_protocol::DICORE_PROTOCOL_VERSION;
pub use gateway::CapabilityGateway;
pub use manifest::PluginManifest;
