//! 插件生命周期、原子写入/快照回滚、7 域权限分发矩阵与挂载诊断领域的 JNI 安全出口。

use dicore_plugin::{is_bundled_core_plugin, CapabilityDomain};
use dicore_protocol::DiCoreError;
use jni::objects::{JClass, JString};
use jni::sys::{jboolean, jstring, JNI_TRUE};
use jni::JNIEnv;
use serde_json::{json, Value};

use crate::guard::{into_jstring, read_jstring, run_guarded_direct_json, run_guarded_raw_string};
use crate::jni_bus::declared_perms_of;
use crate::runtime::with_global_runtime;

/// 确保单个内置插件已解包至 `files/plugins/<id>/`（传入 `{"manifest.json":"...","plugin.js":"..."}`）。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativeEnsureBuiltinUnpacked(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    plugin_id: JString<'_>,
    files_json: JString<'_>,
) -> jstring {
    let out = run_guarded_direct_json(|| {
        let id = read_jstring(&mut env, &plugin_id)?;
        let raw = read_jstring(&mut env, &files_json)?;
        let pairs = parse_file_map(&raw)?;
        let refs: Vec<(&str, &str)> = pairs
            .iter()
            .map(|(k, v)| (k.as_str(), v.as_str()))
            .collect();
        with_global_runtime(|rt| {
            let unpacked = rt.plugin_manager.ensure_builtin_unpacked(&id, &refs)?;
            Ok(json!({ "ok": true, "id": id, "unpacked": unpacked }))
        })
    });
    into_jstring(&env, &out)
}

/// 扫描并返回 `CarOSNative.pluginsList()` 标准清单 JSON 数组字符串。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativePluginsList(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jstring {
    let out = run_guarded_direct_json(|| {
        with_global_runtime(|rt| {
            let list = rt.plugin_manager.list_plugins(&rt.gateway);
            Ok(Value::Array(list))
        })
    });
    into_jstring(&env, &out)
}

/// 同步直接读取插件文件原文（对应 `CarOSNative.pluginRead(id, file)`，失败时安全返回空串）。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativePluginRead(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    plugin_id: JString<'_>,
    file_name: JString<'_>,
) -> jstring {
    let out = run_guarded_raw_string("", || {
        let Ok(id) = read_jstring(&mut env, &plugin_id) else {
            return String::new();
        };
        let Ok(file) = read_jstring(&mut env, &file_name) else {
            return String::new();
        };
        with_global_runtime(|rt| rt.plugin_manager.read_file(&id, &file).unwrap_or_default())
    });
    into_jstring(&env, &out)
}

/// 结构化读取插件文件（返回 `{ok, data, error}`，供 `readPluginAsync` 与 `Studio.command("read")` 使用）。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativePluginReadResult(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    plugin_id: JString<'_>,
    file_name: JString<'_>,
) -> jstring {
    let out = run_guarded_direct_json(|| {
        let id = read_jstring(&mut env, &plugin_id)?;
        let file = read_jstring(&mut env, &file_name)?;
        with_global_runtime(|rt| {
            let content = rt.plugin_manager.read_file(&id, &file)?;
            Ok(json!({ "ok": true, "data": content }))
        })
    });
    into_jstring(&env, &out)
}

/// 原子写入插件文件并自动维护 8 版本备份快照（对应 `pluginWrite` / `writePluginAsync`）。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativePluginWrite(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    plugin_id: JString<'_>,
    file_name: JString<'_>,
    content: JString<'_>,
) -> jstring {
    let out = run_guarded_direct_json(|| {
        let id = read_jstring(&mut env, &plugin_id)?;
        let file = read_jstring(&mut env, &file_name)?;
        let body = read_jstring(&mut env, &content)?;
        with_global_runtime(|rt| {
            let now = rt.now_system_ms();
            rt.plugin_manager.write_file(&id, &file, &body, now)
        })
    });
    into_jstring(&env, &out)
}

