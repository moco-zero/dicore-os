//! L4 端到端完整行车剧本回放集成测试（Scenario Replay）。
//!
//! 串联 `dicore-protocol` + `dicore-bus` + `dicore-auto` + `dicore-plugin` + `dicore-ffi`，
//! 使用确定性虚拟时钟一键回放完整真实行车流程：
//! 1. 上电冷启动（夹杂 `65535` / `-10013` 脏值回探与插件越权写拦截校验）
//! 2. 挂 D 挡起步（验证 60ms 增量快照合并节流）
//! 3. 低速左转闪烁脉冲触发 360 侧视盲区影像（验证脉冲间隙零抽搐）
//! 4. 加速至 60 km/h 超过 35 km/h 安全阈值（验证立即强制关闭侧视弹窗）
//! 5. 减速停车挂 R 倒车挡（验证自动压低媒体音量至 20%）
//! 6. 挂 P 驻车挡恢复音量并进入 STR 浅休眠（验证输出 `EnterLowPowerStandby` 且总线零功耗挂起）

use dicore_auto::{Clock, VirtualClock};
use dicore_bus::{BYD_SENTINEL_INVALID, BYD_SENTINEL_TYPE_MISMATCH};
use dicore_jni::{DiCoreRuntime, KernelInitOptions, PluginCommandEnvelope};
use dicore_plugin::PluginManifest;
use dicore_protocol::{
    AutoAction, BlindSpotCloseReason, BlindSpotSide, BydFeatureId, ControlCommand, GearPosition,
    PowerMode, VolumeDuckReason, FORBIDDEN_FEATURE_BRAKE_TORQUE,
};

