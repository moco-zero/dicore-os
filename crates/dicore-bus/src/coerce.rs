//! 对齐原版 `SimCar.coerce` 的 50+ 项车况遥测字段类型强转换、物理区间校验与精度量化规则。

use dicore_protocol::TelemetrySnapshot;
use serde_json::Value;

use crate::signals::AC_WIND_MODES;

/// 对单个字段执行与原版 `SimCar.coerce` 100% 一致的类型转换、物理边界检查与精度量化。
pub fn coerce_and_apply(snap: &mut TelemetrySnapshot, key: &str, raw: &Value) -> bool {
    match key {
        "speed" => parse_int_in(raw, 0, 300).map(|v| snap.speed = v).is_some(),
        "soc" => parse_int_in(raw, 0, 100).map(|v| snap.soc = v).is_some(),
        "socTarget" => parse_int_in(raw, 15, 70)
            .map(|v| snap.soc_target = v)
            .is_some(),
        "socMode" => parse_enum_str(raw, &["smart", "force"])
            .map(|s| snap.soc_mode = s)
            .is_some(),
        "regenMode" => parse_enum_str(raw, &["standard", "high"])
            .map(|s| snap.regen_mode = s)
            .is_some(),
        "tyreFL" => parse_tyre_bar(raw).map(|s| snap.tyre_fl = s).is_some(),
        "tyreFR" => parse_tyre_bar(raw).map(|s| snap.tyre_fr = s).is_some(),
        "tyreRL" => parse_tyre_bar(raw).map(|s| snap.tyre_rl = s).is_some(),
        "tyreRR" => parse_tyre_bar(raw).map(|s| snap.tyre_rr = s).is_some(),
        "driverSeatHeat" => parse_int_in(raw, 0, 3)
            .map(|v| snap.driver_seat_heat = v)
            .is_some(),
        "driverSeatVent" => parse_int_in(raw, 0, 3)
            .map(|v| snap.driver_seat_vent = v)
            .is_some(),
        "passengerSeatHeat" => parse_int_in(raw, 0, 3)
            .map(|v| snap.passenger_seat_heat = v)
            .is_some(),
        "passengerSeatVent" => parse_int_in(raw, 0, 3)
            .map(|v| snap.passenger_seat_vent = v)
            .is_some(),
        "acOn" => parse_bool(raw).map(|v| snap.ac_on = v).is_some(),
        "acCool" => parse_bool(raw).map(|v| snap.ac_cool = v).is_some(),
        "acCycleInner" => parse_bool(raw).map(|v| snap.ac_cycle_inner = v).is_some(),
        "acWind" => parse_int_in(raw, 1, 7).map(|v| snap.ac_wind = v).is_some(),
        "acWindMode" => parse_enum_str(raw, &AC_WIND_MODES[1..])
            .map(|s| snap.ac_wind_mode = s)
            .is_some(),
        "acTemp" => parse_int_in(raw, 17, 33)
            .map(|v| snap.ac_temp = v)
            .is_some(),
        "acPassTemp" => parse_int_in(raw, 17, 33)
            .map(|v| snap.ac_pass_temp = v)
            .is_some(),
        "innerTemp" => parse_int_in(raw, -45, 90)
            .map(|v| snap.inner_temp = v)
            .is_some(),
        "outerTemp" => parse_int_in(raw, -45, 90)
            .map(|v| snap.outer_temp = v)
            .is_some(),
        "frontDefrost" => parse_bool(raw).map(|v| snap.front_defrost = v).is_some(),
        "mirrorHeat" => parse_bool(raw).map(|v| snap.mirror_heat = v).is_some(),
        "wiperOn" => parse_bool(raw).map(|v| snap.wiper_on = v).is_some(),
        "vtolOn" => parse_bool(raw).map(|v| snap.vtol_on = v).is_some(),
        "hmaOn" => parse_bool(raw).map(|v| snap.hma_on = v).is_some(),
        "headlightLevel" => parse_float_in(raw, 0.0, 5.0)
            .map(|x| {
                #[allow(clippy::cast_possible_truncation)]
                let step = ((x * 2.0).round() as i32 + 1).clamp(1, 11);
                snap.headlight_level = f64::from(step - 1) / 2.0;
            })
            .is_some(),
        "drlOn" => parse_bool(raw).map(|v| snap.drl_on = v).is_some(),
        "maintRemainKm" => parse_int_in(raw, 0, 20_000)
            .map(|v| snap.maint_remain_km = v)
            .is_some(),
        "maintRemainHevKm" => parse_int_in(raw, 0, 20_000)
            .map(|v| snap.maint_remain_hev_km = v)
            .is_some(),
        "maintRemainDays" => parse_int_in(raw, 0, 990)
            .map(|v| snap.maint_remain_days = v)
            .is_some(),
        "totalKm" => parse_float_in(raw, 0.0, 2_000_000.0)
            .map(|v| snap.total_km = v)
            .is_some(),
        "hevKm" => parse_int_in(raw, 0, 2_000_000)
            .map(|v| snap.hev_km = v)
            .is_some(),
        "evKm" => parse_int_in(raw, 0, 2_000_000)
            .map(|v| snap.ev_km = v)
            .is_some(),
        "totalElecKwh" => parse_float_in(raw, 0.0, 500_000.0)
            .map(|v| snap.total_elec_kwh = round_n(v, 100.0))
            .is_some(),
        "totalFuelL" => parse_float_in(raw, 0.0, 500_000.0)
            .map(|v| snap.total_fuel_l = round_n(v, 100.0))
            .is_some(),
        "totalElecPhm" => parse_float_in(raw, 0.0, 99.9)
            .map(|v| snap.total_elec_phm = round_n(v, 10.0))
            .is_some(),
        "totalFuelPhm" => parse_float_in(raw, 0.0, 99.9)
            .map(|v| snap.total_fuel_phm = round_n(v, 10.0))
            .is_some(),
        "last50ElecPhm" => parse_float_in(raw, 0.0, 99.9)
            .map(|v| snap.last50_elec_phm = round_n(v, 10.0))
            .is_some(),
        "last50FuelPhm" => parse_float_in(raw, 0.0, 99.9)
            .map(|v| snap.last50_fuel_phm = round_n(v, 10.0))
            .is_some(),
        "evRange" => parse_int_in(raw, 0, 999)
            .map(|v| snap.ev_range = v)
            .is_some(),
        "fuelRange" => parse_int_in(raw, 0, 1_500)
            .map(|v| snap.fuel_range = v)
            .is_some(),
        "fuelPercent" => parse_int_in(raw, 0, 100)
            .map(|v| snap.fuel_percent = v)
            .is_some(),
        "engineRpm" => parse_int_in(raw, 0, 12_000)
            .map(|v| snap.engine_rpm = v)
            .is_some(),
        "motorRpm" => parse_int_in(raw, 0, 20_000)
            .map(|v| snap.motor_rpm = v)
            .is_some(),
        "journeyKm" => parse_float_in(raw, 0.0, 8_000.0)
            .map(|v| snap.journey_km = v)
            .is_some(),
        "tripKm" => parse_float_in(raw, 0.0, 2_000_000.0)
            .map(|v| snap.trip_km = v)
            .is_some(),
        "tripHevKm" => parse_float_in(raw, 0.0, 2_000_000.0)
            .map(|v| snap.trip_hev_km = v)
            .is_some(),
        "tripElecKwh" => parse_float_in(raw, 0.0, 500.0)
            .map(|v| snap.trip_elec_kwh = v)
            .is_some(),
        "tripFuelL" => parse_float_in(raw, 0.0, 400.0)
            .map(|v| snap.trip_fuel_l = v)
            .is_some(),
        "steeringAngleDeg" => parse_float_in(raw, -1080.0, 1080.0)
            .map(|v| snap.steering_angle_deg = round_n(v, 10.0))
            .is_some(),
        "gear" => parse_enum_str(raw, &["P", "R", "N", "D"])
            .map(|s| snap.gear = s)
            .is_some(),
        "belt" => parse_bool(raw).map(|v| snap.belt = v).is_some(),
        "doorOpen" => parse_bool(raw).map(|v| snap.door_open = v).is_some(),
        "doorFL" => parse_bool(raw)
            .map(|v| {
                snap.door_fl = v;
                sync_door_summary(snap);
            })
            .is_some(),
        "doorFR" => parse_bool(raw)
            .map(|v| {
                snap.door_fr = v;
                sync_door_summary(snap);
            })
            .is_some(),
        "doorRL" => parse_bool(raw)
            .map(|v| {
                snap.door_rl = v;
                sync_door_summary(snap);
            })
            .is_some(),
        "doorRR" => parse_bool(raw)
            .map(|v| {
                snap.door_rr = v;
                sync_door_summary(snap);
            })
            .is_some(),
        "windows" => parse_windows(raw).map(|w| snap.windows = w).is_some(),
        "lowBeam" => parse_bool(raw).map(|v| snap.low_beam = v).is_some(),
        "slope" => parse_int_in(raw, -60, 60).map(|v| snap.slope = v).is_some(),
        "tsrOn" => parse_bool(raw).map(|v| snap.tsr_on = v).is_some(),
        "screenOn" => parse_bool(raw).map(|v| snap.screen_on = v).is_some(),
        "wifiSsid" => raw
            .as_str()
            .map(str::trim)
            .filter(|s| !s.is_empty() && s.len() <= 96)
            .map(|s| snap.wifi_ssid = s.to_string())
            .is_some(),
        "brightnessPct" => parse_int_in(raw, 1, 100)
            .map(|v| snap.brightness_pct = v)
            .is_some(),
        "memUsedPct" => parse_int_in(raw, 1, 99)
            .map(|v| snap.mem_used_pct = Some(v))
            .is_some(),
        "altitudeM" => parse_float_in(raw, -500.0, 10_000.0)
            .map(|v| snap.altitude_m = Some(round_n(v, 2.0)))
            .is_some(),
        "headingDeg" => parse_float_in(raw, 0.0, 360.0)
            .map(|v| snap.heading_deg = Some(v.round().rem_euclid(360.0)))
            .is_some(),
        "controlChannel" => parse_enum_str(raw, &["Sim", "SDK", "Shizuku", "LocalADB"])
            .map(|s| snap.control_channel = s)
            .is_some(),
        "controlRestricted" => parse_bool(raw)
            .map(|v| snap.control_restricted = v)
            .is_some(),
        "controlAccess" => apply_control_access(snap, raw),
        "channelStatus" => apply_channel_status(snap, raw),
        _ => false,
    }
}

