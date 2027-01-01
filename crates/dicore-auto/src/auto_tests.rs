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