/// 乐观锁并发保护写入（对应 `Studio.command("save")`）。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativePluginReplaceIfCurrent(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    plugin_id: JString<'_>,
    file_name: JString<'_>,
    original: JString<'_>,
    updated: JString<'_>,
) -> jstring {
    let out = run_guarded_direct_json(|| {
        let id = read_jstring(&mut env, &plugin_id)?;
        let file = read_jstring(&mut env, &file_name)?;
        let orig = read_jstring(&mut env, &original)?;
        let next = read_jstring(&mut env, &updated)?;
        with_global_runtime(|rt| {
            let now = rt.now_system_ms();
            rt.plugin_manager
                .replace_if_current(&id, &file, &orig, &next, now)
        })
    });
    into_jstring(&env, &out)
}

/// AI Studio 单点精确补丁替换（要求 `before` 唯一匹配）。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativePluginPatchOnce(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    plugin_id: JString<'_>,
    file_name: JString<'_>,
    before: JString<'_>,
    after: JString<'_>,
) -> jstring {
    let out = run_guarded_direct_json(|| {
        let id = read_jstring(&mut env, &plugin_id)?;
        let file = read_jstring(&mut env, &file_name)?;
        let bef = read_jstring(&mut env, &before)?;
        let aft = read_jstring(&mut env, &after)?;
        with_global_runtime(|rt| {
            let now = rt.now_system_ms();
            rt.plugin_manager
                .patch_file_once(&id, &file, &bef, &aft, now)
        })
    });
    into_jstring(&env, &out)
}

/// 创建第三方自定义插件（对应 `CarOSNative.pluginCreate(specJson)`）。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativePluginCreate(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    spec_json: JString<'_>,
) -> jstring {
    let out = run_guarded_direct_json(|| {
        let raw = read_jstring(&mut env, &spec_json)?;
        let spec: Value = serde_json::from_str(&raw).map_err(|e| DiCoreError::InvalidPayload {
            reason: format!("插件创建参数 JSON 解析失败: {e}"),
        })?;
        with_global_runtime(|rt| {
            let now = rt.now_system_ms();
            rt.plugin_manager.create_plugin(&spec, now)
        })
    });
    into_jstring(&env, &out)
}

/// 切换插件启用/停用状态（对应 `pluginSetEnabled` / Studio `toggle`）。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativePluginSetEnabled(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    plugin_id: JString<'_>,
    enabled: jboolean,
) -> jstring {
    let out = run_guarded_direct_json(|| {
        let id = read_jstring(&mut env, &plugin_id)?;
        let flag = enabled == JNI_TRUE;
        with_global_runtime(|rt| {
            let now = rt.now_system_ms();
            rt.plugin_manager.set_enabled(&id, flag, now)
        })
    });
    into_jstring(&env, &out)
}

/// 一键回滚插件至最近一次或指定名称快照（对应 `pluginRollback` / Studio `rollback`）。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativePluginRollback(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    plugin_id: JString<'_>,
    snapshot_name: JString<'_>,
) -> jstring {
    let out = run_guarded_direct_json(|| {
        let id = read_jstring(&mut env, &plugin_id)?;
        let snap = read_jstring(&mut env, &snapshot_name)?;
        let opt = (!snap.trim().is_empty()).then_some(snap.as_str());
        with_global_runtime(|rt| rt.plugin_manager.rollback(&id, opt))
    });
    into_jstring(&env, &out)
}

/// 将内置插件重置为 APK 出厂原始文件（对应 `pluginResetBuiltin` / Studio `reset`）。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativePluginResetBuiltin(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    plugin_id: JString<'_>,
    stock_files_json: JString<'_>,
) -> jstring {
    let out = run_guarded_direct_json(|| {
        let id = read_jstring(&mut env, &plugin_id)?;
        let raw = read_jstring(&mut env, &stock_files_json)?;
        let pairs = parse_file_map(&raw)?;
        let refs: Vec<(&str, &str)> = pairs
            .iter()
            .map(|(k, v)| (k.as_str(), v.as_str()))
            .collect();
        with_global_runtime(|rt| {
            let now = rt.now_system_ms();
            rt.plugin_manager.reset_builtin(&id, &refs, now)
        })
    });
    into_jstring(&env, &out)
}

