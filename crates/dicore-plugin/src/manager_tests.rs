//! L1 单元测试：`PluginManager` 内置解包、原子写入、乐观锁、8 版本快照轮转回滚、14 核心插件默认权限与诊断脱敏。

use std::env;
use std::fs;

use serde_json::json;

use crate::backup::MAX_BACKUPS_PER_PLUGIN;
use crate::capability::CapabilityDomain;
use crate::diagnostics::StudioDiagnostics;
use crate::gateway::CapabilityGateway;
use crate::manager::PluginManager;
use crate::manifest::BUILTIN_CORE_PLUGIN_IDS;

#[test]
fn test_l1_14_builtin_plugins_default_permissions_and_third_party_isolation() {
    let mut gw = CapabilityGateway::with_builtin_cards();
    assert_eq!(BUILTIN_CORE_PLUGIN_IDS.len(), 14);

    for id in BUILTIN_CORE_PLUGIN_IDS {
        // 全部 14 个核心内置插件均开箱拥有 5 项常规权限域
        for std_dom in [
            CapabilityDomain::BydRead,
            CapabilityDomain::BydWrite,
            CapabilityDomain::CarProvider,
            CapabilityDomain::SysControl,
            CapabilityDomain::NetAccess,
        ] {
            assert!(
                gw.is_domain_granted(id, true, &[], std_dom),
                "内置插件 {id} 必须默认拥有 {}",
                std_dom.as_str()
            );
        }

        // 仅 core-settings-studio 开箱拥有 sys.shell 与 plugin.manage 高危权限
        let is_settings = id == "core-settings-studio";
        assert_eq!(
            gw.is_domain_granted(id, true, &[], CapabilityDomain::SysShell),
            is_settings
        );
        assert_eq!(
            gw.is_domain_granted(id, true, &[], CapabilityDomain::PluginManage),
            is_settings
        );
    }

    // 第三方插件：未声明 byd.write 必须拒绝；即便恶意在 manifest 声明 sys.shell / plugin.manage 也必须 100% 拒绝！
    let malicious_decl = vec![
        "byd.write".to_string(),
        "sys.shell".to_string(),
        "plugin.manage".to_string(),
    ];
    assert!(gw.is_domain_granted("user-weather", false, &[], CapabilityDomain::BydRead));
    assert!(!gw.is_domain_granted("user-weather", false, &[], CapabilityDomain::BydWrite));
    assert!(gw.is_domain_granted(
        "user-weather",
        false,
        &malicious_decl,
        CapabilityDomain::BydWrite
    ));
    assert!(!gw.is_domain_granted(
        "user-weather",
        false,
        &malicious_decl,
        CapabilityDomain::SysShell
    ));
    assert!(!gw.is_domain_granted(
        "user-weather",
        false,
        &malicious_decl,
        CapabilityDomain::PluginManage
    ));

    // 用户在设置页手动授予 "allow" / "deny" 覆盖后立即生效
    let res = gw
        .set_override("user-weather", "sys.shell", "allow", false, &malicious_decl)
        .expect("设置权限覆盖应成功");
    assert_eq!(res.get("granted"), Some(&json!(true)));
    assert!(gw.is_domain_granted(
        "user-weather",
        false,
        &malicious_decl,
        CapabilityDomain::SysShell
    ));
}

