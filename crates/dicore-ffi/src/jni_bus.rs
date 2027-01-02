//! 车况遥测、`SimCar` 仿真、`BYDAutoFeatureIds` 检索、快捷车控与 LRC/方控领域的 JNI 安全出口。

use dicore_auto::{
    has_any_bound_action, lyric_window_at, parse_lrc, resolve_bound_action,
    resolve_byd_steering_key,
};
use dicore_bus::execute_quick_action;
use dicore_plugin::{is_bundled_core_plugin, CapabilityDomain};
use dicore_protocol::{
    DiCoreError, FORBIDDEN_FEATURE_BRAKE_TORQUE, FORBIDDEN_FEATURE_POWERTRAIN_REQUEST,
    FORBIDDEN_FEATURE_STEERING_TORQUE,
};
use jni::objects::{JClass, JString};
use jni::sys::{jboolean, jint, jlong, jstring, JNI_TRUE};
use jni::JNIEnv;
use serde_json::{json, Value};

use crate::guard::{into_jstring, read_jstring, run_guarded_direct_json, run_guarded_raw_string};
use crate::runtime::{with_global_runtime, DiCoreRuntime};
use crate::telemetry_delta::encode_delta_wire;

/// 获取当前最新 45+ 字段标准 `car.telemetry` JSON 字符串（对应 `CarOSNative.bydTelemetry()`）。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativeGetBydTelemetry(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jstring {
    let out = run_guarded_direct_json(|| {
        with_global_runtime(|rt| {
            let now = rt.now_system_ms();
            let boot = rt.sim_car.snapshot().trip_id.parse::<u64>().unwrap_or(now);
            let snap = rt.sim_car.snapshot_mut();
            snap.ts = now;
            snap.trip_seconds = now.saturating_sub(boot) / 1000;
            snap.feature_count = rt.feature_index.len();
            snap.to_frontend_value()
        })
    });
    into_jstring(&env, &out)
}

/// 获取 `CarOSNative.bydCapabilities()` 标准能力与通道诊断 JSON。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativeGetBydCapabilities(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    privilege_core_json: JString<'_>,
) -> jstring {
    let out = run_guarded_direct_json(|| {
        let priv_raw = read_jstring(&mut env, &privilege_core_json)?;
        let priv_val: Value = serde_json::from_str(&priv_raw).unwrap_or_else(|_| json!({}));
        with_global_runtime(|rt| Ok(build_byd_capabilities_in_runtime(rt, &priv_val)))
    });
    into_jstring(&env, &out)
}

pub(crate) fn build_byd_capabilities_in_runtime(rt: &DiCoreRuntime, priv_val: &Value) -> Value {
    let snap = rt.sim_car.snapshot();
    let byd_sdk = !rt.use_mock_source;
    let uid2000_ready = priv_val
        .get("uid2000Ready")
        .and_then(Value::as_bool)
        .unwrap_or(false);
    let has_any_read_channel = snap
        .channel_status
        .values()
        .any(|st| st.trim() == "可读" || st.trim() == "无有效值");
    let sdk_control_ready = !snap.control_restricted;
    // LocalADB 仅在 BydAutoController::readFeature 提供 dumpsys auto 只读回退，无车控写入通道；
    // 因此 uid2000_ready 仅可提升 genericReadReady，严禁在 snap.control_restricted == true 时虚报 genericWriteReady 或清除 controlRestricted。
    let generic_read_ready = !byd_sdk || uid2000_ready || sdk_control_ready || has_any_read_channel;
    let generic_write_ready = !byd_sdk || sdk_control_ready;
    let control_restricted = if byd_sdk {
        snap.control_restricted
    } else {
        false
    };
    let control_channel = if !byd_sdk {
        "Sim"
    } else {
        snap.control_channel.as_str()
    };
    json!({
        "bydSdk": byd_sdk,
        "featureCount": rt.feature_index.len(),
        "genericReadReady": generic_read_ready,
        "genericWriteReady": generic_write_ready,
        "controlRestricted": control_restricted,
        "controlChannel": control_channel,
        "controlAccess": snap.control_access,
        "channelStatus": snap.channel_status,
        "privilegeCore": priv_val,
        "available": [
            "speed", "soc", "acOn", "steeringAngleDeg", "lowBeam", "drlOn",
            "headlightLevel", "maintRemainKm", "maintRemainDays", "gear",
            "belt", "doorOpen", "windows", "wiperOn", "slope",
            "driverSeatHeat", "driverSeatVent", "socTarget", "tsrOn", "screenOn"
        ],
        "windows": snap.windows,
        "tsrOn": snap.tsr_on,
        "screenOn": snap.screen_on,
    })
}

