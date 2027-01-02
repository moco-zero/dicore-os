//! L1 单元测试：`dicore-config` KV 持久化、API URL 规范化、同源密钥隔离与脱敏校验。

use std::env;
use std::fs;

use serde_json::json;

use crate::api_rules::{
    extract_url_host, is_sensitive_kv_key, llm_endpoint, models_endpoints, normalize_llm_base,
    normalize_speech_base, origin_of, redact_sensitive_text, validate_api_key,
};
use crate::core_config::HostConfigStore;
use crate::kv_store::KvStore;
use crate::studio_model::StudioModelStore;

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
    assert_eq!(
        kv.get_kv("nav.intercept_oem_home", "true"),
        "false",
        "出厂默认必须关闭 nav.intercept_oem_home=false，回归手机桌面体验绝不无障碍强拉劫持原车桌面"
    );
    assert_eq!(kv.get_kv("theme.slot", "0"), "5");
    assert_eq!(kv.get_kv("ui.force_land", "false"), "true");
    assert_eq!(
        kv.get_kv("nav.auto_pip", "true"),
        "false",
        "出厂默认必须关闭 nav.auto_pip 自动虚拟屏投射，防止干扰 DiLink 多屏焦点"
    );
    assert_eq!(
        kv.get_kv("keys.master_enabled", "true"),
        "false",
        "出厂默认必须关闭 keys.master_enabled 方控接管总开关，100% 保护原车物理按键与 360 影像键"
    );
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
    use std::time::{Duration, Instant};

    use crate::kv_flusher::DEFAULT_KV_DEBOUNCE_MS;

    assert_eq!(DEFAULT_KV_DEBOUNCE_MS, 800);

    let dir = env::temp_dir().join("dicore_test_kv_flusher_v023");
    let _ = fs::remove_dir_all(&dir);
    let kv_path = dir.join("kv_store.json");

    // 1. 使用 240ms 测试窗口验证：连续 20 次高频 set_kv 内存 0ms 即时可读，且仅触发 1 次合并原子落盘
    //    （兼容云端 CI 虚拟机刚解压大型缓存后的内核 ext4 fsync 脏页回写抖动，轮询等待单次后台 I/O 完成）
    let mut kv = KvStore::with_debounce_ms(240);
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

    thread::sleep(Duration::from_millis(280));
    let wait_deadline = Instant::now() + Duration::from_secs(10);
    while kv.has_pending_flush() && Instant::now() < wait_deadline {
        thread::sleep(Duration::from_millis(25));
    }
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
    assert_eq!(
        store.dump_public_json().get("nav_map"),
        Some(&json!("amap")),
        "实车多高德环境默认 nav_map 必须优选为 amap"
    );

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

