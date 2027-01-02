//! L1 契约单测：`car.telemetry` 45+ 标准字段、SimCar 原子持久化、信号清洗、特征检索与快捷车控。

use std::env;
use std::fs;

use serde_json::json;

use crate::actions::execute_quick_action;
use crate::feature_index::FeatureIndex;
use crate::signals::{
    adapt_odometer, decode_float_signal, decode_int_signal, format_tyre_bar,
    sanitize_steering_angle,
};
use crate::sim_car::SimCar;
use crate::trip_meter::SessionTripMeter;

#[test]
fn test_l1_telemetry_snapshot_45_plus_fields_contract_exact() {
    let sim = SimCar::new();
    let val = serde_json::to_value(sim.snapshot()).expect("TelemetrySnapshot 序列化应成功");
    let obj = val.as_object().expect("应序列化为 JSON 对象");

    // 精确校验原版 14 个内置插件消费的核心驼峰字段名、默认类型与单位格式
    assert_eq!(obj.get("speed"), Some(&json!(0)));
    assert_eq!(obj.get("gear"), Some(&json!("P")));
    assert_eq!(obj.get("soc"), Some(&json!(78)));
    assert_eq!(obj.get("socTarget"), Some(&json!(25)));
    assert_eq!(obj.get("socMode"), Some(&json!("force")));
    assert_eq!(obj.get("regenMode"), Some(&json!("high")));
    assert_eq!(obj.get("tyreFL"), Some(&json!("2.15bar")));
    assert_eq!(obj.get("tyreFR"), Some(&json!("2.12bar")));
    assert_eq!(obj.get("tyreRL"), Some(&json!("2.22bar")));
    assert_eq!(obj.get("tyreRR"), Some(&json!("2.22bar")));
    assert_eq!(obj.get("acOn"), Some(&json!(true)));
    assert_eq!(obj.get("acCool"), Some(&json!(true)));
    assert_eq!(obj.get("acCycleInner"), Some(&json!(true)));
    assert_eq!(obj.get("acWind"), Some(&json!(3)));
    assert_eq!(obj.get("acWindMode"), Some(&json!("face")));
    assert_eq!(obj.get("acTemp"), Some(&json!(24)));
    assert_eq!(obj.get("acPassTemp"), Some(&json!(24)));
    assert_eq!(obj.get("innerTemp"), Some(&json!(22)));
    assert_eq!(obj.get("outerTemp"), Some(&json!(12)));
    assert_eq!(obj.get("steeringAngleDeg"), Some(&json!(0.0)));
    assert_eq!(obj.get("totalKm"), Some(&json!(66729.0)));
    assert_eq!(obj.get("hevKm"), Some(&json!(29160)));
    assert_eq!(obj.get("evKm"), Some(&json!(37569)));
    assert_eq!(obj.get("last50ElecPhm"), Some(&json!(13.6)));
    assert_eq!(obj.get("last50FuelPhm"), Some(&json!(3.8)));
    assert_eq!(obj.get("windows"), Some(&json!([0, 0, 0, 0])));
    assert_eq!(obj.get("doorFL"), Some(&json!(false)));
    assert_eq!(obj.get("belt"), Some(&json!(true)));
    assert_eq!(obj.get("controlChannel"), Some(&json!("Sim")));
    assert_eq!(obj.get("controlRestricted"), Some(&json!(false)));
    assert_eq!(
        obj.get("controlAccess"),
        Some(&json!({"ac": true, "setting": true, "charging": true, "vehicle": true}))
    );
    assert!(obj.len() >= 58, "标准遥测字段数必须完整覆盖 45+ 项契约");
}

