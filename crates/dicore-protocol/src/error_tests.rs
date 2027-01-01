//! `error` 子模块独立单元测试。

use super::*;

#[test]
fn test_protocol_version_and_error_code_mapping() {
    assert_eq!(DICORE_PROTOCOL_VERSION, "1.0.0");
    let err = DiCoreError::PermissionDenied {
        plugin_id: "card.music".to_string(),
        required_domain: "byd.write".to_string(),
    };
    assert_eq!(err.error_code(), "PERMISSION_DENIED");
}
