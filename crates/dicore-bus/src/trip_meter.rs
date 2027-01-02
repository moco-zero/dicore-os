//! 对齐原版 `BydHardwareBridge.applySessionTrip` 的单次会话行程里程、电耗与油耗增量计算器。

use dicore_protocol::TelemetrySnapshot;

/// 桌面单次启动会话的行程与能耗累计计算器。
#[derive(Debug, Clone)]
pub struct SessionTripMeter {
    /// 桌面进程启动时的基准毫秒时间戳。
    boot_ms: u64,
    /// 首次采样锁定的总里程基准值（km）。
    base_total_km: Option<f64>,
    /// 首次采样锁定的 HEV 混动里程基准值（km）。
    base_hev_km: Option<f64>,
    /// 首次采样锁定的历史总耗电基准值（kWh）。
    base_total_elec_kwh: Option<f64>,
    /// 首次采样锁定的历史总耗油基准值（L）。
    base_total_fuel_l: Option<f64>,
    /// 上一次有效采样的电池 SOC（%）。
    prev_soc: Option<f64>,
    /// 会话期间累计单调下降的 SOC 百分比总和。
    accum_soc_drop_pct: f64,
    /// 上一次有效采样的燃油百分比（%）。
    prev_fuel_pct: Option<f64>,
    /// 会话期间累计单调下降的燃油百分比总和。
    accum_fuel_drop_pct: f64,
    /// GPS 轨迹备用累计距离（米）。
    gps_metres: f64,
}

impl SessionTripMeter {
    /// 以桌面启动时间戳创建全新的会话行程计算器。
    pub fn new(boot_ms: u64) -> Self {
        Self {
            boot_ms,
            base_total_km: None,
            base_hev_km: None,
            base_total_elec_kwh: None,
            base_total_fuel_l: None,
            prev_soc: None,
            accum_soc_drop_pct: 0.0,
            prev_fuel_pct: None,
            accum_fuel_drop_pct: 0.0,
            gps_metres: 0.0,
        }
    }

    /// 累加一段有效 GPS 位移（米）。
    pub fn add_gps_metres(&mut self, delta_metres: f64) {
        if delta_metres.is_finite() && delta_metres > 0.0 {
            self.gps_metres += delta_metres;
        }
    }