/// 批量注入真车反射扫描到的 `BYDAutoFeatureIds` 表（JSON 对象 `{"NAME": id}`）。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativeLoadReflectedFids(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    fids_json: JString<'_>,
) -> jstring {
    let out = run_guarded_direct_json(|| {
        let raw = read_jstring(&mut env, &fids_json)?;
        let parsed: Value =
            serde_json::from_str(&raw).map_err(|e| DiCoreError::InvalidPayload {
                reason: format!("解析反射 FeatureIds 失败: {e}"),
            })?;
        let mut pairs = Vec::new();
        if let Some(obj) = parsed.as_object() {
            for (k, v) in obj {
                if let Some(id) = v.as_i64().and_then(|n| i32::try_from(n).ok()) {
                    pairs.push((k.clone(), id));
                }
            }
        }
        with_global_runtime(|rt| {
            rt.feature_index.load_reflected_catalog(pairs);
            let count = rt.feature_index.len();
            rt.sim_car.snapshot_mut().feature_count = count;
            Ok(json!({ "ok": true, "count": count }))
        })
    });
    into_jstring(&env, &out)
}

/// 多关键词 `|` 检索 `BYDAutoFeatureIds`（对应 `CarOSNative.bydSearchFids(keyword, limit)`）。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativeSearchBydFids(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    keyword: JString<'_>,
    limit: jint,
) -> jstring {
    let out = run_guarded_direct_json(|| {
        let kw = read_jstring(&mut env, &keyword)?;
        let lim = usize::try_from(limit.max(1)).unwrap_or(50);
        with_global_runtime(|rt| {
            let entries = rt.feature_index.search_fids(&kw, lim);
            serde_json::to_value(entries).map_err(|e| DiCoreError::InvalidPayload {
                reason: format!("序列化特征检索结果失败: {e}"),
            })
        })
    });
    into_jstring(&env, &out)
}

/// 执行带 `byd.write` 权限校验与 27 项白名单编排的快捷车控（对应 `bydAction` / `bydActionFor`）。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativeExecuteBydActionFor(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    plugin_id: JString<'_>,
    action: JString<'_>,
    params_json: JString<'_>,
    is_real_car: jboolean,
) -> jstring {
    let out = run_guarded_direct_json(|| {
        let caller = read_jstring(&mut env, &plugin_id)?;
        let act = read_jstring(&mut env, &action)?;
        let params_raw = read_jstring(&mut env, &params_json)?;
        let params: Value = if params_raw.trim().is_empty() {
            json!({})
        } else {
            serde_json::from_str(&params_raw).unwrap_or_else(|_| json!({}))
        };
        let real = is_real_car == JNI_TRUE;
        with_global_runtime(|rt| execute_byd_action_in_runtime(rt, &caller, &act, &params, real))
    });
    into_jstring(&env, &out)
}

/// 通用底层特征读取（校验 `byd.read` 并解析 `fid`，对应 `bydReadFor`）。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativeBydReadFor(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    plugin_id: JString<'_>,
    device: JString<'_>,
    fid_or_key: JString<'_>,
) -> jstring {
    let out = run_guarded_direct_json(|| {
        let caller = read_jstring(&mut env, &plugin_id)?;
        let dev = read_jstring(&mut env, &device)?;
        let fk = read_jstring(&mut env, &fid_or_key)?;
        with_global_runtime(|rt| Ok(check_byd_read_in_runtime(rt, &caller, &dev, &fk)))
    });
    into_jstring(&env, &out)
}

