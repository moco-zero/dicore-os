//! 100% 对齐原版 `car.telemetry` / `SimCar` 的 50+ 项标准驼峰车况遥测 JSON 契约模型。

use std::collections::{BTreeMap, BTreeSet};

use serde::{Deserialize, Serialize};

/// 车辆四域写入控制权限快照（100% 对齐原版 `t.controlAccess.{ac, setting, charging, vehicle}` 契约）。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ControlAccessSnapshot {
    /// 空调与除霜域（`ac_power` / `ac_temp` / `ac_wind` / `mirror_heat` 等）写入权限。
    pub ac: bool,
    /// 车辆设置与座椅/大灯/保电目标/能量回馈域（`driver_seat_*` / `soc_target` / `regen_mode` 等）写入权限。
    pub setting: bool,
    /// 动力电池保电策略与外放电域（`soc_mode` / `vtol`）写入权限。
    pub charging: bool,
    /// 车身车窗/车灯/驾驶辅助域（`window_*` / `drl` / `hma` / `tsr`）写入权限。
    pub vehicle: bool,
}

impl ControlAccessSnapshot {
    /// 构造四域全授权快照（模拟车机默认态）。
    pub const fn all_granted() -> Self {
        Self {
            ac: true,
            setting: true,
            charging: true,
            vehicle: true,
        }
    }

    /// 构造四域全受限快照（真车无 `auto` 服务或全组未授权时的安全零假阳初始态）。
    pub const fn all_denied() -> Self {
        Self {
            ac: false,
            setting: false,
            charging: false,
            vehicle: false,
        }
    }

    /// 判断四域是否全部受限（对应 `controlRestricted = !(ac || setting || charging || vehicle)`）。
    #[inline]
    pub const fn is_all_restricted(&self) -> bool {
        !(self.ac || self.setting || self.charging || self.vehicle)
    }

    /// 根据真车 `auto` 服务分组读取状态表派生四域车控权限（显式白名单：仅 `"可读"` / `"无有效值"` 视为通道有效响应，严禁在 `"响应无效"` / `"读取失败"` / `"未授权"` / `"无服务"` 下产生假阳）。
    pub fn from_real_channels(channels: &BTreeMap<String, String>) -> Self {
        Self {
            ac: is_channel_domain_authorized(channels, &["climate"]),
            setting: is_setting_domain_authorized(channels),
            charging: is_channel_domain_authorized(channels, &["energy"]),
            vehicle: is_channel_domain_authorized(channels, &["doors", "light", "drive"]),
        }
    }
}

impl Default for ControlAccessSnapshot {
    fn default() -> Self {
        Self::all_granted()
    }
}

#[inline]
fn is_hard_denied_channel_state(st: &str) -> bool {
    matches!(st, "未授权" | "无服务" | "无接口")
}

#[inline]
fn is_valid_sampled_channel_state(st: &str) -> bool {
    matches!(st, "可读" | "无有效值")
}

fn is_channel_domain_authorized(channels: &BTreeMap<String, String>, groups: &[&str]) -> bool {
    let mut has_valid_group = false;
    for &grp in groups {
        if let Some(raw) = channels.get(grp) {
            let st = raw.trim();
            if is_hard_denied_channel_state(st) {
                return false;
            }
            if is_valid_sampled_channel_state(st) {
                has_valid_group = true;
            }
        }
    }
    has_valid_group
}

fn is_setting_domain_authorized(channels: &BTreeMap<String, String>) -> bool {
    let seats = channels.get("seats").map_or("", |s| s.trim());
    let headlight = channels.get("headlight").map_or("", |s| s.trim());
    if is_hard_denied_channel_state(seats) || is_hard_denied_channel_state(headlight) {
        return false;
    }
    if is_valid_sampled_channel_state(seats) || is_valid_sampled_channel_state(headlight) {
        return true;
    }
    if (seats.is_empty() || seats == "无字段") && (headlight.is_empty() || headlight == "无字段")
    {
        let energy = channels.get("energy").map_or("", |s| s.trim());
        if !is_hard_denied_channel_state(energy) && energy == "可读" {
            return true;
        }
    }
    false
}

