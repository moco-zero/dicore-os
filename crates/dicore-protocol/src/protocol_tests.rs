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
}
