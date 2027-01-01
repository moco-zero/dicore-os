//! `dicore-ffi` L2 跨语言契约一致性（车况/插件/配置/ADB 全域覆盖）与 Panic 零闪退防火墙单元测试。

use std::env;
use std::fs;

use dicore_protocol::{ControlCommand, DiCoreError, MediaTrackState};
use serde_json::{json, Value};

use crate::guard::{
    run_guarded_direct_json, run_guarded_raw_string, trigger_controlled_panic_json, FfiEnvelope,
};
use crate::jni_bus::{apply_sim_debug_op, execute_byd_action_in_runtime};
use crate::runtime::{DiCoreRuntime, KernelInitOptions, PluginCommandEnvelope};

#[test]
fn test_l2_chinese_lyrics_emoji_empty_and_128kb_payload_lossless_roundtrip() {
    let mut rt = DiCoreRuntime::new();
    let _ = rt.init_with_options(KernelInitOptions::default());

    // 构造包含中文歌词、复杂多字节 Emoji 歌名与 128KB 超长扩展歌词的极端负载
    let huge_verse = "星河滚烫 迪核领航 🎶 ".repeat(6_000);
    assert!(huge_verse.len() > 128 * 1024);

    let track = MediaTrackState {
        title: "🚗💨 夜曲 (比亚迪 DiLink 杜比全景声臻享版) 🎵✨🔥".to_string(),
        artist: String::new(),
        current_lyric: format!("故事的小黄花 从出生那年就飘着 | {huge_verse}"),
        playing: true,
    };

    let req = PluginCommandEnvelope {
        plugin_id: "cc.dicore.card.media".to_string(),
        command: ControlCommand::SyncMediaTrack {
            track: track.clone(),
        },
    };
    let req_json = serde_json::to_string(&req).unwrap_or_default();

    let resp_json = rt.execute_plugin_command_guarded(&req_json, 1_000);
    let parsed: Result<FfiEnvelope<Value>, _> = serde_json::from_str(&resp_json);
    assert!(parsed.is_ok());
    if let Ok(env_res) = parsed {
        assert!(env_res.ok);
    }

    let event = rt.poll_event_at(1_060);
    assert!(event.state_diff.is_some());
    if let Some(diff) = event.state_diff {
        assert_eq!(diff.media, Some(track));
    }
}

#[test]
fn test_l2_forced_panic_probe_100_percent_isolated_without_sigabrt() {
    let panic_json = trigger_controlled_panic_json(true);
    let parsed: Result<FfiEnvelope<Value>, _> = serde_json::from_str(&panic_json);
    assert!(parsed.is_ok());
    if let Ok(env_res) = parsed {
        assert!(!env_res.ok);
        assert_eq!(env_res.error_code.as_deref(), Some("FFI_PANIC_ISOLATED"));
        assert!(env_res.message.unwrap_or_default().contains("test_panic"));
    }

    // 验证直接 JSON 守卫与原始字符串守卫同样 100% 隔离 Panic
    #[allow(clippy::panic)]
    let direct_panic = run_guarded_direct_json(|| -> Result<Value, DiCoreError> {
        panic!("direct_json_panic_probe");
    });
    assert!(direct_panic.contains("FFI_PANIC_ISOLATED"));

    #[allow(clippy::panic)]
    let raw_panic = run_guarded_raw_string("safe_fallback", || -> String {
        panic!("raw_str_panic_probe");
    });
    assert_eq!(raw_panic, "safe_fallback");

    let healthy_json = trigger_controlled_panic_json(false);
    assert!(healthy_json.contains("\"ok\":true"));
}

