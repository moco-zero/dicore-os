//! 离线仿真车况发生器（`MockVehicleEngine`），保障非比亚迪环境与模拟器开箱可运行、可演示。

use dicore_protocol::BydFeatureId;

use crate::sanitizer::BYD_SENTINEL_TYPE_MISMATCH;
use crate::source::SignalSource;
use crate::throttler::VehicleBus;

/// 确定性离线仿真车况发生器。
#[derive(Debug, Default, Clone)]
pub struct MockVehicleEngine {
    /// 累计推进的模拟行驶时间（ms）。
    elapsed_ms: u64,
}

impl MockVehicleEngine {
    /// 创建全新的离线仿真车况发生器实例。
    pub fn new() -> Self {
        Self { elapsed_ms: 0 }
    }

    /// 获取累计推进的仿真时间（ms）。
    pub fn elapsed_ms(&self) -> u64 {
        self.elapsed_ms
    }
}

impl SignalSource for MockVehicleEngine {
    fn sample_tick(&mut self, delta_ms: u64, bus: &mut VehicleBus) {
        if bus.is_standby_suspended() {
            return;
        }
        self.elapsed_ms = self.elapsed_ms.saturating_add(delta_ms);
        let t_sec = (self.elapsed_ms as f64) / 1000.0;

        // 模拟 D 挡城市巡航平滑车速曲线（25.0 ~ 65.0 km/h）
        let speed = (45.0 + 20.0 * (t_sec * 0.35).sin()).clamp(0.0, 120.0);
        // 模拟电量 SOC 与纯电续航随行驶缓慢下降
        let soc = (88.0 - (t_sec * 0.005)).clamp(15.0, 100.0);
        #[allow(clippy::cast_possible_truncation, clippy::cast_sign_loss)]
        let ev_range = ((soc / 100.0) * 510.0).round() as i32;
        // 模拟行车热胎带来的 242 ~ 248 kPa 胎压轻微抬升
        #[allow(clippy::cast_possible_truncation)]
        let warm_kpa = ((t_sec * 0.1).sin().abs() * 6.0).round() as i32;
        // 模拟座舱温度向空调设定温度 24.0℃ 平滑收敛
        let cabin_temp = 24.0 + 1.5 * (-t_sec * 0.05).exp();

        let _ = bus.ingest_raw_signal(BydFeatureId::GearboxLevel, 4, None, self.elapsed_ms);
        let _ = bus.ingest_raw_signal(
            BydFeatureId::VehicleSpeed,
            BYD_SENTINEL_TYPE_MISMATCH,
            Some((speed * 10.0).round() / 10.0),
            self.elapsed_ms,
        );
        let _ = bus.ingest_raw_signal(
            BydFeatureId::BatterySoc,
            BYD_SENTINEL_TYPE_MISMATCH,
            Some((soc * 10.0).round() / 10.0),
            self.elapsed_ms,
        );
        let _ = bus.ingest_raw_signal(BydFeatureId::EvRangeKm, ev_range, None, self.elapsed_ms);
        for (feature, base) in [
            (BydFeatureId::TirePressureFrontLeft, 242),
            (BydFeatureId::TirePressureFrontRight, 242),
            (BydFeatureId::TirePressureRearLeft, 244),
            (BydFeatureId::TirePressureRearRight, 244),
        ] {
            let _ = bus.ingest_raw_signal(feature, base + warm_kpa, None, self.elapsed_ms);
        }
        let _ = bus.ingest_raw_signal(
            BydFeatureId::CabinTemp,
            BYD_SENTINEL_TYPE_MISMATCH,
            Some((cabin_temp * 10.0).round() / 10.0),
            self.elapsed_ms,
        );
    }

    fn source_name(&self) -> &'static str {
        "MockVehicleEngine"
    }
}
