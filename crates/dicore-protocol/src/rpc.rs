//! 面向 `CarOSNative` 的 BYD 特征检索、快捷控车响应与异步 `rpc.result` 信封模型。

use serde::{Deserialize, Serialize};

use crate::telemetry::TelemetrySnapshot;

/// `bydSearchFids(keyword, limit)` 返回的单条 `BYDAutoFeatureIds` 特征条目。
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct FeatureEntry {
    /// 特征字段常量名（如 `"AC_TEMP_MAIN_SET"`）。
    pub key: String,
    /// 十六进制编码表示（如 `"0x1de00003"`）。
    pub hex: String,
    /// 有符号 32 位整型特征值。
    pub id: i32,
}

/// 快捷控车动作编排产出的底层硬件写操作描述符（真车模式下由宿主反射/Shizuku 执行）。
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct HardwareWriteOp {
    /// 比亚迪设备组整型编号（如 `1000` 空调、`1023` 设置、`1009` 充电）。
    pub device_type: i32,
    /// 优先匹配的 `BYDAutoFeatureIds` 常量名。
    pub feature_name: String,
    /// 常量未命中时的备用十六进制特征码。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub fallback_hex: Option<String>,
    /// 编码后的目标写入整型值。
    pub value: i32,
}

/// `bydAction` / `bydActionFor` 统一返回的快捷控车结果对象。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct BydActionResult {
    /// 动作是否被接受并执行。
    pub ok: bool,
    /// 请求执行的动作标识（如 `"ac_temp"`）。
    pub action: String,
    /// 是否已收到真车总线状态回执确认。
    pub acknowledged: bool,
    /// 是否运行于离线模拟车机模式。
    pub simulated: bool,
    /// 人类可读执行说明。
    pub message: String,
    /// 失败时的错误原因（成功时省略）。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
    /// 需要 Android 宿主同步执行的系统级副作用标识（如 `"wifi:true"`, `"bluetooth:false"`, `"screen:false"`）。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub host_effect: Option<String>,
    /// 真车模式下需下发的底层特征写入序列（模拟模式下为空或仅作审计参考）。
    #[serde(skip_serializing_if = "Vec::is_empty", default)]
    pub hardware_ops: Vec<HardwareWriteOp>,
    /// 执行后的最新完整车况快照。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub telemetry: Option<TelemetrySnapshot>,
}

/// `window.__carosEvent("rpc.result", payload)` 标准异步 RPC 回调信封。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RpcResultPayload {
    /// 前端 `makeRpc` 分配的请求唯一标识（如 `"rpc_1"`）。
    pub req_id: String,
    /// 异步调用是否成功。
    pub ok: bool,
    /// 成功时的业务返回数据。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub data: Option<serde_json::Value>,
    /// 失败时的错误消息文本。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
}

impl RpcResultPayload {
    /// 构造异步 RPC 成功响应。
    pub fn ok(req_id: impl Into<String>, data: serde_json::Value) -> Self {
        Self {
            req_id: req_id.into(),
            ok: true,
            data: Some(data),
            error: None,
        }
    }

    /// 构造异步 RPC 失败响应。
    pub fn err(req_id: impl Into<String>, error: impl Into<String>) -> Self {
        Self {
            req_id: req_id.into(),
            ok: false,
            data: None,
            error: Some(error.into()),
        }
    }
}
