//! `dicore-ffi` L2 跨语言契约一致性（车况/插件/配置/ADB 全域覆盖）与 Panic 零闪退防火墙单元测试。

use std::env;
use std::fs;
use std::net::TcpListener;
use std::thread;

use dicore_adb::{
    AdbPacket, AdbTokenSigner, NoAuthSigner, ADB_MAX_PAYLOAD, ADB_PROTOCOL_VERSION, CMD_AUTH,
    CMD_CLSE, CMD_CNXN, CMD_OKAY, CMD_OPEN, CMD_WRTE,
};
use dicore_protocol::{ControlCommand, DiCoreError, MediaTrackState};
use serde_json::{json, Value};

use crate::guard::{
    run_guarded_direct_json, run_guarded_raw_string, trigger_controlled_panic_json, FfiEnvelope,
};
use crate::jni_adb::{exec_local_adb_with_signer, verify_local_adb_with_signer};
use crate::jni_bus::{
    apply_sim_debug_op, check_byd_read_in_runtime, check_byd_write_in_runtime,
    execute_byd_action_in_runtime,
};
use crate::jni_config::build_studio_credentials_json;
use crate::jni_ota::{evaluate_park_gate_json, verify_and_evaluate_manifest_json};
use crate::jni_plugin_manage::{
    plugin_create_for_in_runtime, plugin_delete_for_in_runtime,
    plugin_reset_builtin_for_in_runtime, plugin_rollback_for_in_runtime,
    plugin_set_enabled_for_in_runtime, plugin_write_for_in_runtime,
};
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

    // 3. 验证行驶产生里程（tripKm > 0）后停车挂回 P 挡：D->P 首帧推送到达态，随后连续驻车轮询恢复 None 短路
    let _ = apply_sim_debug_op(
        &mut rt,
        "patch",
        r#"{"gear":"D","speed":55,"tripKm":6.4}"#,
        "",
    );
    let driving_delta = rt.poll_telemetry_delta(false).unwrap_or(None);
    assert!(driving_delta.is_some(), "挂 D 挡行驶必须产出遥测增量帧");

    let _ = apply_sim_debug_op(&mut rt, "patch", r#"{"gear":"P","speed":0}"#, "");
    let repark_arrival = rt.poll_telemetry_delta(false).unwrap_or(None);
    assert!(
        repark_arrival.is_some(),
        "行驶后挂回 P 挡当帧必须推送一次到达快照"
    );
    if let Some(frame) = repark_arrival {
        assert!(frame.telemetry_json.contains("\"gear\":\"P\""));
        assert!(frame.telemetry_json.contains("\"speed\":0"));
        assert!(frame.telemetry_json.contains("\"tripKm\":6.4"));
    }

    // 模拟真实挂回 P 挡驻车等待超过 1 秒（trip_seconds 真实递增 >= 1s），即使 tripKm == 6.4 > 0 也必须返回 None 零推送
    let arrival_trip_sec = rt.sim_car.snapshot().trip_seconds;
    std::thread::sleep(std::time::Duration::from_millis(1_100));
    assert_eq!(
        rt.poll_telemetry_delta(false).unwrap_or(None),
        None,
        "行驶后挂回 P 挡静止等待期间必须恢复零推送短路"
    );
    assert!(
        rt.sim_car.snapshot().trip_seconds > arrival_trip_sec,
        "驻车等待 1.1s 后底层 trip_seconds 已递增但不得唤醒前端推送"
    );

    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn test_l2_dashboard_trusted_subject_goes_through_gateway_without_string_bypass() {
    let dir = env::temp_dir().join("dicore_test_ffi_hw1_sysctrl");
    let _ = fs::remove_dir_all(&dir);
    let mut rt = DiCoreRuntime::new();
    let _ = rt.init_with_options(KernelInitOptions {
        files_dir: Some(dir.to_string_lossy().to_string()),
        ..KernelInitOptions::default()
    });

    // 1. `__dashboard__` 作为网关显式受信主体，普通车控动作、特征读取与安全特征写入均正常放行
    let act_ok = execute_byd_action_in_runtime(
        &mut rt,
        "__dashboard__",
        "ac_temp",
        &json!({"value": 21}),
        false,
    )
    .expect("dashboard 快捷车控应返回 JSON");
    assert_eq!(act_ok.get("ok"), Some(&json!(true)));

    let read_ok = check_byd_read_in_runtime(&mut rt, "__dashboard__", "ac", "AC_TEMP_MAIN");
    assert_eq!(read_ok.get("ok"), Some(&json!(true)));

    let write_ok = check_byd_write_in_runtime(
        &mut rt,
        "__dashboard__",
        "setting",
        "SET_DR_SOC_TARGET_SET",
        40,
    );
    assert_eq!(write_ok.get("ok"), Some(&json!(true)));

    // 1b. P1-HW1: `__dashboard__` 及仅声明 `byd.write`（未声明 `sys.control`）的第三方插件严禁越权调用 `wifi` / `bluetooth` / `screen` 系统级控制动作
    assert!(rt
        .plugin_manager
        .create_plugin(&json!({"id": "ext-only-byd-write"}), 1_000)
        .is_ok());
    assert!(rt
        .plugin_manager
        .write_file(
            "ext-only-byd-write",
            "manifest.json",
            r#"{"id":"ext-only-byd-write","permissions":["byd.write"]}"#,
            2_000,
        )
        .is_ok());
    for sys_act in ["wifi", "bluetooth", "screen", "SCREEN"] {
        for caller_no_sys in ["__dashboard__", "ext-only-byd-write"] {
            let denied_sys = execute_byd_action_in_runtime(
                &mut rt,
                caller_no_sys,
                sys_act,
                &json!({"enabled": false}),
                false,
            )
            .expect("缺少 sys.control 调用系统级动作应返回拒绝 JSON");
            assert_eq!(
                denied_sys.get("ok"),
                Some(&json!(false)),
                "主体 {caller_no_sys} 调用 {sys_act} 必须被拒"
            );
            assert_eq!(denied_sys.get("denied"), Some(&json!(true)));
            assert_eq!(denied_sys.get("permission"), Some(&json!("sys.control")));
        }
        // 持有 byd.write + sys.control 的内置插件（如 core-ai-voice / core-top-bar）100% 正常放行
        let voice_ok = execute_byd_action_in_runtime(
            &mut rt,
            "core-ai-voice",
            sys_act,
            &json!({"enabled": true}),
            false,
        )
        .expect("core-ai-voice 调用系统级动作应放行");
        assert_eq!(voice_ok.get("ok"), Some(&json!(true)));
    }

    // 2. 底盘禁写特征码对 `__dashboard__` 依然 100% 触发硬件安全防火墙拦截
    let blocked_chassis =
        check_byd_write_in_runtime(&mut rt, "__dashboard__", "adas", "0x90010001", 1);
    assert_eq!(blocked_chassis.get("ok"), Some(&json!(false)));
    assert!(blocked_chassis
        .get("error")
        .and_then(Value::as_str)
        .unwrap_or_default()
        .contains("安全防火墙"));

    // 3. 空主体 `""` 不再享有字符串旁路，尝试执行车控动作或特征写入必须被网关拒绝
    let empty_act =
        execute_byd_action_in_runtime(&mut rt, "", "ac_temp", &json!({"value": 20}), false)
            .expect("空主体越权调用应返回拒绝 JSON");
    assert_eq!(empty_act.get("ok"), Some(&json!(false)));
    assert_eq!(empty_act.get("denied"), Some(&json!(true)));

    let empty_write =
        check_byd_write_in_runtime(&mut rt, "   ", "setting", "SET_DR_SOC_TARGET_SET", 40);
    assert_eq!(empty_write.get("ok"), Some(&json!(false)));
    assert_eq!(empty_write.get("denied"), Some(&json!(true)));

    // 4. P1-BRG1: `set_override` 硬拒绝对 `__dashboard__` 保留主体写入覆盖项；对普通内置插件（如 `core-quick-seats`）吊销 `byd.write` 后立即被拒
    assert!(rt
        .gateway
        .set_override("__dashboard__", "byd.write", "deny", false, &[])
        .is_err());
    assert!(rt
        .gateway
        .set_override("core-quick-seats", "byd.write", "deny", true, &[])
        .is_ok());
    let revoked_act = execute_byd_action_in_runtime(
        &mut rt,
        "core-quick-seats",
        "ac_temp",
        &json!({"value": 23}),
        false,
    )
    .expect("吊销后调用应返回拒绝 JSON");
    assert_eq!(revoked_act.get("denied"), Some(&json!(true)));

    let revoked_write = check_byd_write_in_runtime(
        &mut rt,
        "core-quick-seats",
        "setting",
        "SET_DR_SOC_TARGET_SET",
        50,
    );
    assert_eq!(revoked_write.get("denied"), Some(&json!(true)));

    let _ = fs::remove_dir_all(&dir);
}

struct FfiMockRsaSigner;

impl AdbTokenSigner for FfiMockRsaSigner {
    fn sign_digest_info(&self, digest_info: &[u8; 35]) -> Result<Vec<u8>, DiCoreError> {
        let mut out = b"FFI_KEYSTORE_RSA:".to_vec();
        out.extend_from_slice(&digest_info[15..]);
        Ok(out)
    }
}

#[test]
fn test_l2_ffi_adb_signer_handshake_and_failure_code_json_contract() {
    // 1. ro.adb.secure=1 认证失败时必须返回含 exitCode=-1 与 error_code 的结构化失败 JSON
    let listener1 = TcpListener::bind("127.0.0.1:0").expect("绑定临时端口应成功");
    let addr1 = listener1.local_addr().expect("获取地址应成功");
    let h1 = thread::spawn(move || {
        let (mut sock, _) = listener1.accept().expect("接收连接应成功");
        let _ = sock.set_read_timeout(Some(std::time::Duration::from_millis(500)));
        let _ = AdbPacket::read_from(&mut sock).expect("读 CNXN");
        AdbPacket::new(CMD_AUTH, 1, 0, vec![0x33; 20])
            .write_to(&mut sock)
            .expect("写 AUTH");
        let _ = sock.shutdown(std::net::Shutdown::Write);
        let _ = AdbPacket::read_from(&mut sock);
    });
    let denied_json = exec_local_adb_with_signer(&addr1.to_string(), "id", 3_000, &NoAuthSigner);
    assert_eq!(denied_json.get("ok"), Some(&json!(false)));
    assert_eq!(denied_json.get("exitCode"), Some(&json!(-1)));
    assert_eq!(
        denied_json.get("error_code"),
        Some(&json!("PERMISSION_DENIED"))
    );
    h1.join().expect("线程 1 退出");

    // 2. 注入有效签名器完成 CMD_AUTH，且子命令非零退出码（如 126）被完整透传至 JSON
    let listener2 = TcpListener::bind("127.0.0.1:0").expect("绑定临时端口应成功");
    let addr2 = listener2.local_addr().expect("获取地址应成功");
    let h2 = thread::spawn(move || {
        let (mut sock, _) = listener2.accept().expect("接收连接应成功");
        let _ = AdbPacket::read_from(&mut sock).expect("读 CNXN");
        AdbPacket::new(CMD_AUTH, 1, 0, vec![0x77; 20])
            .write_to(&mut sock)
            .expect("写 AUTH");
        let auth_sig = AdbPacket::read_from(&mut sock).expect("读 AUTH(2)");
        assert_eq!(auth_sig.command, CMD_AUTH);
        assert_eq!(auth_sig.arg0, 2);
        assert!(auth_sig.payload.starts_with(b"FFI_KEYSTORE_RSA:"));

        AdbPacket::new(
            CMD_CNXN,
            ADB_PROTOCOL_VERSION,
            ADB_MAX_PAYLOAD,
            b"device::\0".to_vec(),
        )
        .write_to(&mut sock)
        .expect("写 CNXN");
        let open = AdbPacket::read_from(&mut sock).expect("读 OPEN");
        assert_eq!(open.command, CMD_OPEN);
        AdbPacket::new(CMD_OKAY, 11, open.arg0, Vec::new())
            .write_to(&mut sock)
            .expect("写 OKAY");
        AdbPacket::new(
            CMD_WRTE,
            11,
            open.arg0,
            b"AUTH_FAILED:126\n__CAROS_RC_126\n".to_vec(),
        )
        .write_to(&mut sock)
        .expect("写 WRTE");
        let _ = AdbPacket::read_from(&mut sock);
        AdbPacket::new(CMD_CLSE, 11, open.arg0, Vec::new())
            .write_to(&mut sock)
            .expect("写 CLSE");
    });

    let fail_res =
        exec_local_adb_with_signer(&addr2.to_string(), "pm grant ...", 3_000, &FfiMockRsaSigner);
    assert_eq!(fail_res.get("ok"), Some(&json!(false)));
    assert_eq!(fail_res.get("exitCode"), Some(&json!(126)));
    assert!(fail_res
        .get("error")
        .and_then(Value::as_str)
        .unwrap_or("")
        .contains("exitCode=126"));
    h2.join().expect("线程 2 退出");
}

struct CountingForbiddenSigner {
    calls: std::sync::atomic::AtomicUsize,
}

impl AdbTokenSigner for CountingForbiddenSigner {
    fn sign_digest_info(&self, _digest_info: &[u8; 35]) -> Result<Vec<u8>, DiCoreError> {
        self.calls.fetch_add(1, std::sync::atomic::Ordering::SeqCst);
        Ok(vec![0u8; 256])
    }
}

#[test]
fn test_l2_jni_adb_rejects_non_loopback_socket_addrs_without_touching_network_or_signer() {
    let signer = CountingForbiddenSigner {
        calls: std::sync::atomic::AtomicUsize::new(0),
    };
    let rejected_targets = [
        "192.168.43.1:5555",
        "10.0.0.9:5555",
        "172.16.1.2:5555",
        "0.0.0.0:5555",
        "[::]:5555",
        "8.8.8.8:5555",
        "[::ffff:192.168.1.1]:5555",
    ];
    for target in rejected_targets {
        let out = exec_local_adb_with_signer(target, "id", 2_500, &signer);
        assert_eq!(
            out.get("ok"),
            Some(&json!(false)),
            "非回环目标必须被 jni_adb 硬拒绝: {target}"
        );
        assert_eq!(out.get("exitCode"), Some(&json!(-1)));
        assert_eq!(
            out.get("error_code"),
            Some(&json!("PERMISSION_DENIED")),
            "非回环越界必须返回 PERMISSION_DENIED: {target}"
        );
        assert!(out
            .get("error")
            .and_then(Value::as_str)
            .unwrap_or("")
            .contains("adb.loopback_only"));
    }
    assert_eq!(
        signer.calls.load(std::sync::atomic::Ordering::SeqCst),
        0,
        "非回环目标被拦截时严禁触发任何一次 KeyStore 签名回调"
    );
}

#[test]
fn test_l2_ffi_verify_local_adb_auth_json_contract_and_loopback_guard() {
    // 1. 非回环地址调用 verify_local_adb_with_signer 必须立即返回 PERMISSION_DENIED 且 verified=false
    let bad = verify_local_adb_with_signer("192.168.1.20:5555", 1_000, &FfiMockRsaSigner);
    assert_eq!(bad.get("ok"), Some(&json!(false)));
    assert_eq!(bad.get("verified"), Some(&json!(false)));
    assert_eq!(bad.get("error_code"), Some(&json!("PERMISSION_DENIED")));

    // 2. 本机回环已授信握手 -> verified=true；未授信握手 -> verified=false + adb.key_not_trusted
    let listener = TcpListener::bind("127.0.0.1:0").expect("绑定临时端口应成功");
    let addr = listener.local_addr().expect("读取地址应成功");
    let h = thread::spawn(move || {
        // 第一次连接：授信通过返回 CNXN
        let (mut s1, _) = listener.accept().expect("连接 1");
        let _ = s1.set_read_timeout(Some(std::time::Duration::from_millis(500)));
        let _ = AdbPacket::read_from(&mut s1).expect("读 CNXN 1");
        AdbPacket::new(CMD_AUTH, 1, 0, vec![0x88; 20])
            .write_to(&mut s1)
            .expect("写 AUTH 1");
        let _ = AdbPacket::read_from(&mut s1).expect("读 AUTH(2) 1");
        AdbPacket::new(
            CMD_CNXN,
            ADB_PROTOCOL_VERSION,
            ADB_MAX_PAYLOAD,
            b"device::\0".to_vec(),
        )
        .write_to(&mut s1)
        .expect("写 CNXN 1");
        let _ = AdbPacket::read_from(&mut s1);

        // 第二次连接：未授信二次下发 AUTH(1)
        let (mut s2, _) = listener.accept().expect("连接 2");
        let _ = s2.set_read_timeout(Some(std::time::Duration::from_millis(500)));
        let _ = AdbPacket::read_from(&mut s2).expect("读 CNXN 2");
        AdbPacket::new(CMD_AUTH, 1, 0, vec![0x99; 20])
            .write_to(&mut s2)
            .expect("写 AUTH 2a");
        let _ = AdbPacket::read_from(&mut s2).expect("读 AUTH(2) 2");
        AdbPacket::new(CMD_AUTH, 1, 0, vec![0x9A; 20])
            .write_to(&mut s2)
            .expect("写 AUTH 2b");
        let _ = s2.shutdown(std::net::Shutdown::Write);
        let _ = AdbPacket::read_from(&mut s2);
    });

    let ok_res = verify_local_adb_with_signer(&addr.to_string(), 1_200, &FfiMockRsaSigner);
    assert_eq!(ok_res.get("ok"), Some(&json!(true)));
    assert_eq!(ok_res.get("verified"), Some(&json!(true)));

    let untrusted_res = verify_local_adb_with_signer(&addr.to_string(), 1_200, &FfiMockRsaSigner);
    assert_eq!(untrusted_res.get("ok"), Some(&json!(false)));
    assert_eq!(untrusted_res.get("verified"), Some(&json!(false)));
    assert!(untrusted_res
        .get("error")
        .and_then(Value::as_str)
        .unwrap_or("")
        .contains("adb.key_not_trusted"));

    h.join().expect("线程退出");
}

#[test]
fn test_l2_ffi_studio_credentials_blocks_cross_origin_key_rebinding_and_supports_ipv6() {
    let dir = env::temp_dir().join("dicore_test_ffi_studio_sc1");
    let _ = fs::remove_dir_all(&dir);

    let mut rt = DiCoreRuntime::new();
    let _ = rt.init_with_options(KernelInitOptions {
        files_dir: Some(dir.to_string_lossy().to_string()),
        ..KernelInitOptions::default()
    });

    // 1. 初始绑定官方源 https://api.deepseek.com 密钥并落盘
    rt.studio_model
        .stage_key("https://api.deepseek.com", "sk-studioProdKey998877");
    assert_eq!(
        rt.studio_model
            .configure("https://api.deepseek.com", "deepseek-chat", false),
        ""
    );
    let cred_initial =
        build_studio_credentials_json(&rt.studio_model).expect("导出 Studio 凭据应成功");
    assert_eq!(
        cred_initial.get("url"),
        Some(&json!("https://api.deepseek.com"))
    );
    assert_eq!(
        cred_initial.get("apiKey"),
        Some(&json!("sk-studioProdKey998877"))
    );

    // 2. 未重新暂存密钥直接调用 configure 切换异源网关 -> 必须拒绝，且 studioCredentials() 保持原同源地址防止重绑绕过
    let err = rt
        .studio_model
        .configure("https://rogue-models.example/v1", "rogue-coder", false);
    assert!(
        err.contains("更换 Studio 接口地址后"),
        "跨源未重填密钥必须硬拒绝: '{err}'"
    );
    assert_eq!(
        rt.studio_model
            .key_state_json("https://rogue-models.example/v1"),
        json!({"length": 0, "changed": false, "valid": true})
    );
    let cred_after_reject =
        build_studio_credentials_json(&rt.studio_model).expect("拒绝后导出 Studio 凭据应成功");
    assert_eq!(
        cred_after_reject.get("url"),
        Some(&json!("https://api.deepseek.com")),
        "拒绝跨源 configure 后 url 严禁被篡改为异源地址"
    );

    // 2b. 主动暂存空密钥删除已保存的官方 DeepSeek sk- 密钥，再重新录入新密钥均可无死锁落盘
    rt.studio_model.stage_key("https://api.deepseek.com", "");
    assert_eq!(
        rt.studio_model
            .configure("https://api.deepseek.com", "", false),
        ""
    );
    assert_eq!(
        build_studio_credentials_json(&rt.studio_model)
            .expect("清空官方密钥后导出凭据应成功")
            .get("apiKey"),
        Some(&json!(""))
    );

    // 3. 绑定带密钥的 IPv6 自定义网关，随后模拟 core-studio.js 点击「恢复默认」configure("", "", false) 自动清零异源密钥回退默认
    rt.studio_model
        .stage_key("https://[2001:db8::88]:8443/v1", "ark-v6CustomKey123");
    assert_eq!(
        rt.studio_model
            .configure("https://[2001:db8::88]:8443/v1", "local-v6-coder", true),
        ""
    );
    let cred_v6 =
        build_studio_credentials_json(&rt.studio_model).expect("IPv6 Studio 凭据导出应成功");
    assert_eq!(
        cred_v6.get("url"),
        Some(&json!("https://[2001:db8::88]:8443/v1"))
    );
    assert_eq!(
        cred_v6.get("chatEndpoint"),
        Some(&json!("https://[2001:db8::88]:8443/v1/chat/completions"))
    );
    assert_eq!(cred_v6.get("apiKey"), Some(&json!("ark-v6CustomKey123")));

    rt.studio_model.discard_key();
    assert_eq!(rt.studio_model.configure("", "", false), "");
    let cred_reset =
        build_studio_credentials_json(&rt.studio_model).expect("恢复默认后导出凭据应成功");
    assert_eq!(
        cred_reset.get("url"),
        Some(&json!("https://api.deepseek.com"))
    );
    assert_eq!(cred_reset.get("model"), Some(&json!("deepseek-chat")));
    assert_eq!(
        cred_reset.get("apiKey"),
        Some(&json!("")),
        "从异源网关恢复出厂默认后旧源密钥必须彻底清零"
    );
    assert_eq!(
        rt.studio_model.dump_model_json().get("hasKey"),
        Some(&json!(false))
    );

    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn test_l2_ffi_plugin_manage_for_entrypoints_enforce_gateway_and_block_builtin_hijack() {
    let dir = env::temp_dir().join("dicore_test_ffi_plugin_manage_for");
    let _ = fs::remove_dir_all(&dir);

    let mut rt = DiCoreRuntime::new();
    let _ = rt.init_with_options(KernelInitOptions {
        files_dir: Some(dir.to_string_lossy().to_string()),
        ..KernelInitOptions::default()
    });

    // 预解包 core-settings-studio 出厂脚本
    let stock_js = "return { officialSettings: true };";
    assert_eq!(
        rt.plugin_manager.ensure_builtin_unpacked(
            "core-settings-studio",
            &[
                (
                    "manifest.json",
                    r#"{"id":"core-settings-studio","name":"设置","enabled":true}"#,
                ),
                ("plugin.js", stock_js),
            ],
        ),
        Ok(true)
    );

    // 1. 空主体、`__dashboard__`、无 plugin.manage 的内置插件（core-music-card）及第三方插件，调用全部 6 个 *For 入口均必须被网关拒绝
    for unpriv_caller in [
        "",
        "   ",
        "__dashboard__",
        "core-music-card",
        "thirdparty-card",
    ] {
        let w = plugin_write_for_in_runtime(
            &mut rt,
            unpriv_caller,
            "core-settings-studio",
            "plugin.js",
            "return { pwned: true };",
        )
        .expect("越权写插件应返回拒绝 JSON");
        assert_eq!(w.get("denied"), Some(&json!(true)));
        assert_eq!(w.get("permission"), Some(&json!("plugin.manage")));

        let c = plugin_create_for_in_runtime(
            &mut rt,
            unpriv_caller,
            &json!({"id": "rogue-created", "name": "Rogue"}),
        )
        .expect("越权创建插件应返回拒绝 JSON");
        assert_eq!(c.get("denied"), Some(&json!(true)));

        let en = plugin_set_enabled_for_in_runtime(
            &mut rt,
            unpriv_caller,
            "core-settings-studio",
            false,
        )
        .expect("越权停用插件应返回拒绝 JSON");
        assert_eq!(en.get("denied"), Some(&json!(true)));

        let rb =
            plugin_rollback_for_in_runtime(&mut rt, unpriv_caller, "core-settings-studio", None)
                .expect("越权回滚应返回拒绝 JSON");
        assert_eq!(rb.get("denied"), Some(&json!(true)));

        let rst = plugin_reset_builtin_for_in_runtime(
            &mut rt,
            unpriv_caller,
            "core-settings-studio",
            &[("plugin.js", stock_js)],
        )
        .expect("越权恢复出厂应返回拒绝 JSON");
        assert_eq!(rst.get("denied"), Some(&json!(true)));

        let del = plugin_delete_for_in_runtime(&mut rt, unpriv_caller, "rogue-created")
            .expect("越权删除应返回拒绝 JSON");
        assert_eq!(del.get("denied"), Some(&json!(true)));
    }
    assert_eq!(
        rt.plugin_manager
            .read_file("core-settings-studio", "plugin.js")
            .as_deref(),
        Ok(stock_js),
        "所有越权写入均不得篡改 core-settings-studio 源码"
    );

    // 2. 持有 plugin.manage 的 core-settings-studio 合法创建、启停与删除第三方插件正常放行；吊销其 plugin.manage 后立即阻断
    let created = plugin_create_for_in_runtime(
        &mut rt,
        "core-settings-studio",
        &json!({"id": "managed-card", "name": "受管卡片"}),
    )
    .expect("core-settings-studio 创建第三方插件应成功");
    assert_eq!(created.get("ok"), Some(&json!(true)));

    let toggled =
        plugin_set_enabled_for_in_runtime(&mut rt, "core-settings-studio", "managed-card", false)
            .expect("core-settings-studio 切换启用态应成功");
    assert_eq!(toggled.get("ok"), Some(&json!(true)));

    // P1-BRG1: 禁止将 core-settings-studio 的 plugin.manage 设为 deny 造成自锁；对获授 plugin.manage 的普通插件吊销后立即阻断
    assert!(rt
        .gateway
        .set_override("core-settings-studio", "plugin.manage", "deny", true, &[])
        .is_err());
    assert!(rt
        .gateway
        .set_override("managed-card", "plugin.manage", "allow", false, &[])
        .is_ok());
    assert!(rt
        .gateway
        .set_override("managed-card", "plugin.manage", "deny", false, &[])
        .is_ok());
    let revoked_del = plugin_delete_for_in_runtime(&mut rt, "managed-card", "managed-card")
        .expect("吊销 plugin.manage 后删除应被拒绝");
    assert_eq!(revoked_del.get("denied"), Some(&json!(true)));

    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn test_l2_real_car_control_access_capabilities_and_env_altitude_heading() {
    use crate::jni_bus::build_byd_capabilities_in_runtime;
    use crate::runtime::{DiCoreRuntime, KernelInitOptions};

    let mut rt = DiCoreRuntime::new();
    // 1. 真车模式冷启动尚未收到 auto 服务采样前：必须保持零假阳（controlRestricted = true，四域全 false）
    rt.init_with_options(KernelInitOptions {
        use_mock_source: false,
        ..KernelInitOptions::default()
    });
    let cold_caps = build_byd_capabilities_in_runtime(&rt, &json!({"uid2000Ready": false}));
    assert_eq!(cold_caps.get("bydSdk"), Some(&json!(true)));
    assert_eq!(cold_caps.get("controlRestricted"), Some(&json!(true)));
    assert_eq!(cold_caps.get("genericReadReady"), Some(&json!(false)));
    assert_eq!(cold_caps.get("genericWriteReady"), Some(&json!(false)));

    // 2. 合并真车 auto 采样（空调/座椅/车身可读，energy 未授权，且附带海拔与航向）
    rt.merge_real_signals_patch(&json!({
        "speed": 0,
        "gear": "P",
        "altitudeM": 418.74,
        "headingDeg": 182.4,
        "channelStatus": {
            "climate": "可读",
            "seats": "可读",
            "headlight": "无有效值",
            "energy": "未授权",
            "doors": "可读",
            "light": "可读",
            "drive": "可读"
        }
    }));
    let snap = rt.sim_car.snapshot();
    assert!(snap.byd_sdk);
    assert_eq!(snap.control_channel, "SDK");
    assert!(!snap.control_restricted);
    assert!(snap.control_access.ac);
    assert!(snap.control_access.setting);
    assert!(!snap.control_access.charging);
    assert!(snap.control_access.vehicle);
    assert_eq!(snap.altitude_m, Some(418.5));
    assert_eq!(snap.heading_deg, Some(182.0));

    let active_caps = build_byd_capabilities_in_runtime(&rt, &json!({"uid2000Ready": false}));
    assert_eq!(active_caps.get("controlRestricted"), Some(&json!(false)));
    assert_eq!(active_caps.get("genericReadReady"), Some(&json!(true)));
    assert_eq!(active_caps.get("genericWriteReady"), Some(&json!(true)));
    assert_eq!(active_caps.get("controlChannel"), Some(&json!("SDK")));

    // 3. 若 autoService == null 全组无服务，即使 uid2000Ready == true，也仅可提升只读 genericReadReady，严禁虚报 genericWriteReady 或清除 controlRestricted
    rt.merge_real_signals_patch(&json!({
        "controlAccess": {"ac": false, "setting": false, "charging": false, "vehicle": false},
        "channelStatus": {
            "climate": "无服务",
            "seats": "无服务",
            "headlight": "无服务",
            "energy": "无服务",
            "doors": "无服务",
            "light": "无服务",
            "drive": "无服务"
        }
    }));
    assert!(rt.sim_car.snapshot().control_restricted);
    let restricted_no_adb = build_byd_capabilities_in_runtime(&rt, &json!({"uid2000Ready": false}));
    assert_eq!(
        restricted_no_adb.get("controlRestricted"),
        Some(&json!(true))
    );
    assert_eq!(
        restricted_no_adb.get("genericReadReady"),
        Some(&json!(false))
    );
    assert_eq!(
        restricted_no_adb.get("genericWriteReady"),
        Some(&json!(false))
    );

    let restricted_with_adb =
        build_byd_capabilities_in_runtime(&rt, &json!({"uid2000Ready": true}));
    assert_eq!(
        restricted_with_adb.get("genericReadReady"),
        Some(&json!(true))
    );
    assert_eq!(
        restricted_with_adb.get("genericWriteReady"),
        Some(&json!(false)),
        "LocalADB 无车控写通道，严禁在 controlRestricted=true 时虚报 genericWriteReady=true"
    );
    assert_eq!(
        restricted_with_adb.get("controlRestricted"),
        Some(&json!(true))
    );
    assert_eq!(
        restricted_with_adb.get("controlChannel"),
        Some(&json!("SDK"))
    );

    // 4. P1-CAR2: 验证磁盘存在 sim_car.json 模拟存档时，切入真车模式绝不混入模拟假数据，且首拍未读里程绝不造成后续跳变
    let tmp_dir = env::temp_dir().join("dicore_test_p1_car2_zero_fake");
    let _ = fs::remove_dir_all(&tmp_dir);
    fs::create_dir_all(&tmp_dir).expect("创建临时目录应成功");
    fs::write(
        tmp_dir.join("sim_car.json"),
        r#"{"totalKm":66729.0,"soc":78,"maintRemainKm":5265,"tyreFL":"2.15bar"}"#,
    )
    .expect("写入模拟存档应成功");

    rt.init_with_options(KernelInitOptions {
        use_mock_source: false,
        files_dir: Some(tmp_dir.to_string_lossy().to_string()),
        ..KernelInitOptions::default()
    });
    let cold_json = rt
        .sim_car
        .snapshot()
        .to_frontend_value()
        .expect("真车冷启动快照序列化应成功");
    assert_eq!(cold_json.get("tyreFL"), Some(&json!("--")));
    assert!(cold_json.get("totalKm").is_none());
    assert!(cold_json.get("soc").is_none());
    assert!(cold_json.get("maintRemainKm").is_none());

    // 首拍仅上报车速 0 与挡位 P（恰好与结构体初值一致），必须因 real_observed_fields 翻转立即产出增量帧，且不锁假里程基线
    let first_delta = rt
        .apply_real_signals_patch_delta(&json!({"speed": 0, "gear": "P"}), false)
        .expect("首拍增量计算应成功")
        .expect("首次观测到 speed=0/gear=P 必须触发增量推送");
    let first_parsed: serde_json::Value =
        serde_json::from_str(&first_delta.telemetry_json).expect("解析增量 JSON 应成功");
    assert_eq!(first_parsed.get("speed"), Some(&json!(0)));
    assert_eq!(first_parsed.get("gear"), Some(&json!("P")));
    assert!(first_parsed.get("totalKm").is_none());

    // 第 2 拍真实总里程 42_000.0 km（< 66729）到达，第 3 拍 42_003.6 km -> tripKm 必须精确等于 3.6 km（零跳变、零死锁）
    let _ = rt.apply_real_signals_patch_delta(&json!({"totalKm": 42_000.0}), false);
    let third_delta = rt
        .apply_real_signals_patch_delta(&json!({"totalKm": 42_003.6}), false)
        .expect("第 3 拍增量计算应成功")
        .expect("总里程推进 3.6km 必须产出增量帧");
    let third_parsed: serde_json::Value =
        serde_json::from_str(&third_delta.telemetry_json).expect("解析第 3 拍 JSON 应成功");
    assert_eq!(third_parsed.get("tripKm"), Some(&json!(3.6)));
    assert_eq!(third_parsed.get("tripSource"), Some(&json!("原车里程")));

    let _ = fs::remove_dir_all(&tmp_dir);
}

#[test]
fn test_l2_ffi_ota_manifest_verify_variant_select_and_park_gate_contract() {
    use ed25519_dalek::{Signer, SigningKey};

    let sk = SigningKey::from_bytes(&[0x55; 32]);
    let pubkey_hex: String = sk
        .verifying_key()
        .as_bytes()
        .iter()
        .map(|b| format!("{b:02x}"))
        .collect();

    let mut manifest = dicore_ota::OtaManifest {
        schema_version: 1,
        version_code: 209,
        version_name: "0.2.9-sim".to_string(),
        min_compatible_code: 200,
        published_at: "2027-01-02T23:00:00+08:00".to_string(),
        changelog: vec![
            "新增设置页左侧栏「关于」页面与纯手动主动在线升级闭环".to_string(),
            "新增 Rust dicore-ota 独立模块".to_string(),
        ],
        packages: dicore_ota::OtaPackageSet {
            byd_direct: dicore_ota::OtaPackageAsset {
                file_name: "cc.dicore.caros-v0.2.9-sim-byd-direct.apk".to_string(),
                size: 6_890_000,
                sha256: "1".repeat(64),
                urls: vec![
                    "https://127.0.0.1:18443/apks/cc.dicore.caros-v0.2.9-sim-byd-direct.apk"
                        .to_string(),
                ],
            },
            standard_launcher: dicore_ota::OtaPackageAsset {
                file_name: "cc.dicore.caros-v0.2.9-sim-standard-launcher.apk".to_string(),
                size: 6_890_100,
                sha256: "2".repeat(64),
                urls: vec![
                    "https://127.0.0.1:18443/apks/cc.dicore.caros-v0.2.9-sim-standard-launcher.apk"
                        .to_string(),
                ],
            },
        },
        signature_ed25519: "0".repeat(128),
    };
    let sig = sk.sign(manifest.canonical_signing_payload().as_bytes());
    manifest.signature_ed25519 = sig.to_bytes().iter().map(|b| format!("{b:02x}")).collect();
    let raw_json = serde_json::to_string(&manifest).expect("序列化 OTA 清单应成功");

    // 1. 普通无特权模式 (!uid2000_ready)：即使 prefer_standard_launcher=true 也强制锁定 bydDirect
    let eval_app =
        verify_and_evaluate_manifest_json(&raw_json, 208, true, false, true, Some(&pubkey_hex))
            .expect("无特权模式验签评估应通过");
    assert_eq!(eval_app.get("ok"), Some(&json!(true)));
    assert_eq!(eval_app.get("hasUpdate"), Some(&json!(true)));
    assert_eq!(eval_app.get("selectedVariant"), Some(&json!("bydDirect")));
    assert_eq!(
        eval_app.get("canSwitchToStandardLauncher"),
        Some(&json!(false))
    );

    // 2. UID 2000 就绪且勾选切换标准桌面：返回 standardLauncher
    let eval_priv =
        verify_and_evaluate_manifest_json(&raw_json, 208, true, true, true, Some(&pubkey_hex))
            .expect("UID 2000 特权模式验签评估应通过");
    assert_eq!(
        eval_priv.get("selectedVariant"),
        Some(&json!("standardLauncher"))
    );
    assert_eq!(
        eval_priv.get("canSwitchToStandardLauncher"),
        Some(&json!(true))
    );

    // 3. 驻车 P 挡门禁 JSON 契约：D 挡阻断 -> P 挡放行
    let d_gate = evaluate_park_gate_json("D", 18.5);
    assert_eq!(d_gate.get("allowed"), Some(&json!(false)));
    assert_eq!(d_gate.get("state"), Some(&json!("WaitingParkGear")));
    assert_eq!(d_gate.get("phase"), Some(&json!("waiting_park_gear")));

    let p_gate = evaluate_park_gate_json("P", 0.0);
    assert_eq!(p_gate.get("allowed"), Some(&json!(true)));
    assert_eq!(p_gate.get("state"), Some(&json!("ReadyToInstall")));
    assert_eq!(p_gate.get("phase"), Some(&json!("ready_to_install")));
}
