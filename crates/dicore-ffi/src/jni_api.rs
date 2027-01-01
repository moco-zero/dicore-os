//! 面向 Android 宿主 `cc.dicore.caros.ffi.RustCoreBridge` 的 JNI 跨语言安全导出层。
//!
//! 所有 `extern "system"` 函数均经过 [`crate::guard::run_guarded_json`] 包裹，
//! 确保任何异常均被转化为 UTF-8 JSON 字符串安全返回 JVM，零未捕获崩溃。

use dicore_protocol::DiCoreError;
use jni::objects::{JClass, JString};
use jni::sys::{jboolean, jdouble, jint, jlong, jstring, JNI_TRUE};
use jni::JNIEnv;

use crate::guard::{run_guarded_json, trigger_controlled_panic_json};
use crate::runtime::{with_global_runtime, KernelInitOptions};

/// 安全读取 JVM 传入的 `JString`（当指针为空或转换异常时返回结构化 [`DiCoreError`]）。
fn read_jstring(env: &mut JNIEnv<'_>, input: &JString<'_>) -> Result<String, DiCoreError> {
    if input.is_null() {
        return Ok(String::new());
    }
    env.get_string(input)
        .map(Into::into)
        .map_err(|e| DiCoreError::InvalidPayload {
            reason: format!("JNI 字符串解码失败: {e}"),
        })
}

/// 将 Rust UTF-8 JSON 字符串安全包装为 JVM `jstring` 返回（失败时退化为空指针保护，不引发崩溃）。
fn into_jstring(env: &JNIEnv<'_>, json: &str) -> jstring {
    match env.new_string(json) {
        Ok(s) => s.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

/// 初始化 DiCore Rust 微内核运行时（配置合并节流时间窗、模拟源开关与自动化规则阈值）。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativeInit(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    config_json: JString<'_>,
) -> jstring {
    let response = run_guarded_json(|| {
        let raw = read_jstring(&mut env, &config_json)?;
        let opts = if raw.trim().is_empty() {
            KernelInitOptions::default()
        } else {
            serde_json::from_str::<KernelInitOptions>(&raw).map_err(|e| {
                DiCoreError::InvalidPayload {
                    reason: format!("微内核初始化配置 JSON 解析错误: {e}"),
                }
            })?
        };
        Ok(with_global_runtime(|rt| rt.init_with_options(opts)))
    });
    into_jstring(&env, &response)
}

/// 切换遥测采集活跃/待机挂起状态（Activity `onStop`/息屏时置为 `false`，保障待机 CPU `< 1%`）。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativeSetTelemetryActive(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
    active: jboolean,
) -> jstring {
    let is_active = active == JNI_TRUE;
    let response = run_guarded_json(|| {
        let state = with_global_runtime(|rt| rt.set_telemetry_active(is_active));
        Ok(serde_json::json!({ "telemetry_active": state }))
    });
    into_jstring(&env, &response)
}

/// 注入来自 `BydRawBridge` 反射采集的原始特征信号（支持 `-10013` 双类型浮点回退值）。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativeInjectRawSignal(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
    feature_code: jint,
    raw_int: jint,
    double_val: jdouble,
    has_double: jboolean,
) -> jstring {
    let response = run_guarded_json(|| {
        #[allow(clippy::cast_sign_loss)]
        let code = feature_code as u32;
        let fallback = (has_double == JNI_TRUE).then_some(double_val);
        with_global_runtime(|rt| {
            let now = rt.now_system_ms();
            rt.inject_raw_signal_at(code, raw_int, fallback, now)
        })
    });
    into_jstring(&env, &response)
}

/// 推进模拟车况源（非比亚迪车机降级模式）与条件联动状态机，返回合并事件帧 JSON。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativeTickMockAndAuto(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
    delta_ms: jlong,
) -> jstring {
    let response = run_guarded_json(|| {
        let dt = u64::try_from(delta_ms.max(0)).unwrap_or(60);
        let event = with_global_runtime(|rt| {
            let now = rt.now_system_ms();
            rt.tick_mock_and_auto(dt, now)
        });
        Ok(event)
    });
    into_jstring(&env, &response)
}

/// 执行经 7 域插件权限网关与底盘安全白名单双重校验的插件控制请求。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativeExecutePluginCommand(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    request_json: JString<'_>,
) -> jstring {
    let response = run_guarded_json(|| {
        let raw = read_jstring(&mut env, &request_json)?;
        with_global_runtime(|rt| {
            let now = rt.now_system_ms();
            rt.execute_plugin_command_raw(&raw, now)
        })
    });
    into_jstring(&env, &response)
}

/// 按 60ms 时间窗合并策略拉取增量状态快照与联动动作队列。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativePollStateDiff(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jstring {
    let response = run_guarded_json(|| {
        let event = with_global_runtime(|rt| {
            let now = rt.now_system_ms();
            rt.poll_event_at(now)
        });
        Ok(event)
    });
    into_jstring(&env, &response)
}

/// L2/L3 跨语言异常隔离自检接口：验证触发内部 `panic!` 时 100% 返回安全错误 JSON 而不闪退。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativeSimulatePanicForTest(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
    should_panic: jboolean,
) -> jstring {
    let response = trigger_controlled_panic_json(should_panic == JNI_TRUE);
    into_jstring(&env, &response)
}
