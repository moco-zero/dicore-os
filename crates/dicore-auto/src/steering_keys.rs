//! 对齐原版 `CarAccessibilityService` 的比亚迪方向盘实体按键（`0x130`/`0x125` 等）槽位识别与重映射引擎。

use serde::{Deserialize, Serialize};
use serde_json::Value;

/// 默认方向盘语音键扫描码（`304` = `0x130`）。
pub const DEFAULT_BYD_VOICE_KEYCODE: i32 = 304;
/// 方向盘音量滚轮按压键扫描码（`293` = `0x125`）。
pub const BYD_VOLUME_ROLLER_PRESS_KEYCODE: i32 = 293;
/// 方控长按判定时间阈值（ms）。
pub const STEERING_LONG_PRESS_MS: u64 = 550;
/// 方控双击判定时间窗（ms）。
pub const STEERING_DOUBLE_CLICK_MS: u64 = 360;

/// 比亚迪方向盘 9 大标准功能键槽位枚举（与 `core-steering-keys` / `core-settings-studio` 完全一致）。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
pub enum SteeringKeySlot {
    /// 屏幕旋转键（`305` / 长按专码 `306`）。
    Rotate,
    /// MODE 模式切换键（`289`）。
    Mode,
    /// 上一曲拨杆（`88` / 长按专码 `303`）。
    Pre,
    /// 下一曲拨杆（`87` / 长按专码 `302`）。
    Next,
    /// 语音唤醒键（`304`=`0x130`、`231`、`290` / 长按专码 `312`）。
    Voice,
    /// 蓝牙/车载电话键（`311`、`313`、`5`）。
    Phone,
    /// 自定义空白键（`294`=`0x126`、`300` / 长按专码 `301`）。
    Blank,
    /// 右侧音量滚轮中键按压（`293`=`0x125`、`317`、`164`、`85`）。
    Center,
    /// 右侧星号 `*` 自定义键（`351`、`502` / 长按专码 `503`）。
    Rm,
}

impl SteeringKeySlot {
    /// 返回与前端 `hardware.key_raw` 及 `keys.bindings` 对齐的槽位字符串名称。
    pub fn as_str(self) -> &'static str {
        match self {
            Self::Rotate => "Rotate",
            Self::Mode => "Mode",
            Self::Pre => "Pre",
            Self::Next => "Next",
            Self::Voice => "Voice",
            Self::Phone => "Phone",
            Self::Blank => "Blank",
            Self::Center => "Center",
            Self::Rm => "Rm",
        }
    }
}

/// 方向盘硬件按键扫描码匹配结果。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SteeringKeyMatch {
    /// 命中的逻辑槽位。
    pub slot: SteeringKeySlot,
    /// 是否属于车机 MCU 独立上报的专用长按扫描码（按下瞬间即触发长按动作）。
    pub dedicated_long_press: bool,
}

/// 将 Android/DiLink 硬件 `keyCode` 解析为方向盘槽位（自动排除音量上下滚轮 `291/292`、360 全景键 `288` 与电源/返回键）。
pub fn resolve_byd_steering_key(
    key_code: i32,
    custom_voice_code: i32,
    custom_phone_code: i32,
    custom_rotate_code: i32,
) -> Option<SteeringKeyMatch> {
    // 严格放行系统底层音量增减、原车 360 物理键、电源键与系统导航键，绝不劫持误伤
    if matches!(key_code, 291 | 292 | 288 | 26 | 24 | 25 | 4 | 3) {
        return None;
    }

    // 优先匹配用户通过学习录制的自定义键码
    if custom_rotate_code > 0 && key_code == custom_rotate_code {
        return Some(SteeringKeyMatch {
            slot: SteeringKeySlot::Rotate,
            dedicated_long_press: false,
        });
    }
    if custom_voice_code > 0 && key_code == custom_voice_code {
        return Some(SteeringKeyMatch {
            slot: SteeringKeySlot::Voice,
            dedicated_long_press: false,
        });
    }
    if custom_phone_code > 0 && key_code == custom_phone_code {
        return Some(SteeringKeyMatch {
            slot: SteeringKeySlot::Phone,
            dedicated_long_press: false,
        });
    }

    match key_code {
        // MCU 专用长按扫描码
        306 => Some(SteeringKeyMatch {
            slot: SteeringKeySlot::Rotate,
            dedicated_long_press: true,
        }),
        303 => Some(SteeringKeyMatch {
            slot: SteeringKeySlot::Pre,
            dedicated_long_press: true,
        }),
        302 => Some(SteeringKeyMatch {
            slot: SteeringKeySlot::Next,
            dedicated_long_press: true,
        }),
        312 => Some(SteeringKeyMatch {
            slot: SteeringKeySlot::Voice,
            dedicated_long_press: true,
        }),
        301 => Some(SteeringKeyMatch {
            slot: SteeringKeySlot::Blank,
            dedicated_long_press: true,
        }),
        503 => Some(SteeringKeyMatch {
            slot: SteeringKeySlot::Rm,
            dedicated_long_press: true,
        }),
        // 常规短按扫描码
        305 => Some(SteeringKeyMatch {
            slot: SteeringKeySlot::Rotate,
            dedicated_long_press: false,
        }),
        289 => Some(SteeringKeyMatch {
            slot: SteeringKeySlot::Mode,
            dedicated_long_press: false,
        }),
        88 => Some(SteeringKeyMatch {
            slot: SteeringKeySlot::Pre,
            dedicated_long_press: false,
        }),
        87 => Some(SteeringKeyMatch {
            slot: SteeringKeySlot::Next,
            dedicated_long_press: false,
        }),
        304 | 231 | 290 => Some(SteeringKeyMatch {
            slot: SteeringKeySlot::Voice,
            dedicated_long_press: false,
        }),
        311 | 313 | 5 => Some(SteeringKeyMatch {
            slot: SteeringKeySlot::Phone,
            dedicated_long_press: false,
        }),
        294 | 300 => Some(SteeringKeyMatch {
            slot: SteeringKeySlot::Blank,
            dedicated_long_press: false,
        }),
        317 | 293 | 164 | 85 => Some(SteeringKeyMatch {
            slot: SteeringKeySlot::Center,
            dedicated_long_press: false,
        }),
        351 | 502 => Some(SteeringKeyMatch {
            slot: SteeringKeySlot::Rm,
            dedicated_long_press: false,
        }),
        _ => None,
    }
}

/// 从 `keys.bindings` JSON 配置中查询指定槽位与手势（`"single"` | `"double"` | `"long"`）绑定的目标动作标识。
pub fn resolve_bound_action(
    bindings_json: &str,
    slot: SteeringKeySlot,
    gesture: &str,
) -> Option<String> {
    let g = match gesture.trim() {
        "single" | "double" | "long" => gesture.trim(),
        _ => return None,
    };
    let parsed: Value = serde_json::from_str(bindings_json).ok()?;
    let lookup_key = format!("{g}{}", slot.as_str());
    parsed
        .get(&lookup_key)
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty() && *s != "none")
        .map(ToString::to_string)
}

#[cfg(test)]
#[path = "lrc_key_tests.rs"]
mod lrc_key_tests;