/// 删除第三方插件（对应 `pluginDelete` / Studio `delete`，删除成功后同步清除权限网关覆盖残留）。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativePluginDelete(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    plugin_id: JString<'_>,
) -> jstring {
    let out = run_guarded_direct_json(|| {
        let id = read_jstring(&mut env, &plugin_id)?;
        with_global_runtime(|rt| {
            let now = rt.now_system_ms();
            let res = rt.plugin_manager.delete_plugin(&id, now)?;
            let _ = rt.gateway.purge_deleted_plugin(&id);
            Ok(res)
        })
    });
    into_jstring(&env, &out)
}

/// 校验插件是否获授指定权限域（获授返回 `{"ok":true}`，拒绝返回标准 `deniedJson`）。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativeCheckPluginDomain(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    plugin_id: JString<'_>,
    domain_str: JString<'_>,
) -> jstring {
    let out = run_guarded_direct_json(|| {
        let id = read_jstring(&mut env, &plugin_id)?;
        let dom_raw = read_jstring(&mut env, &domain_str)?;
        let domain = CapabilityDomain::parse_strict(&dom_raw)?;
        with_global_runtime(|rt| {
            let declared = declared_perms_of(rt, &id);
            let builtin = is_bundled_core_plugin(&id);
            if rt
                .gateway
                .is_domain_granted(&id, builtin, &declared, domain)
            {
                Ok(json!({ "ok": true, "granted": true }))
            } else {
                Ok(rt.gateway.denied_json(&id, domain))
            }
        })
    });
    into_jstring(&env, &out)
}

/// 查询单个插件的权限详情（对应 `CarOSNative.privilegeStatus(pluginId)`）。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativePrivilegeStatus(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    plugin_id: JString<'_>,
    privilege_core_json: JString<'_>,
) -> jstring {
    let out = run_guarded_direct_json(|| {
        let id = read_jstring(&mut env, &plugin_id)?;
        let priv_raw = read_jstring(&mut env, &privilege_core_json)?;
        let priv_val: Value = serde_json::from_str(&priv_raw).unwrap_or_else(|_| json!({}));
        with_global_runtime(|rt| {
            let declared = declared_perms_of(rt, &id);
            let builtin = is_bundled_core_plugin(&id);
            Ok(rt
                .gateway
                .describe_plugin_json(&id, builtin, &declared, &priv_val))
        })
    });
    into_jstring(&env, &out)
}

/// 查询全量插件权限矩阵（需调用方持有 `plugin.manage` 权限，对应 `CarOSNative.privilegeMatrix`）。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativePrivilegeMatrix(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    caller_plugin_id: JString<'_>,
    privilege_core_json: JString<'_>,
) -> jstring {
    let out = run_guarded_direct_json(|| {
        let caller = read_jstring(&mut env, &caller_plugin_id)?;
        let priv_raw = read_jstring(&mut env, &privilege_core_json)?;
        let priv_val: Value = serde_json::from_str(&priv_raw).unwrap_or_else(|_| json!({}));
        with_global_runtime(|rt| {
            let caller_decl = declared_perms_of(rt, &caller);
            if !rt.gateway.is_domain_granted(
                &caller,
                is_bundled_core_plugin(&caller),
                &caller_decl,
                CapabilityDomain::PluginManage,
            ) {
                return Ok(rt
                    .gateway
                    .denied_json(&caller, CapabilityDomain::PluginManage));
            }
            let list = rt.plugin_manager.list_plugins(&rt.gateway);
            Ok(rt.gateway.list_matrix_json(&list, &priv_val))
        })
    });
    into_jstring(&env, &out)
}

