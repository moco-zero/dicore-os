//! `dicore-protocol` 协议契约独立单元测试。

use crate::event::StateDiff;
use crate::feature_id::{
    classify_feature_code, BydFeatureId, FeatureSafetyClass, FORBIDDEN_FEATURE_BRAKE_TORQUE,
};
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
