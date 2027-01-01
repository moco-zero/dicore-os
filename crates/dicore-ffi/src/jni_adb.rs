//! 纯 Rust 本机 `127.0.0.1:5555` ADB 握手执行与一键自授权脚本生成的 JNI 安全出口。

use std::net::SocketAddr;
use std::panic::{catch_unwind, AssertUnwindSafe};

use dicore_adb::{
    build_default_dicore_authorize_script, build_toggle_wireless_adb_script, probe_local_adb_port,
    LocalAdbClient, NoAuthSigner, DEFAULT_LOCAL_ADB_ADDR,
};
use dicore_protocol::DiCoreError;
use jni::objects::{JClass, JString};
use jni::sys::{jboolean, jint, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;

use crate::guard::{into_jstring, read_jstring, run_guarded_direct_json, run_guarded_raw_string};

/// 快速探测本机 `127.0.0.1:5555` 无线 ADB 守护进程是否在线。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativeProbeLocalAdb(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    addr: JString<'_>,
    timeout_ms: jint,
) -> jboolean {
    let res = catch_unwind(AssertUnwindSafe(|| {
        let raw_addr = read_jstring(&mut env, &addr).unwrap_or_default();
        let target = if raw_addr.trim().is_empty() {
            DEFAULT_LOCAL_ADB_ADDR
        } else {
            raw_addr.trim()
        };
        let timeout = u64::try_from(timeout_ms.max(100)).unwrap_or(350);
        probe_local_adb_port(target, timeout)
    }));
    if matches!(res, Ok(true)) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

/// 通过纯 Rust ADB TCP 协议栈在 `127.0.0.1:5555`（或指定回环端口）执行 Shell 命令并返回 JSON 结果。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativeExecLocalAdb(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    addr: JString<'_>,
    command: JString<'_>,
    timeout_ms: jint,
) -> jstring {
    let out = run_guarded_direct_json(|| {
        let raw_addr = read_jstring(&mut env, &addr)?;
        let cmd = read_jstring(&mut env, &command)?;
        let target_str = if raw_addr.trim().is_empty() {
            DEFAULT_LOCAL_ADB_ADDR
        } else {
            raw_addr.trim()
        };
        let sock_addr =
            target_str
                .parse::<SocketAddr>()
                .map_err(|e| DiCoreError::InvalidPayload {
                    reason: format!("非法本机 ADB 地址 '{target_str}': {e}"),
                })?;
        let timeout = u64::try_from(timeout_ms.max(2_000)).unwrap_or(10_000);
        let client = LocalAdbClient::new(sock_addr);
        let res = client.exec_shell(&cmd, timeout, &NoAuthSigner)?;
        serde_json::to_value(res).map_err(|e| DiCoreError::InvalidPayload {
            reason: format!("序列化 ADB 结果失败: {e}"),
        })
    });
    into_jstring(&env, &out)
}

/// 获取适配 `cc.dicore.caros` 包名的一键特权自授权幂等 Shell 脚本。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativeGetOneClickAuthorizeScript(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jstring {
    let out = run_guarded_raw_string("", build_default_dicore_authorize_script);
    into_jstring(&env, &out)
}

/// 获取开启或关闭本机 `5555` 端口无线 ADB 的 Shell 命令。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativeGetToggleWirelessAdbScript(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    enable: jboolean,
) -> jstring {
    let flag = enable == JNI_TRUE;
    let out = run_guarded_raw_string("", || build_toggle_wireless_adb_script(flag).to_string());
    into_jstring(&_env, &out)
}
