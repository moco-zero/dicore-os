//! 对齐原版 `VehicleSignals.java` 的真车批量信号清洗解码、里程单位自适应与胎压/空调编码器。

use serde_json::{json, Value};

/// 比亚迪空调吹风模式枚举索引表（`1..=7` 对应原版前端 7 种风向状态）。
pub const AC_WIND_MODES: [&str; 8] = [
    "",
    "face",
    "face_feet",
    "feet",
    "feet_glass",
    "glass",
    "all",
    "face_glass",
];

/// 判断方向盘转角原始浮点值是否处于有效物理范围（`-1080.0..=1080.0`，自动过滤 `-10011/-10013/2047/65535`）。
pub fn is_valid_steering_angle(v: f64) -> bool {
    v.is_finite() && v.abs() <= 1080.0
}

/// 清洗方向盘转角并按 `0.1` 度步进做四舍五入（对齐 `Math.rint(v * 10) / 10`）。
pub fn sanitize_steering_angle(v: f64) -> Option<f64> {
    if !is_valid_steering_angle(v) {
        return None;
    }
    Some((v * 10.0).round() / 10.0)
}

/// 自适应解码总里程（兼容部分 DiLink 固件以 `0.1km` 为单位、部分固件以 `1km` 为单位的差异）。
pub fn adapt_odometer(raw: i32, ev_km: Option<i32>, hev_km: Option<i32>) -> f64 {
    let raw_f = f64::from(raw);
    if let (Some(ev), Some(hev)) = (ev_km, hev_km) {
        let combined = i64::from(ev) + i64::from(hev);
        if (i64::from(raw) - combined).abs() <= 2 {
            return raw_f;
        }
        if ((raw_f / 10.0) - (combined as f64)).abs() <= 2.0 {
            return (raw_f / 10.0 * 10.0).round() / 10.0;
        }
    }
    if let Some(hev) = hev_km {
        if raw_f / 10.0 < f64::from(hev) {
            return raw_f;
        }
    }
    (raw_f / 10.0 * 10.0).round() / 10.0
}

/// 将真车胎压 kPa 整型值（`1..=600`，过滤 `0` 与 `65535`）格式化为原版前端 `"2.15bar"` 字符串。
pub fn format_tyre_bar(kpa: i32) -> Option<String> {
    if !(1..=600).contains(&kpa) {
        return None;
    }
    Some(format!("{:.2}bar", f64::from(kpa) / 100.0))
}

/// 校验指定遥测字段原始数值是否在合法物理区间（100% 对齐 `VehicleSignals.valid`）。
pub fn is_signal_valid(key: &str, v: f64) -> bool {
    if !v.is_finite() {
        return false;
    }
    if key == "slope" {
        return (-60.0..=60.0).contains(&v);
    }
    if key == "innerTemp" || key == "outerTemp" {
        return (-45.0..=90.0).contains(&v) && (v - v.round()).abs() < 1e-6;
    }
    if v < 0.0
        || (v - 65535.0).abs() < 1e-3
        || (v + 10011.0).abs() < 1e-3
        || (v + 10013.0).abs() < 1e-3
    {
        return false;
    }

    let is_int = (v - v.round()).abs() < 1e-6;
    match key {
        "drlOn" => is_int && (v == 1.0 || v == 2.0),
        "headlightLevel" | "headlightLeft" | "headlightRight" => {
            is_int && (1.0..=11.0).contains(&v)
        }
        "maintRemainKm" | "maintRemainHevKm" => is_int && v <= 20_000.0,
        "maintRemainDays" => is_int && v <= 990.0,
        "totalElecKwh" | "totalFuelL" => v <= 500_000.0,
        "totalElecPhm" | "totalFuelPhm" | "last50ElecPhm" | "last50FuelPhm" => v <= 99.9,
        k if k.starts_with("window") => is_int && v <= 100.0,
        "gear" => is_int && (1.0..=4.0).contains(&v),
        "wiperLevel" => is_int && v <= 11.0,
        "wiperState" => is_int && v <= 2.0,
        "speed" => v <= 300.0,
        "soc" => v <= 100.0,
        "evRange" => is_int && v <= 999.0,
        "fuelRange" => is_int && v <= 1_500.0,
        "fuelPercent" => is_int && v <= 100.0,
        "journeyKm" => v < 8_000.0 && (v - 2047.0).abs() > 1e-3 && (v - 4095.0).abs() > 1e-3,
        "engineRpm" | "backupRpm" => is_int && v < 8_191.0,
        "motorRpm" | "rearRpm" => is_int && v < 20_000.0 && (v - 15_000.0).abs() > 1e-3,
        "soh" => is_int && v > 0.0 && v <= 100.0,
        k if k.starts_with("tyre") => is_int && v > 0.0 && v <= 600.0,
        "acTemp" | "acPassTemp" => is_int && (17.0..=33.0).contains(&v),
        "acWind" => is_int && v <= 7.0,
        "acWindMode" => is_int && (1.0..=7.0).contains(&v),
        k if k.contains("Seat") => is_int && (1.0..=4.0).contains(&v),
        "socTarget" => is_int && (15.0..=70.0).contains(&v),
        "socMode" | "regenMode" => is_int && (v == 1.0 || v == 2.0),
        k if k.ends_with("Km") => is_int && v <= 2_000_000.0,
        _ => is_int && (v == 0.0 || v == 1.0),
    }
}