/// 修改插件权限分发覆盖策略（需调用方持有 `plugin.manage` 权限，对应 `setPluginPermission`）。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativeSetPluginPermission(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    caller_plugin_id: JString<'_>,
    target_plugin_id: JString<'_>,
    perm: JString<'_>,
    mode: JString<'_>,
) -> jstring {
    let out = run_guarded_direct_json(|| {
        let caller = read_jstring(&mut env, &caller_plugin_id)?;
        let target = read_jstring(&mut env, &target_plugin_id)?;
        let perm_str = read_jstring(&mut env, &perm)?;
        let mode_str = read_jstring(&mut env, &mode)?;
        with_global_runtime(|rt| {
            let caller_decl = declared_perms_of(rt, &caller);
            if !rt.gateway.is_domain_granted(
                &caller,
                is_bundled_core_plugin(&caller),
                &caller_decl,
                CapabilityDomain::PluginManage,
            ) {
                return Ok(rt
                    .gateway
                    .denied_json(&caller, CapabilityDomain::PluginManage));
            }
            let target_decl = declared_perms_of(rt, &target);
            let target_builtin = is_bundled_core_plugin(&target);
            rt.gateway
                .set_override(&target, &perm_str, &mode_str, target_builtin, &target_decl)
        })
    });
    into_jstring(&env, &out)
}

/// 上报插件挂载状态与运行时错误至环形诊断缓冲区（对应 `reportPluginDiagnostics`）。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativeReportPluginDiagnostics(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    plugin_id: JString<'_>,
    phase: JString<'_>,
    mounted: jboolean,
    error: JString<'_>,
) -> jstring {
    let out = run_guarded_direct_json(|| {
        let id = read_jstring(&mut env, &plugin_id)?;
        let ph = read_jstring(&mut env, &phase)?;
        let err = read_jstring(&mut env, &error)?;
        let is_mounted = mounted == JNI_TRUE;
        with_global_runtime(|rt| {
            let now = rt.now_system_ms();
            rt.diagnostics
                .report_plugin_diagnostics(&id, &ph, is_mounted, &err, now);
            Ok(json!({ "ok": true }))
        })
    });
    into_jstring(&env, &out)
}

/// 记录 WebView Console 消息至脱敏环形诊断缓冲区。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativeRecordConsoleLog(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    level: JString<'_>,
    message: JString<'_>,
    source: JString<'_>,
) -> jstring {
    let out = run_guarded_direct_json(|| {
        let lv = read_jstring(&mut env, &level)?;
        let msg = read_jstring(&mut env, &message)?;
        let src = read_jstring(&mut env, &source)?;
        with_global_runtime(|rt| {
            let now = rt.now_system_ms();
            rt.diagnostics.record_console(&lv, &msg, &src, now);
            Ok(json!({ "ok": true }))
        })
    });
    into_jstring(&env, &out)
}

/// 导出完整脱敏诊断快照（供日志收集与 Studio 故障定位使用）。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativeGetDiagnosticsSnapshot(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jstring {
    let out =
        run_guarded_direct_json(|| with_global_runtime(|rt| Ok(rt.diagnostics.snapshot_json())));
    into_jstring(&env, &out)
}

pub(crate) fn parse_file_map(raw_json: &str) -> Result<Vec<(String, String)>, DiCoreError> {
    let parsed: Value =
        serde_json::from_str(raw_json).map_err(|e| DiCoreError::InvalidPayload {
            reason: format!("解析内置插件文件映射 JSON 失败: {e}"),
        })?;
    let Some(obj) = parsed.as_object() else {
        return Err(DiCoreError::InvalidPayload {
            reason: "内置插件文件映射必须为 JSON 对象".to_string(),
        });
    };
    let mut out = Vec::with_capacity(obj.len());
    for (k, v) in obj {
        if let Some(s) = v.as_str() {
            out.push((k.clone(), s.to_string()));
        }
    }
    Ok(out)
}
