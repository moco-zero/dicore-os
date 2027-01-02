//! `dicore-protocol` 协议契约独立单元测试。

use crate::event::StateDiff;
use crate::feature_id::{
    classify_feature_code, BydFeatureId, FeatureSafetyClass, FORBIDDEN_FEATURE_BRAKE_TORQUE,
};
use crate::telemetry::TelemetrySnapshot;
use crate::vehicle::VehicleState;

#[test]
fn test_feature_safety_classification() {
    assert_eq!(
        classify_feature_code(BydFeatureId::VehicleSpeed.code()),
        FeatureSafetyClass::TelemetryReadOnly
    );
    assert_eq!(
        classify_feature_code(BydFeatureId::AcTargetTemp.code()),
        FeatureSafetyClass::ComfortWhitelistedWrite
    );
    assert_eq!(
        classify_feature_code(FORBIDDEN_FEATURE_BRAKE_TORQUE),
        FeatureSafetyClass::ForbiddenOrUnknown
    );
}

#[test]
fn test_state_diff_omits_unchanged_fields() {
    let base = VehicleState::default();
    let mut next = base.clone();
    assert!(StateDiff::between(&base, &next, 100).is_none());

    next.speed_kmh = 52.4;
    let diff = StateDiff::between(&base, &next, 160);
    assert!(diff.is_some());
    if let Some(d) = diff {
        assert_eq!(d.speed_kmh, Some(52.4));
        assert!(d.gear.is_none());
        let encoded = serde_json::to_string(&d).unwrap_or_default();
        assert!(encoded.contains("\"speed_kmh\":52.4"));
        assert!(!encoded.contains("\"gear\""));
    }
}

#[test]
fn test_telemetry_semantic_fingerprint_parked_idle_short_circuit_and_wakeup() {
    let base = TelemetrySnapshot {
        ts: 1_000,
        trip_seconds: 3,
        ..TelemetrySnapshot::default()
    };

    // 1. P 挡驻车静止且 trip_km == 0.0 时，ts 与 trip_seconds 持续递增不改变语义指纹（实现 0 WebView 推送）
    let mut parked_later = base.clone();
    parked_later.ts = 65_000;
    parked_later.trip_seconds = 67;
    assert!(base.is_parked_idle());
    assert!(parked_later.is_parked_idle());
    assert_eq!(
        base.semantic_fingerprint(),
        parked_later.semantic_fingerprint()
    );
    assert!(base.semantically_eq(&parked_later));

    // 2. P 挡静止期间一旦调节空调、座椅通风、胎压或 Wi-Fi 状态，立即产出新指纹唤醒推送
    let mut ac_changed = parked_later.clone();
    ac_changed.ac_temp = 21;
    assert_ne!(
        base.semantic_fingerprint(),
        ac_changed.semantic_fingerprint()
    );
    assert!(!base.semantically_eq(&ac_changed));

    // 3. 一旦切入 D 挡（或车速 > 0 / trip_km > 0），脱离驻车静默态，且行驶中 trip_seconds 秒跳正常产出新指纹
    let mut driving_t1 = base.clone();
    driving_t1.gear = "D".to_string();
    driving_t1.speed = 42;
    driving_t1.trip_km = 0.6;
    driving_t1.trip_seconds = 80;
    assert!(!driving_t1.is_parked_idle());
    assert!(!base.semantically_eq(&driving_t1));

    let mut driving_t2 = driving_t1.clone();
    driving_t2.trip_seconds = 81;
    assert_ne!(
        driving_t1.semantic_fingerprint(),
        driving_t2.semantic_fingerprint()
    );
    assert!(!driving_t1.semantically_eq(&driving_t2));

    // 4. 行驶产生 trip_km > 0 后停车重新挂回 P 挡：
    //    - D -> P 首帧必须判定不等价（触发到达快照推送）；
    //    - 此后保持 P 挡且 speed == 0 时，即使 trip_km > 0 且 trip_seconds 递增，也必须重新恢复零推送短路！
    let mut reparked_t1 = driving_t2.clone();
    reparked_t1.gear = "P".to_string();
    reparked_t1.speed = 0;
    reparked_t1.trip_km = 4.8;
    reparked_t1.trip_seconds = 320;
    assert!(
        reparked_t1.is_parked_idle(),
        "行驶后挂回 P 挡且车速为 0 时必须重新进入 is_parked_idle 驻车节流态"
    );
    assert!(
        !driving_t2.semantically_eq(&reparked_t1),
        "从 D 挡切回 P 挡的首帧必须触发语义变更推送"
    );

    let mut reparked_t2 = reparked_t1.clone();
    reparked_t2.ts = 395_000;
    reparked_t2.trip_seconds = 395;
    assert!(reparked_t2.is_parked_idle());
    assert_eq!(
        reparked_t1.semantic_fingerprint(),
        reparked_t2.semantic_fingerprint(),
        "行驶后挂回 P 挡静止期间 trip_seconds 秒跳严禁改变语义指纹"
    );
    assert!(reparked_t1.semantically_eq(&reparked_t2));
}

