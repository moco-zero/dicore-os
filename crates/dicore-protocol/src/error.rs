//! 统一跨语言错误模型与协议版本定义子模块。

use serde::{Deserialize, Serialize};
use thiserror::Error;

/// DiCore 微内核跨语言协议版本号（v2.0 原版前端 1:1 契约兼容版）。
pub const DICORE_PROTOCOL_VERSION: &str = "2.0.0";

/// DiCore 微内核统一错误枚举。
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Error)]
pub enum DiCoreError {
    /// 输入信号属于比亚迪总线无效哨兵脏值或超出物理合理区间。
    #[error("无效或被污染的总线信号({code}): {reason}")]
    DirtySignal {
        /// 错误分类代号。
        code: String,
        /// 详细中文原因描述。
        reason: String,
    },

    /// 触碰行车安全红线：禁止写入非白名单或底盘动力敏感特征。
    #[error("安全防火墙拦截特征写入(feature={feature_code:#010x}): {reason}")]
    UnsafeFeatureBlocked {
        /// 被拦截的特征编码。
        feature_code: u32,
        /// 拦截原因说明。
        reason: String,
    },

    /// 插件未获授所需能力域权限。
    #[error("插件权限拒绝(plugin={plugin_id}, domain={required_domain})")]
    PermissionDenied {
        /// 调用方插件标识。
        plugin_id: String,
        /// 缺失的能力域名称。
        required_domain: String,
    },

    /// 插件清单或跨语言 JSON 参数格式非法。
    #[error("协议或清单校验失败: {reason}")]
    InvalidPayload {
        /// 失败原因说明。
        reason: String,
    },

    /// 文件原子读写、快照轮转或本机套接字 I/O 失败。
    #[error("文件系统或本机通信异常: {reason}")]
    IoFailure {
        /// 失败原因说明。
        reason: String,
    },

    /// 乐观锁版本冲突或目标状态不满足前置约束。
    #[error("状态或并发冲突: {reason}")]
    Conflict {
        /// 冲突原因说明。
        reason: String,
    },

    /// FFI 边界捕获到未预期内部异常并已完成安全隔离。
    #[error("FFI 边界已隔离内部异常: {reason}")]
    FfiPanicIsolated {
        /// 捕获的异常摘要。
        reason: String,
    },
}

impl DiCoreError {
    /// 返回面向跨语言 JSON 响应的标准化错误码字符串。
    pub fn error_code(&self) -> &'static str {
        match self {
            Self::DirtySignal { .. } => "DIRTY_SIGNAL",
            Self::UnsafeFeatureBlocked { .. } => "UNSAFE_FEATURE_BLOCKED",
            Self::PermissionDenied { .. } => "PERMISSION_DENIED",
            Self::InvalidPayload { .. } => "INVALID_PAYLOAD",
            Self::IoFailure { .. } => "IO_FAILURE",
            Self::Conflict { .. } => "CONFLICT",
            Self::FfiPanicIsolated { .. } => "FFI_PANIC_ISOLATED",
        }
    }
}

#[cfg(test)]
#[path = "error_tests.rs"]
mod tests;
