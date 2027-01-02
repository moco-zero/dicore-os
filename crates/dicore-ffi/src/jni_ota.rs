//! 纯手动主动在线升级（OTA）清单验签、双变体智能选包、流式 SHA-256 核验与驻车 P 挡安全门禁的 JNI 安全出口。

use std::path::Path;

use dicore_ota::{
    active_ota_pubkey_hex, evaluate_park_gear_gate, evaluate_verified_manifest, parse_ota_manifest,
    verify_apk_file_digest, verify_manifest_signature, verify_manifest_signature_with_key,
};
use dicore_protocol::DiCoreError;
use jni::objects::{JClass, JString};
use jni::sys::{jboolean, jdouble, jint, jlong, jstring, JNI_TRUE};
use jni::JNIEnv;
use serde_json::{json, Value};

use crate::guard::{into_jstring, read_jstring, run_guarded_direct_json, run_guarded_raw_string};

/// 执行升级清单反序列化、Ed25519 密码学验签、防降级判定与双变体选包评估（供 JNI 与单元测试共享）。
pub fn verify_and_evaluate_manifest_json(
    manifest_json: &str,
    current_version_code: u32,
    current_is_byd_direct: bool,
    uid2000_ready: bool,
    prefer_standard_launcher: bool,
    pubkey_override_for_test: Option<&str>,
) -> Result<Value, DiCoreError> {
    let manifest = parse_ota_manifest(manifest_json)?;
    match pubkey_override_for_test {
        Some(pk) if !pk.trim().is_empty() => verify_manifest_signature_with_key(&manifest, pk)?,
        _ => verify_manifest_signature(&manifest)?,
    }
    let eval = evaluate_verified_manifest(
        manifest,
        current_version_code,
        current_is_byd_direct,
        uid2000_ready,
        prefer_standard_launcher,
    )?;

    Ok(json!({
        "ok": true,
        "hasUpdate": eval.has_update,
        "upToDate": eval.up_to_date,
        "versionCode": eval.manifest.version_code,
        "versionName": eval.manifest.version_name,
        "minCompatibleCode": eval.manifest.min_compatible_code,
        "publishedAt": eval.manifest.published_at,
        "changelog": eval.manifest.changelog,
        "selectedVariant": eval.selected_variant.as_str(),
        "canSwitchToStandardLauncher": eval.can_switch_to_standard_launcher,
        "selectedPackage": eval.selected_package,
        "packages": eval.manifest.packages,
    }))
}

/// 构造驻车 P 挡安全门禁校验结果 JSON（供 JNI 与单元测试共享）。
pub fn evaluate_park_gate_json(gear: &str, speed_kmh: f64) -> Value {
    let decision = evaluate_park_gear_gate(gear, speed_kmh);
    json!({
        "ok": true,
        "allowed": decision.allowed,
        "state": decision.state.as_str(),
        "phase": decision.phase,
        "gear": decision.gear,
        "speedKmh": decision.speed_kmh,
        "reason": decision.reason,
    })
}

/// 读取当前微内核固化的 64 位十六进制 Ed25519 升级验签公钥。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativeOtaGetPubkeyHex(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jstring {
    let out = run_guarded_raw_string("", || active_ota_pubkey_hex().to_string());
    into_jstring(&env, &out)
}

/// 校验 `latest.json` 清单的 Ed25519 数字签名、防降级版本边界并智能选定目标变体安装包。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativeOtaVerifyAndEvaluateManifest(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    manifest_json: JString<'_>,
    current_version_code: jint,
    current_is_byd_direct: jboolean,
    uid2000_ready: jboolean,
    prefer_standard_launcher: jboolean,
) -> jstring {
    let out = run_guarded_direct_json(|| {
        let raw_json = read_jstring(&mut env, &manifest_json)?;
        let cur_code =
            u32::try_from(current_version_code).map_err(|_| DiCoreError::InvalidPayload {
                reason: format!("当前宿主 versionCode 非法 ({current_version_code})"),
            })?;
        verify_and_evaluate_manifest_json(
            &raw_json,
            cur_code,
            current_is_byd_direct == JNI_TRUE,
            uid2000_ready == JNI_TRUE,
            prefer_standard_launcher == JNI_TRUE,
            None,
        )
    });
    into_jstring(&env, &out)
}

/// 流式校验已下载 APK 文件的 ZIP 魔数头、精确字节长度与恒定时间 SHA-256 哈希。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativeOtaVerifyApkFile(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    apk_path: JString<'_>,
    expected_size: jlong,
    expected_sha256_hex: JString<'_>,
) -> jstring {
    let out = run_guarded_direct_json(|| {
        let raw_path = read_jstring(&mut env, &apk_path)?;
        let exp_sha = read_jstring(&mut env, &expected_sha256_hex)?;
        let exp_size = u64::try_from(expected_size).map_err(|_| DiCoreError::InvalidPayload {
            reason: format!("期望 APK 字节数非法 ({expected_size})"),
        })?;
        let verified_sha = verify_apk_file_digest(Path::new(&raw_path), exp_size, &exp_sha)?;
        Ok(json!({
            "ok": true,
            "size": exp_size,
            "sha256": verified_sha,
        }))
    });
    into_jstring(&env, &out)
}

/// 校验当前车辆挡位与实时车速是否满足 P 挡驻车覆盖安装门禁。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativeOtaEvaluateParkGate(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    gear: JString<'_>,
    speed_kmh: jdouble,
) -> jstring {
    let out = run_guarded_direct_json(|| {
        let raw_gear = read_jstring(&mut env, &gear)?;
        Ok(evaluate_park_gate_json(&raw_gear, speed_kmh))
    });
    into_jstring(&env, &out)
}
