//! 纯 Rust 本机 `127.0.0.1:5555` ADB 握手执行与一键自授权脚本生成的 JNI 安全出口。

use std::net::SocketAddr;
use std::panic::{catch_unwind, AssertUnwindSafe};

use dicore_adb::{
    build_default_dicore_authorize_script, build_toggle_wireless_adb_script, probe_local_adb_port,
    AdbTokenSigner, LocalAdbClient, DEFAULT_LOCAL_ADB_ADDR,
};
use jni::objects::{JClass, JObject, JString};
use jni::sys::{jboolean, jint, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use serde_json::{json, Value};

use crate::adb_keystore_signer::JniKeyStoreAdbSigner;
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

/// 通过纯 Rust ADB TCP 协议栈与宿主 `AndroidKeyStore` RSA 签名器在 `127.0.0.1:5555` 执行 Shell 命令并返回结构化 JSON。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativeExecLocalAdb<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    addr: JString<'local>,
    command: JString<'local>,
    timeout_ms: jint,
    allow_enroll: jboolean,
    signer: JObject<'local>,
) -> jstring {
    let out = run_guarded_direct_json(|| {
        let raw_addr = read_jstring(&mut env, &addr)?;
        let cmd = read_jstring(&mut env, &command)?;
        let enroll_flag = allow_enroll == JNI_TRUE;
        let jni_signer = JniKeyStoreAdbSigner::new(&mut env, &signer, enroll_flag);
        Ok(exec_local_adb_with_signer(
            &raw_addr,
            &cmd,
            timeout_ms,
            &jni_signer,
        ))
    });
    into_jstring(&env, &out)
}

/// 执行本机 ADB Shell 命令并将握手拒绝、超时或非零退出码完整编码为前端契约一致的 JSON（零掩盖透传）。
pub fn exec_local_adb_with_signer(
    raw_addr: &str,
    cmd: &str,
    timeout_ms: i32,
    signer: &dyn AdbTokenSigner,
) -> Value {
    let target_str = if raw_addr.trim().is_empty() {
        DEFAULT_LOCAL_ADB_ADDR
    } else {
        raw_addr.trim()
    };
    let sock_addr = match target_str.parse::<SocketAddr>() {
        Ok(a) => a,
        Err(e) => {
            return json!({
                "ok": false,
                "mode": "local_adb",
                "exitCode": -1,
                "error_code": "INVALID_PAYLOAD",
                "error": format!("非法本机 ADB 地址 '{target_str}': {e}"),
                "output": "",
            });
        }
    };
    let timeout = u64::try_from(timeout_ms.max(2_000)).unwrap_or(10_000);
    let client = LocalAdbClient::new(sock_addr);
    match client.exec_shell(cmd, timeout, signer) {
        Ok(res) => {
            let mut obj = json!({
                "ok": res.ok,
                "mode": res.mode,
                "exitCode": res.exit_code,
                "output": res.output,
            });
            if !res.ok {
                let err_msg = if res.output.trim().is_empty() {
                    format!("本机 ADB 命令返回非零退出码 ({})", res.exit_code)
                } else {
                    format!(
                        "本机 ADB 命令失败 (exitCode={}): {}",
                        res.exit_code,
                        res.output.lines().last().unwrap_or("").trim()
                    )
                };
                if let Some(map) = obj.as_object_mut() {
                    map.insert("error".to_string(), Value::String(err_msg));
                }
            }
            obj
        }
        Err(err) => json!({
            "ok": false,
            "mode": "local_adb",
            "exitCode": -1,
            "error_code": err.error_code(),
            "error": err.to_string(),
            "output": "",
        }),
    }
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
