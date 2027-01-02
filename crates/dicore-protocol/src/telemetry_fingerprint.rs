//! `TelemetrySnapshot` 排除 `ts` 的确定性语义指纹与驻车静止零推送增量比对器。

use std::collections::hash_map::DefaultHasher;
use std::hash::{Hash, Hasher};

use crate::telemetry::TelemetrySnapshot;

#[inline]
fn normalize_f64_bits(v: f64) -> u64 {
    if v == 0.0 {
        0
    } else if v.is_nan() {
        0x7ff8_0000_0000_0000
    } else {
        v.to_bits()
    }
}

impl TelemetrySnapshot {
    /// 判断车辆当前是否处于「P 挡驻车静止」状态（与本会话是否已累计 `trip_km` 行驶里程无关）。
    ///
    /// 当 `gear == "P" && speed == 0` 时（含首次上电驻车，以及行驶一段里程后重新停车挂回 `P` 挡）：
    /// - 挂入 `P` 挡且车速归零的首帧因挡位/车速/`effective_trip_seconds` 变化会立即向前端推送一次到达态快照；
    /// - 随后驻车静止期间后台轮询忽略 `trip_seconds` 的秒级跳动，恢复 `0` 次 WebView `evaluateJavascript` 推送短路。
    #[inline]
    pub fn is_parked_idle(&self) -> bool {
        self.gear.eq_ignore_ascii_case("P") && self.speed == 0
    }

    /// 返回参与语义变更判定的有效行程秒数（P 挡静止期间归一为 `0`，非 P 挡或车速 `> 0` 行驶期间实时透传）。
    #[inline]
    pub fn effective_trip_seconds(&self) -> u64 {
        if self.is_parked_idle() {
            0
        } else {
            self.trip_seconds
        }
    }