fn apply_control_access(snap: &mut TelemetrySnapshot, raw: &Value) -> bool {
    let Some(obj) = raw.as_object() else {
        return false;
    };
    let mut updated = false;
    if let Some(v) = obj.get("ac").and_then(parse_bool) {
        snap.control_access.ac = v;
        updated = true;
    }
    if let Some(v) = obj.get("setting").and_then(parse_bool) {
        snap.control_access.setting = v;
        updated = true;
    }
    if let Some(v) = obj.get("charging").and_then(parse_bool) {
        snap.control_access.charging = v;
        updated = true;
    }
    if let Some(v) = obj.get("vehicle").and_then(parse_bool) {
        snap.control_access.vehicle = v;
        updated = true;
    }
    if updated {
        snap.control_restricted = snap.control_access.is_all_restricted();
    }
    updated
}

fn apply_channel_status(snap: &mut TelemetrySnapshot, raw: &Value) -> bool {
    let Some(obj) = raw.as_object() else {
        return false;
    };
    let mut updated = false;
    for (k, v) in obj {
        if let Some(status_text) = v.as_str() {
            let clean_key = k.trim();
            let clean_val = status_text.trim();
            if !clean_key.is_empty() && !clean_val.is_empty() {
                snap.channel_status
                    .insert(clean_key.to_string(), clean_val.to_string());
                updated = true;
            }
        }
    }
    updated
}