/// 面向前端 14 个内置插件（`CarOS.byd.telemetry()` 与 `car.telemetry` 事件）的标准全量车况快照。
///
/// 所有字段名、数值类型与单位（如 `"2.15bar"` 胎压字符串、`"P"|"R"|"N"|"D"` 挡位）均与原版前端 1:1 严格对齐。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TelemetrySnapshot {
    /// 实时车速（km/h，范围 `0..=300`）。
    pub speed: i32,
    /// 当前挡位（`"P"` | `"R"` | `"N"` | `"D"`）。
    pub gear: String,
    /// 发动机转速（rpm，范围 `0..=12000`）。
    pub engine_rpm: i32,
    /// 驱动电机转速（rpm，范围 `0..=20000`）。
    pub motor_rpm: i32,
    /// 方向盘实时转角（度，范围 `-1080.0..=1080.0`，步进 `0.1`）。
    pub steering_angle_deg: f64,
    /// 车身纵向坡度（度，范围 `-60..=60`）。
    pub slope: i32,
    /// 能量回馈强度模式（`"standard"` | `"high"`）。
    pub regen_mode: String,
    /// SOC 保电策略模式（`"smart"` | `"force"`）。
    pub soc_mode: String,
    /// SOC 保电目标百分比（范围 `15..=70`）。
    pub soc_target: i32,
    /// 动力电池剩余电量 SOC（%，范围 `0..=100`）。
    pub soc: i32,
    /// 纯电剩余续航（km，范围 `0..=999`）。
    pub ev_range: i32,
    /// 燃油剩余续航（km，范围 `0..=1500`）。
    pub fuel_range: i32,
    /// 燃油油箱剩余百分比（%，范围 `0..=100`）。
    pub fuel_percent: i32,
    /// VTOL 对外放电开关状态。
    pub vtol_on: bool,
    /// 总行驶里程（km，范围 `0.0..=2_000_000.0`）。
    pub total_km: f64,
    /// HEV 混动累计行驶里程（km）。
    pub hev_km: i32,
    /// EV 纯电累计行驶里程（km）。
    pub ev_km: i32,
    /// 仪表当前小计行程里程（km，范围 `0.0..=8000.0`）。
    pub journey_km: f64,
    /// 本次桌面会话累计行程里程（km）。
    pub trip_km: f64,
    /// 本次会话 HEV 混动行驶里程（km）。
    pub trip_hev_km: f64,
    /// 本次会话累计耗电量（kWh）。
    pub trip_elec_kwh: f64,
    /// 本次会话累计耗油量（L）。
    pub trip_fuel_l: f64,
    /// 历史累计总耗电量（kWh）。
    pub total_elec_kwh: f64,
    /// 历史累计总耗油量（L）。
    pub total_fuel_l: f64,
    /// 累计百公里平均电耗（kWh/100km）。
    pub total_elec_phm: f64,
    /// 累计百公里平均油耗（L/100km）。
    pub total_fuel_phm: f64,
    /// 最近 50km 百公里电耗（kWh/100km）。
    #[serde(rename = "last50ElecPhm")]
    pub last50_elec_phm: f64,
    /// 最近 50km 百公里油耗（L/100km）。
    #[serde(rename = "last50FuelPhm")]
    pub last50_fuel_phm: f64,
    /// 距离下次常规保养剩余总里程（km）。
    pub maint_remain_km: i32,
    /// 距离下次保养剩余 HEV 里程（km）。
    pub maint_remain_hev_km: i32,
    /// 距离下次保养剩余天数。
    pub maint_remain_days: i32,
    /// 左前轮胎压（字符串带单位格式，如 `"2.15bar"`）。
    #[serde(rename = "tyreFL")]
    pub tyre_fl: String,
    /// 右前轮胎压（字符串带单位格式，如 `"2.12bar"`）。
    #[serde(rename = "tyreFR")]
    pub tyre_fr: String,
    /// 左后轮胎压（字符串带单位格式，如 `"2.22bar"`）。
    #[serde(rename = "tyreRL")]
    pub tyre_rl: String,
    /// 右后轮胎压（字符串带单位格式，如 `"2.22bar"`）。
    #[serde(rename = "tyreRR")]
    pub tyre_rr: String,
    /// 空调总电源开关。
    pub ac_on: bool,
    /// 空调 A/C 制冷压缩机开关。
    pub ac_cool: bool,
    /// 空调内外循环状态（`true` 为内循环）。
    pub ac_cycle_inner: bool,
    /// 空调风量挡位（`1..=7`）。
    pub ac_wind: i32,
    /// 空调吹风模式（`"face"|"face_feet"|"feet"|"feet_glass"|"glass"|"all"|"face_glass"`）。
    pub ac_wind_mode: String,
    /// 主驾空调设定温度（℃，`17..=33`）。
    pub ac_temp: i32,
    /// 副驾空调设定温度（℃，`17..=33`）。
    pub ac_pass_temp: i32,
    /// 车内实测温度（℃，`-45..=90`）。
    pub inner_temp: i32,
    /// 车外环境温度（℃，`-45..=90`）。
    pub outer_temp: i32,
    /// 前风挡除雾开关。
    pub front_defrost: bool,
    /// 后视镜/后风挡加热除霜开关。
    pub mirror_heat: bool,
    /// 主驾座椅加热挡位（`0..=3`）。
    pub driver_seat_heat: i32,
    /// 主驾座椅通风挡位（`0..=3`）。
    pub driver_seat_vent: i32,
    /// 副驾座椅加热挡位（`0..=3`）。
    pub passenger_seat_heat: i32,
    /// 副驾座椅通风挡位（`0..=3`）。
    pub passenger_seat_vent: i32,
    /// 主驾安全带系紧状态。
    pub belt: bool,
    /// 全车任意车门开启汇总标志。
    pub door_open: bool,
    /// 左前门开启状态。
    #[serde(rename = "doorFL")]
    pub door_fl: bool,
    /// 右前门开启状态。
    #[serde(rename = "doorFR")]
    pub door_fr: bool,
    /// 左后门开启状态。
    #[serde(rename = "doorRL")]
    pub door_rl: bool,
    /// 右后门开启状态。
    #[serde(rename = "doorRR")]
    pub door_rr: bool,
    /// 四门车窗开度百分比数组 `[左前, 右前, 左后, 右后]`（`0..=100`）。
    pub windows: [i32; 4],
    /// 近光灯点亮状态。
    pub low_beam: bool,
    /// 日间行车灯开启状态。
    pub drl_on: bool,
    /// HMA 智能远近光辅助开关。
    pub hma_on: bool,
    /// 大灯高度调节挡位（`0.0..=5.0`，步进 `0.5`）。
    pub headlight_level: f64,
    /// 前雨刮工作状态。
    pub wiper_on: bool,
    /// TSR 交通标志识别开关。
    pub tsr_on: bool,
    /// 屏幕点亮状态。
    pub screen_on: bool,
    /// 当前是否连接真实比亚迪硬件 SDK。
    pub byd_sdk: bool,
    /// 当前车控写入通道标识（模拟态 `"Sim"`，真车硬件态 `"SDK"`，特权桥接 `"LocalADB"` / `"Shizuku"`）。
    pub control_channel: String,
    /// 当前车辆控制是否处于全受限只读态（`!(ac || setting || charging || vehicle)`）。
    pub control_restricted: bool,
    /// 四大车控能力域（`ac` / `setting` / `charging` / `vehicle`）实时可写权限快照。
    pub control_access: ControlAccessSnapshot,
    /// 当前已注册的 `BYDAutoFeatureIds` 总数。
    pub feature_count: usize,
    /// 快照生成毫秒时间戳。
    pub ts: u64,
    /// 本次行程会话 ID。
    pub trip_id: String,
    /// 本次行程已持续秒数。
    pub trip_seconds: u64,
    /// 行程里程数据来源描述（如 `"模拟车机"`、`"原车里程"`、`"仪表行程"`）。
    pub trip_source: String,
    /// 当前连接 Wi-Fi SSID 名称。
    pub wifi_ssid: String,
    /// 当前系统屏幕亮度百分比（`1..=100`）。
    pub brightness_pct: i32,
    /// 系统内存占用百分比（可选，`1..=99`）。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub mem_used_pct: Option<i32>,
    /// 车辆海拔高度（米，可选，`0.5m` 量化，供 `core-top-bar` 显示）。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub altitude_m: Option<f64>,
    /// 车辆航向角（度，可选，`1.0°` 量化，`0.0..360.0`，供 `core-tyre-compass` 罗盘旋转）。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub heading_deg: Option<f64>,
    /// 各车辆子系统采样通道状态表。
    pub channel_status: BTreeMap<String, String>,
    /// 真车模式（`byd_sdk == true`）下已由硬件真实采样或真实行程源派生的字段集合（不直接输出至 JSON）。
    #[serde(skip)]
    pub real_observed_fields: BTreeSet<String>,
}