/// 通用底层特征写入预检（校验 `byd.write` 与底盘白名单，对应 `bydWriteFor`）。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativeBydWriteFor(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    plugin_id: JString<'_>,
    device: JString<'_>,
    fid_or_key: JString<'_>,
    value: jint,
) -> jstring {
    let out = run_guarded_direct_json(|| {
        let caller = read_jstring(&mut env, &plugin_id)?;
        let dev = read_jstring(&mut env, &device)?;
        let fk = read_jstring(&mut env, &fid_or_key)?;
        with_global_runtime(|rt| Ok(check_byd_write_in_runtime(rt, &caller, &dev, &fk, value)))
    });
    into_jstring(&env, &out)
}

/// 供 `SimDebugReceiver` 处理 `SIM_STATE` 广播（`op`: `"reset"` | `"patch"` | `"set"`），实时返回最新 `TelemetrySnapshot`。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativeSimApplyCommand(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    op: JString<'_>,
    key_or_state: JString<'_>,
    value_str: JString<'_>,
) -> jstring {
    let out = run_guarded_direct_json(|| {
        let op_str = read_jstring(&mut env, &op)?;
        let arg1 = read_jstring(&mut env, &key_or_state)?;
        let arg2 = read_jstring(&mut env, &value_str)?;
        with_global_runtime(|rt| apply_sim_debug_op(rt, &op_str, &arg1, &arg2))
    });
    into_jstring(&env, &out)
}

/// 后台轮询专用增量遥测出口：若无语义变化则返回空串 `""` 直接短路；有变化（或 `force == true`）返回 `"1\n<json>"` / `"0\n<json>"`。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativePollTelemetryIfChanged(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
    force: jboolean,
) -> jstring {
    let force_flag = force == JNI_TRUE;
    let out = run_guarded_raw_string("", || {
        with_global_runtime(|rt| {
            rt.poll_telemetry_delta(force_flag)
                .map(encode_delta_wire)
                .unwrap_or_default()
        })
    });
    into_jstring(&env, &out)
}

/// 真车批量采样合并与会话行程计算（将宿主反射读到的字段合并入状态树并计算 `tripKm/tripElecKwh/tripFuelL`，100% 向后兼容）。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativeApplyRealSignalsPatch(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    signals_json: JString<'_>,
) -> jstring {
    let out = run_guarded_direct_json(|| {
        let raw = read_jstring(&mut env, &signals_json)?;
        let patch: Value = serde_json::from_str(&raw).map_err(|e| DiCoreError::InvalidPayload {
            reason: format!("真车信号补丁 JSON 解析失败: {e}"),
        })?;
        with_global_runtime(|rt| {
            rt.merge_real_signals_patch(&patch);
            rt.sim_car.snapshot().to_frontend_value()
        })
    });
    into_jstring(&env, &out)
}

/// 真车后台轮询专用增量采样出口：合并真车信号补丁后执行语义指纹比对，无变化返回空串 `""` 短路。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativeApplyRealSignalsPatchIfChanged(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    signals_json: JString<'_>,
    force: jboolean,
) -> jstring {
    let force_flag = force == JNI_TRUE;
    let out = run_guarded_raw_string("", || {
        let Ok(raw) = read_jstring(&mut env, &signals_json) else {
            return String::new();
        };
        let Ok(patch) = serde_json::from_str::<Value>(&raw) else {
            return String::new();
        };
        with_global_runtime(|rt| {
            rt.apply_real_signals_patch_delta(&patch, force_flag)
                .map(encode_delta_wire)
                .unwrap_or_default()
        })
    });
    into_jstring(&env, &out)
}

/// 解析 LRC 歌词文本并按播放进度定位三行滚动歌词窗口。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativeParseLrcWindow(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    lrc_raw: JString<'_>,
    pos_ms: jlong,
) -> jstring {
    let out = run_guarded_direct_json(|| {
        let raw = read_jstring(&mut env, &lrc_raw)?;
        let pos = u64::try_from(pos_ms.max(0)).unwrap_or(0);
        let lines = parse_lrc(&raw);
        let win = lyric_window_at(&lines, pos);
        Ok(json!({
            "ok": true,
            "count": lines.len(),
            "index": win.index,
            "lyricPrev": win.prev,
            "lyricCurr": win.current,
            "lyricNext": win.next,
        }))
    });
    into_jstring(&env, &out)
}

