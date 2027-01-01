//! L1 单元测试：`dicore-config` KV 持久化、API URL 规范化、同源密钥隔离与脱敏校验。

use std::env;
use std::fs;

use serde_json::json;

use crate::api_rules::{
    is_sensitive_kv_key, llm_endpoint, models_endpoints, normalize_llm_base, normalize_speech_base,
    redact_sensitive_text, validate_api_key,
};
use crate::core_config::HostConfigStore;
use crate::kv_store::KvStore;

#[test]
fn test_l1_api_url_normalization_and_https_loopback_rules() {
    assert_eq!(
        normalize_llm_base("  https://API.DeepSeek.com:443/v1/chat/completions/  ").ok(),
        Some("https://api.deepseek.com/v1".to_string())
    );
    assert_eq!(
        llm_endpoint("https://api.deepseek.com").ok(),
        Some("https://api.deepseek.com/chat/completions".to_string())
    );
    assert_eq!(
        models_endpoints("https://api.deepseek.com").ok(),
        Some(vec![
            "https://api.deepseek.com/models".to_string(),
            "https://api.deepseek.com/v1/models".to_string()
        ])
    );

    // 本机回环允许 HTTP，公网 HTTP 必须硬拦截
    assert!(normalize_llm_base("http://127.0.0.1:11434/v1").is_ok());
    assert!(normalize_llm_base("http://localhost:8080").is_ok());
    assert!(normalize_llm_base("http://api.deepseek.com").is_err());
    assert!(normalize_llm_base("https://user:pass@api.deepseek.com").is_err());
    assert!(normalize_llm_base("https://api.deepseek.com?key=123").is_err());
    assert!(normalize_llm_base("https://api.deepseek.com/v1/../admin").is_err());

    assert_eq!(
        normalize_speech_base("wss://openspeech.bytedance.com/api/v3/plan/sauc/bigmodel_async")
            .ok(),
        Some("wss://openspeech.bytedance.com".to_string())
    );
}

#[test]
fn test_l1_api_key_validation_redaction_and_origin_scoping() {
    assert!(validate_api_key(Some("api.deepseek.com"), "sk-abcdef123456").is_ok());
    assert!(validate_api_key(Some("api.deepseek.com"), "invalid-prefix").is_err());
    assert!(validate_api_key(None, "包含中文密钥").is_err());
    assert!(validate_api_key(None, "has space").is_err());

    let dirty_log = "Auth error: Bearer eyJhbGciOi123 and key sk-live99887766 or ark-token5544";
    let clean = redact_sensitive_text(dirty_log, &["customSecret99"]);
    assert!(!clean.contains("eyJhbGciOi123"));
    assert!(!clean.contains("live99887766"));
    assert!(!clean.contains("token5544"));
    assert!(clean.contains("Bearer ***"));
    assert!(clean.contains("sk-***"));
    assert!(clean.contains("ark-***"));

    let dir = env::temp_dir().join("dicore_test_config_v2");
    let _ = fs::remove_dir_all(&dir);
    let cfg_path = dir.join("core_config.json");

    let mut store = HostConfigStore::load_or_default(&cfg_path);
    assert!(store.set_config("api_key", "sk-secret12345").is_ok());
    let dumped = store.dump_public_json();
    assert_eq!(dumped.get("api_key_set"), Some(&json!(true)));
    assert!(
        !dumped.to_string().contains("sk-secret12345"),
        "getConfig() 严禁向前端暴露任何明文 API 密钥"
    );

    // 更换自定义 Base URL 时若未提供新密钥，旧源密钥不得越域泄露
    assert!(store
        .save_ai_settings_payload(&json!({ "base_url": "https://llm.example.com/v1" }))
        .is_err());
    assert!(store
        .set_config("base_url", "https://llm.example.com/v1")
        .is_ok());
    assert_eq!(store.effective_llm_api_key(), None);
    assert_eq!(
        store.dump_public_json().get("api_key_set"),
        Some(&json!(false))
    );

    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn test_l1_kv_store_defaults_persistence_and_sensitive_filter() {
    let dir = env::temp_dir().join("dicore_test_kv_v2");
    let _ = fs::remove_dir_all(&dir);
    let kv_path = dir.join("kv_store.json");

    let mut kv = KvStore::load_or_default(&kv_path);
    assert_eq!(kv.get_kv("theme.slot", "0"), "5");
    assert_eq!(kv.get_kv("ui.force_land", "false"), "true");
    assert!(kv.set_kv("theme.slot", "8").is_ok());
    assert!(kv.set_kv("user_api_token", "sk-shouldNotLeak").is_ok());

    let reloaded = KvStore::load_or_default(&kv_path);
    assert_eq!(reloaded.get_kv("theme.slot", "5"), "8");
    assert!(is_sensitive_kv_key("user_api_token"));
    assert!(reloaded.get_studio_safe_kv("user_api_token").is_err());

    let _ = fs::remove_dir_all(&dir);
}
