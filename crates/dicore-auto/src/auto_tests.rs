//! `dicore-auto` L1 确定性单元测试（虚拟时钟脉冲防抖、超速解除盲区、倒车降音与危险写拦截）。

use dicore_protocol::{
    AutoAction, BlindSpotCloseReason, BlindSpotSide, BydFeatureId, GearPosition, PowerMode,
    TurnSignalState, VehicleState, VolumeDuckReason, FORBIDDEN_FEATURE_BRAKE_TORQUE,
    FORBIDDEN_FEATURE_POWERTRAIN_REQUEST, FORBIDDEN_FEATURE_STEERING_TORQUE,
};

use crate::clock::VirtualClock;
use crate::engine::{validate_whitelisted_write, AutomationEngine};

#[test]
fn test_l1_turn_signal_pulse_blinking_never_twitches_360_camera() {
    let clock = VirtualClock::new(10_000);
    let mut engine = AutomationEngine::new();
    let mut state = VehicleState {
        gear: GearPosition::Drive,
        speed_kmh: 18.0,
        ..VehicleState::default()
    };

    // t=10000ms：左转向灯首次脉冲高电平（对应比亚迪总线值 2）-> 仅打开 1 次左侧盲区影像
    state.turn_signal = TurnSignalState::Left;
    let act1 = engine.evaluate_with_clock(&state, &clock);
    assert_eq!(
        act1,
        vec![AutoAction::OpenBlindSpotCamera {
            side: BlindSpotSide::Left
        }]
    );

    // 模拟转向灯以 400ms 周期在 Off(0) / Left(2) 之间连续闪烁跳变：防抖窗口 1200ms 内绝不关闭或重开
    for signal in [
        TurnSignalState::Off,
        TurnSignalState::Left,
        TurnSignalState::Off,
        TurnSignalState::Left,
        TurnSignalState::Off,
    ] {
        clock.advance_ms(400);
        state.turn_signal = signal;
        let actions = engine.evaluate_with_clock(&state, &clock);
        assert!(actions.is_empty(), "闪烁脉冲间隙严禁产生开关抽搐动作");
    }

    // 转向灯拨杆回位后持续熄灭满 1200ms（前面已熄灭 400ms，再推进 900ms 合计 1300ms >= 1200ms）
    clock.advance_ms(900);
    let close_act = engine.evaluate_with_clock(&state, &clock);
    assert_eq!(
        close_act,
        vec![AutoAction::CloseBlindSpotCamera {
            reason: BlindSpotCloseReason::TurnSignalEnded
        }]
    );
}

#[test]
fn test_l1_speed_exceeding_35kmh_immediately_dismisses_blind_spot_popup() {
    let clock = VirtualClock::new(20_000);
    let mut engine = AutomationEngine::new();
    let mut state = VehicleState {
        gear: GearPosition::Drive,
        speed_kmh: 22.0,
        turn_signal: TurnSignalState::Right,
        ..VehicleState::default()
    };

    assert_eq!(
        engine.evaluate_with_clock(&state, &clock),
        vec![AutoAction::OpenBlindSpotCamera {
            side: BlindSpotSide::Right
        }]
    );

    // 转向灯仍在闪烁，但车速加速至 42.0 km/h（> 35.0 km/h 安全阈值）-> 立即强制解除弹窗
    clock.advance_ms(300);
    state.speed_kmh = 42.0;
    assert_eq!(
        engine.evaluate_with_clock(&state, &clock),
        vec![AutoAction::CloseBlindSpotCamera {
            reason: BlindSpotCloseReason::SpeedExceededThreshold
        }]
    );

    // 持续高速打灯期间严禁重新弹出
    clock.advance_ms(300);
    assert!(engine.evaluate_with_clock(&state, &clock).is_empty());
}

#[test]
fn test_l1_reverse_gear_volume_ducking_and_str_standby() {
    let clock = VirtualClock::new(30_000);
    let mut engine = AutomationEngine::new();
    let mut state = VehicleState {
        gear: GearPosition::Reverse,
        ..VehicleState::default()
    };

    // 挂 R 挡自动压低媒体音量至 20%
    assert_eq!(
        engine.evaluate_with_clock(&state, &clock),
        vec![AutoAction::DuckMediaVolume {
            target_percent: 20,
            reason: VolumeDuckReason::ReverseGearEngaged
        }]
    );

    // 挂回 P 挡自动恢复媒体音量
    clock.advance_ms(2_000);
    state.gear = GearPosition::Park;
    assert_eq!(
        engine.evaluate_with_clock(&state, &clock),
        vec![AutoAction::RestoreMediaVolume]
    );

    // 进入 STR 浅休眠立即发出低功耗挂起指令
    clock.advance_ms(500);
    state.power_mode = PowerMode::StrSleep;
    assert_eq!(
        engine.evaluate_with_clock(&state, &clock),
        vec![AutoAction::EnterLowPowerStandby]
    );
}

