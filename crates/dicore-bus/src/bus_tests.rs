//! `dicore-bus` L1 确定性单元测试集（脏值注入、`-10013` 双类型回退、时间窗合并节流与模拟源）。

use std::cell::Cell;

use dicore_protocol::{BydFeatureId, GearPosition};

use crate::mock_engine::MockVehicleEngine;
use crate::sanitizer::{
    CachedSignalKind, BYD_SENTINEL_INVALID, BYD_SENTINEL_TYPE_MISMATCH, BYD_SENTINEL_UNINSTALLED,
};
use crate::source::{RawBusProbe, SignalSource};
use crate::throttler::VehicleBus;

/// 用于记录底层反射调用次数并模拟哨兵返回值的假探针。
struct FakeProbe {
    int_calls: Cell<u32>,
    double_calls: Cell<u32>,
    int_ret: i32,
    double_ret: f64,
}

impl RawBusProbe for FakeProbe {
    fn read_int(&self, _feature: BydFeatureId) -> i32 {
        self.int_calls.set(self.int_calls.get() + 1);
        self.int_ret
    }

    fn read_double(&self, _feature: BydFeatureId) -> f64 {
        self.double_calls.set(self.double_calls.get() + 1);
        self.double_ret
    }
}

#[test]
fn test_l1_dirty_sentinels_and_extreme_values_rejected_without_pollution() {
    let mut bus = VehicleBus::default();
    let baseline = bus.state().clone();

    // 1. 注入 65535 无效占位哨兵
    assert!(bus
        .ingest_raw_signal(BydFeatureId::VehicleSpeed, BYD_SENTINEL_INVALID, None, 10)
        .is_err());
    assert!(bus
        .ingest_raw_signal(
            BydFeatureId::TirePressureFrontLeft,
            BYD_SENTINEL_INVALID,
            None,
            15
        )
        .is_err());

    // 2. 注入 -10011 硬件未装配哨兵，并验证后续调用直接命中缓存短路
    let probe = FakeProbe {
        int_calls: Cell::new(0),
        double_calls: Cell::new(0),
        int_ret: BYD_SENTINEL_UNINSTALLED,
        double_ret: 0.0,
    };
    assert!(bus
        .probe_from_hardware(&probe, BydFeatureId::HoodDoor, 20)
        .is_err());
    assert_eq!(
        bus.sanitizer().cached_kind(BydFeatureId::HoodDoor),
        CachedSignalKind::HardwareUninstalled
    );
    assert_eq!(
        bus.probe_from_hardware(&probe, BydFeatureId::HoodDoor, 30),
        Ok(false)
    );
    assert_eq!(probe.int_calls.get(), 1);

    // 3. 注入 NaN、Infinity 及越界车速/SOC/胎压
    for bad_double in [f64::NAN, f64::INFINITY, -65535.0, 65535.0] {
        assert!(bus
            .ingest_raw_signal(
                BydFeatureId::VehicleSpeed,
                BYD_SENTINEL_TYPE_MISMATCH,
                Some(bad_double),
                40
            )
            .is_err());
    }
    assert!(bus
        .ingest_raw_signal(BydFeatureId::VehicleSpeed, -10, None, 50)
        .is_err());
    assert!(bus
        .ingest_raw_signal(BydFeatureId::VehicleSpeed, 450, None, 55)
        .is_err());
    assert!(bus
        .ingest_raw_signal(BydFeatureId::BatterySoc, 120, None, 60)
        .is_err());
    assert!(bus
        .ingest_raw_signal(BydFeatureId::TirePressureRearLeft, 800, None, 65)
        .is_err());

    // 断言状态树完全无污染且 Diff 输出为空
    assert_eq!(bus.state(), &baseline);
    assert!(bus.poll_coalesced_diff(100).is_none());
    assert!(bus.sanitizer().dropped_dirty_count() >= 9);
}

#[test]
fn test_l1_minus10013_double_fallback_and_type_cache() {
    let mut bus = VehicleBus::default();
    let probe = FakeProbe {
        int_calls: Cell::new(0),
        double_calls: Cell::new(0),
        int_ret: BYD_SENTINEL_TYPE_MISMATCH,
        double_ret: 64.5,
    };

    // 第一次读取：read_int 返回 -10013 -> 自动回退 read_double 并缓存 DoubleFallback
    assert_eq!(
        bus.probe_from_hardware(&probe, BydFeatureId::VehicleSpeed, 100),
        Ok(true)
    );
    assert!((bus.state().speed_kmh - 64.5).abs() < 1e-4);
    assert_eq!(probe.int_calls.get(), 1);
    assert_eq!(probe.double_calls.get(), 1);
    assert_eq!(
        bus.sanitizer().cached_kind(BydFeatureId::VehicleSpeed),
        CachedSignalKind::DoubleFallback
    );

    // 第二次读取：直接走缓存的 getDouble，不再调用 getInt
    assert_eq!(
        bus.probe_from_hardware(&probe, BydFeatureId::VehicleSpeed, 160),
        Ok(true)
    );
    assert_eq!(probe.int_calls.get(), 1);
    assert_eq!(probe.double_calls.get(), 2);
}

#[test]
fn test_l1_coalesced_diff_throttling_and_standby_suspend() {
    let mut bus = VehicleBus::new(60);
    assert!(bus.poll_coalesced_diff(1_000).is_none());

    // t=1000ms：首次更新车速并推送基线
    let _ = bus.ingest_raw_signal(BydFeatureId::VehicleSpeed, 25, None, 1_000);
    assert!(bus.poll_coalesced_diff(1_000).is_some());

    // 60ms 窗口内连续跳变：1015ms、1030ms、1045ms 均不提前推送
    for (ts, spd, tp) in [(1_015, 30, 241), (1_030, 35, 244), (1_045, 40, 246)] {
        let _ = bus.ingest_raw_signal(BydFeatureId::VehicleSpeed, spd, None, ts);
        let _ = bus.ingest_raw_signal(BydFeatureId::TirePressureFrontLeft, tp, None, ts);
        assert!(bus.poll_coalesced_diff(ts).is_none());
    }

    // t=1060ms 到达窗口：合并产出单条快照
    let diff = bus.poll_coalesced_diff(1_060);
    assert!(diff.is_some());
    if let Some(d) = diff {
        assert_eq!(d.speed_kmh, Some(40.0));
        assert_eq!(d.tire_pressure.map(|t| t.front_left_kpa), Some(246));
        assert!(d.gear.is_none());
    }

    // 无状态变化时推进时间，零冗余推送
    assert!(bus.poll_coalesced_diff(1_200).is_none());

    // 收到 STR 休眠信号后立即挂起遥测
    let _ = bus.ingest_raw_signal(BydFeatureId::VehicleSpeed, 0, None, 1_300);
    let _ = bus.ingest_raw_signal(BydFeatureId::PowerLifecycle, 3, None, 1_300);
    assert!(bus.is_standby_suspended());
    assert!(bus.poll_coalesced_diff(1_500).is_none());
}

#[test]
fn test_l1_mock_engine_produces_valid_driving_telemetry() {
    let mut bus = VehicleBus::new(60);
    let mut mock = MockVehicleEngine::new();
    assert_eq!(mock.source_name(), "MockVehicleEngine");

    mock.sample_tick(400, &mut bus);
    assert_eq!(bus.state().gear, GearPosition::Drive);
    assert!(bus.state().speed_kmh > 0.0 && bus.state().speed_kmh <= 120.0);
    assert!(bus.poll_coalesced_diff(400).is_some());
}