fn sync_door_summary(snap: &mut TelemetrySnapshot) {
    snap.door_open = snap.door_fl || snap.door_fr || snap.door_rl || snap.door_rr;
}

fn round_n(v: f64, scale: f64) -> f64 {
    (v * scale).round() / scale
}

pub(crate) fn parse_bool(raw: &Value) -> Option<bool> {
    match raw {
        Value::Bool(b) => Some(*b),
        Value::Number(n) => match n.as_i64() {
            Some(1) => Some(true),
            Some(0) => Some(false),
            _ => None,
        },
        Value::String(s) => match s.trim().to_ascii_lowercase().as_str() {
            "true" | "1" | "on" => Some(true),
            "false" | "0" | "off" => Some(false),
            _ => None,
        },
        _ => None,
    }
}

pub(crate) fn parse_int_in(raw: &Value, min: i32, max: i32) -> Option<i32> {
    let f = match raw {
        Value::Number(n) => n.as_f64()?,
        Value::String(s) => s.trim().parse::<f64>().ok()?,
        _ => return None,
    };
    if !f.is_finite() || (f - f.round()).abs() > 1e-6 {
        return None;
    }
    #[allow(clippy::cast_possible_truncation)]
    let iv = f.round() as i64;
    if iv < i64::from(min) || iv > i64::from(max) {
        return None;
    }
    i32::try_from(iv).ok()
}