    /// 计算排除毫秒时间戳 `ts` 的 64 位语义指纹（编译期全字段解构确保新增字段零遗漏）。
    pub fn semantic_fingerprint(&self) -> u64 {
        let Self {
            speed,
            gear,
            engine_rpm,
            motor_rpm,
            steering_angle_deg,
            slope,
            regen_mode,
            soc_mode,
            soc_target,
            soc,
            ev_range,
            fuel_range,
            fuel_percent,
            vtol_on,
            total_km,
            hev_km,
            ev_km,
            journey_km,
            trip_km,
            trip_hev_km,
            trip_elec_kwh,
            trip_fuel_l,
            total_elec_kwh,
            total_fuel_l,
            total_elec_phm,
            total_fuel_phm,
            last50_elec_phm,
            last50_fuel_phm,
            maint_remain_km,
            maint_remain_hev_km,
            maint_remain_days,
            tyre_fl,
            tyre_fr,
            tyre_rl,
            tyre_rr,
            ac_on,
            ac_cool,
            ac_cycle_inner,
            ac_wind,
            ac_wind_mode,
            ac_temp,
            ac_pass_temp,
            inner_temp,
            outer_temp,
            front_defrost,
            mirror_heat,
            driver_seat_heat,
            driver_seat_vent,
            passenger_seat_heat,
            passenger_seat_vent,
            belt,
            door_open,
            door_fl,
            door_fr,
            door_rl,
            door_rr,
            windows,
            low_beam,
            drl_on,
            hma_on,
            headlight_level,
            wiper_on,
            tsr_on,
            screen_on,
            byd_sdk,
            control_channel,
            control_restricted,
            control_access,
            feature_count,
            ts,
            trip_id,
            trip_seconds: _,
            trip_source,
            wifi_ssid,
            brightness_pct,
            mem_used_pct,
            altitude_m,
            heading_deg,
            channel_status,
            real_observed_fields,
        } = self;
        let _ = ts;

        let mut h = DefaultHasher::new();
        speed.hash(&mut h);
        gear.hash(&mut h);
        engine_rpm.hash(&mut h);
        motor_rpm.hash(&mut h);
        normalize_f64_bits(*steering_angle_deg).hash(&mut h);
        slope.hash(&mut h);
        regen_mode.hash(&mut h);
        soc_mode.hash(&mut h);
        soc_target.hash(&mut h);
        soc.hash(&mut h);
        ev_range.hash(&mut h);
        fuel_range.hash(&mut h);
        fuel_percent.hash(&mut h);
        vtol_on.hash(&mut h);
        normalize_f64_bits(*total_km).hash(&mut h);
        hev_km.hash(&mut h);
        ev_km.hash(&mut h);
        normalize_f64_bits(*journey_km).hash(&mut h);
        normalize_f64_bits(*trip_km).hash(&mut h);
        normalize_f64_bits(*trip_hev_km).hash(&mut h);
        normalize_f64_bits(*trip_elec_kwh).hash(&mut h);
        normalize_f64_bits(*trip_fuel_l).hash(&mut h);
        normalize_f64_bits(*total_elec_kwh).hash(&mut h);
        normalize_f64_bits(*total_fuel_l).hash(&mut h);
        normalize_f64_bits(*total_elec_phm).hash(&mut h);
        normalize_f64_bits(*total_fuel_phm).hash(&mut h);
        normalize_f64_bits(*last50_elec_phm).hash(&mut h);
        normalize_f64_bits(*last50_fuel_phm).hash(&mut h);
        maint_remain_km.hash(&mut h);
        maint_remain_hev_km.hash(&mut h);
        maint_remain_days.hash(&mut h);
        tyre_fl.hash(&mut h);
        tyre_fr.hash(&mut h);
        tyre_rl.hash(&mut h);
        tyre_rr.hash(&mut h);
        ac_on.hash(&mut h);
        ac_cool.hash(&mut h);
        ac_cycle_inner.hash(&mut h);
        ac_wind.hash(&mut h);
        ac_wind_mode.hash(&mut h);
        ac_temp.hash(&mut h);
        ac_pass_temp.hash(&mut h);
        inner_temp.hash(&mut h);
        outer_temp.hash(&mut h);
        front_defrost.hash(&mut h);
        mirror_heat.hash(&mut h);
        driver_seat_heat.hash(&mut h);
        driver_seat_vent.hash(&mut h);
        passenger_seat_heat.hash(&mut h);
        passenger_seat_vent.hash(&mut h);
        belt.hash(&mut h);
        door_open.hash(&mut h);
        door_fl.hash(&mut h);
        door_fr.hash(&mut h);
        door_rl.hash(&mut h);
        door_rr.hash(&mut h);
        windows.hash(&mut h);
        low_beam.hash(&mut h);
        drl_on.hash(&mut h);
        hma_on.hash(&mut h);
        normalize_f64_bits(*headlight_level).hash(&mut h);
        wiper_on.hash(&mut h);
        tsr_on.hash(&mut h);
        screen_on.hash(&mut h);
        byd_sdk.hash(&mut h);
        control_channel.hash(&mut h);
        control_restricted.hash(&mut h);
        control_access.hash(&mut h);
        feature_count.hash(&mut h);
        trip_id.hash(&mut h);
        self.effective_trip_seconds().hash(&mut h);
        trip_source.hash(&mut h);
        wifi_ssid.hash(&mut h);
        brightness_pct.hash(&mut h);
        mem_used_pct.hash(&mut h);
        altitude_m.map(normalize_f64_bits).hash(&mut h);
        heading_deg.map(normalize_f64_bits).hash(&mut h);
        for (k, v) in channel_status {
            k.hash(&mut h);
            v.hash(&mut h);
        }
        real_observed_fields.hash(&mut h);
        h.finish()
    }

