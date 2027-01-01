//! 空调温控、座椅通风加热与除霜类的快捷控车动作处理子模块。

use dicore_protocol::{BydActionResult, HardwareWriteOp};
use serde_json::Value;

use crate::coerce::{coerce_and_apply, parse_bool, parse_int_in};
use crate::signals::encode_wind_mode;
use crate::sim_car::SimCar;

/// 处理空调与座椅舒适域快捷动作。
pub(crate) fn handle_climate_or_seat(
    sim: &mut SimCar,
    act: &str,
    params: &Value,
    is_real_car: bool,
) -> Option<BydActionResult> {
    match act {
        "driver_seat_heat" | "driver_seat_vent" | "passenger_seat_heat" | "passenger_seat_vent" => {
            Some(handle_seat_action(sim, act, params, is_real_car))
        }
        "ac_power" => Some(handle_simple_ac_bool(
            sim,
            act,
            "acOn",
            "AC_POWER_STATE_SET",
            bool_param(params, "enabled", true),
            is_real_car,
        )),
        "ac_cool" => Some(handle_simple_ac_bool(
            sim,
            act,
            "acCool",
            "AC_COMPRESSOR_MODE_SET",
            bool_param(params, "enabled", true),
            is_real_car,
        )),
        "ac_cycle" => {
            let cur = sim.snapshot().ac_cycle_inner;
            let inner = params
                .get("inner")
                .and_then(parse_bool)
                .or_else(|| {
                    params
                        .get("mode")
                        .and_then(Value::as_str)
                        .map(|m| m.eq_ignore_ascii_case("inner"))
                })
                .or_else(|| params.get("enabled").and_then(parse_bool))
                .unwrap_or(!cur);
            Some(handle_simple_ac_bool(
                sim,
                act,
                "acCycleInner",
                "AC_CYCLE_MODE_SET",
                inner,
                is_real_car,
            ))
        }
        "ac_wind" => {
            let lv = params
                .get("value")
                .or_else(|| params.get("level"))
                .and_then(|v| parse_int_in(v, 0, 7))
                .unwrap_or(3)
                .clamp(1, 7);
            if !is_real_car {
                sim.snapshot_mut().ac_wind = lv;
                sim.snapshot_mut().ac_on = true;
                let _ = sim.save_if_bound();
            }
            Some(ok_result(
                sim,
                act,
                format!("空调风量已设为 {lv} 挡"),
                is_real_car,
                None,
                vec![op(1000, "AC_WIND_LEVEL_SET", None, lv)],
            ))
        }
        "ac_wind_mode" => {
            let req = params
                .get("mode")
                .and_then(Value::as_str)
                .or_else(|| params.get("fallbackMode").and_then(Value::as_str));
            let current = sim.snapshot().ac_wind_mode.clone();
            let Some((code, resolved_mode)) = encode_wind_mode(req, &current) else {
                return Some(err_result(act, "不支持的空调风向模式"));
            };
            if !is_real_car {
                sim.snapshot_mut().ac_wind_mode = resolved_mode.to_string();
                let _ = sim.save_if_bound();
            }
            Some(ok_result(
                sim,
                act,
                format!("吹风模式已切换为 {resolved_mode}"),
                is_real_car,
                None,
                vec![op(1000, "AC_WIND_MODE_SET", None, code)],
            ))
        }
        "ac_temp" | "ac_pass_temp" => {
            let temp = params
                .get("value")
                .and_then(|v| parse_int_in(v, 15, 35))
                .unwrap_or(24)
                .clamp(17, 33);
            let is_main = act == "ac_temp";
            if !is_real_car {
                if is_main {
                    sim.snapshot_mut().ac_temp = temp;
                } else {
                    sim.snapshot_mut().ac_pass_temp = temp;
                }
                sim.snapshot_mut().ac_on = true;
                let _ = sim.save_if_bound();
            }
            let feat = if is_main {
                "AC_TEMP_MAIN_SET"
            } else {
                "AC_TEMP_DEPUTY_SET"
            };
            Some(ok_result(
                sim,
                act,
                format!("空调温度已设为 {temp}℃"),
                is_real_car,
                None,
                vec![op(1000, feat, None, temp)],
            ))
        }
        "front_defrost" => Some(handle_simple_ac_bool(
            sim,
            act,
            "frontDefrost",
            "AC_DEFROST_FRONT_STATE_SET",
            bool_param(params, "enabled", true),
            is_real_car,
        )),
        "mirror_heat" => {
            let on = bool_param(params, "enabled", true);
            if !is_real_car {
                sim.snapshot_mut().mirror_heat = on;
                let _ = sim.save_if_bound();
            }
            Some(ok_result(
                sim,
                act,
                format!("后视镜加热已{}", if on { "开启" } else { "关闭" }),
                is_real_car,
                None,
                vec![op(
                    1000,
                    "AC_DEFROST_REAR_STATE_SET",
                    Some("0x1de0001d"),
                    i32::from(on),
                )],
            ))
        }
        _ => None,
    }
}