#[test]
fn test_l2_v2_runtime_bus_plugin_config_full_domain_contract() {
    let dir = env::temp_dir().join("dicore_test_ffi_v2_domains");
    let _ = fs::remove_dir_all(&dir);

    let mut rt = DiCoreRuntime::new();
    let init_res = rt.init_with_options(KernelInitOptions {
        throttle_window_ms: 60,
        use_mock_source: true,
        files_dir: Some(dir.to_string_lossy().to_string()),
        ..KernelInitOptions::default()
    });
    assert_eq!(init_res.get("protocol_version"), Some(&json!("2.0.0")));

    // 1. 车况仿真补丁与权限网关控车契约
    let patched = apply_sim_debug_op(
        &mut rt,
        "patch",
        r#"{"speed":72,"gear":"D","tyreFL":"2.35bar"}"#,
        "",
    )
    .expect("SimDebug 补丁应成功");
    assert_eq!(patched.get("speed"), Some(&json!(72)));
    assert_eq!(patched.get("tyreFL"), Some(&json!("2.35bar")));

    // 内置插件 core-quick-seats 合法调座椅通风 -> 允许
    let allowed_act = execute_byd_action_in_runtime(
        &mut rt,
        "core-quick-seats",
        "driver_seat_vent",
        &json!({"enabled": true, "level": 2}),
        false,
    )
    .expect("车控动作调用应返回 JSON");
    assert_eq!(allowed_act.get("ok"), Some(&json!(true)));

    // 未声明 byd.write 的第三方插件尝试调用 bydActionFor -> 返回标准 deniedJson
    let denied_act = execute_byd_action_in_runtime(
        &mut rt,
        "thirdparty-clock",
        "ac_temp",
        &json!({"value": 20}),
        false,
    )
    .expect("越权车控应返回拒绝 JSON");
    assert_eq!(denied_act.get("ok"), Some(&json!(false)));
    assert_eq!(denied_act.get("denied"), Some(&json!(true)));

    // 2. 插件管理与 KV / 配置持久化契约
    assert!(rt.kv_store.set_kv("theme.slot", "3").is_ok());
    assert_eq!(rt.kv_store.get_kv("theme.slot", "5"), "3");
    assert!(rt.kv_store.flush_now().is_ok());
    assert!(rt
        .core_config
        .set_config("api_key", "sk-ffiTestKey99")
        .is_ok());
    assert!(!rt
        .core_config
        .dump_public_json()
        .to_string()
        .contains("sk-ffiTestKey99"));

    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn test_l2_parked_idle_telemetry_short_circuit_and_runtime_perm_cache_refresh() {
    let dir = env::temp_dir().join("dicore_test_ffi_v023_delta");
    let _ = fs::remove_dir_all(&dir);

    let mut rt = DiCoreRuntime::new();
    let _ = rt.init_with_options(KernelInitOptions {
        throttle_window_ms: 60,
        use_mock_source: true,
        files_dir: Some(dir.to_string_lossy().to_string()),
        ..KernelInitOptions::default()
    });

    // 1. 首帧轮询必须产出初始快照 + 外设变更标志；随后在 P 挡静止态连续轮询必须返回 None 短路
    let first = rt.poll_telemetry_delta(false).unwrap_or(None);
    assert!(first.is_some());
    if let Some(f) = first {
        assert!(f.peripheral_changed);
    }
    let second_idle = rt.poll_telemetry_delta(false).unwrap_or(None);
    assert_eq!(
        second_idle, None,
        "P 挡静止且无车况变更时后台轮询必须返回 None 零推送"
    );

    // 2. 第三方插件初始未声明 byd.write -> 车控拒绝；写入带 byd.write 的 manifest 后缓存自动刷新 -> 立即放行且唤醒增量推送
    assert!(rt
        .plugin_manager
        .create_plugin(&json!({"id": "ext-ac-panel"}), 1_000)
        .is_ok());
    let denied = execute_byd_action_in_runtime(
        &mut rt,
        "ext-ac-panel",
        "ac_temp",
        &json!({"value": 19}),
        false,
    );
    assert_eq!(
        denied.ok().and_then(|v| v.get("denied").cloned()),
        Some(json!(true))
    );

    assert!(rt
        .plugin_manager
        .write_file(
            "ext-ac-panel",
            "manifest.json",
            r#"{"id":"ext-ac-panel","permissions":["byd.write"]}"#,
            2_000,
        )
        .is_ok());
    let allowed = execute_byd_action_in_runtime(
        &mut rt,
        "ext-ac-panel",
        "ac_temp",
        &json!({"value": 19}),
        false,
    );
    assert_eq!(
        allowed.ok().and_then(|v| v.get("ok").cloned()),
        Some(json!(true))
    );

    let woke_delta = rt.poll_telemetry_delta(false).unwrap_or(None);
    assert!(woke_delta.is_some(), "空调温度变更后增量轮询必须立即唤醒");
    if let Some(f) = woke_delta {
        assert!(f.peripheral_changed);
        assert!(f.telemetry_json.contains("\"acTemp\":19"));
    }
    assert_eq!(rt.poll_telemetry_delta(false).unwrap_or(None), None);

    let _ = fs::remove_dir_all(&dir);
}