pub(crate) fn parse_float_in(raw: &Value, min: f64, max: f64) -> Option<f64> {
    let f = match raw {
        Value::Number(n) => n.as_f64()?,
        Value::String(s) => s.trim().parse::<f64>().ok()?,
        _ => return None,
    };
    if !f.is_finite() || f < min || f > max {
        return None;
    }
    Some(f)
}

fn parse_enum_str(raw: &Value, allowed: &[&str]) -> Option<String> {
    let s = raw.as_str()?.trim();
    allowed
        .iter()
        .find(|&&item| item == s)
        .map(|&item| item.to_string())
}

fn parse_tyre_bar(raw: &Value) -> Option<String> {
    let s = raw.as_str()?.trim();
    let num_part = s.strip_suffix("bar")?;
    if num_part.is_empty() || num_part.starts_with('+') || num_part.starts_with('-') {
        return None;
    }
    let parts: Vec<&str> = num_part.split('.').collect();
    if parts.len() > 2
        || parts[0].is_empty()
        || parts[0].len() > 2
        || !parts[0].chars().all(|c| c.is_ascii_digit())
    {
        return None;
    }
    if parts.len() == 2
        && (parts[1].is_empty()
            || parts[1].len() > 2
            || !parts[1].chars().all(|c| c.is_ascii_digit()))
    {
        return None;
    }
    let val = num_part.parse::<f64>().ok()?;
    if !(0.5..=6.0).contains(&val) {
        return None;
    }
    Some(s.to_string())
}

fn parse_windows(raw: &Value) -> Option<[i32; 4]> {
    let arr = match raw {
        Value::Array(a) => a.clone(),
        Value::String(s) => serde_json::from_str::<Vec<Value>>(s).ok()?,
        _ => return None,
    };
    if arr.len() != 4 {
        return None;
    }
    let mut out = [0; 4];
    for (idx, item) in arr.iter().enumerate() {
        out[idx] = parse_int_in(item, 0, 100)?;
    }
    Some(out)
}
