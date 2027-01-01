//! `error` 子模块独立单元测试。

use super::*;

#[test]
fn test_protocol_version_and_error_code_mapping() {
    assert_eq!(DICORE_PROTOCOL_VERSION, "2.0.0");
    let err = DiCoreError::PermissionDenied {
        plugin_id: "card.music".to_string(),
        required_domain: "byd.write".to_string(),
    };
    assert_eq!(err.error_code(), "PERMISSION_DENIED");

    let conflict = DiCoreError::Conflict {
        reason: "源文件已改变".to_string(),
    };
    assert_eq!(conflict.error_code(), "CONFLICT");
}