    /// 精确判定两帧遥测快照是否在业务语义上完全等价（排除 `ts`，且在 `P` 挡静止未起步时忽略 `trip_seconds` 秒跳）。
    pub fn semantically_eq(&self, other: &Self) -> bool {
        self.speed == other.speed
            && self.gear == other.gear
            && self.engine_rpm == other.engine_rpm
            && self.motor_rpm == other.motor_rpm
            && normalize_f64_bits(self.steering_angle_deg)
                == normalize_f64_bits(other.steering_angle_deg)
            && self.slope == other.slope
            && self.regen_mode == other.regen_mode
            && self.soc_mode == other.soc_mode
            && self.soc_target == other.soc_target
            && self.soc == other.soc
            && self.ev_range == other.ev_range
            && self.fuel_range == other.fuel_range
            && self.fuel_percent == other.fuel_percent
            && self.vtol_on == other.vtol_on
            && normalize_f64_bits(self.total_km) == normalize_f64_bits(other.total_km)
            && self.hev_km == other.hev_km
            && self.ev_km == other.ev_km
            && normalize_f64_bits(self.journey_km) == normalize_f64_bits(other.journey_km)
            && normalize_f64_bits(self.trip_km) == normalize_f64_bits(other.trip_km)
            && normalize_f64_bits(self.trip_hev_km) == normalize_f64_bits(other.trip_hev_km)
            && normalize_f64_bits(self.trip_elec_kwh) == normalize_f64_bits(other.trip_elec_kwh)
            && normalize_f64_bits(self.trip_fuel_l) == normalize_f64_bits(other.trip_fuel_l)
            && normalize_f64_bits(self.total_elec_kwh) == normalize_f64_bits(other.total_elec_kwh)
            && normalize_f64_bits(self.total_fuel_l) == normalize_f64_bits(other.total_fuel_l)
            && normalize_f64_bits(self.total_elec_phm) == normalize_f64_bits(other.total_elec_phm)
            && normalize_f64_bits(self.total_fuel_phm) == normalize_f64_bits(other.total_fuel_phm)
            && normalize_f64_bits(self.last50_elec_phm) == normalize_f64_bits(other.last50_elec_phm)
            && normalize_f64_bits(self.last50_fuel_phm) == normalize_f64_bits(other.last50_fuel_phm)
            && self.maint_remain_km == other.maint_remain_km
            && self.maint_remain_hev_km == other.maint_remain_hev_km
            && self.maint_remain_days == other.maint_remain_days
            && self.tyre_fl == other.tyre_fl
            && self.tyre_fr == other.tyre_fr
            && self.tyre_rl == other.tyre_rl
            && self.tyre_rr == other.tyre_rr
            && self.ac_on == other.ac_on
            && self.ac_cool == other.ac_cool
            && self.ac_cycle_inner == other.ac_cycle_inner
            && self.ac_wind == other.ac_wind
            && self.ac_wind_mode == other.ac_wind_mode
            && self.ac_temp == other.ac_temp
            && self.ac_pass_temp == other.ac_pass_temp
            && self.inner_temp == other.inner_temp
            && self.outer_temp == other.outer_temp
            && self.front_defrost == other.front_defrost
            && self.mirror_heat == other.mirror_heat
            && self.driver_seat_heat == other.driver_seat_heat
            && self.driver_seat_vent == other.driver_seat_vent
            && self.passenger_seat_heat == other.passenger_seat_heat
            && self.passenger_seat_vent == other.passenger_seat_vent
            && self.belt == other.belt
            && self.door_open == other.door_open
            && self.door_fl == other.door_fl
            && self.door_fr == other.door_fr
            && self.door_rl == other.door_rl
            && self.door_rr == other.door_rr
            && self.windows == other.windows
            && self.low_beam == other.low_beam
            && self.drl_on == other.drl_on
            && self.hma_on == other.hma_on
            && normalize_f64_bits(self.headlight_level) == normalize_f64_bits(other.headlight_level)
            && self.wiper_on == other.wiper_on
            && self.tsr_on == other.tsr_on
            && self.screen_on == other.screen_on
            && self.byd_sdk == other.byd_sdk
            && self.control_channel == other.control_channel
            && self.control_restricted == other.control_restricted
            && self.control_access == other.control_access
            && self.feature_count == other.feature_count
            && self.trip_id == other.trip_id
            && self.effective_trip_seconds() == other.effective_trip_seconds()
            && self.trip_source == other.trip_source
            && self.wifi_ssid == other.wifi_ssid
            && self.brightness_pct == other.brightness_pct
            && self.mem_used_pct == other.mem_used_pct
            && self.altitude_m.map(normalize_f64_bits) == other.altitude_m.map(normalize_f64_bits)
            && self.heading_deg.map(normalize_f64_bits) == other.heading_deg.map(normalize_f64_bits)
            && self.channel_status == other.channel_status
            && self.real_observed_fields == other.real_observed_fields
    }
}
