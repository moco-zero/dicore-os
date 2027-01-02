//! 真车模式（`bydSdk == true`）已观测传感器字段掩码与前端零假数据序列化器。
//!
//! 设计目标：
//! 1. 模拟态（`byd_sdk == false`）下保持 50+ 项全量默认仿真字段 100% 原样输出；
//! 2. 真车态（`byd_sdk == true`）下严禁将未从 `auto` 服务真实采集到的 `SimCar` 默认假值（如 `66729.0 km`、`78%`、`5265 km` 保养）
//!    暴露给前端或 `SessionTripMeter`，仅输出宿主元字段、占位胎压（`"--"` 或真实值）与已在 `real_observed_fields` 登记的真实字段。

use serde_json::Value;

use crate::error::DiCoreError;
use crate::telemetry::TelemetrySnapshot;

/// 真车模式下无论传感器是否完成首拍采样均固定保留输出的宿主元字段与占位胎压字段。
pub const ALWAYS_EMITTED_REAL_CAR_FIELDS: &[&str] = &[
    "bydSdk",
    "controlChannel",
    "controlRestricted",
    "controlAccess",
    "featureCount",
    "ts",
    "tripId",
    "tripSeconds",
    "tripSource",
    "wifiSsid",
    "brightnessPct",
    "memUsedPct",
    "altitudeM",
    "headingDeg",
    "channelStatus",
    "screenOn",
    "tyreFL",
    "tyreFR",
    "tyreRL",
    "tyreRR",
];

/// 判断指定驼峰 JSON 键名是否属于真车模式常驻输出的宿主元字段或胎压字段。
#[inline]
pub fn is_always_emitted_real_car_field(field_name: &str) -> bool {
    ALWAYS_EMITTED_REAL_CAR_FIELDS.contains(&field_name)
}

impl TelemetrySnapshot {
    /// 记录真车模式下某个标准驼峰遥测字段已被真实采样或由真实源派生。
    pub fn mark_real_field_observed(&mut self, key: &str) {
        let trimmed = key.trim();
        if trimmed.is_empty()
            || is_always_emitted_real_car_field(trimmed) && !trimmed.starts_with("tyre")
        {
            return;
        }
        self.real_observed_fields.insert(trimmed.to_string());
        if matches!(trimmed, "doorFL" | "doorFR" | "doorRL" | "doorRR") {
            self.real_observed_fields.insert("doorOpen".to_string());
        }
    }

    /// 判断真车模式下指定传感器字段是否已被真实采样观测到。
    #[inline]
    pub fn is_real_field_observed(&self, key: &str) -> bool {
        self.real_observed_fields.contains(key)
    }

    /// 序列化为面向前端 WebView / JS 插件消费的遥测 JSON 对象：
    /// - 模拟态（`!byd_sdk`）：全量字段输出；
    /// - 真车态（`byd_sdk`）：剔除一切尚未真实观测到的传感器/行程字段，彻底杜绝 `SimCar` 假数据污染。
    pub fn to_frontend_value(&self) -> Result<Value, DiCoreError> {
        let mut val = serde_json::to_value(self).map_err(|e| DiCoreError::InvalidPayload {
            reason: format!("遥测快照序列化失败: {e}"),
        })?;
        if self.byd_sdk {
            if let Some(obj) = val.as_object_mut() {
                obj.retain(|k, _| {
                    is_always_emitted_real_car_field(k.as_str())
                        || self.real_observed_fields.contains(k)
                });
            }
        }
        Ok(val)
    }

    /// 序列化为面向前端消费的紧凑 JSON 字符串。
    pub fn to_frontend_json_string(&self) -> Result<String, DiCoreError> {
        let val = self.to_frontend_value()?;
        serde_json::to_string(&val).map_err(|e| DiCoreError::InvalidPayload {
            reason: format!("遥测快照 JSON 字符串编码失败: {e}"),
        })
    }
}
