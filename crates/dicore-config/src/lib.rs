//! `dicore-config`：DiCore 核心配置、原子持久化 KV 存储与 API 端点规范化/密钥脱敏门面。
//!
//! 严格遵循极简门面（Facade-Only）架构规范：本文件仅做子模块声明与对外重导出，严禁编写业务逻辑或单元测试。

#![deny(clippy::unwrap_used)]

pub mod api_rules;
pub mod core_config;
pub mod kv_flusher;
pub mod kv_store;
pub mod studio_model;

pub use api_rules::{
    is_sensitive_kv_key, llm_endpoint, models_endpoints, normalize_llm_base, normalize_speech_base,
    origin_of, redact_sensitive_text, validate_api_key,
};
pub use core_config::{HostConfigStore, DEFAULT_LLM_BASE_URL, DEFAULT_SPEECH_BASE_URL};
pub use kv_flusher::{KvWriteBehindFlusher, DEFAULT_KV_DEBOUNCE_MS};
pub use kv_store::KvStore;
pub use studio_model::{StudioModelStore, DEFAULT_STUDIO_MODEL};
