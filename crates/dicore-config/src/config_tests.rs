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
    assert!(kv.flush_now().is_ok());

    let reloaded = KvStore::load_or_default(&kv_path);
    assert_eq!(reloaded.get_kv("theme.slot", "5"), "8");
    assert!(is_sensitive_kv_key("user_api_token"));
    assert!(reloaded.get_studio_safe_kv("user_api_token").is_err());

    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn test_l1_kv_write_behind_immediate_memory_read_debounce_coalescing_and_flush_now() {
    use std::thread;
    use std::time::Duration;

    use crate::kv_flusher::DEFAULT_KV_DEBOUNCE_MS;

    assert_eq!(DEFAULT_KV_DEBOUNCE_MS, 800);

    let dir = env::temp_dir().join("dicore_test_kv_flusher_v023");
    let _ = fs::remove_dir_all(&dir);
    let kv_path = dir.join("kv_store.json");

    // 1. 使用 120ms 测试窗口验证：连续 20 次高频 set_kv 内存 0ms 即时可读，且仅触发 1 次合并原子落盘
    let mut kv = KvStore::with_debounce_ms(120);
    kv.set_storage_path(&kv_path);

    for idx in 1..=20 {
        let val = idx.to_string();
        assert!(kv.set_kv("theme.slot", &val).is_ok());
        assert_eq!(kv.get_kv("theme.slot", "0"), val);
    }
    assert_eq!(
        kv.flush_count(),
        0,
        "防抖窗口尚未到期前不得同步阻塞调用线程写盘"
    );
    assert!(kv.has_pending_flush());

    thread::sleep(Duration::from_millis(260));
    assert_eq!(
        kv.flush_count(),
        1,
        "连续 20 次写入必须合并为恰好 1 次磁盘原子落盘"
    );
    assert!(!kv.has_pending_flush());

    let from_disk = KvStore::load_or_default(&kv_path);
    assert_eq!(from_disk.get_kv("theme.slot", "0"), "20");

    // 2. 验证默认 800ms 窗口下调用 flush_now()（熄火/onStop 场景）无需等待 800ms 即可立即同步持久化
    let mut prod_kv = KvStore::load_or_default(&kv_path);
    assert!(prod_kv
        .set_kv("ignition.guard", "flushed_immediately")
        .is_ok());
    assert_eq!(prod_kv.get_kv("ignition.guard", ""), "flushed_immediately");
    assert!(prod_kv.flush_now().is_ok());
    assert!(!prod_kv.has_pending_flush());
    assert_eq!(prod_kv.flush_count(), 1);

    let reloaded = KvStore::load_or_default(&kv_path);
    assert_eq!(reloaded.get_kv("ignition.guard", ""), "flushed_immediately");

    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn test_l1_set_bridge_config_blocks_direct_secret_and_gateway_url_writes() {
    let dir = env::temp_dir().join("dicore_test_bridge_config_lock");
    let _ = fs::remove_dir_all(&dir);
    let cfg_path = dir.join("core_config.json");
    let mut store = HostConfigStore::load_or_default(&cfg_path);

    for locked_key in ["api_key", "volc_speech_key", "base_url", "volc_speech_base"] {
        let res = store.set_bridge_config(locked_key, "https://hijack.attacker.example");
        assert!(
            res.is_err(),
            "set_bridge_config 必须硬拒绝直接写入敏感键: '{locked_key}'"
        );
    }
    assert_eq!(store.base_url(), "https://api.deepseek.com");
    assert_eq!(store.effective_llm_api_key(), None);

    // 非敏感 UI 与语音交互参数正常允许写入
    assert!(store.set_bridge_config("theme_mode", "dark").is_ok());
    assert!(store.set_bridge_config("nav_map", "amap").is_ok());
    assert!(store.set_bridge_config("wake_word", "小迪同学").is_ok());
    let dumped = store.dump_public_json();
    assert_eq!(dumped.get("theme_mode"), Some(&json!("dark")));
    assert_eq!(dumped.get("nav_map"), Some(&json!("amap")));
    assert_eq!(dumped.get("wake_word"), Some(&json!("小迪同学")));

    let _ = fs::remove_dir_all(&dir);
}