#[test]
fn test_l1_plugin_manager_optimistic_lock_8_backups_rotation_and_rollback() {
    let dir = env::temp_dir().join("dicore_test_plugin_mgr_v2");
    let _ = fs::remove_dir_all(&dir);

    let mut mgr = PluginManager::new(&dir);
    let gw = CapabilityGateway::with_builtin_cards();

    let stock_manifest = r#"{"id":"core-music-card","name":"音乐卡","version":"1.0.0","slot":"right-music","enabled":true,"builtin":true,"entry":"plugin.js"}"#;
    let stock_js = "export function mount() { return 'v0_stock'; }";

    // 1. 首次解包内置插件成功，重复解包绝不覆盖用户编辑
    assert_eq!(
        mgr.ensure_builtin_unpacked(
            "core-music-card",
            &[("manifest.json", stock_manifest), ("plugin.js", stock_js)],
        ),
        Ok(true)
    );

    // 2. 乐观锁冲突测试：传入错误的 original 必须返回 Conflict 拒绝覆盖
    assert!(mgr
        .replace_if_current(
            "core-music-card",
            "plugin.js",
            "stale_code",
            "hacked_code",
            1_000
        )
        .is_err());

    // 3. 连续写入 11 次新版本（v1..=v11），验证 .backups 自动轮转最多保留 8 份快照
    let mut prev_code = stock_js.to_string();
    for ver in 1..=11u64 {
        let next_code = format!("export function mount() {{ return 'v{ver}'; }}");
        let w = mgr
            .replace_if_current(
                "core-music-card",
                "plugin.js",
                &prev_code,
                &next_code,
                1_000 + ver * 100,
            )
            .expect("乐观锁匹配时写入应成功");
        let count = w
            .get("backupCount")
            .and_then(serde_json::Value::as_u64)
            .unwrap_or(0) as usize;
        assert!(
            count <= MAX_BACKUPS_PER_PLUGIN,
            "备份快照数不得超过 {MAX_BACKUPS_PER_PLUGIN} 份"
        );
        prev_code = next_code;
    }

    let listed = mgr.list_plugins(&gw);
    assert_eq!(listed.len(), 1);
    assert_eq!(
        listed[0].get("backupCount"),
        Some(&json!(MAX_BACKUPS_PER_PLUGIN))
    );

    // 4. 重复调用 ensure_builtin_unpacked 绝不覆盖当前的 v11 修改
    assert_eq!(
        mgr.ensure_builtin_unpacked(
            "core-music-card",
            &[("manifest.json", stock_manifest), ("plugin.js", stock_js)],
        ),
        Ok(false)
    );
    assert!(mgr
        .read_file("core-music-card", "plugin.js")
        .unwrap_or_default()
        .contains("v11"));

    // 5. 一键回滚应恢复到 v10 并消费最新一份快照（剩余 7 份）
    let rb = mgr
        .rollback("core-music-card", None)
        .expect("一键回滚应成功");
    assert_eq!(rb.get("remainingBackups"), Some(&json!(7)));
    assert!(mgr
        .read_file("core-music-card", "plugin.js")
        .unwrap_or_default()
        .contains("v10"));

    // 6. 恢复出厂设置应还原为 v0_stock，且严禁删除核心内置插件
    assert!(mgr.delete_plugin("core-music-card", 5_000).is_err());
    assert!(mgr
        .reset_builtin(
            "core-music-card",
            &[("manifest.json", stock_manifest), ("plugin.js", stock_js)],
            6_000,
        )
        .is_ok());
    assert_eq!(
        mgr.read_file("core-music-card", "plugin.js")
            .ok()
            .as_deref(),
        Some(stock_js)
    );

    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn test_l1_studio_diagnostics_ring_buffer_and_secret_redaction() {
    let mut diag = StudioDiagnostics::new();
    diag.record_console(
        "ERROR",
        "Request failed with Bearer secretTokenXYZ and key sk-mySecret999",
        "plugin.js:42",
        1_500,
    );
    diag.report_plugin_diagnostics(
        "core-ai-voice",
        "mount",
        false,
        "Key ark-secretKey888 invalid",
        1_600,
    );

    let snap_str = diag.snapshot_json().to_string();
    assert!(!snap_str.contains("secretTokenXYZ"));
    assert!(!snap_str.contains("mySecret999"));
    assert!(!snap_str.contains("secretKey888"));
    assert!(snap_str.contains("Bearer ***"));
    assert!(snap_str.contains("sk-***"));
    assert!(snap_str.contains("ark-***"));
}
