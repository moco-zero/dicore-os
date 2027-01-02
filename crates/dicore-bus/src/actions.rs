//! 对齐原版 `BydHardwareBridge.executeQuickAction` 的 27 项白名单快捷车控动作总调度器。

use dicore_protocol::BydActionResult;
use serde_json::Value;

use crate::action_comfort::{bool_param, err_result, handle_climate_or_seat, ok_result, op};
use crate::coerce::{coerce_and_apply, parse_bool, parse_float_in, parse_int_in};
use crate::sim_car::SimCar;

/// 执行经白名单强校验的 `bydAction` / `bydActionFor` 快捷车控指令。
///
/// 任何不在 27 项舒适域白名单内的未知指令或底盘制动/转向/动力控制指令均会被 100% 拒绝。
pub fn execute_quick_action(
    sim: &mut SimCar,
    action: &str,
    params: &Value,
    is_real_car: bool,
) -> BydActionResult {
    let norm = action.trim().to_ascii_lowercase();
    let act = norm.as_str();
    if let Some(res) = handle_climate_or_seat(sim, act, params, is_real_car) {
        return res;
    }

    match act {
        "soc_target" => {
            let target = params
                .get("value")
                .and_then(|v| parse_int_in(v, 10, 80))
                .unwrap_or(25)
                .clamp(15, 70);
            if !is_real_car {
                sim.snapshot_mut().soc_target = target;
                let _ = sim.save_if_bound();
            }
            ok_result(
                sim,
                act,
                format!("SOC 保电目标已设为 {target}%"),
                is_real_car,
                None,
                vec![op(
                    1023,
                    "SET_DR_SOC_TARGET_SET",
                    Some("0x4e300038"),
                    target,
                )],
            )
        }
        "soc_mode" => {
            let mode = params
                .get("mode")
                .and_then(Value::as_str)
                .map(str::trim)
                .filter(|m| *m == "smart" || *m == "force")
                .unwrap_or("force");
            if !is_real_car {
                sim.snapshot_mut().soc_mode = mode.to_string();
                let _ = sim.save_if_bound();
            }
            let code = if mode == "force" { 2 } else { 1 };
            ok_result(
                sim,
                act,
                format!("保电策略已切换为 {mode}"),
                is_real_car,
                None,
                vec![op(
                    1009,
                    "CHARGING_SOC_SAVE_SWITCH_SET",
                    Some("0x2ea00008"),
                    code,
                )],
            )
        }
        "regen_mode" => {
            let mode = params
                .get("mode")
                .and_then(Value::as_str)
                .map(str::trim)
                .filter(|m| *m == "standard" || *m == "high")
                .unwrap_or("high");
            if !is_real_car {
                sim.snapshot_mut().regen_mode = mode.to_string();
                let _ = sim.save_if_bound();
            }
            let code = if mode == "high" { 2 } else { 1 };
            ok_result(
                sim,
                act,
                format!("能量回馈已切换为 {mode}"),
                is_real_car,
                None,
                vec![op(1023, "SET_DR_ENERGY_FB_SET", Some("0x4e300025"), code)],
            )
        }
        "vtol" | "hma" => {
            let Some(on) = params.get("enabled").and_then(parse_bool) else {
                return err_result(act, "必须显式指定 enabled 布尔参数");
            };
            let is_vtol = act == "vtol";
            if !is_real_car {
                if is_vtol {
                    sim.snapshot_mut().vtol_on = on;
                } else {
                    sim.snapshot_mut().hma_on = on;
                }
                let _ = sim.save_if_bound();
            }
            let (dev, feat, hex) = if is_vtol {
                (1009, "CHARGING_VTOL_DISCHARGE_SWITCH_SET", "0x2ea0000b")
            } else {
                (1038, "ADAS_HMA_SWITCH_SET", "0x38500020")
            };
            ok_result(
                sim,
                act,
                format!("{act} 已{}", if on { "开启" } else { "关闭" }),
                is_real_car,
                None,
                vec![op(dev, feat, Some(hex), i32::from(on))],
            )
        }
        "drl" => {
            let parsed = params
                .get("enabled")
                .and_then(parse_bool)
                .or_else(|| params.get("value").and_then(parse_bool))
                .or_else(|| {
                    params.get("mode").and_then(Value::as_str).and_then(|m| {
                        if m.eq_ignore_ascii_case("on") {
                            Some(true)
                        } else if m.eq_ignore_ascii_case("off") {
                            Some(false)
                        } else {
                            None
                        }
                    })
                });
            let Some(on) = parsed else {
                return err_result(act, "日行灯参数无效");
            };
            if !is_real_car {
                sim.snapshot_mut().drl_on = on;
                let _ = sim.save_if_bound();
            }
            ok_result(
                sim,
                act,
                format!("日间行车灯已{}", if on { "开启" } else { "关闭" }),
                is_real_car,
                None,
                vec![op(
                    1004,
                    "LIGHT_DAY_RUNNING_LIGHT_AUTO_STATE_SET",
                    Some("0x43100046"),
                    if on { 1 } else { 2 },
                )],
            )
        }
        "headlight_height" => {
            let Some(lv) = params
                .get("level")
                .or_else(|| params.get("value"))
                .and_then(|v| parse_float_in(v, 0.0, 5.0))
            else {
                return err_result(act, "大灯高度超出 0.0~5.0 合法范围");
            };
            #[allow(clippy::cast_possible_truncation)]
            let raw_code = ((lv * 2.0).round() as i32 + 1).clamp(1, 11);
            if !is_real_car {
                let _ =
                    coerce_and_apply(sim.snapshot_mut(), "headlightLevel", &serde_json::json!(lv));
                let _ = sim.save_if_bound();
            }
            ok_result(
                sim,
                act,
                format!("大灯高度已调至 {:.1} 挡", f64::from(raw_code - 1) / 2.0),
                is_real_car,
                None,
                vec![op(
                    1023,
                    "SET_CMD_HEADLAMP_HEIGHT_LEVEL_SET",
                    Some("0x43100024"),
                    raw_code,
                )],
            )
        }
        "tsr" => {
            let on = bool_param(params, "enabled", true);
            if !is_real_car {
                sim.snapshot_mut().tsr_on = on;
                let _ = sim.save_if_bound();
            }
            ok_result(
                sim,
                act,
                format!("交通标志识别已{}", if on { "开启" } else { "关闭" }),
                is_real_car,
                None,
                vec![op(1038, "ADAS_TSR_SWITCH_SET", None, i32::from(on))],
            )
        }
        "window_open" | "window_half" | "window_vent" | "window_close" => {
            let pct = match act {
                "window_open" => 100,
                "window_half" => 50,
                "window_vent" => 15,
                _ => 0,
            };
            if !is_real_car {
                sim.snapshot_mut().windows = [pct, pct, pct, pct];
                let _ = sim.save_if_bound();
            }
            let ops = [
                "BODYWORK_WINDOW_LEFT_FRONT_PERCENT",
                "BODYWORK_WINDOW_RIGHT_FRONT_PERCENT",
                "BODYWORK_WINDOW_LEFT_REAR_PERCENT",
                "BODYWORK_WINDOW_RIGHT_REAR_PERCENT",
            ]
            .into_iter()
            .map(|f| op(1001, f, None, pct))
            .collect();
            ok_result(
                sim,
                act,
                format!("四门车窗开度已设为 {pct}%"),
                is_real_car,
                None,
                ops,
            )
        }
        "sim_wiper" => {
            if is_real_car {
                return err_result(act, "请使用联动预览");
            }
            let on = bool_param(params, "enabled", !sim.snapshot().wiper_on);
            sim.snapshot_mut().wiper_on = on;
            let _ = sim.save_if_bound();
            ok_result(
                sim,
                act,
                format!("模拟雨刮已{}", if on { "开启" } else { "关闭" }),
                false,
                None,
                Vec::new(),
            )
        }
        "wifi" | "bluetooth" | "screen" => {
            let on = bool_param(params, "enabled", true);
            if act == "screen" && !is_real_car {
                sim.snapshot_mut().screen_on = on;
                let _ = sim.save_if_bound();
            }
            ok_result(
                sim,
                act,
                format!("系统 {act} 状态已请求切换为 {on}"),
                is_real_car,
                Some(format!("{act}:{on}")),
                Vec::new(),
            )
        }
        _ => err_result(act, "非白名单或禁止操作的控车动作已被安全防火墙拦截"),
    }
}