/// 解析比亚迪方控硬件扫描码并查询当前手势绑定的目标动作。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativeResolveSteeringKey(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    key_code: jint,
    gesture: JString<'_>,
) -> jstring {
    let out = run_guarded_direct_json(|| {
        let gest = read_jstring(&mut env, &gesture)?;
        with_global_runtime(|rt| {
            let cfg = rt.core_config.dump_public_json();
            let custom_voice = cfg
                .get("voice_keycode")
                .and_then(Value::as_i64)
                .and_then(|v| i32::try_from(v).ok())
                .unwrap_or(304);
            let custom_phone = cfg
                .get("phone_keycode")
                .and_then(Value::as_i64)
                .and_then(|v| i32::try_from(v).ok())
                .unwrap_or(0);
            let custom_rotate = rt
                .kv_store
                .get_kv("keys.rotate_keycode", "0")
                .parse::<i32>()
                .unwrap_or(0);

            let Some(matched) =
                resolve_byd_steering_key(key_code, custom_voice, custom_phone, custom_rotate)
            else {
                return Ok(json!({ "matched": false }));
            };
            let bindings = rt.kv_store.get_kv("keys.bindings", "{}");
            let has_any_bound =
                has_any_bound_action(&bindings, matched.slot, matched.dedicated_long_press);
            let eff_gesture = if matched.dedicated_long_press {
                "long"
            } else if gest.is_empty() {
                "single"
            } else {
                &gest
            };
            let bound_action = resolve_bound_action(&bindings, matched.slot, eff_gesture);
            Ok(json!({
                "matched": true,
                "slot": matched.slot.as_str(),
                "dedicatedLongPress": matched.dedicated_long_press,
                "hasAnyBoundAction": has_any_bound,
                "boundAction": bound_action,
            }))
        })
    });
    into_jstring(&env, &out)
}

pub(crate) fn is_host_system_control_action(action: &str) -> bool {
    let act = action.trim();
    act.eq_ignore_ascii_case("wifi")
        || act.eq_ignore_ascii_case("bluetooth")
        || act.eq_ignore_ascii_case("screen")
}

pub(crate) fn execute_byd_action_in_runtime(
    rt: &mut DiCoreRuntime,
    caller: &str,
    action: &str,
    params: &Value,
    is_real_car: bool,
) -> Result<Value, DiCoreError> {
    // 彻底消除字符串旁路：桌面受信主体（`__dashboard__`）、空主体与所有插件一律统一经 CapabilityGateway 鉴权；
    // 其中 `wifi` / `bluetooth` / `screen` 系统级控制动作除 `byd.write` 外还必须同时持有 `sys.control` 权限域。
    let trimmed = caller.trim();
    let declared = declared_perms_of(rt, trimmed);
    let builtin = is_bundled_core_plugin(trimmed);
    if !rt
        .gateway
        .is_domain_granted(trimmed, builtin, &declared, CapabilityDomain::BydWrite)
    {
        return Ok(rt.gateway.denied_json(trimmed, CapabilityDomain::BydWrite));
    }
    if is_host_system_control_action(action)
        && !rt
            .gateway
            .is_domain_granted(trimmed, builtin, &declared, CapabilityDomain::SysControl)
    {
        return Ok(rt
            .gateway
            .denied_json(trimmed, CapabilityDomain::SysControl));
    }
    let result = execute_quick_action(&mut rt.sim_car, action, params, is_real_car);
    serde_json::to_value(result).map_err(|e| DiCoreError::InvalidPayload {
        reason: format!("序列化车控响应失败: {e}"),
    })
}

