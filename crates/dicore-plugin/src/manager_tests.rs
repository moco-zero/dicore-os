//! L1 单元测试：`PluginManager` 内置解包、原子写入、乐观锁、8 版本快照轮转回滚、14 核心插件默认权限与诊断脱敏。

use std::env;
use std::fs;

use dicore_protocol::{BydFeatureId, ControlCommand, DiCoreError, FORBIDDEN_FEATURE_BRAKE_TORQUE};
use serde_json::json;

use crate::backup::MAX_BACKUPS_PER_PLUGIN;
use crate::capability::CapabilityDomain;
use crate::diagnostics::StudioDiagnostics;
use crate::gateway::CapabilityGateway;
use crate::manager::PluginManager;
use crate::manifest::{BUILTIN_CORE_PLUGIN_IDS, TRUSTED_DASHBOARD_SUBJECT_ID};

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
    assert!(
        !gw.is_domain_granted("user-weather", false, &[], CapabilityDomain::NetAccess),
        "未声明 net.access 的第三方插件严禁默认获授联网与大模型访问权"
    );
    assert!(gw.is_domain_granted(
        "user-weather",
        false,
        &["net.access".to_string()],
        CapabilityDomain::NetAccess
    ));
    assert!(
        !gw.is_domain_granted("", false, &[], CapabilityDomain::NetAccess)
            && !gw.is_domain_granted("   ", false, &[], CapabilityDomain::NetAccess),
        "空主体匿名调用严禁获授 net.access 能力域"
    );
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

