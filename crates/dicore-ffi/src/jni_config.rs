//! 核心配置（`getConfig/setConfig`）、持久化 KV（`getKv/setKv`）、API 密钥脱敏与 Studio 模型配置的 JNI 安全出口。

use dicore_config::{llm_endpoint, models_endpoints, StudioModelStore};
use dicore_protocol::DiCoreError;
use jni::objects::{JClass, JString};
use jni::sys::{jboolean, jstring, JNI_TRUE};
use jni::JNIEnv;
use serde_json::{json, Value};

use crate::guard::{into_jstring, read_jstring, run_guarded_direct_json, run_guarded_raw_string};
use crate::runtime::with_global_runtime;

/// 获取面向前端脱敏的 24 项核心配置 JSON（对应 `CarOSNative.getConfig()`）。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativeGetConfig(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jstring {
    let out =
        run_guarded_direct_json(|| with_global_runtime(|rt| Ok(rt.core_config.dump_public_json())));
    into_jstring(&env, &out)
}

/// 更新单项非敏感核心配置（对应 `CarOSNative.setConfigFor`，底层硬拒绝直接写明文密钥或网关地址）。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativeSetConfig(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    key: JString<'_>,
    value: JString<'_>,
) -> jstring {
    let out = run_guarded_direct_json(|| {
        let k = read_jstring(&mut env, &key)?;
        let v = read_jstring(&mut env, &value)?;
        with_global_runtime(|rt| {
            rt.core_config.set_bridge_config(&k, &v)?;
            Ok(json!({ "ok": true }))
        })
    });
    into_jstring(&env, &out)
}

/// 批量校验并保存设置页提交的 AI/语音 API 配置表单（对应 `saveAiApiSettingsAsync`）。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativeSaveAiApiSettings(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    payload_json: JString<'_>,
) -> jstring {
    let out = run_guarded_direct_json(|| {
        let raw = read_jstring(&mut env, &payload_json)?;
        let payload: Value =
            serde_json::from_str(&raw).map_err(|e| DiCoreError::InvalidPayload {
                reason: format!("解析 AI 设置表单 JSON 失败: {e}"),
            })?;
        with_global_runtime(|rt| rt.core_config.save_ai_settings_payload(&payload))
    });
    into_jstring(&env, &out)
}

/// 仅供宿主原生网络代理层（`llmChatAsync` / `fetchLlmModelsAsync` / `SpeechEngine`）内部读取当前同源匹配的端点与密钥。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativeGetHostLlmCredentials(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jstring {
    let out = run_guarded_direct_json(|| {
        with_global_runtime(|rt| {
            let base = rt.core_config.base_url().to_string();
            let chat_ep = llm_endpoint(&base)?;
            let model_eps = models_endpoints(&base)?;
            let api_key = rt
                .core_config
                .effective_llm_api_key()
                .unwrap_or("")
                .to_string();
            let speech_key = rt
                .core_config
                .effective_speech_api_key()
                .unwrap_or("")
                .to_string();
            let public_cfg = rt.core_config.dump_public_json();
            Ok(json!({
                "ok": true,
                "baseUrl": base,
                "chatEndpoint": chat_ep,
                "modelsEndpoints": model_eps,
                "apiKey": api_key,
                "speechKey": speech_key,
                "config": public_cfg,
            }))
        })
    });
    into_jstring(&env, &out)
}

/// 读取持久化 KV 键值（对应 `CarOSNative.getKv(key, defVal)`，直接返回原始字符串）。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativeGetKv(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    key: JString<'_>,
    def_val: JString<'_>,
) -> jstring {
    let out = run_guarded_raw_string("", || {
        let k = read_jstring(&mut env, &key).unwrap_or_default();
        let d = read_jstring(&mut env, &def_val).unwrap_or_default();
        with_global_runtime(|rt| rt.kv_store.get_kv(&k, &d))
    });
    into_jstring(&env, &out)
}

/// 写入持久化 KV 键值（内存 `0ms` 即时更新，后台 `800ms` 防抖合并落盘，对应 `CarOSNative.setKv(key, value)`）。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativeSetKv(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    key: JString<'_>,
    value: JString<'_>,
) -> jstring {
    let out = run_guarded_direct_json(|| {
        let k = read_jstring(&mut env, &key)?;
        let v = read_jstring(&mut env, &value)?;
        with_global_runtime(|rt| {
            rt.kv_store.set_kv(&k, &v)?;
            Ok(json!({ "ok": true }))
        })
    });
    into_jstring(&env, &out)
}

/// 立即同步落盘所有待防抖写入的 KV 数据（供宿主 `MainActivity.onStop()` / `onDestroy()` 兜底调用）。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativeFlushStorage(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jstring {
    let out = run_guarded_direct_json(|| {
        with_global_runtime(|rt| {
            rt.kv_store.flush_now()?;
            Ok(json!({
                "ok": true,
                "flushCount": rt.kv_store.flush_count(),
            }))
        })
    });
    into_jstring(&env, &out)
}