#[test]
fn test_real_car_control_access_derivation_and_env_fingerprint() {
    let mut snap = TelemetrySnapshot::default();
    assert_eq!(snap.control_channel, "Sim");
    assert!(!snap.control_restricted);
    assert!(
        snap.control_access.ac
            && snap.control_access.setting
            && snap.control_access.charging
            && snap.control_access.vehicle
    );

    // 切入真车冷启动未采样态：必须零假阳，四域全 false 且 control_restricted = true
    snap.configure_hardware_mode(true);
    assert_eq!(snap.control_channel, "SDK");
    assert!(snap.control_restricted);
    assert!(snap.control_access.is_all_restricted());

    // 模拟 autoService == null 全组“无服务”：严禁产生假阳
    for grp in [
        "climate",
        "seats",
        "headlight",
        "energy",
        "doors",
        "light",
        "drive",
    ] {
        snap.channel_status
            .insert(grp.to_string(), "无服务".to_string());
    }
    snap.derive_real_control_access();
    assert!(snap.control_restricted);
    assert!(!snap.control_access.ac && !snap.control_access.setting);

    // 模拟宋PLUS DM-i 真车部分分组可读、energy 未授权
    snap.channel_status
        .insert("climate".to_string(), "可读".to_string());
    snap.channel_status
        .insert("seats".to_string(), "可读".to_string());
    snap.channel_status
        .insert("headlight".to_string(), "无有效值".to_string());
    snap.channel_status
        .insert("energy".to_string(), "未授权".to_string());
    snap.channel_status
        .insert("doors".to_string(), "可读".to_string());
    snap.channel_status
        .insert("light".to_string(), "可读".to_string());
    snap.channel_status
        .insert("drive".to_string(), "可读".to_string());
    snap.derive_real_control_access();
    assert!(snap.control_access.ac);
    assert!(snap.control_access.setting);
    assert!(!snap.control_access.charging);
    assert!(snap.control_access.vehicle);
    assert!(!snap.control_restricted);

    // 海拔与航向变更必须触发语义指纹更新，且 None 时省略 JSON 字段
    let fp_before = snap.semantic_fingerprint();
    let json_without_env = serde_json::to_string(&snap).unwrap_or_default();
    assert!(!json_without_env.contains("altitudeM"));
    assert!(!json_without_env.contains("headingDeg"));

    let mut with_env = snap.clone();
    with_env.altitude_m = Some(412.5);
    with_env.heading_deg = Some(278.0);
    assert_ne!(fp_before, with_env.semantic_fingerprint());
    assert!(!snap.semantically_eq(&with_env));
    let json_with_env = serde_json::to_string(&with_env).unwrap_or_default();
    assert!(json_with_env.contains("\"altitudeM\":412.5"));
    assert!(json_with_env.contains("\"headingDeg\":278.0"));

    // P1-CAR2: "响应无效" / "读取失败" 严禁产生 controlAccess 假阳；真车前端序列化严禁泄露未采样假值
    let mut err_ch = TelemetrySnapshot::default();
    err_ch.configure_hardware_mode(true);
    for grp in [
        "climate",
        "seats",
        "headlight",
        "energy",
        "doors",
        "light",
        "drive",
    ] {
        err_ch
            .channel_status
            .insert(grp.to_string(), "响应无效".to_string());
    }
    err_ch.derive_real_control_access();
    assert!(err_ch.control_restricted);
    assert!(err_ch.control_access.is_all_restricted());

    // seats/headlight 均为 "无字段" 但 energy 为 "可读" 时，setting 允许参考 energy；任一关联组 "未授权" 立即阻断
    err_ch
        .channel_status
        .insert("seats".to_string(), "无字段".to_string());
    err_ch
        .channel_status
        .insert("headlight".to_string(), "无字段".to_string());
    err_ch
        .channel_status
        .insert("energy".to_string(), "可读".to_string());
    err_ch.derive_real_control_access();
    assert!(err_ch.control_access.setting && err_ch.control_access.charging);
    err_ch
        .channel_status
        .insert("headlight".to_string(), "未授权".to_string());
    err_ch.derive_real_control_access();
    assert!(!err_ch.control_access.setting);

    // 真车未采样时 to_frontend_value 必须省略 totalKm/maintRemainKm/soc 等模拟假值，胎压保持 "--"
    let cold_front = err_ch.to_frontend_value().expect("真车前端序列化应成功");
    let cold_obj = cold_front.as_object().expect("应为对象");
    assert_eq!(cold_obj.get("tyreFL"), Some(&serde_json::json!("--")));
    assert_eq!(
        cold_obj.get("tripSource"),
        Some(&serde_json::json!("等待读取"))
    );
    for absent in [
        "totalKm",
        "hevKm",
        "soc",
        "maintRemainKm",
        "maintRemainHevKm",
        "maintRemainDays",
        "innerTemp",
        "acTemp",
        "speed",
        "gear",
    ] {
        assert!(
            !cold_obj.contains_key(absent),
            "真车未采样字段 {absent} 严禁回显 SimCar 默认假值"
        );
    }

    // 当真车首次观测到与默认初值相同的 speed=0 / gear="P" 时，real_observed_fields 变化必须驱动语义指纹翻转
    let fp_unobserved = err_ch.semantic_fingerprint();
    let mut observed_same_val = err_ch.clone();
    observed_same_val.mark_real_field_observed("speed");
    observed_same_val.mark_real_field_observed("gear");
    assert_ne!(fp_unobserved, observed_same_val.semantic_fingerprint());
    assert!(!err_ch.semantically_eq(&observed_same_val));
    let obs_front = observed_same_val
        .to_frontend_value()
        .expect("观测后前端序列化应成功");
    assert_eq!(obs_front.get("speed"), Some(&serde_json::json!(0)));
    assert_eq!(obs_front.get("gear"), Some(&serde_json::json!("P")));
}