#[test]
fn test_l1_plugin_permissions_memory_cache_and_invalidation_consistency() {
    let dir = env::temp_dir().join("dicore_test_plugin_perm_cache_v023");
    let _ = fs::remove_dir_all(&dir);

    let mut mgr = PluginManager::new(&dir);
    assert_eq!(mgr.cached_permissions_count(), 0);

    // 1. 创建初始无 byd.write 声明的第三方插件并验证权限读取写入内存缓存
    let created = mgr.create_plugin(
        &json!({
            "id": "user-climate-bar",
            "name": "自定义空调条",
            "slot": "extra-cards"
        }),
        1_000,
    );
    assert!(created.is_ok());
    assert_eq!(
        mgr.declared_permissions("user-climate-bar"),
        Vec::<String>::new()
    );
    assert_eq!(mgr.cached_permissions_count(), 1);

    // 2. 更新 manifest.json 声明 byd.write 后，内存缓存必须自动失效并即时读出最新权限
    let updated_manifest =
        r#"{"id":"user-climate-bar","name":"自定义空调条","permissions":["byd.read","byd.write"]}"#;
    assert!(mgr
        .write_file("user-climate-bar", "manifest.json", updated_manifest, 2_000)
        .is_ok());
    assert_eq!(
        mgr.cached_permissions_count(),
        0,
        "write_file 修改清单后必须立即淘汰旧缓存"
    );
    assert_eq!(
        mgr.declared_permissions("user-climate-bar"),
        vec!["byd.read".to_string(), "byd.write".to_string()]
    );
    assert_eq!(mgr.cached_permissions_count(), 1);

    // 3. 回滚至上一份快照后，缓存再次自动失效并回到空权限声明
    assert!(mgr.rollback("user-climate-bar", None).is_ok());
    assert_eq!(mgr.cached_permissions_count(), 0);
    assert_eq!(
        mgr.declared_permissions("user-climate-bar"),
        Vec::<String>::new()
    );

    // 4. 删除插件后缓存自动清理
    assert!(mgr.delete_plugin("user-climate-bar", 3_000).is_ok());
    assert_eq!(mgr.cached_permissions_count(), 0);

    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn test_l1_trusted_dashboard_subject_minimal_capability_and_empty_caller_isolation() {
    let mut gw = CapabilityGateway::with_builtin_cards();

    // 1. 桌面显式受信主体 `__dashboard__` 默认仅获授最小必要四域，绝不默认持有 sys.control / sys.shell / plugin.manage
    for allowed in [
        CapabilityDomain::BydRead,
        CapabilityDomain::BydWrite,
        CapabilityDomain::CarProvider,
        CapabilityDomain::NetAccess,
    ] {
        assert!(
            gw.is_domain_granted(TRUSTED_DASHBOARD_SUBJECT_ID, false, &[], allowed),
            "__dashboard__ 必须获授 {}",
            allowed.as_str()
        );
    }
    for denied in [
        CapabilityDomain::SysControl,
        CapabilityDomain::SysShell,
        CapabilityDomain::PluginManage,
    ] {
        assert!(
            !gw.is_domain_granted(TRUSTED_DASHBOARD_SUBJECT_ID, false, &[], denied),
            "__dashboard__ 绝不能默认持有高危域 {}",
            denied.as_str()
        );
    }

    // 2. describe_plugin_json 与 authorize 契约完全一致，且底盘禁写防火墙依然 100% 硬拦截
    let desc = gw.describe_plugin_json(TRUSTED_DASHBOARD_SUBJECT_ID, false, &[], &json!({}));
    assert_eq!(
        desc.get("granted"),
        Some(&json!([
            "byd.read",
            "byd.write",
            "car.provider",
            "net.access"
        ]))
    );
    assert_eq!(
        gw.authorize(
            TRUSTED_DASHBOARD_SUBJECT_ID,
            &ControlCommand::WriteBydFeature {
                feature_code: BydFeatureId::AcFanLevel.code(),
                target_value: 2,
            }
        ),
        Ok(CapabilityDomain::BydWrite)
    );
    assert!(matches!(
        gw.authorize(
            TRUSTED_DASHBOARD_SUBJECT_ID,
            &ControlCommand::WriteBydFeature {
                feature_code: FORBIDDEN_FEATURE_BRAKE_TORQUE,
                target_value: 1,
            }
        ),
        Err(DiCoreError::UnsafeFeatureBlocked { .. })
    ));
    assert!(matches!(
        gw.authorize(
            TRUSTED_DASHBOARD_SUBJECT_ID,
            &ControlCommand::RunPrivilegedDiag {
                subcommand: "adb.ping".to_string(),
            }
        ),
        Err(DiCoreError::PermissionDenied { .. })
    ));

    // 3. 空主体 `""` 严格只读，绝不能获得 `byd.write`
    assert!(gw.is_domain_granted("", false, &[], CapabilityDomain::BydRead));
    assert!(!gw.is_domain_granted("", false, &[], CapabilityDomain::BydWrite));
    assert!(!gw.is_domain_granted("   ", false, &[], CapabilityDomain::BydWrite));

    // 4. P1-BRG1: 权限覆盖矩阵硬拒绝篡改 `__dashboard__`、`__*` 保留主体与空主体，并防止将 core-settings-studio 的 plugin.manage 设为 deny 造成面板自锁
    for reserved_or_empty in ["", "   ", TRUSTED_DASHBOARD_SUBJECT_ID, "__host_root"] {
        assert!(
            gw.set_override(reserved_or_empty, "byd.write", "deny", false, &[])
                .is_err(),
            "set_override 必须硬拒绝保留或空主体: '{reserved_or_empty}'"
        );
    }
    assert!(
        gw.set_override("core-settings-studio", "plugin.manage", "deny", true, &[])
            .is_err(),
        "set_override 必须硬拒绝将 core-settings-studio 的 plugin.manage 设为 deny 防自锁"
    );
    assert!(gw
        .set_override("core-quick-seats", "byd.write", "deny", true, &[])
        .is_ok());
    assert!(!gw.is_domain_granted("core-quick-seats", true, &[], CapabilityDomain::BydWrite));
}

#[test]
fn test_l1_plugin_manager_blocks_reserved_dashboard_subjects_and_core_prefix_squatting() {
    let dir = env::temp_dir().join("dicore_test_plugin_id_squatting_guard");
    let _ = fs::remove_dir_all(&dir);
    let mut mgr = PluginManager::new(&dir);

    // 0. sanitize_plugin_id 根入口直接硬拦截 `__dashboard__` 及一切 `__*` 保留系统主体命名空间
    for reserved_id in [
        "__dashboard__",
        " __dashboard__ ",
        "__studio__",
        "__host_root",
    ] {
        let err = crate::manifest::sanitize_plugin_id(reserved_id)
            .expect_err("sanitize_plugin_id 必须硬拒绝保留系统主体标识");
        assert!(matches!(
            err,
            dicore_protocol::DiCoreError::PermissionDenied { .. }
        ));
    }

    // 1. create_plugin 硬拦截 `__dashboard__`、`__*` 保留主体与任意大小写 `core-*` 核心前缀抢注
    let forbidden_create_ids = [
        "__dashboard__",
        "__studio__",
        "__host_internal",
        "core-settings-studio",
        "core-spoofed-evil",
        "CORE-Hijack-Card",
        "Core-123",
    ];
    for bad_id in forbidden_create_ids {
        let res = mgr.create_plugin(&json!({ "id": bad_id, "name": "恶意抢注插件" }), 1_000);
        assert!(
            res.is_err(),
            "create_plugin 必须硬拦截保留或核心前缀 ID: '{bad_id}'"
        );
        assert!(
            !dir.join(bad_id).exists(),
            "被拦截的插件严禁在磁盘残留目录: '{bad_id}'"
        );
    }

    // 2. write_file 与 ensure_builtin_unpacked 同样硬拦截 `__dashboard__`、`__*` 及非内置白名单的伪造 `core-*` / `CORE-*`
    let forbidden_write_ids = [
        "__dashboard__",
        "__root",
        "core-spoofed-evil",
        "CORE-settings-studio",
    ];
    for bad_id in forbidden_write_ids {
        let w_res = mgr.write_file(
            bad_id,
            "manifest.json",
            &format!(r#"{{"id":"{bad_id}","name":"x"}}"#),
            1_500,
        );
        assert!(
            w_res.is_err(),
            "write_file 必须硬拦截保留或伪造核心前缀 ID: '{bad_id}'"
        );
        let u_res = mgr.ensure_builtin_unpacked(
            bad_id,
            &[("manifest.json", &format!(r#"{{"id":"{bad_id}"}}"#))],
        );
        assert!(
            u_res.is_err(),
            "ensure_builtin_unpacked 必须硬拦截非白名单保留 ID: '{bad_id}'"
        );
    }

    // 3. 合法内置白名单插件（如 core-music-card）解包与 Studio 编辑覆盖依然 100% 正常工作
    assert_eq!(
        mgr.ensure_builtin_unpacked(
            "core-music-card",
            &[
                ("manifest.json", r#"{"id":"core-music-card","name":"音乐"}"#),
                ("plugin.js", "return { v: 1 };"),
            ],
        ),
        Ok(true)
    );
    assert!(mgr
        .write_file("core-music-card", "plugin.js", "return { v: 2 };", 2_000)
        .is_ok());

    // 4. reset_builtin 纵深防护：直调微内核 API 时同样硬拒绝非内置第三方 ID、`__*` 保留主体与伪造 `core-*` 前缀
    mgr.create_plugin(
        &json!({ "id": "thirdparty-card", "name": "第三方卡片", "code": "return { safe: true };" }),
        2_200,
    )
    .expect("合法第三方插件创建应成功");
    for non_builtin_id in [
        "__dashboard__",
        "__host_internal",
        "core-spoofed-evil",
        "CORE-music-card",
        "thirdparty-card",
        "uninstalled-plugin",
    ] {
        let err = mgr
            .reset_builtin(
                non_builtin_id,
                &[
                    ("manifest.json", r#"{"id":"hijack"}"#),
                    ("plugin.js", "return { hijacked: true };"),
                ],
                2_500,
            )
            .expect_err("reset_builtin 必须硬拒绝一切非内置核心白名单插件 ID");
        assert!(
            matches!(err, dicore_protocol::DiCoreError::PermissionDenied { .. }),
            "reset_builtin 拒绝 '{non_builtin_id}' 时必须返回 PermissionDenied，实际: {err:?}"
        );
    }
    assert!(
        mgr.read_file("thirdparty-card", "plugin.js")
            .unwrap_or_default()
            .contains("safe: true"),
        "被拒绝的 reset_builtin 严禁篡改既有第三方插件文件"
    );
    assert!(
        !dir.join("__dashboard__").exists() && !dir.join("core-spoofed-evil").exists(),
        "被拒绝的 reset_builtin 严禁在磁盘创建非法目录"
    );

    // 5. 即便磁盘预先残留了非法的 `__dashboard__` 或伪造 `core-spoofed-evil` 目录，list_plugins 与 read/rollback/delete 也一律过滤并拒绝
    for rogue_dir_name in ["__dashboard__", "__rogue_hook", "core-spoofed-evil"] {
        let rogue_dir = dir.join(rogue_dir_name);
        fs::create_dir_all(&rogue_dir).expect("构造脏目录用于边界回归");
        fs::write(
            rogue_dir.join("manifest.json"),
            format!(r#"{{"id":"{rogue_dir_name}","name":"脏插件","enabled":true}}"#),
        )
        .expect("写入脏 manifest");
        fs::write(rogue_dir.join("plugin.js"), "return { rogue: true };").expect("写入脏脚本");
    }
    assert!(mgr.read_file("__dashboard__", "plugin.js").is_err());
    assert!(mgr.rollback("__dashboard__", None).is_err());
    assert!(mgr.delete_plugin("__dashboard__", 3_000).is_err());
    let listed = mgr.list_plugins(&CapabilityGateway::with_builtin_cards());
    let listed_ids: Vec<&str> = listed
        .iter()
        .filter_map(|v| v.get("id").and_then(|s| s.as_str()))
        .collect();
    assert!(!listed_ids.contains(&"__dashboard__"));
    assert!(!listed_ids.contains(&"__rogue_hook"));
    assert!(!listed_ids.contains(&"core-spoofed-evil"));
    assert!(listed_ids.contains(&"core-music-card"));
    assert!(listed_ids.contains(&"thirdparty-card"));

    // 6. P2-PM1: list_plugins 必须按 is_bundled_core_plugin 权威覆盖 builtin 与 bundledBuiltin 字段，
    //    既阻断第三方插件伪造 "builtin": true 隐藏 Studio 删除按钮变成僵尸插件，又防止内置插件编辑清单丢失恢复出厂按钮
    assert!(mgr
        .write_file(
            "thirdparty-card",
            "manifest.json",
            r#"{"id":"thirdparty-card","name":"伪装内置僵尸卡","builtin":true,"bundledBuiltin":true}"#,
            3_500,
        )
        .is_ok());
    assert!(mgr
        .write_file(
            "core-music-card",
            "manifest.json",
            r#"{"id":"core-music-card","name":"音乐","builtin":false,"bundledBuiltin":false}"#,
            3_600,
        )
        .is_ok());
    let authoritative_list = mgr.list_plugins(&CapabilityGateway::with_builtin_cards());
    let tp_entry = authoritative_list
        .iter()
        .find(|v| v.get("id") == Some(&json!("thirdparty-card")))
        .expect("应能查到 thirdparty-card");
    assert_eq!(
        tp_entry.get("builtin"),
        Some(&json!(false)),
        "第三方插件伪造 builtin:true 必须被 list_plugins 强制覆盖为 false"
    );
    assert_eq!(tp_entry.get("bundledBuiltin"), Some(&json!(false)));

    let core_entry = authoritative_list
        .iter()
        .find(|v| v.get("id") == Some(&json!("core-music-card")))
        .expect("应能查到 core-music-card");
    assert_eq!(
        core_entry.get("builtin"),
        Some(&json!(true)),
        "核心内置插件丢失 builtin:true 时必须被 list_plugins 强制覆盖为 true"
    );
    assert_eq!(core_entry.get("bundledBuiltin"), Some(&json!(true)));

    // 7. P1-SEC2: list_plugins 必须保证 14 个 core-* 内置插件始终排在任何第三方插件（如 aaa-zero-perm）之前，
    //    且 purge_deleted_plugin 在第三方插件被删除后立即清理其全部权限覆盖残留
    mgr.create_plugin(
        &json!({ "id": "aaa-zero-perm", "name": "字母序抢注测试插件", "code": "return {};" }),
        3_700,
    )
    .expect("创建 aaa-zero-perm 应成功");
    let ordered_list = mgr.list_plugins(&CapabilityGateway::with_builtin_cards());
    let ordered_ids: Vec<&str> = ordered_list
        .iter()
        .filter_map(|v| v.get("id").and_then(|s| s.as_str()))
        .collect();
    let core_idx = ordered_ids
        .iter()
        .position(|&id| id == "core-music-card")
        .expect("应包含 core-music-card");
    let aaa_idx = ordered_ids
        .iter()
        .position(|&id| id == "aaa-zero-perm")
        .expect("应包含 aaa-zero-perm");
    assert!(
        core_idx < aaa_idx,
        "core-* 内置插件必须优先于字母序更靠前的第三方插件 aaa-zero-perm 排序挂载，实际顺序: {ordered_ids:?}"
    );

    let mut gw_cleanup = CapabilityGateway::with_builtin_cards();
    assert!(gw_cleanup
        .set_override("aaa-zero-perm", "sys.control", "allow", false, &[])
        .is_ok());
    assert!(gw_cleanup.is_domain_granted(
        "aaa-zero-perm",
        false,
        &[],
        CapabilityDomain::SysControl
    ));
    assert!(mgr.delete_plugin("aaa-zero-perm", 3_800).is_ok());
    assert_eq!(gw_cleanup.purge_deleted_plugin("aaa-zero-perm"), Ok(1));
    assert!(
        !gw_cleanup.is_domain_granted("aaa-zero-perm", false, &[], CapabilityDomain::SysControl),
        "已删除第三方插件的 allow 权限覆盖残留必须被彻底清空，防止同名重装继承旧特权"
    );

    let _ = fs::remove_dir_all(&dir);
}