/// 解码比亚迪整型总线特征值为前端标准 JSON 值（对齐 `VehicleSignals.decode`）。
pub fn decode_int_signal(key: &str, raw_val: i32) -> Option<Value> {
    if key == "drlOn" {
        return match raw_val {
            1 => Some(Value::Bool(true)),
            2 => Some(Value::Bool(false)),
            _ => None,
        };
    }
    if matches!(key, "headlightLevel" | "headlightLeft" | "headlightRight") {
        return if (1..=11).contains(&raw_val) {
            Some(json!(f64::from(raw_val - 1) / 2.0))
        } else {
            None
        };
    }
    let mut v = raw_val;
    if key == "motorRpm" || key == "rearRpm" {
        if v <= -20_000 || v == -10011 || v == -10013 || v == -15_000 {
            return None;
        }
        v = v.abs();
    }
    if !is_signal_valid(key, f64::from(v)) {
        return None;
    }

    match key {
        "gear" => match v {
            1 => Some(json!("P")),
            2 => Some(json!("R")),
            3 => Some(json!("N")),
            4 => Some(json!("D")),
            _ => None,
        },
        "lowBeam" | "belt" | "acOn" | "acCool" | "acCycleInner" | "frontDefrost" | "mirrorHeat" => {
            Some(Value::Bool(v == 1))
        }
        k if k.starts_with("door") => Some(Value::Bool(v == 1)),
        k if k.starts_with("tyre") => format_tyre_bar(v).map(Value::String),
        k if k.contains("Seat") => Some(json!(v - 1)),
        "acWindMode" => usize::try_from(v)
            .ok()
            .and_then(|idx| AC_WIND_MODES.get(idx).copied())
            .filter(|s| !s.is_empty())
            .map(|s| Value::String(s.to_string())),
        "socMode" => Some(json!(if v == 2 { "force" } else { "smart" })),
        "regenMode" => Some(json!(if v == 2 { "high" } else { "standard" })),
        _ => Some(json!(v)),
    }
}

/// 解码比亚迪浮点型总线特征值为前端标准 JSON 数值（对齐 `VehicleSignals.floating`）。
pub fn decode_float_signal(key: &str, raw_val: f64) -> Option<Value> {
    if !is_signal_valid(key, raw_val) {
        return None;
    }
    match key {
        "journeyKm" | "totalElecPhm" | "totalFuelPhm" | "last50ElecPhm" | "last50FuelPhm" => {
            Some(json!((raw_val * 10.0).round() / 10.0))
        }
        "totalElecKwh" | "totalFuelL" => Some(json!((raw_val * 100.0).round() / 100.0)),
        _ => {
            #[allow(clippy::cast_possible_truncation)]
            let rounded = raw_val.round() as i32;
            Some(json!(rounded))
        }
    }
}

/// 根据前雨刮挡位与工作状态解码 `wiperOn` 布尔值。
pub fn decode_wiper_state(level: i32, state: i32) -> Option<bool> {
    if !(0..=11).contains(&level) || !(0..=2).contains(&state) {
        return None;
    }
    Some((level > 1 && level < 10) || (level >= 10 && state == 1) || state > 0)
}

/// 将风向字符串或循环切换请求编码为比亚迪空调 `AC_WIND_MODE_SET` 整型指令值（`1..=7`）。
pub fn encode_wind_mode(requested: Option<&str>, current: &str) -> Option<(i32, &'static str)> {
    if let Some(req) = requested {
        let trimmed = req.trim();
        for (idx, mode) in AC_WIND_MODES.iter().enumerate().skip(1) {
            if *mode == trimmed {
                #[allow(clippy::cast_possible_truncation, clippy::cast_possible_wrap)]
                return Some((idx as i32, *mode));
            }
        }
    }
    match current {
        "face" => Some((3, "feet")),
        "feet" => Some((2, "face_feet")),
        "face_feet" => Some((1, "face")),
        _ => Some((1, "face")),
    }
}