impl Default for TelemetrySnapshot {
    fn default() -> Self {
        let mut channel_status = BTreeMap::new();
        for group in [
            "drive",
            "tyres",
            "seats",
            "climate",
            "energy",
            "distance",
            "range",
            "rpm",
            "body",
            "light",
            "headlight",
            "maintenance",
            "consumption",
            "journey",
        ] {
            channel_status.insert(group.to_string(), "模拟车机".to_string());
        }
        Self {
            speed: 0,
            gear: "P".to_string(),
            engine_rpm: 0,
            motor_rpm: 0,
            steering_angle_deg: 0.0,
            slope: 0,
            regen_mode: "high".to_string(),
            soc_mode: "force".to_string(),
            soc_target: 25,
            soc: 78,
            ev_range: 30,
            fuel_range: 248,
            fuel_percent: 18,
            vtol_on: false,
            total_km: 66729.0,
            hev_km: 29160,
            ev_km: 37569,
            journey_km: 0.0,
            trip_km: 0.0,
            trip_hev_km: 0.0,
            trip_elec_kwh: 0.0,
            trip_fuel_l: 0.0,
            total_elec_kwh: 4210.5,
            total_fuel_l: 1280.4,
            total_elec_phm: 14.2,
            total_fuel_phm: 4.1,
            last50_elec_phm: 13.6,
            last50_fuel_phm: 3.8,
            maint_remain_km: 5265,
            maint_remain_hev_km: 4818,
            maint_remain_days: 293,
            tyre_fl: "2.15bar".to_string(),
            tyre_fr: "2.12bar".to_string(),
            tyre_rl: "2.22bar".to_string(),
            tyre_rr: "2.22bar".to_string(),
            ac_on: true,
            ac_cool: true,
            ac_cycle_inner: true,
            ac_wind: 3,
            ac_wind_mode: "face".to_string(),
            ac_temp: 24,
            ac_pass_temp: 24,
            inner_temp: 22,
            outer_temp: 12,
            front_defrost: false,
            mirror_heat: false,
            driver_seat_heat: 0,
            driver_seat_vent: 0,
            passenger_seat_heat: 0,
            passenger_seat_vent: 0,
            belt: true,
            door_open: false,
            door_fl: false,
            door_fr: false,
            door_rl: false,
            door_rr: false,
            windows: [0, 0, 0, 0],
            low_beam: false,
            drl_on: true,
            hma_on: false,
            headlight_level: 0.0,
            wiper_on: false,
            tsr_on: false,
            screen_on: true,
            byd_sdk: false,
            control_channel: "Sim".to_string(),
            control_restricted: false,
            control_access: ControlAccessSnapshot::all_granted(),
            feature_count: 0,
            ts: 0,
            trip_id: "0".to_string(),
            trip_seconds: 0,
            trip_source: "模拟车机".to_string(),
            wifi_ssid: "未连接 WiFi".to_string(),
            brightness_pct: 50,
            mem_used_pct: None,
            altitude_m: None,
            heading_deg: None,
            channel_status,
            real_observed_fields: BTreeSet::new(),
        }
    }
}