#[test]
fn test_l1_sim_car_coerce_and_atomic_persistence() {
    let dir = env::temp_dir().join("dicore_test_sim_car_v2");
    let _ = fs::remove_dir_all(&dir);
    let path = dir.join("sim_car.json");

    let mut sim = SimCar::load_or_default(&path);
    let updated = sim
        .patch_json(&json!({
            "speed": 68,
            "gear": "D",
            "soc": 82,
            "tyreFL": "2.40bar",
            "headlightLevel": 2.3,
            "steeringAngleDeg": -135.64,
            "altitudeM": 398.26,
            "headingDeg": 359.7,
            "controlChannel": "SDK",
            "controlAccess": {"ac": true, "setting": false, "charging": true, "vehicle": true},
            "invalidSpeed": 999,
            "tyreFR": "9.99bar",
            "acTemp": 99
        }))
        .expect("补丁写入应成功");
    assert_eq!(updated, 10);
    assert_eq!(sim.snapshot().speed, 68);
    assert_eq!(sim.snapshot().gear, "D");
    assert_eq!(sim.snapshot().tyre_fl, "2.40bar");
    assert_eq!(sim.snapshot().tyre_fr, "2.12bar"); // 非法 9.99bar 被拒绝，保留默认值
    assert_eq!(sim.snapshot().ac_temp, 24); // 非法 99℃ 被拒绝
    assert!((sim.snapshot().headlight_level - 2.5).abs() < 1e-6);
    assert!((sim.snapshot().steering_angle_deg - (-135.6)).abs() < 1e-6);
    assert_eq!(sim.snapshot().altitude_m, Some(398.5));
    assert_eq!(sim.snapshot().heading_deg, Some(0.0));
    assert_eq!(sim.snapshot().control_channel, "SDK");
    assert!(sim.snapshot().control_access.ac && !sim.snapshot().control_access.setting);
    assert!(!sim.snapshot().control_restricted);

    // 重新从磁盘加载验证原子持久化无损恢复
    let reloaded = SimCar::load_or_default(&path);
    assert_eq!(reloaded.snapshot().speed, 68);
    assert_eq!(reloaded.snapshot().gear, "D");
    assert_eq!(reloaded.snapshot().tyre_fl, "2.40bar");

    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn test_l1_vehicle_signals_decoding_and_sentinel_filtering() {
    // 胎压格式化与哨兵过滤
    assert_eq!(format_tyre_bar(240), Some("2.40bar".to_string()));
    assert_eq!(format_tyre_bar(0), None);
    assert_eq!(format_tyre_bar(65535), None);

    // 里程 0.1km vs 1km 自适应
    assert!((adapt_odometer(667_290, Some(37_569), Some(29_160)) - 66_729.0).abs() < 1e-4);
    assert!((adapt_odometer(66_729, Some(37_569), Some(29_160)) - 66_729.0).abs() < 1e-4);

    // 特殊哨兵拦截：发动机转速 8191、电机转速 15000、小计里程 2047/4095、转角 -10011/-10013/65535
    assert_eq!(decode_int_signal("engineRpm", 8191), None);
    assert_eq!(decode_int_signal("motorRpm", 15000), None);
    assert_eq!(decode_int_signal("motorRpm", -10013), None);
    assert_eq!(decode_int_signal("motorRpm", -3200), Some(json!(3200)));
    assert_eq!(decode_float_signal("journeyKm", 2047.0), None);
    assert_eq!(decode_float_signal("journeyKm", 4095.0), None);
    assert_eq!(decode_float_signal("journeyKm", 38.64), Some(json!(38.6)));
    assert_eq!(sanitize_steering_angle(-10011.0), None);
    assert_eq!(sanitize_steering_angle(65535.0), None);
    assert_eq!(sanitize_steering_angle(-42.36), Some(-42.4));

    // 空调风向、保电模式、座椅挡位解码
    assert_eq!(decode_int_signal("acWindMode", 2), Some(json!("face_feet")));
    assert_eq!(decode_int_signal("socMode", 2), Some(json!("force")));
    assert_eq!(decode_int_signal("driverSeatVent", 3), Some(json!(2)));
}

#[test]
fn test_l1_feature_search_and_quick_actions_and_trip_meter() {
    let idx = FeatureIndex::with_builtin_catalog();
    let hits = idx.search_fids("AC_TEMP|SEAT_VENT", 50);
    assert!(hits.len() >= 4);
    assert!(idx.resolve_id("AC_TEMP_MAIN_SET").is_some());
    assert_eq!(idx.resolve_id("0x1de00004"), Some(0x1DE0_0004));

    let mut sim = SimCar::new();
    let res = execute_quick_action(&mut sim, "ac_temp", &json!({"value": 21}), false);
    assert!(res.ok && res.simulated);
    assert_eq!(sim.snapshot().ac_temp, 21);

    let seat_res = execute_quick_action(
        &mut sim,
        "driver_seat_vent",
        &json!({"enabled": true, "level": 3}),
        false,
    );
    assert!(seat_res.ok);
    assert_eq!(sim.snapshot().driver_seat_vent, 3);

    // 严禁执行底盘制动/转向等非白名单动作
    let blocked = execute_quick_action(
        &mut sim,
        "chassis_brake_torque",
        &json!({"value": 99}),
        false,
    );
    assert!(!blocked.ok);

    // 会话行程增量计算（含 P1-CAR2 真车冷启动首拍未观测到 totalKm 时严禁锁定 66729.0 假基线）
    let mut meter = SessionTripMeter::new(1_000);
    let mut snap = sim.snapshot().clone();
    snap.configure_hardware_mode(true);
    // 首拍：distance 分组尚未返回有效值，不得锁定 66729.0 km 或 soc=78 假基线
    meter.apply_to_real_snapshot(&mut snap, 2_000, 18.3, 48.0);
    assert!(!snap.is_real_field_observed("tripKm"));
    assert_eq!(snap.trip_source, "等待读取");

    // 第 2 拍：真车真实总里程 80_000.0 km（> 66729）首次到达，必须锁定 80_000.0 为基线（绝不暴增 13271 km）
    snap.total_km = 80_000.0;
    snap.total_elec_kwh = 3_100.0;
    snap.mark_real_field_observed("totalKm");
    snap.mark_real_field_observed("totalElecKwh");
    meter.apply_to_real_snapshot(&mut snap, 5_000, 18.3, 48.0);
    assert!((snap.trip_km - 0.0).abs() < 1e-6);
    assert!(snap.is_real_field_observed("tripKm"));

    // 第 3 拍：行驶 12.4 km，消耗 1.85 kWh
    snap.total_km += 12.4;
    snap.total_elec_kwh += 1.85;
    meter.apply_to_real_snapshot(&mut snap, 62_000, 18.3, 48.0);
    assert!((snap.trip_km - 12.4).abs() < 1e-6);
    assert!((snap.trip_elec_kwh - 1.85).abs() < 1e-6);
    assert_eq!(snap.trip_seconds, 61);
    assert_eq!(snap.trip_source, "原车里程");
}