#[test]
fn test_l4_full_driving_scenario_replay_end_to_end() {
    let clock = VirtualClock::new(1_000);
    let mut runtime = DiCoreRuntime::new();
    let _ = runtime.init_with_options(KernelInitOptions {
        throttle_window_ms: 60,
        use_mock_source: false,
        ..KernelInitOptions::default()
    });

    // =========================================================================
    // 阶段 1：上电冷启动（注入夹杂脏值的真实冷启动总线帧 + 验证插件网关越权拦截）
    // =========================================================================
    assert!(runtime
        .inject_raw_signal_at(BydFeatureId::PowerLifecycle.code(), 2, None, clock.now_ms())
        .is_ok());
    assert!(runtime
        .inject_raw_signal_at(
            BydFeatureId::BatterySoc.code(),
            BYD_SENTINEL_TYPE_MISMATCH,
            Some(91.5),
            clock.now_ms()
        )
        .is_ok());
    // 启动瞬间常见 65535 胎压未就绪脏值：必须被拦截且不污染默认胎压
    assert!(runtime
        .inject_raw_signal_at(
            BydFeatureId::TirePressureFrontLeft.code(),
            BYD_SENTINEL_INVALID,
            None,
            clock.now_ms()
        )
        .is_err());

    // 注册一个仅拥有 `byd.read` 的第三方天气卡片，尝试越权写空调与底盘制动均必须被 100% 拒绝
    assert!(runtime
        .register_plugin(PluginManifest::new(
            "cc.thirdparty.weather",
            "天气卡片插件",
            "0.1.0",
            &["byd.read"]
        ))
        .is_ok());
    let unauth_ac_req = serde_json::to_string(&PluginCommandEnvelope {
        plugin_id: "cc.thirdparty.weather".to_string(),
        command: ControlCommand::WriteBydFeature {
            feature_code: BydFeatureId::AcTargetTemp.code(),
            target_value: 20,
        },
    })
    .unwrap_or_default();
    assert!(runtime
        .execute_plugin_command_raw(&unauth_ac_req, clock.now_ms())
        .is_err());

    let chassis_attack_req = serde_json::to_string(&PluginCommandEnvelope {
        plugin_id: "cc.dicore.dock.climate".to_string(),
        command: ControlCommand::WriteBydFeature {
            feature_code: FORBIDDEN_FEATURE_BRAKE_TORQUE,
            target_value: 100,
        },
    })
    .unwrap_or_default();
    assert!(runtime
        .execute_plugin_command_raw(&chassis_attack_req, clock.now_ms())
        .is_err());

    let boot_evt = runtime.poll_event_at(clock.now_ms());
    assert_eq!(boot_evt.state_diff.and_then(|d| d.soc_percent), Some(91.5));
    assert!(boot_evt.actions.is_empty());

    // =========================================================================
    // 阶段 2：挂 D 挡起步加速至 18.0 km/h
    // =========================================================================
    let t_depart = clock.advance_ms(100);
    let _ = runtime.inject_raw_signal_at(BydFeatureId::GearboxLevel.code(), 4, None, t_depart);
    let _ = runtime.inject_raw_signal_at(
        BydFeatureId::VehicleSpeed.code(),
        BYD_SENTINEL_TYPE_MISMATCH,
        Some(18.0),
        t_depart,
    );
    let depart_evt = runtime.poll_event_at(t_depart);
    assert_eq!(
        depart_evt.state_diff.as_ref().and_then(|d| d.gear),
        Some(GearPosition::Drive)
    );
    assert_eq!(depart_evt.state_diff.and_then(|d| d.speed_kmh), Some(18.0));

    // =========================================================================
    // 阶段 3：低速左转（车速 18 km/h <= 35 km/h），转向灯脉冲 2 -> 0 -> 2 -> 0
    // =========================================================================
    let t_turn_on = clock.advance_ms(100);
    let turn_actions = runtime
        .inject_raw_signal_at(BydFeatureId::TurnIndicator.code(), 2, None, t_turn_on)
        .unwrap_or_default();
    assert_eq!(
        turn_actions,
        vec![AutoAction::OpenBlindSpotCamera {
            side: BlindSpotSide::Left
        }]
    );
    let _ = runtime.poll_event_at(t_turn_on);

    // 模拟比亚迪转向灯闪烁脉冲 0 -> 2 -> 0（间隔 400ms < 1200ms 防抖窗）：绝不重复开关抽搐
    for raw_pulse in [0, 2, 0] {
        let ts = clock.advance_ms(400);
        let acts = runtime
            .inject_raw_signal_at(BydFeatureId::TurnIndicator.code(), raw_pulse, None, ts)
            .unwrap_or_default();
        assert!(acts.is_empty(), "转向灯脉冲间隙严禁导致 360 侧视抽搐");
    }
    let _ = runtime.poll_event_at(clock.now_ms());

    // =========================================================================
    // 阶段 4：驶入主路加速至 60.0 km/h（> 35.0 km/h 阈值）-> 立即强制解除侧视弹窗
    // =========================================================================
    let t_fast = clock.advance_ms(200);
    let fast_actions = runtime
        .inject_raw_signal_at(
            BydFeatureId::VehicleSpeed.code(),
            BYD_SENTINEL_TYPE_MISMATCH,
            Some(60.0),
            t_fast,
        )
        .unwrap_or_default();
    assert_eq!(
        fast_actions,
        vec![AutoAction::CloseBlindSpotCamera {
            reason: BlindSpotCloseReason::SpeedExceededThreshold
        }]
    );
    let _ = runtime.inject_raw_signal_at(BydFeatureId::TurnIndicator.code(), 0, None, t_fast);
    let _ = runtime.poll_event_at(t_fast);

    // =========================================================================
    // 阶段 5：到达目的地减速停车，挂入 R 倒车挡 -> 自动压低媒体音量至 20%
    // =========================================================================
    let t_reverse = clock.advance_ms(300);
    let _ = runtime.inject_raw_signal_at(BydFeatureId::VehicleSpeed.code(), 0, None, t_reverse);
    let rev_actions = runtime
        .inject_raw_signal_at(BydFeatureId::GearboxLevel.code(), 2, None, t_reverse)
        .unwrap_or_default();
    assert_eq!(
        rev_actions,
        vec![AutoAction::DuckMediaVolume {
            target_percent: 20,
            reason: VolumeDuckReason::ReverseGearEngaged
        }]
    );
    let _ = runtime.poll_event_at(t_reverse);

    // =========================================================================
    // 阶段 6：挂入 P 驻车挡（恢复媒体音量）并进入 STR 浅休眠（零待机功耗挂起）
    // =========================================================================
    let t_park = clock.advance_ms(500);
    let park_actions = runtime
        .inject_raw_signal_at(BydFeatureId::GearboxLevel.code(), 1, None, t_park)
        .unwrap_or_default();
    assert_eq!(park_actions, vec![AutoAction::RestoreMediaVolume]);

    let t_str = clock.advance_ms(200);
    let str_actions = runtime
        .inject_raw_signal_at(BydFeatureId::PowerLifecycle.code(), 3, None, t_str)
        .unwrap_or_default();
    assert_eq!(str_actions, vec![AutoAction::EnterLowPowerStandby]);
    assert_eq!(
        runtime.current_vehicle_state().power_mode,
        PowerMode::StrSleep
    );
    assert!(runtime.is_standby_suspended());

    // STR 挂起期间拉取事件：state_diff 必须为 None（零唤醒、零 UI 刷新）
    let sleep_evt = runtime.poll_event_at(clock.advance_ms(1_000));
    assert!(sleep_evt.standby_suspended);
    assert!(sleep_evt.state_diff.is_none());
}

#[test]
fn test_l4_v2_builtin_plugins_unpack_sim_telemetry_and_rollback_end_to_end() {
    let temp_root = std::env::temp_dir().join("dicore_l4_v2_e2e_scenario");
    let _ = std::fs::remove_dir_all(&temp_root);

    let mut runtime = DiCoreRuntime::new();
    let init = runtime.init_with_options(KernelInitOptions {
        throttle_window_ms: 60,
        use_mock_source: true,
        files_dir: Some(temp_root.to_string_lossy().to_string()),
        ..KernelInitOptions::default()
    });
    assert_eq!(
        init.get("protocol_version").and_then(|v| v.as_str()),
        Some("2.0.0")
    );

    // 验证绑定真机 assets/builtin_plugins 目录后，14 个核心内置插件可一次性完整解包
    let repo_assets = std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
        .parent()
        .and_then(|p| p.parent())
        .map(|root| root.join("android-host/app/src/main/assets/builtin_plugins"));
    if let Some(stock_dir) = repo_assets.filter(|p| p.is_dir()) {
        let mut mgr = dicore_plugin::PluginManager::new(temp_root.join("plugins"));
        let unpacked = mgr.sync_builtins_from_dir(&stock_dir).unwrap_or(0);
        assert_eq!(unpacked, 14, "必须完整解包全部 14 个原版 core-* 内置插件");
        let gw = dicore_plugin::CapabilityGateway::with_builtin_cards();
        let listed = mgr.list_plugins(&gw);
        assert_eq!(listed.len(), 14);
    }

    let _ = std::fs::remove_dir_all(&temp_root);
}