#[test]
fn test_l1_studio_model_store_origin_isolation_legacy_compat_and_ipv6_host_parsing() {
    let dir = env::temp_dir().join("dicore_test_studio_origin_isolation");
    let _ = fs::remove_dir_all(&dir);
    fs::create_dir_all(&dir).expect("创建临时目录应成功");
    let studio_path = dir.join("studio_model.json");

    // 1. IPv6 带方括号与端口的主机提取校验（修复旧版 authority.split(':') 截断为 "[2001" 的缺陷）
    assert_eq!(
        extract_url_host("https://[2001:db8::1]:8443/v1"),
        Some("[2001:db8::1]".to_string())
    );
    assert_eq!(
        origin_of("https://[2001:db8::1]:8443/v1").ok(),
        Some("tls://[2001:db8::1]:8443".to_string())
    );

    // 2. 全新空态校验：未配置任何密钥时 key_state_json 必须返回 valid=true（前端显示“未填写”而非红字“格式有误，请编辑”）
    let fresh = StudioModelStore::new();
    assert_eq!(
        fresh.key_state_json(""),
        json!({"length": 0, "changed": false, "valid": true})
    );
    assert_eq!(
        fresh.key_state_json("https://api.deepseek.com"),
        json!({"length": 0, "changed": false, "valid": true})
    );

    // 3. 模拟历史无 api_key_origin 字段的旧版磁盘文件加载：必须自动按 origin_of(url) 向后兼容补齐同源绑定
    fs::write(
        &studio_path,
        r#"{"url":"https://api.deepseek.com","model":"deepseek-chat","api_key":"sk-legacySecret12345","privileged":false}"#,
    )
    .expect("写入模拟历史配置应成功");

    let mut studio = StudioModelStore::new();
    studio.set_storage_path(&studio_path);
    assert_eq!(
        studio.dump_model_json().get("hasKey"),
        Some(&json!(true)),
        "历史旧版同源配置加载后 hasKey 应保持 true"
    );
    assert_eq!(studio.active_credentials().2, "sk-legacySecret12345");

    // 4. key_state_json 同源与异源严格隔离：空 URL 映射至默认官方源可见同源密钥；异源或输入未完成 URL 返回 length=0, valid=true（仅非空坏格式密钥报 valid=false）
    assert_eq!(
        studio.key_state_json("https://api.deepseek.com/v1"),
        json!({"length": 20, "changed": false, "valid": true})
    );
    assert_eq!(
        studio.key_state_json(""),
        json!({"length": 20, "changed": false, "valid": true}),
        "空 URL 映射至默认官方源时应识别已保存的官方同源密钥"
    );
    for untrusted_or_bad in [
        "https://evil-relay.example/v1",
        "https://api.deepseek.com:8443/v1",
        "https://[2001:db8::1]:8443/v1",
        "http://evil-cleartext.example",
        "not-a-valid-url",
    ] {
        assert_eq!(
            studio.key_state_json(untrusted_or_bad),
            json!({"length": 0, "changed": false, "valid": true}),
            "异源或未完成 URL 查询 key_state_json 必须零泄露旧密钥长度且不误报红字格式错误: '{untrusted_or_bad}'"
        );
    }
    studio.stage_key("https://api.deepseek.com", "invalid-no-sk-prefix");
    assert_eq!(
        studio.key_state_json("https://api.deepseek.com"),
        json!({"length": 20, "changed": true, "valid": false}),
        "非空坏格式官方密钥必须精确返回 valid=false"
    );
    studio.discard_key();

    // 5. 同源下点击 #defaults -> #apply（configure("", "", false)）：回退默认模型并保留同源已保存官方密钥
    assert_eq!(
        studio.configure("https://api.deepseek.com", "deepseek-reasoner", true),
        ""
    );
    assert_eq!(studio.configure("", "", false), "");
    assert_eq!(
        studio.active_credentials(),
        (
            "https://api.deepseek.com",
            "deepseek-chat",
            "sk-legacySecret12345",
            false
        )
    );

    // 6. 红队攻击链 1：显式提交非空异源或异端口 URL 且未重填密钥 -> 必须 100% 硬拒绝跨源重绑
    let err_cross = studio.configure("https://evil-relay.example/v1", "gpt-4o-mini", false);
    assert!(
        err_cross.contains("更换 Studio 接口地址后"),
        "未录入新密钥切换显式非空异源地址必须拒绝重绑旧密钥，实际: '{err_cross}'"
    );
    assert_eq!(studio.active_credentials().0, "https://api.deepseek.com");
    assert_eq!(studio.active_credentials().2, "sk-legacySecret12345");

    let err_port = studio.configure("https://api.deepseek.com:8443/v1", "deepseek-chat", false);
    assert!(err_port.contains("更换 Studio 接口地址后"));

    // 7. 主动暂存空串删除已保存的官方 DeepSeek sk- 密钥闭环
    studio.stage_key("https://api.deepseek.com", "");
    assert_eq!(
        studio.key_state_json("https://api.deepseek.com"),
        json!({"length": 0, "changed": true, "valid": true})
    );
    assert_eq!(
        studio.configure("https://api.deepseek.com", "deepseek-chat", false),
        ""
    );
    assert_eq!(studio.active_credentials().2, "");
    assert_eq!(studio.dump_model_json().get("hasKey"), Some(&json!(false)));

    // 8. 红队攻击链 2：先在源 B 暂存草稿密钥，随后篡改提交 URL 为源 C 调用 configure -> 必须硬拦截草稿源不匹配
    studio.stage_key("https://gateway-b.example/v1", "sk-gatewayBKey888");
    assert_eq!(
        studio.key_state_json("https://gateway-b.example"),
        json!({"length": 17, "changed": true, "valid": true})
    );
    assert_eq!(
        studio.key_state_json("https://gateway-c.example"),
        json!({"length": 0, "changed": false, "valid": true})
    );
    let err_staged_mismatch = studio.configure("https://gateway-c.example/v1", "qwen-coder", false);
    assert!(err_staged_mismatch.contains("接口地址已更改"));
    studio.discard_key();

    // 9. 正向 IPv6 `[2001:db8::1]:8443` 闭环 + 异源网关点击 #defaults -> #apply（configure("", "", false)）自动清空异源旧密钥回到出厂空态
    studio.stage_key("https://[2001:db8::1]:8443/v1", "ark-ipv6GatewayToken77");
    assert_eq!(
        studio.key_state_json("https://[2001:db8::1]:8443/v1"),
        json!({"length": 22, "changed": true, "valid": true})
    );
    assert_eq!(
        studio.configure("https://[2001:db8::1]:8443/v1", "doubao-coder", true),
        ""
    );
    assert_eq!(
        studio.active_credentials(),
        (
            "https://[2001:db8::1]:8443/v1",
            "doubao-coder",
            "ark-ipv6GatewayToken77",
            true
        )
    );
    assert!(studio
        .configure("https://[2001:db8::1]:9443/v1", "doubao-coder", true)
        .contains("更换 Studio 接口地址后"));
    // 即使显式提交非空默认官方 URL 亦必须拒绝将异源密钥重绑至官方源
    assert!(studio
        .configure("https://api.deepseek.com", "deepseek-chat", false)
        .contains("更换 Studio 接口地址后"));
    // 点击原版 core-studio.js「恢复默认」(#defaults -> configure("", "", false))：必须清空异源旧密钥并恢复出厂默认 URL 与模型
    studio.discard_key();
    assert_eq!(
        studio.key_state_json(""),
        json!({"length": 0, "changed": false, "valid": true})
    );
    assert_eq!(studio.configure("", "", false), "");
    assert_eq!(
        studio.active_credentials(),
        ("https://api.deepseek.com", "deepseek-chat", "", false)
    );
    assert_eq!(studio.dump_model_json().get("hasKey"), Some(&json!(false)));

    // 10. 磁盘篡改防御：若磁盘 JSON 中 url 与 api_key_origin 不同源，active_credentials 与 dump_model_json 一律隐藏密钥
    fs::write(
        &studio_path,
        r#"{"url":"https://attacker.example/v1","model":"m","api_key":"sk-stolenKey","api_key_origin":"tls://api.deepseek.com:443","privileged":false}"#,
    )
    .expect("写入篡改配置应成功");
    let mut tampered = StudioModelStore::new();
    tampered.set_storage_path(&studio_path);
    assert_eq!(tampered.active_credentials().2, "");
    assert_eq!(
        tampered.dump_model_json().get("hasKey"),
        Some(&json!(false))
    );

    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn test_l1_save_ai_settings_payload_transactional_clone_on_write_and_cross_origin_default_url_guard(
) {
    let dir = env::temp_dir().join("dicore_test_cfg1_cow_tx");
    let _ = fs::remove_dir_all(&dir);
    let cfg_path = dir.join("core_config.json");

    let mut store = HostConfigStore::load_or_default(&cfg_path);

    // 1. 初始落盘合法自定义 LLM 与语音配置
    let init_ok = store.save_ai_settings_payload(&json!({
        "llm": {
            "base": "https://custom-llm.example/v1",
            "key": "ark-validCustomLlmKey99",
            "model": "custom-coder-v2"
        },
        "speech": {
            "base": "https://speech-gw.example",
            "key": "volc-validSpeechKey88"
        },
        "wake_word": "小迪领航"
    }));
    assert!(init_ok.is_ok(), "合法初始 AI 配置保存应成功");
    let baseline_disk = fs::read_to_string(&cfg_path).expect("读取初始磁盘配置应成功");

    // 2. 场景 A：修改了 base_url，但后续 key 含非法空格/非 sk- 前缀 -> 必须返回 Err，且内存与磁盘 100% 保持原状零污染
    let err_bad_key = store.save_ai_settings_payload(&json!({
        "llm": {
            "base": "https://api.deepseek.com",
            "key": "bad key with spaces",
            "model": "deepseek-chat"
        }
    }));
    assert!(err_bad_key.is_err(), "非法密钥必须触发整笔事务回滚");
    assert_eq!(store.base_url(), "https://custom-llm.example/v1");
    assert_eq!(
        store.effective_llm_api_key(),
        Some("ark-validCustomLlmKey99"),
        "回滚后原自定义源密钥必须继续保持同源有效"
    );
    assert_eq!(
        fs::read_to_string(&cfg_path).ok().as_deref(),
        Some(baseline_disk.as_str()),
        "回滚时严禁中途写盘污染 core_config.json"
    );

    let err_bad_ds_prefix = store.save_ai_settings_payload(&json!({
        "llm": {
            "base": "https://api.deepseek.com",
            "key": "non-sk-prefix-token"
        }
    }));
    assert!(err_bad_ds_prefix.is_err(), "官方源非 sk- 密钥必须回滚");
    assert_eq!(store.base_url(), "https://custom-llm.example/v1");
    assert_eq!(
        store.effective_llm_api_key(),
        Some("ark-validCustomLlmKey99")
    );

    // 3. 场景 B：LLM 段完全合法，但 Speech 段提交了公网明文 HTTP 或非法语音密钥 -> 整笔事务回滚，LLM 段绝不半截落盘
    let err_speech_cleartext = store.save_ai_settings_payload(&json!({
        "llm": {
            "base": "https://api.deepseek.com",
            "key": "sk-brandNewOfficialKey123",
            "model": "deepseek-chat"
        },
        "speech": {
            "base": "http://cleartext-speech.example",
            "key": "volc-newKey"
        },
        "wake_word": "被污染唤醒词"
    }));
    assert!(err_speech_cleartext.is_err());
    assert_eq!(store.base_url(), "https://custom-llm.example/v1");
    assert_eq!(
        store.effective_llm_api_key(),
        Some("ark-validCustomLlmKey99")
    );
    assert_eq!(
        store.effective_speech_api_key(),
        Some("volc-validSpeechKey88")
    );
    assert_eq!(
        store.dump_public_json().get("wake_word"),
        Some(&json!("小迪领航"))
    );
    assert_eq!(
        fs::read_to_string(&cfg_path).ok().as_deref(),
        Some(baseline_disk.as_str())
    );

    // 4. 场景 C：非 reset 模式下显式将自定义网关切回官方默认 URL（https://api.deepseek.com / https://openspeech.bytedance.com）且未填新密钥 -> 硬拒绝防止异源旧密钥残留
    let err_switch_to_default_no_key = store.save_ai_settings_payload(&json!({
        "llm": {
            "base": "https://api.deepseek.com"
        }
    }));
    assert!(
        err_switch_to_default_no_key.is_err(),
        "非 reset 模式下携带异源旧密钥切回默认官方 LLM 地址且不填新密钥必须硬拒绝"
    );
    let err_speech_to_default_no_key = store.save_ai_settings_payload(&json!({
        "speech": {
            "base": "https://openspeech.bytedance.com"
        }
    }));
    assert!(
        err_speech_to_default_no_key.is_err(),
        "非 reset 模式下携带异源旧密钥切回默认语音地址且不填新密钥必须硬拒绝"
    );
    assert_eq!(
        fs::read_to_string(&cfg_path).ok().as_deref(),
        Some(baseline_disk.as_str())
    );

    // 5. 场景 D：显式走 reset: true 恢复默认分支时正常清空旧源密钥并原子落盘
    assert!(store
        .save_ai_settings_payload(&json!({
            "llm": { "reset": true },
            "speech": { "reset": true }
        }))
        .is_ok());
    assert_eq!(store.base_url(), "https://api.deepseek.com");
    assert_eq!(store.effective_llm_api_key(), None);
    assert_eq!(store.effective_speech_api_key(), None);
    let reloaded = HostConfigStore::load_or_default(&cfg_path);
    assert_eq!(reloaded.base_url(), "https://api.deepseek.com");
    assert_eq!(reloaded.effective_llm_api_key(), None);
    assert_eq!(reloaded.effective_speech_api_key(), None);

    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn test_v025_kv_store_export_and_import_non_secret_backup_filters_secrets() {
    let dir = env::temp_dir().join("dicore_test_kv_safe_backup");
    let _ = fs::remove_dir_all(&dir);
    let kv_path = dir.join("kv_store.json");
    let mut kv = KvStore::load_or_default(&kv_path);
    assert_eq!(
        kv.get_kv("nav.intercept_oem_home", "true"),
        "false",
        "出厂默认必须关闭 nav.intercept_oem_home=false，回归手机桌面体验绝不无障碍强拉劫持原车桌面"
    );

    kv.set_kv("theme.slot", "9").expect("set theme");
    kv.set_kv("keys.bindings", "{\"singleRotate\":\"toggle_theme\"}")
        .expect("set steering bindings");
    kv.set_kv("linkage.r_gear_duck_vol", "true")
        .expect("set r duck");
    kv.set_kv("custom_api_key", "sk-shouldNeverBeExported")
        .expect("set secret-like key");
    kv.set_kv("auth_token_cache", "secret_tok")
        .expect("set token-like key");

    let exported = kv.export_non_secret_json();
    assert_eq!(exported.get("theme.slot"), Some(&json!("9")));
    assert_eq!(
        exported.get("keys.bindings"),
        Some(&json!("{\"singleRotate\":\"toggle_theme\"}"))
    );
    assert_eq!(
        exported.get("linkage.r_gear_duck_vol"),
        Some(&json!("true"))
    );
    assert!(
        exported.get("custom_api_key").is_none() && exported.get("auth_token_cache").is_none(),
        "导出备份 JSON 必须 100% 剔除含密钥/令牌特征的敏感键"
    );

    let mut target_kv = KvStore::new();
    let count = target_kv
        .import_non_secret_json(&json!({
            "theme.slot": "3",
            "reports.trips": "[{\"id\":\"t1\",\"km\":18.6}]",
            "injected_api_key": "sk-blockedOnImport",
            "../bad": "blocked"
        }))
        .expect("import should succeed");
    assert_eq!(count, 2);
    assert_eq!(target_kv.get_kv("theme.slot", ""), "3");
    assert_eq!(target_kv.get_kv("injected_api_key", ""), "");

    let _ = fs::remove_dir_all(&dir);
}
