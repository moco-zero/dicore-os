//! FFI 跨语言边界 `std::panic::catch_unwind` 异常隔离防火墙与统一 JSON 信封封装。

use std::any::Any;
use std::panic::{catch_unwind, AssertUnwindSafe};

use dicore_protocol::DiCoreError;
use jni::objects::JString;
use jni::sys::jstring;
use jni::JNIEnv;
use serde::{Deserialize, Serialize};

/// 跨 JNI 统一返回给 Android JVM 宿主的 JSON 响应信封。
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct FfiEnvelope<T> {
    /// 调用是否成功执行。
    pub ok: bool,
    /// 成功时的业务负载。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub data: Option<T>,
    /// 失败时的标准化错误码（如 `"PERMISSION_DENIED"`、`"FFI_PANIC_ISOLATED"`）。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error_code: Option<String>,
    /// 失败时的可读中文诊断消息。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub message: Option<String>,
}

impl<T: Serialize> FfiEnvelope<T> {
    /// 构造成功响应信封。
    pub fn success(data: T) -> Self {
        Self {
            ok: true,
            data: Some(data),
            error_code: None,
            message: None,
        }
    }

    /// 构造来自 [`DiCoreError`] 的结构化错误信封。
    pub fn from_error(err: &DiCoreError) -> FfiEnvelope<()> {
        FfiEnvelope {
            ok: false,
            data: None,
            error_code: Some(err.error_code().to_string()),
            message: Some(err.to_string()),
        }
    }
}

/// 在 `catch_unwind` 异常防火墙保护下执行业务闭包，并序列化为安全 JSON 字符串。
///
/// 即使内部发生未预期的 `panic!`，也会被 100% 捕获并转换为 `FFI_PANIC_ISOLATED` JSON 返回，
/// 彻底杜绝跨 FFI 栈展开引发 Android 进程 `SIGABRT` 黑屏闪退。
pub fn run_guarded_json<T, F>(operation: F) -> String
where
    T: Serialize,
    F: FnOnce() -> Result<T, DiCoreError>,
{
    let caught = catch_unwind(AssertUnwindSafe(operation));
    match caught {
        Ok(Ok(payload)) => serialize_or_fallback(&FfiEnvelope::success(payload)),
        Ok(Err(domain_err)) => serialize_or_fallback(&FfiEnvelope::<()>::from_error(&domain_err)),
        Err(panic_payload) => {
            let detail = extract_panic_message(panic_payload.as_ref());
            let err = DiCoreError::FfiPanicIsolated { reason: detail };
            serialize_or_fallback(&FfiEnvelope::<()>::from_error(&err))
        }
    }
}

/// 在 `catch_unwind` 异常防火墙保护下执行直接返回前端标准 JSON 值（或原始字符串）的闭包。
///
/// 专用于 `CarOSNative` / `Studio` 同名桥接接口：成功时直接输出契约要求的 JSON 文本，
/// 发生错误或未预期 Panic 时 100% 捕获并返回 `{"ok":false,"error":"..."}` 安全降级 JSON。
pub fn run_guarded_direct_json<F>(operation: F) -> String
where
    F: FnOnce() -> Result<serde_json::Value, DiCoreError>,
{
    let caught = catch_unwind(AssertUnwindSafe(operation));
    match caught {
        Ok(Ok(val)) => serde_json::to_string(&val)
            .unwrap_or_else(|_| "{\"ok\":false,\"error\":\"序列化失败\"}".to_string()),
        Ok(Err(err)) => serde_json::json!({
            "ok": false,
            "error_code": err.error_code(),
            "error": err.to_string(),
        })
        .to_string(),
        Err(panic_payload) => {
            let detail = extract_panic_message(panic_payload.as_ref());
            serde_json::json!({
                "ok": false,
                "error_code": "FFI_PANIC_ISOLATED",
                "error": format!("FFI 异常防火墙已安全拦截内部 Panic: {detail}"),
            })
            .to_string()
        }
    }
}

/// 在 `catch_unwind` 异常防火墙保护下执行直接返回原始文本（如 `getKv`、`pluginRead`）的闭包。
pub fn run_guarded_raw_string<F>(fallback: &str, operation: F) -> String
where
    F: FnOnce() -> String,
{
    match catch_unwind(AssertUnwindSafe(operation)) {
        Ok(text) => text,
        Err(_) => fallback.to_string(),
    }
}

/// 安全读取 JVM 传入的 `JString`（指针为空或编码异常时返回结构化错误，零崩溃）。
pub fn read_jstring(env: &mut JNIEnv<'_>, input: &JString<'_>) -> Result<String, DiCoreError> {
    if input.is_null() {
        return Ok(String::new());
    }
    env.get_string(input)
        .map(Into::into)
        .map_err(|e| DiCoreError::InvalidPayload {
            reason: format!("JNI 字符串解码失败: {e}"),
        })
}

/// 将 Rust UTF-8 字符串安全包装为 JVM `jstring` 返回（失败时返回空指针保护，不引发 SIGABRT）。
pub fn into_jstring(env: &JNIEnv<'_>, text: &str) -> jstring {
    match env.new_string(text) {
        Ok(s) => s.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

/// L2 测试专用受控 Panic 探针接口：当 `should_panic` 为 `true` 时故意触发 `panic!("test_panic")`，
/// 用于自动化验证 FFI 防火墙能 100% 捕获异常且绝不穿透崩溃。
#[allow(clippy::panic)]
pub fn trigger_controlled_panic_json(should_panic: bool) -> String {
    run_guarded_json(|| {
        if should_panic {
            panic!("test_panic: FFI 跨语言防火墙异常隔离自检探针");
        }
        Ok("healthy")
    })
}

fn extract_panic_message(payload: &(dyn Any + Send)) -> String {
    if let Some(s) = payload.downcast_ref::<&'static str>() {
        (*s).to_string()
    } else if let Some(s) = payload.downcast_ref::<String>() {
        s.clone()
    } else {
        "未知类型的内部 Panic 负载".to_string()
    }
}

fn serialize_or_fallback<T: Serialize>(envelope: &FfiEnvelope<T>) -> String {
    serde_json::to_string(envelope).unwrap_or_else(|_| {
        "{\"ok\":false,\"error_code\":\"SERIALIZE_FAILURE\",\"message\":\"FFI 响应序列化失败\"}"
            .to_string()
    })
}

#[cfg(test)]
#[path = "ffi_tests.rs"]
mod tests;