/// 导出全量非密钥常规 KV 快照 JSON（仅供宿主受 `sys.control` + 一次性会话令牌保护的局域网备份服务调用）。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativeExportSafeKvJson(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jstring {
    let out = run_guarded_direct_json(|| {
        with_global_runtime(|rt| Ok(rt.kv_store.export_non_secret_json()))
    });
    into_jstring(&env, &out)
}

/// 批量导入恢复非密钥常规 KV 快照 JSON（自动过滤任何敏感密钥键并同步刷盘）。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativeImportSafeKvJson(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    kv_json: JString<'_>,
) -> jstring {
    let out = run_guarded_direct_json(|| {
        let raw = read_jstring(&mut env, &kv_json)?;
        let parsed: Value =
            serde_json::from_str(&raw).map_err(|e| DiCoreError::InvalidPayload {
                reason: format!("解析备份 KV JSON 失败: {e}"),
            })?;
        with_global_runtime(|rt| {
            let count = rt.kv_store.import_non_secret_json(&parsed)?;
            Ok(json!({
                "ok": true,
                "importedCount": count,
            }))
        })
    });
    into_jstring(&env, &out)
}

/// 导出 `Studio.model()` 标准脱敏模型配置 JSON。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativeStudioModel(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jstring {
    let out =
        run_guarded_direct_json(|| with_global_runtime(|rt| Ok(rt.studio_model.dump_model_json())));
    into_jstring(&env, &out)
}

/// 暂存 Studio 原生密钥弹窗录入的草稿密钥。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativeStudioStageKey(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    url: JString<'_>,
    key: JString<'_>,
) -> jstring {
    let out = run_guarded_direct_json(|| {
        let u = read_jstring(&mut env, &url)?;
        let k = read_jstring(&mut env, &key)?;
        with_global_runtime(|rt| {
            rt.studio_model.stage_key(&u, &k);
            Ok(json!({ "ok": true }))
        })
    });
    into_jstring(&env, &out)
}

/// 丢弃 Studio 未保存的草稿密钥（对应 `Studio.discardKey()`）。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativeStudioDiscardKey(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jstring {
    let out = run_guarded_direct_json(|| {
        with_global_runtime(|rt| {
            rt.studio_model.discard_key();
            Ok(json!({ "ok": true }))
        })
    });
    into_jstring(&env, &out)
}

/// 查询 Studio 密钥状态 JSON（对应 `Studio.keyState(url)`）。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativeStudioKeyState(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    url: JString<'_>,
) -> jstring {
    let out = run_guarded_direct_json(|| {
        let u = read_jstring(&mut env, &url)?;
        with_global_runtime(|rt| Ok(rt.studio_model.key_state_json(&u)))
    });
    into_jstring(&env, &out)
}

/// 校验并提交 Studio 模型配置（对应 `Studio.configure(url, model, privileged)`，成功返回 `""`）。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativeStudioConfigure(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    url: JString<'_>,
    model: JString<'_>,
    privileged: jboolean,
) -> jstring {
    let out = run_guarded_raw_string("配置保存异常", || {
        let Ok(u) = read_jstring(&mut env, &url) else {
            return "参数编码错误".to_string();
        };
        let Ok(m) = read_jstring(&mut env, &model) else {
            return "参数编码错误".to_string();
        };
        let priv_flag = privileged == JNI_TRUE;
        with_global_runtime(|rt| rt.studio_model.configure(&u, &m, priv_flag))
    });
    into_jstring(&env, &out)
}

/// 构造供宿主 `StudioWindow` 内部执行模型探测与 AI 任务读取的同源受控凭据 JSON。
pub fn build_studio_credentials_json(store: &StudioModelStore) -> Result<Value, DiCoreError> {
    let (url, model, key, privileged) = store.active_credentials();
    let (staged_url, staged_key) = store.staged_credentials();
    let chat_ep = llm_endpoint(url)?;
    Ok(json!({
        "ok": true,
        "url": url,
        "chatEndpoint": chat_ep,
        "model": model,
        "apiKey": key,
        "stagedUrl": staged_url.unwrap_or(""),
        "stagedKey": staged_key.unwrap_or(""),
        "privileged": privileged,
    }))
}

/// 仅供宿主 `StudioWindow` 内部执行模型探测与 AI 任务时读取已保存及同源暂存凭据。
#[no_mangle]
pub extern "system" fn Java_cc_dicore_caros_ffi_RustCoreBridge_nativeStudioCredentials(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jstring {
    let out = run_guarded_direct_json(|| {
        with_global_runtime(|rt| build_studio_credentials_json(&rt.studio_model))
    });
    into_jstring(&env, &out)
}
