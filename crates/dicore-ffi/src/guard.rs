//! FFI 跨语言边界 `std::panic::catch_unwind` 异常隔离防火墙与统一 JSON 信封封装。

use std::any::Any;
use std::panic::{catch_unwind, AssertUnwindSafe};

use dicore_protocol::DiCoreError;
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
