//! 带调用方主体身份强制校验 `plugin.manage` 能力域的插件生命周期管理 JNI 安全出口。
//!
//! 纵深防御架构红线：与 Kotlin 宿主 `PluginContextRegistry` 不透明句柄校验构成双层零信任防线；
//! 任何经过 FFI 调用插件写入、创建、启停、回滚、恢复出厂或删除的 `*For` 请求，均必须在微内核
//! [`CapabilityGateway`] 内再次强制核验 `caller_plugin_id` 持有 `plugin.manage` 权限。

use dicore_plugin::{is_bundled_core_plugin, CapabilityDomain};
use dicore_protocol::DiCoreError;
use jni::objects::{JClass, JString};
use jni::sys::{jboolean, jstring, JNI_TRUE};
use jni::JNIEnv;
use serde_json::Value;

use crate::guard::{into_jstring, read_jstring, run_guarded_direct_json};
use crate::jni_bus::declared_perms_of;
use crate::jni_plugin::parse_file_map;
use crate::runtime::{with_global_runtime, DiCoreRuntime};

/// 在微内核网关中强制校验 `caller` 是否获授 `plugin.manage` 权限；未获授时返回标准 `denied_json`。
pub(crate) fn ensure_plugin_manage_granted(rt: &mut DiCoreRuntime, caller: &str) -> Option<Value> {
    let trimmed = caller.trim();
    let declared = declared_perms_of(rt, trimmed);
    let builtin = is_bundled_core_plugin(trimmed);
    if rt
        .gateway
        .is_domain_granted(trimmed, builtin, &declared, CapabilityDomain::PluginManage)
    {
        None
    } else {
        Some(
            rt.gateway
                .denied_json(trimmed, CapabilityDomain::PluginManage),
        )
    }
}

/// 经 `plugin.manage` 网关鉴权后原子写入插件文件。
pub(crate) fn plugin_write_for_in_runtime(
    rt: &mut DiCoreRuntime,
    caller: &str,
    target_id: &str,
    file_name: &str,
    content: &str,
) -> Result<Value, DiCoreError> {
    if let Some(denied) = ensure_plugin_manage_granted(rt, caller) {
        return Ok(denied);
    }
    let now = rt.now_system_ms();
    rt.plugin_manager
        .write_file(target_id, file_name, content, now)
}

/// 经 `plugin.manage` 网关鉴权后创建第三方自定义插件。
pub(crate) fn plugin_create_for_in_runtime(
    rt: &mut DiCoreRuntime,
    caller: &str,
    spec: &Value,
) -> Result<Value, DiCoreError> {
    if let Some(denied) = ensure_plugin_manage_granted(rt, caller) {
        return Ok(denied);
    }
    let now = rt.now_system_ms();
    rt.plugin_manager.create_plugin(spec, now)
}

/// 经 `plugin.manage` 网关鉴权后切换插件启用/停用状态。
pub(crate) fn plugin_set_enabled_for_in_runtime(
    rt: &mut DiCoreRuntime,
    caller: &str,
    target_id: &str,
    enabled: bool,
) -> Result<Value, DiCoreError> {
    if let Some(denied) = ensure_plugin_manage_granted(rt, caller) {
        return Ok(denied);
    }
    let now = rt.now_system_ms();
    rt.plugin_manager.set_enabled(target_id, enabled, now)
}

/// 经 `plugin.manage` 网关鉴权后回滚插件历史快照。
pub(crate) fn plugin_rollback_for_in_runtime(
    rt: &mut DiCoreRuntime,
    caller: &str,
    target_id: &str,
    snapshot_name: Option<&str>,
) -> Result<Value, DiCoreError> {
    if let Some(denied) = ensure_plugin_manage_granted(rt, caller) {
        return Ok(denied);
    }
    rt.plugin_manager.rollback(target_id, snapshot_name)
}

/// 经 `plugin.manage` 网关鉴权后将内置插件恢复为 APK 出厂原始文件。
pub(crate) fn plugin_reset_builtin_for_in_runtime(
    rt: &mut DiCoreRuntime,
    caller: &str,
    target_id: &str,
    stock_files: &[(&str, &str)],
) -> Result<Value, DiCoreError> {
    if let Some(denied) = ensure_plugin_manage_granted(rt, caller) {
        return Ok(denied);
    }
    let now = rt.now_system_ms();
    rt.plugin_manager.reset_builtin(target_id, stock_files, now)
}

/// 经 `plugin.manage` 网关鉴权后删除第三方插件，并同步清理其在权限网关中的残留覆盖记录。
pub(crate) fn plugin_delete_for_in_runtime(
    rt: &mut DiCoreRuntime,
    caller: &str,
    target_id: &str,
) -> Result<Value, DiCoreError> {
    if let Some(denied) = ensure_plugin_manage_granted(rt, caller) {
        return Ok(denied);
    }
    let now = rt.now_system_ms();
    let res = rt.plugin_manager.delete_plugin(target_id, now)?;
    let _ = rt.gateway.purge_deleted_plugin(target_id);
    Ok(res)
}