    /// 在真车模式下根据最新采样快照计算并填充 `tripKm`、`tripHevKm`、`tripElecKwh`、`tripFuelL` 与 `tripSource`。
    pub fn apply_to_real_snapshot(
        &mut self,
        snap: &mut TelemetrySnapshot,
        now_ms: u64,
        ev_capacity_kwh: f64,
        fuel_capacity_l: f64,
    ) {
        snap.trip_id = self.boot_ms.to_string();
        snap.trip_seconds = now_ms.saturating_sub(self.boot_ms) / 1000;
        snap.ts = now_ms;

        let ev_cap = if ev_capacity_kwh.is_finite() && ev_capacity_kwh > 0.0 {
            ev_capacity_kwh
        } else {
            18.3
        };
        let fuel_cap = if fuel_capacity_l.is_finite() && fuel_capacity_l > 0.0 {
            fuel_capacity_l
        } else {
            48.0
        };

        // 1. 仅在 soc / fuelPercent 真实已采样观测时才追踪单调下降量，彻底杜绝未采样默认假值（soc=78）污染基线
        let soc_observed = !snap.byd_sdk || snap.is_real_field_observed("soc");
        if soc_observed && (0..=100).contains(&snap.soc) {
            let soc_now = f64::from(snap.soc);
            if let Some(prev) = self.prev_soc {
                if soc_now < prev {
                    self.accum_soc_drop_pct += prev - soc_now;
                }
            }
            self.prev_soc = Some(soc_now);
        }
        let fuel_pct_observed = !snap.byd_sdk || snap.is_real_field_observed("fuelPercent");
        if fuel_pct_observed && (0..=100).contains(&snap.fuel_percent) {
            let fuel_now = f64::from(snap.fuel_percent);
            if let Some(prev) = self.prev_fuel_pct {
                if fuel_now < prev {
                    self.accum_fuel_drop_pct += prev - fuel_now;
                }
            }
            self.prev_fuel_pct = Some(fuel_now);
        }

        // 2. 计算 tripKm 与 tripSource（仅在 totalKm 或 journeyKm 真实已观测时才锁定会话基准值，杜绝 66729km 假基线跳变）
        let total_valid = (!snap.byd_sdk || snap.is_real_field_observed("totalKm"))
            && snap.total_km.is_finite()
            && (0.0..=2_000_000.0).contains(&snap.total_km);
        let journey_valid = (!snap.byd_sdk || snap.is_real_field_observed("journeyKm"))
            && snap.journey_km.is_finite()
            && snap.journey_km > 0.0
            && snap.journey_km < 8_000.0;

        if total_valid {
            let base = *self.base_total_km.get_or_insert(snap.total_km);
            let delta = (snap.total_km - base).max(0.0);
            if delta >= 0.1 {
                snap.trip_km = round1(delta);
                snap.trip_source = "原车里程".to_string();
            } else if journey_valid {
                snap.trip_km = round1(snap.journey_km);
                snap.trip_source = "仪表行程".to_string();
            } else {
                snap.trip_km = 0.0;
                snap.trip_source = "原车里程".to_string();
            }
            snap.mark_real_field_observed("tripKm");
        } else if journey_valid {
            snap.trip_km = round1(snap.journey_km);
            snap.trip_source = "仪表行程".to_string();
            snap.mark_real_field_observed("tripKm");
        } else if self.gps_metres > 0.0 {
            snap.trip_km = round1(self.gps_metres / 1000.0);
            snap.trip_source = "GPS".to_string();
            snap.mark_real_field_observed("tripKm");
        }

        // 3. 计算 tripHevKm（仅当 hevKm 真实已观测时锁定基线）
        let hev_valid = (!snap.byd_sdk || snap.is_real_field_observed("hevKm"))
            && (0..=2_000_000).contains(&snap.hev_km);
        if hev_valid {
            let hev_f = f64::from(snap.hev_km);
            let base_hev = *self.base_hev_km.get_or_insert(hev_f);
            snap.trip_hev_km = round1((hev_f - base_hev).max(0.0));
            snap.mark_real_field_observed("tripHevKm");
        }

        // 4. 计算 tripElecKwh 与 tripFuelL（仅当累计能耗或 SOC/油量百分比真实已观测时计算）
        let total_elec_valid = (!snap.byd_sdk || snap.is_real_field_observed("totalElecKwh"))
            && snap.total_elec_kwh.is_finite()
            && (0.0..=500_000.0).contains(&snap.total_elec_kwh);
        if total_elec_valid {
            let base_e = *self.base_total_elec_kwh.get_or_insert(snap.total_elec_kwh);
            let diff = (snap.total_elec_kwh - base_e).max(0.0);
            snap.trip_elec_kwh = if diff > 0.0 {
                round2(diff)
            } else if self.accum_soc_drop_pct > 0.0 {
                round2(self.accum_soc_drop_pct / 100.0 * ev_cap)
            } else {
                0.0
            };
            snap.mark_real_field_observed("tripElecKwh");
        } else if soc_observed && self.prev_soc.is_some() {
            snap.trip_elec_kwh = if self.accum_soc_drop_pct > 0.0 {
                round2(self.accum_soc_drop_pct / 100.0 * ev_cap)
            } else {
                0.0
            };
            snap.mark_real_field_observed("tripElecKwh");
        }

        let total_fuel_valid = (!snap.byd_sdk || snap.is_real_field_observed("totalFuelL"))
            && snap.total_fuel_l.is_finite()
            && (0.0..=500_000.0).contains(&snap.total_fuel_l);
        if total_fuel_valid {
            let base_f = *self.base_total_fuel_l.get_or_insert(snap.total_fuel_l);
            let diff = (snap.total_fuel_l - base_f).max(0.0);
            snap.trip_fuel_l = if diff > 0.0 {
                round2(diff)
            } else if self.accum_fuel_drop_pct > 0.0 {
                round2(self.accum_fuel_drop_pct / 100.0 * fuel_cap)
            } else {
                0.0
            };
            snap.mark_real_field_observed("tripFuelL");
        } else if fuel_pct_observed && self.prev_fuel_pct.is_some() {
            snap.trip_fuel_l = if self.accum_fuel_drop_pct > 0.0 {
                round2(self.accum_fuel_drop_pct / 100.0 * fuel_cap)
            } else {
                0.0
            };
            snap.mark_real_field_observed("tripFuelL");
        }
    }
}

fn round1(v: f64) -> f64 {
    (v * 10.0).round() / 10.0
}

fn round2(v: f64) -> f64 {
    (v * 100.0).round() / 100.0
}