pub(crate) fn apply_sim_debug_op(
    rt: &mut DiCoreRuntime,
    op: &str,
    key_or_state: &str,
    value_str: &str,
) -> Result<Value, DiCoreError> {
    match op.trim() {
        "reset" => rt.sim_car.reset()?,
        "patch" => {
            let parsed: Value =
                serde_json::from_str(key_or_state).map_err(|e| DiCoreError::InvalidPayload {
                    reason: format!("解析仿真状态 JSON 失败: {e}"),
                })?;
            let _ = rt.sim_car.patch_json(&parsed)?;
        }
        "set" => {
            let _ = rt.sim_car.set_key_str(key_or_state.trim(), value_str)?;
        }
        _ => {}
    }
    let now = rt.now_system_ms();
    rt.sim_car.snapshot_mut().ts = now;
    serde_json::to_value(rt.sim_car.snapshot()).map_err(|e| DiCoreError::InvalidPayload {
        reason: format!("序列化仿真状态失败: {e}"),
    })
}

pub(crate) fn check_byd_read_in_runtime(
    rt: &mut DiCoreRuntime,
    caller: &str,
    dev: &str,
    fk: &str,
) -> Value {
    // 统一走 CapabilityGateway 执行 `byd.read` 能力域校验，禁止依赖字符串旁路
    let trimmed = caller.trim();
    let declared = declared_perms_of(rt, trimmed);
    let builtin = is_bundled_core_plugin(trimmed);
    if !rt
        .gateway
        .is_domain_granted(trimmed, builtin, &declared, CapabilityDomain::BydRead)
    {
        return rt.gateway.denied_json(trimmed, CapabilityDomain::BydRead);
    }
    let Some(fid) = rt.feature_index.resolve_id(fk) else {
        return json!({
            "device": dev,
            "feature": fk,
            "ok": false,
            "error": format!("未找到 FeatureId: {fk}"),
        });
    };
    #[allow(clippy::cast_sign_loss)]
    let hex = format!("0x{:x}", fid as u32);
    json!({
        "device": dev,
        "feature": fk,
        "fid": fid,
        "fidHex": hex,
        "ok": true,
        "simulated": rt.use_mock_source,
        "source": if rt.use_mock_source { "Sim" } else { "SDK" },
        "value": 0,
    })
}

pub(crate) fn check_byd_write_in_runtime(
    rt: &mut DiCoreRuntime,
    caller: &str,
    dev: &str,
    fk: &str,
    value: i32,
) -> Value {
    // 统一走 CapabilityGateway 执行 `byd.write` 能力域校验，禁止依赖字符串旁路
    let trimmed = caller.trim();
    let declared = declared_perms_of(rt, trimmed);
    let builtin = is_bundled_core_plugin(trimmed);
    if !rt
        .gateway
        .is_domain_granted(trimmed, builtin, &declared, CapabilityDomain::BydWrite)
    {
        return rt.gateway.denied_json(trimmed, CapabilityDomain::BydWrite);
    }
    let Some(fid) = rt.feature_index.resolve_id(fk) else {
        return json!({
            "device": dev,
            "feature": fk,
            "value": value,
            "ok": false,
            "error": format!("未找到 FeatureId: {fk}"),
        });
    };
    #[allow(clippy::cast_sign_loss)]
    let code_u32 = fid as u32;
    if matches!(
        code_u32,
        FORBIDDEN_FEATURE_BRAKE_TORQUE
            | FORBIDDEN_FEATURE_STEERING_TORQUE
            | FORBIDDEN_FEATURE_POWERTRAIN_REQUEST
    ) {
        return json!({
            "device": dev,
            "feature": fk,
            "fid": fid,
            "value": value,
            "ok": false,
            "error": "安全防火墙已硬拦截底盘制动/转向/动力域写入请求",
        });
    }
    let hex = format!("0x{code_u32:x}");
    json!({
        "device": dev,
        "feature": fk,
        "fid": fid,
        "fidHex": hex,
        "value": value,
        "ok": true,
        "simulated": rt.use_mock_source,
        "channel": if rt.use_mock_source { "Sim" } else { "SDK" },
    })
}

pub(crate) fn declared_perms_of(rt: &DiCoreRuntime, plugin_id: &str) -> Vec<String> {
    rt.plugin_manager.declared_permissions(plugin_id)
}
