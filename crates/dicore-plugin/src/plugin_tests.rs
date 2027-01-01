//! `dicore-plugin` L1 确定性单元测试（7x7 正交权限矩阵、清单校验与底盘禁区二次硬拦截）。

use dicore_protocol::{
    BydFeatureId, ControlCommand, DiCoreError, MediaTrackState, FORBIDDEN_FEATURE_BRAKE_TORQUE,
    FORBIDDEN_FEATURE_POWERTRAIN_REQUEST, FORBIDDEN_FEATURE_STEERING_TORQUE,
};

use crate::capability::{required_domain_for_command, CapabilityDomain, ALL_CAPABILITY_DOMAINS};
use crate::gateway::CapabilityGateway;
use crate::manifest::PluginManifest;

/// 构造覆盖全部 7 个能力域的代表性指令样本集。
fn sample_commands_for_all_7_domains() -> [(CapabilityDomain, ControlCommand); 7] {
    [
        (
            CapabilityDomain::BydRead,
            ControlCommand::ReadVehicleSnapshot,
        ),
        (
            CapabilityDomain::BydWrite,
            ControlCommand::WriteBydFeature {
                feature_code: BydFeatureId::AcTargetTemp.code(),
                target_value: 23,
            },
        ),
        (
            CapabilityDomain::CarProvider,
            ControlCommand::QueryTripSummary,
        ),
        (
            CapabilityDomain::SysControl,
            ControlCommand::SyncMediaTrack {
                track: MediaTrackState::default(),
            },
        ),
        (
            CapabilityDomain::SysShell,
            ControlCommand::RunPrivilegedDiag {
                subcommand: "adb.ping".to_string(),
            },
        ),
        (
            CapabilityDomain::NetAccess,
            ControlCommand::FetchNetworkResource {
                endpoint: "mdns://cast.local".to_string(),
            },
        ),
        (
            CapabilityDomain::PluginManage,
            ControlCommand::ReloadPlugin {
                target_plugin_id: "cc.dicore.card.weather".to_string(),
            },
        ),
    ]
}

#[test]
fn test_l1_orthogonal_7x7_capability_matrix_100_percent_enforced() {
    let mut gateway = CapabilityGateway::new();
    let commands = sample_commands_for_all_7_domains();

    // 为 7 个域分别注册一个仅持有单一权限域的隔离测试插件
    for granted_domain in ALL_CAPABILITY_DOMAINS {
        let plugin_id = format!("plugin.only.{}", granted_domain.as_str());
        let manifest = PluginManifest::new(
            &plugin_id,
            "单域隔离测试插件",
            "1.0.0",
            &[granted_domain.as_str()],
        );
        assert_eq!(gateway.register_plugin(manifest), Ok(()));
    }

    // 执行 7 x 7 = 49 组正交鉴权矩阵测试：仅当 granted == required 时放行，其余 42 种越权组合 100% 拒绝
    let mut allowed = 0usize;
    let mut denied = 0usize;
    for granted_domain in ALL_CAPABILITY_DOMAINS {
        let plugin_id = format!("plugin.only.{}", granted_domain.as_str());
        for (expected_domain, cmd) in &commands {
            assert_eq!(required_domain_for_command(cmd), *expected_domain);
            let res = gateway.authorize(&plugin_id, cmd);
            if granted_domain == *expected_domain {
                assert_eq!(res, Ok(*expected_domain));
                allowed += 1;
            } else {
                assert!(matches!(res, Err(DiCoreError::PermissionDenied { .. })));
                denied += 1;
            }
        }
    }

    assert_eq!(allowed, 7);
    assert_eq!(denied, 42);
    assert_eq!(gateway.rejected_call_count(), 42);
}

#[test]
fn test_l1_even_with_byd_write_chassis_features_are_100_percent_blocked() {
    let mut gateway = CapabilityGateway::with_builtin_cards();

    // 常驻空调 Dock 合法调节空调温度 -> 放行
    assert_eq!(
        gateway.authorize(
            "cc.dicore.dock.climate",
            &ControlCommand::WriteBydFeature {
                feature_code: BydFeatureId::AcFanLevel.code(),
                target_value: 3,
            }
        ),
        Ok(CapabilityDomain::BydWrite)
    );

    // 即使拥有 byd.write 权限，尝试写底盘制动、转向力矩、电机扭矩或只读车速 -> 100% 被硬件防火墙拦截
    for forbidden in [
        FORBIDDEN_FEATURE_BRAKE_TORQUE,
        FORBIDDEN_FEATURE_STEERING_TORQUE,
        FORBIDDEN_FEATURE_POWERTRAIN_REQUEST,
        BydFeatureId::VehicleSpeed.code(),
    ] {
        let res = gateway.authorize(
            "cc.dicore.dock.climate",
            &ControlCommand::WriteBydFeature {
                feature_code: forbidden,
                target_value: 1,
            },
        );
        assert!(matches!(res, Err(DiCoreError::UnsafeFeatureBlocked { .. })));
    }
}

#[test]
fn test_l1_manifest_validation_rejects_unknown_domains_and_bad_semver() {
    // 非法未知域（如企图声明 byd.chassis）必须拒绝注册
    let bad_domain = PluginManifest::new("bad.plugin", "恶意插件", "1.0.0", &["byd.chassis"]);
    assert!(bad_domain.validate_and_extract_domains().is_err());

    // 非法语义化版本号必须拒绝
    let bad_ver = PluginManifest::new("bad.ver", "版本错误插件", "v1", &["byd.read"]);
    assert!(bad_ver.validate_and_extract_domains().is_err());
}