/// JNI 出口：带 `callerPluginId` 强制校验 `plugin.manage` 的插件文件原子写入。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativePluginWriteFor(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    caller_plugin_id: JString<'_>,
    plugin_id: JString<'_>,
    file_name: JString<'_>,
    content: JString<'_>,
) -> jstring {
    let out = run_guarded_direct_json(|| {
        let caller = read_jstring(&mut env, &caller_plugin_id)?;
        let id = read_jstring(&mut env, &plugin_id)?;
        let file = read_jstring(&mut env, &file_name)?;
        let body = read_jstring(&mut env, &content)?;
        with_global_runtime(|rt| plugin_write_for_in_runtime(rt, &caller, &id, &file, &body))
    });
    into_jstring(&env, &out)
}

/// JNI 出口：带 `callerPluginId` 强制校验 `plugin.manage` 的自定义插件创建。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativePluginCreateFor(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    caller_plugin_id: JString<'_>,
    spec_json: JString<'_>,
) -> jstring {
    let out = run_guarded_direct_json(|| {
        let caller = read_jstring(&mut env, &caller_plugin_id)?;
        let raw = read_jstring(&mut env, &spec_json)?;
        let spec: Value = serde_json::from_str(&raw).map_err(|e| DiCoreError::InvalidPayload {
            reason: format!("插件创建参数 JSON 解析失败: {e}"),
        })?;
        with_global_runtime(|rt| plugin_create_for_in_runtime(rt, &caller, &spec))
    });
    into_jstring(&env, &out)
}

/// JNI 出口：带 `callerPluginId` 强制校验 `plugin.manage` 的插件启停切换。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativePluginSetEnabledFor(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    caller_plugin_id: JString<'_>,
    plugin_id: JString<'_>,
    enabled: jboolean,
) -> jstring {
    let out = run_guarded_direct_json(|| {
        let caller = read_jstring(&mut env, &caller_plugin_id)?;
        let id = read_jstring(&mut env, &plugin_id)?;
        let flag = enabled == JNI_TRUE;
        with_global_runtime(|rt| plugin_set_enabled_for_in_runtime(rt, &caller, &id, flag))
    });
    into_jstring(&env, &out)
}

/// JNI 出口：带 `callerPluginId` 强制校验 `plugin.manage` 的插件快照回滚。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativePluginRollbackFor(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    caller_plugin_id: JString<'_>,
    plugin_id: JString<'_>,
    snapshot_name: JString<'_>,
) -> jstring {
    let out = run_guarded_direct_json(|| {
        let caller = read_jstring(&mut env, &caller_plugin_id)?;
        let id = read_jstring(&mut env, &plugin_id)?;
        let snap = read_jstring(&mut env, &snapshot_name)?;
        let opt = (!snap.trim().is_empty()).then_some(snap.as_str());
        with_global_runtime(|rt| plugin_rollback_for_in_runtime(rt, &caller, &id, opt))
    });
    into_jstring(&env, &out)
}

/// JNI 出口：带 `callerPluginId` 强制校验 `plugin.manage` 的内置插件恢复出厂。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativePluginResetBuiltinFor(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    caller_plugin_id: JString<'_>,
    plugin_id: JString<'_>,
    stock_files_json: JString<'_>,
) -> jstring {
    let out = run_guarded_direct_json(|| {
        let caller = read_jstring(&mut env, &caller_plugin_id)?;
        let id = read_jstring(&mut env, &plugin_id)?;
        let raw = read_jstring(&mut env, &stock_files_json)?;
        let pairs = parse_file_map(&raw)?;
        let refs: Vec<(&str, &str)> = pairs
            .iter()
            .map(|(k, v)| (k.as_str(), v.as_str()))
            .collect();
        with_global_runtime(|rt| plugin_reset_builtin_for_in_runtime(rt, &caller, &id, &refs))
    });
    into_jstring(&env, &out)
}

/// JNI 出口：带 `callerPluginId` 强制校验 `plugin.manage` 的第三方插件删除。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativePluginDeleteFor(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    caller_plugin_id: JString<'_>,
    plugin_id: JString<'_>,
) -> jstring {
    let out = run_guarded_direct_json(|| {
        let caller = read_jstring(&mut env, &caller_plugin_id)?;
        let id = read_jstring(&mut env, &plugin_id)?;
        with_global_runtime(|rt| plugin_delete_for_in_runtime(rt, &caller, &id))
    });
    into_jstring(&env, &out)
}