fn handle_seat_action(
    sim: &mut SimCar,
    act: &str,
    params: &Value,
    is_real_car: bool,
) -> BydActionResult {
    let enabled = bool_param(params, "enabled", true);
    let raw_lv = params
        .get("level")
        .or_else(|| params.get("value"))
        .and_then(|v| parse_int_in(v, 0, 3));
    let target_lv = if !enabled {
        0
    } else {
        match raw_lv {
            Some(0) => 0,
            Some(n) => n.clamp(1, 3),
            None => 2,
        }
    };
    let (field_name, feature_name) = match act {
        "driver_seat_heat" => ("driverSeatHeat", "SET_DRIVER_SEAT_HEATING_STATE_SET"),
        "driver_seat_vent" => ("driverSeatVent", "SET_DRIVER_SEAT_VENTILATING_STATE_SET"),
        "passenger_seat_heat" => ("passengerSeatHeat", "SET_PASSENGER_SEAT_HEATING_STATE_SET"),
        _ => (
            "passengerSeatVent",
            "SET_PASSENGER_SEAT_VENTILATING_STATE_SET",
        ),
    };
    if !is_real_car {
        let _ = coerce_and_apply(
            sim.snapshot_mut(),
            field_name,
            &serde_json::json!(target_lv),
        );
        let _ = sim.save_if_bound();
    }
    ok_result(
        sim,
        act,
        format!("{field_name} 已设为 {target_lv} 挡"),
        is_real_car,
        None,
        vec![op(1023, feature_name, None, target_lv + 1)],
    )
}

fn handle_simple_ac_bool(
    sim: &mut SimCar,
    act: &str,
    field: &str,
    feature: &str,
    on: bool,
    is_real_car: bool,
) -> BydActionResult {
    if !is_real_car {
        let _ = coerce_and_apply(sim.snapshot_mut(), field, &Value::Bool(on));
        let _ = sim.save_if_bound();
    }
    ok_result(
        sim,
        act,
        format!("{field} 已设为 {on}"),
        is_real_car,
        None,
        vec![op(1000, feature, None, i32::from(on))],
    )
}

pub(crate) fn bool_param(params: &Value, key: &str, default: bool) -> bool {
    params.get(key).and_then(parse_bool).unwrap_or(default)
}

pub(crate) fn op(
    device_type: i32,
    feature_name: &str,
    fallback_hex: Option<&str>,
    value: i32,
) -> HardwareWriteOp {
    HardwareWriteOp {
        device_type,
        feature_name: feature_name.to_string(),
        fallback_hex: fallback_hex.map(ToString::to_string),
        value,
    }
}

pub(crate) fn ok_result(
    sim: &SimCar,
    act: &str,
    message: String,
    is_real_car: bool,
    host_effect: Option<String>,
    hardware_ops: Vec<HardwareWriteOp>,
) -> BydActionResult {
    BydActionResult {
        ok: true,
        action: act.to_string(),
        acknowledged: !is_real_car,
        simulated: !is_real_car,
        message,
        error: None,
        host_effect,
        hardware_ops,
        telemetry: if is_real_car {
            None
        } else {
            Some(sim.snapshot().clone())
        },
    }
}

pub(crate) fn err_result(act: &str, reason: &str) -> BydActionResult {
    BydActionResult {
        ok: false,
        action: act.to_string(),
        acknowledged: false,
        simulated: false,
        message: String::new(),
        error: Some(reason.to_string()),
        host_effect: None,
        hardware_ops: Vec::new(),
        telemetry: None,
    }
}