#[test]
fn test_l1_non_whitelisted_and_chassis_features_100_percent_blocked() {
    // 舒适域白名单特征允许写入
    assert_eq!(
        validate_whitelisted_write(BydFeatureId::AcTargetTemp.code()),
        Ok(BydFeatureId::AcTargetTemp)
    );
    assert_eq!(
        validate_whitelisted_write(BydFeatureId::SeatVentilationLevel.code()),
        Ok(BydFeatureId::SeatVentilationLevel)
    );

    // 底盘制动、转向力矩、动力请求、只读车速以及未知编码 100% 拦截
    for dangerous_code in [
        FORBIDDEN_FEATURE_BRAKE_TORQUE,
        FORBIDDEN_FEATURE_STEERING_TORQUE,
        FORBIDDEN_FEATURE_POWERTRAIN_REQUEST,
        BydFeatureId::VehicleSpeed.code(),
        0xDEAD_BEEF,
    ] {
        assert!(validate_whitelisted_write(dangerous_code).is_err());
    }
}

#[test]
fn test_v025_song_plus_dmi_seasonal_seat_reverse_duck_and_park_window_alert() {
    use crate::cabin_assist::{
        DmICabinLinkageAction, DmICabinLinkageInput, DmICabinLinkageTracker,
    };

    // 1. 冬季低温 (6.0℃ <= 10℃) 冷启动首次读到真实 innerTemp -> 开启加热 2 挡，满 15 分钟自动降为 1 挡
    let mut winter_tracker = DmICabinLinkageTracker::new();
    let mut inp = DmICabinLinkageInput {
        now_ms: 1_000,
        seasonal_seat_enabled: true,
        r_gear_duck_enabled: true,
        p_window_alert_enabled: true,
        inner_temp_c: Some(6.0),
        driver_seat_heat: Some(0),
        driver_seat_vent: Some(0),
        gear: Some("P"),
        door_duck_active: false,
        driver_belt: Some(true),
        any_window_open: Some(false),
        current_music_vol: 11,
    };
    let act_start = winter_tracker.evaluate_tick(&inp);
    assert!(matches!(
        act_start.as_slice(),
        [DmICabinLinkageAction::SetDriverSeatHeat { level: 2, .. }]
    ));

    // 总线回传已进入 2 挡，运行 15 分钟后自动降为 1 挡
    inp.now_ms += 2_000;
    inp.driver_seat_heat = Some(2);
    assert!(winter_tracker.evaluate_tick(&inp).is_empty());

    inp.now_ms += DmICabinLinkageTracker::SEAT_STEP_DOWN_DURATION_MS;
    let act_step = winter_tracker.evaluate_tick(&inp);
    assert!(matches!(
        act_step.as_slice(),
        [DmICabinLinkageAction::SetDriverSeatHeat { level: 1, .. }]
    ));

    // 2. 夏季高温 (33.0℃ >= 30℃) 开启通风 2 挡，期间车主手动改到 3 挡 -> 立即退出自动接管（满 15 分钟不再强降 1 挡）
    let mut summer_tracker = DmICabinLinkageTracker::new();
    inp.now_ms = 10_000;
    inp.inner_temp_c = Some(33.0);
    inp.driver_seat_vent = Some(0);
    let summer_start = summer_tracker.evaluate_tick(&inp);
    assert!(matches!(
        summer_start.as_slice(),
        [DmICabinLinkageAction::SetDriverSeatVent { level: 2, .. }]
    ));
    inp.now_ms += 1_000;
    inp.driver_seat_vent = Some(2);
    summer_tracker.evaluate_tick(&inp);
    // 车主手动切为 3 挡
    inp.now_ms += 2_000;
    inp.driver_seat_vent = Some(3);
    assert!(summer_tracker.evaluate_tick(&inp).is_empty());
    assert!(summer_tracker.is_seat_manual_overridden());
    inp.now_ms += DmICabinLinkageTracker::SEAT_STEP_DOWN_DURATION_MS + 5_000;
    assert!(
        summer_tracker.evaluate_tick(&inp).is_empty(),
        "人工手动调挡后严禁在 15 分钟时强行降回 1 挡"
    );

    // 3. 挂 R 挡倒车自动将音量从 11 压低至 3，切 D 挡平滑恢复 11
    inp.gear = Some("R");
    inp.current_music_vol = 11;
    let r_acts = winter_tracker.evaluate_tick(&inp);
    assert!(matches!(
        r_acts.as_slice(),
        [DmICabinLinkageAction::SetMusicVolume { target_vol: 3, .. }]
    ));
    inp.current_music_vol = 3;
    inp.gear = Some("D");
    let d_acts = winter_tracker.evaluate_tick(&inp);
    assert!(matches!(
        d_acts.as_slice(),
        [DmICabinLinkageAction::SetMusicVolume { target_vol: 11, .. }]
    ));

    // 4. 挂 P 挡主驾解安全带 (true -> false) 且存在未关严车窗 -> 立即提醒，60 秒冷却期内不重复轰炸
    inp.gear = Some("P");
    inp.driver_belt = Some(true);
    inp.any_window_open = Some(true);
    winter_tracker.evaluate_tick(&inp);

    inp.now_ms += 1_000;
    inp.driver_belt = Some(false);
    let win_acts = winter_tracker.evaluate_tick(&inp);
    assert_eq!(
        win_acts,
        vec![DmICabinLinkageAction::AlertUnclosedWindow {
            message: "请注意，检测到车窗尚未关严".to_string()
        }]
    );

    // 冷却期内再次系带解带不重复触发，满 60 秒后恢复可提醒
    inp.now_ms += 10_000;
    inp.driver_belt = Some(true);
    winter_tracker.evaluate_tick(&inp);
    inp.now_ms += 1_000;
    inp.driver_belt = Some(false);
    assert!(winter_tracker.evaluate_tick(&inp).is_empty());
}