impl TelemetrySnapshot {
    /// 按硬件模式（模拟态 vs 真车反射态）初始化车控权限态、空占位值与观测掩码，确保真车冷启动零 `SimCar` 假数据污染。
    pub fn configure_hardware_mode(&mut self, byd_sdk: bool) {
        self.byd_sdk = byd_sdk;
        self.real_observed_fields.clear();
        if byd_sdk {
            self.tyre_fl = "--".to_string();
            self.tyre_fr = "--".to_string();
            self.tyre_rl = "--".to_string();
            self.tyre_rr = "--".to_string();
            self.trip_km = 0.0;
            self.trip_hev_km = 0.0;
            self.trip_elec_kwh = 0.0;
            self.trip_fuel_l = 0.0;
            self.trip_source = "等待读取".to_string();
            self.control_channel = "SDK".to_string();
            self.control_access = ControlAccessSnapshot::all_denied();
            self.control_restricted = true;
            self.mem_used_pct = None;
            self.altitude_m = None;
            self.heading_deg = None;
            for val in self.channel_status.values_mut() {
                *val = "等待读取".to_string();
            }
        } else {
            self.control_channel = "Sim".to_string();
            self.control_access = ControlAccessSnapshot::all_granted();
            self.control_restricted = false;
        }
    }

    /// 根据当前真车 `channel_status` 派生 `control_access` 与 `control_restricted`。
    pub fn derive_real_control_access(&mut self) {
        self.control_access = ControlAccessSnapshot::from_real_channels(&self.channel_status);
        self.control_restricted = self.control_access.is_all_restricted();
    }

    /// 计算外设低频变更摘要签名（用于触发 `car.peripherals` 事件去重）。
    pub fn peripheral_signature(&self) -> String {
        format!(
            "{},{},{},{},{},{},{},{},{},{}",
            self.tyre_fl,
            self.tyre_fr,
            self.tyre_rl,
            self.tyre_rr,
            self.ac_wind_mode,
            self.ac_temp,
            self.ac_pass_temp,
            self.ac_wind,
            self.mirror_heat,
            self.wifi_ssid
        )
    }
}
