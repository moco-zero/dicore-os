//! 纯 Rust 本机 `127.0.0.1:5555` ADB 握手执行与一键自授权脚本生成的 JNI 安全出口。

use std::panic::{catch_unwind, AssertUnwindSafe};

use dicore_adb::{
    build_default_dicore_authorize_script, build_toggle_wireless_adb_script,
    parse_loopback_adb_addr, probe_local_adb_port, verify_local_adb_auth, AdbTokenSigner,
    LocalAdbClient,
};
use jni::objects::{JClass, JObject, JString};
use jni::sys::{jboolean, jint, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use serde_json::{json, Value};

use crate::adb_keystore_signer::JniKeyStoreAdbSigner;
use crate::guard::{into_jstring, read_jstring, run_guarded_direct_json, run_guarded_raw_string};

/// 快速探测本机回环 `127.0.0.1:5555`（或指定回环端口）无线 ADB 守护进程是否在线；非回环地址一律拒绝并返回 `false`。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativeProbeLocalAdb(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    addr: JString<'_>,
    timeout_ms: jint,
) -> jboolean {
    let res = catch_unwind(AssertUnwindSafe(|| {
        let raw_addr = read_jstring(&mut env, &addr).unwrap_or_default();
        if parse_loopback_adb_addr(&raw_addr).is_err() {
            return false;
        }
        let timeout = u64::try_from(timeout_ms.max(100)).unwrap_or(350);
        probe_local_adb_port(&raw_addr, timeout)
    }));
    if matches!(res, Ok(true)) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

/// 零弹窗、不启动 `shell:` 子进程的本机回环 ADB `CMD_AUTH` 真实授信探针 JNI 出口。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativeVerifyLocalAdbAuth<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    addr: JString<'local>,
    timeout_ms: jint,
    signer: JObject<'local>,
) -> jstring {
    let out = run_guarded_direct_json(|| {
        let raw_addr = read_jstring(&mut env, &addr)?;
        let jni_signer = JniKeyStoreAdbSigner::new(&mut env, &signer, false);
        Ok(verify_local_adb_with_signer(
            &raw_addr,
            timeout_ms,
            &jni_signer,
        ))
    });
    into_jstring(&env, &out)
}

/// 执行零弹窗、零子进程本机回环 ADB 认证握手核验并返回结构化 JSON。
pub fn verify_local_adb_with_signer(
    raw_addr: &str,
    timeout_ms: i32,
    signer: &dyn AdbTokenSigner,
) -> Value {
    let timeout = u64::try_from(timeout_ms.clamp(300, 5_000)).unwrap_or(1_200);
    match verify_local_adb_auth(raw_addr, timeout, signer) {
        Ok(()) => json!({
            "ok": true,
            "mode": "local_adb",
            "verified": true,
        }),
        Err(err) => json!({
            "ok": false,
            "mode": "local_adb",
            "verified": false,
            "error_code": err.error_code(),
            "error": err.to_string(),
        }),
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

/// 执行本机回环 ADB Shell 命令并将非回环越界拒绝、握手拒绝、超时或非零退出码完整编码为前端契约一致的 JSON。
pub fn exec_local_adb_with_signer(
    raw_addr: &str,
    cmd: &str,
    timeout_ms: i32,
    signer: &dyn AdbTokenSigner,
) -> Value {
    let sock_addr = match parse_loopback_adb_addr(raw_addr) {
        Ok(a) => a,
        Err(err) => {
            return json!({
                "ok": false,
                "mode": "local_adb",
                "exitCode": -1,
                "error_code": err.error_code(),
                "error": err.to_string(),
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
