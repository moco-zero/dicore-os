//! 比亚迪特征总线脏值清洗防火墙与 `-10013` 双类型回退协议缓存器。
//!
//! 拦截并过滤三类典型哨兵脏值：
//! - `65535`：无效占位；
//! - `-10011`：当前车型未装配该硬件（自动缓存跳过后续反射）；
//! - `-10013`：信号不存在或 `getInt` 类型不匹配（自动回退 `getDouble` 并在成功后永久缓存浮点通道）。

use std::collections::HashMap;

use dicore_protocol::{BydFeatureId, DiCoreError, GearPosition, PowerMode, TurnSignalState};

use crate::source::RawBusProbe;

/// 比亚迪总线无效占位哨兵值（65535 / 0xFFFF）。
pub const BYD_SENTINEL_INVALID: i32 = 65535;
/// 比亚迪总线硬件未装配哨兵值（-10011）。
pub const BYD_SENTINEL_UNINSTALLED: i32 = -10011;
/// 比亚迪总线信号不存在或类型不匹配哨兵值（-10013，触发 `getDouble` 回退探测）。
pub const BYD_SENTINEL_TYPE_MISMATCH: i32 = -10013;

/// 针对单个特征码探测后缓存的真实读取策略。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CachedSignalKind {
    /// 尚未完成首次有效探测。
    Unknown,
    /// 确认为整型通道，直接通过 `getInt` 读取。
    IntValue,
    /// 经 `-10013` 回退确认为浮点通道，后续直接通过 `getDouble` 读取。
    DoubleFallback,
    /// 经 `-10011` 确认为当前车型未装配该硬件，后续直接短路跳过探测。
    HardwareUninstalled,
}

/// 经清洗与物理量纲校验后的强类型纯净信号值。
#[derive(Debug, Clone, Copy, PartialEq)]
pub enum SanitizedValue {
    /// 纯净车速（km/h）。
    SpeedKmh(f64),
    /// 纯净挡位状态。
    Gear(GearPosition),
    /// 纯净电池 SOC（%）。
    SocPercent(f64),
    /// 纯净续航里程（km）。
    RangeKm(u32),
    /// 纯净胎压（kPa）。
    TirePressureKpa(u16),
    /// 纯净温度值（℃）。
    TemperatureC(f64),
    /// 纯净布尔开关量。
    Switch(bool),
    /// 纯净风量挡位（0 ~ 7）。
    FanLevel(u8),
    /// 纯净转向灯状态。
    TurnSignal(TurnSignalState),
    /// 纯净电源生命周期状态。
    Power(PowerMode),
    /// 舒适辅助控制回执确认。
    AssistAck,
}

/// 比亚迪特征信号脏值清洗与双类型回退缓存引擎。
#[derive(Debug, Default)]
pub struct BydSignalSanitizer {
    /// 每个特征码对应的探测缓存类型表。
    type_cache: HashMap<BydFeatureId, CachedSignalKind>,
    /// 累计拦截丢弃的脏值次数统计。
    dropped_dirty_count: u64,
}

impl BydSignalSanitizer {
    /// 创建全新的信号清洗器实例。
    pub fn new() -> Self {
        Self::default()
    }

    /// 查询指定特征当前缓存的读取通道类型。
    pub fn cached_kind(&self, feature: BydFeatureId) -> CachedSignalKind {
        self.type_cache
            .get(&feature)
            .copied()
            .unwrap_or(CachedSignalKind::Unknown)
    }

    /// 获取累计被防火墙拦截丢弃的脏值总数。
    pub fn dropped_dirty_count(&self) -> u64 {
        self.dropped_dirty_count
    }

    /// 通过底层 [`RawBusProbe`] 探测单个特征并产出纯净值（未装配硬件时返回 `Ok(None)`）。
    pub fn probe_clean_value(
        &mut self,
        probe: &dyn RawBusProbe,
        feature: BydFeatureId,
    ) -> Result<Option<SanitizedValue>, DiCoreError> {
        match self.cached_kind(feature) {
            CachedSignalKind::HardwareUninstalled => return Ok(None),
            CachedSignalKind::DoubleFallback => {
                return self
                    .sanitize_double(feature, probe.read_double(feature))
                    .map(Some);
            }
            CachedSignalKind::Unknown | CachedSignalKind::IntValue => {}
        }

        let raw_int = probe.read_int(feature);
        self.process_raw_pair(feature, raw_int, || probe.read_double(feature))
    }

    /// 清洗直接跨 FFI 注入的原始信号对。
    pub fn sanitize_direct_pair(
        &mut self,
        feature: BydFeatureId,
        raw_int: i32,
        double_fallback: Option<f64>,
    ) -> Result<Option<SanitizedValue>, DiCoreError> {
        if self.cached_kind(feature) == CachedSignalKind::HardwareUninstalled {
            return Ok(None);
        }
        if self.cached_kind(feature) == CachedSignalKind::DoubleFallback {
            if let Some(d) = double_fallback {
                return self.sanitize_double(feature, d).map(Some);
            }
        }
        self.process_raw_pair(feature, raw_int, || double_fallback.unwrap_or(f64::NAN))
    }

    fn process_raw_pair<F>(
        &mut self,
        feature: BydFeatureId,
        raw_int: i32,
        fallback_fn: F,
    ) -> Result<Option<SanitizedValue>, DiCoreError>
    where
        F: FnOnce() -> f64,
    {
        match raw_int {
            BYD_SENTINEL_INVALID => self.fail_dirty("SENTINEL_65535", feature, "无效占位值 65535"),
            BYD_SENTINEL_UNINSTALLED => {
                self.type_cache
                    .insert(feature, CachedSignalKind::HardwareUninstalled);
                self.fail_dirty(
                    "SENTINEL_MINUS_10011",
                    feature,
                    "当前车型未装配该硬件(-10011)",
                )
            }
            BYD_SENTINEL_TYPE_MISMATCH => {
                let clean = self.sanitize_double(feature, fallback_fn())?;
                self.type_cache
                    .insert(feature, CachedSignalKind::DoubleFallback);
                Ok(Some(clean))
            }
            v => {
                let clean = self.sanitize_int(feature, v)?;
                self.type_cache.insert(feature, CachedSignalKind::IntValue);
                Ok(Some(clean))
            }
        }
    }

    fn sanitize_int(
        &mut self,
        feature: BydFeatureId,
        val: i32,
    ) -> Result<SanitizedValue, DiCoreError> {
        match feature {
            BydFeatureId::VehicleSpeed if (0..=300).contains(&val) => {
                Ok(SanitizedValue::SpeedKmh(f64::from(val)))
            }
            BydFeatureId::GearboxLevel => match val {
                0 | 1 => Ok(SanitizedValue::Gear(GearPosition::Park)),
                2 => Ok(SanitizedValue::Gear(GearPosition::Reverse)),
                3 => Ok(SanitizedValue::Gear(GearPosition::Neutral)),
                4 => Ok(SanitizedValue::Gear(GearPosition::Drive)),
                5 => Ok(SanitizedValue::Gear(GearPosition::Sport)),
                _ => self.fail_range(feature, &format!("非法挡位枚举值 {val}")),
            },
            BydFeatureId::BatterySoc if (0..=100).contains(&val) => {
                Ok(SanitizedValue::SocPercent(f64::from(val)))
            }
            BydFeatureId::EvRangeKm if (0..=2_500).contains(&val) => {
                Ok(SanitizedValue::RangeKm(u32::try_from(val).unwrap_or(0)))
            }
            BydFeatureId::TotalRangeKm if (0..=3_500).contains(&val) => {
                Ok(SanitizedValue::RangeKm(u32::try_from(val).unwrap_or(0)))
            }
            BydFeatureId::TirePressureFrontLeft
            | BydFeatureId::TirePressureFrontRight
            | BydFeatureId::TirePressureRearLeft
            | BydFeatureId::TirePressureRearRight
                if (0..=550).contains(&val) =>
            {
                Ok(SanitizedValue::TirePressureKpa(
                    u16::try_from(val).unwrap_or(0),
                ))
            }
            BydFeatureId::CabinTemp | BydFeatureId::OutsideTemp if (-55..=85).contains(&val) => {
                Ok(SanitizedValue::TemperatureC(f64::from(val)))
            }
            BydFeatureId::AcTargetTemp if (15..=33).contains(&val) => {
                Ok(SanitizedValue::TemperatureC(f64::from(val)))
            }
            BydFeatureId::AcFanLevel if (0..=7).contains(&val) => {
                Ok(SanitizedValue::FanLevel(u8::try_from(val).unwrap_or(0)))
            }
            BydFeatureId::AcPowerSwitch
            | BydFeatureId::AcAutoMode
            | BydFeatureId::DoorFrontLeft
            | BydFeatureId::DoorFrontRight
            | BydFeatureId::DoorRearLeft
            | BydFeatureId::DoorRearRight
            | BydFeatureId::TrunkDoor
            | BydFeatureId::HoodDoor => match val {
                0 => Ok(SanitizedValue::Switch(false)),
                1 => Ok(SanitizedValue::Switch(true)),
                _ => self.fail_range(feature, &format!("布尔状态收到非法值 {val}")),
            },
            BydFeatureId::TurnIndicator => match val {
                0 => Ok(SanitizedValue::TurnSignal(TurnSignalState::Off)),
                1 | 2 => Ok(SanitizedValue::TurnSignal(TurnSignalState::Left)),
                3 | 4 => Ok(SanitizedValue::TurnSignal(TurnSignalState::Right)),
                6 => Ok(SanitizedValue::TurnSignal(TurnSignalState::Hazard)),
                _ => self.fail_range(feature, &format!("未知转向灯脉冲值 {val}")),
            },
            BydFeatureId::PowerLifecycle => match val {
                0 => Ok(SanitizedValue::Power(PowerMode::Off)),
                1 => Ok(SanitizedValue::Power(PowerMode::Acc)),
                2 => Ok(SanitizedValue::Power(PowerMode::On)),
                3 => Ok(SanitizedValue::Power(PowerMode::StrSleep)),
                _ => self.fail_range(feature, &format!("未知电源状态值 {val}")),
            },
            BydFeatureId::AvmBlindSpotTrigger
            | BydFeatureId::SeatVentilationLevel
            | BydFeatureId::MediaDuckVolume => Ok(SanitizedValue::AssistAck),
            _ => self.fail_range(feature, &format!("整型物理区间越界 {val}")),
        }
    }

    fn sanitize_double(
        &mut self,
        feature: BydFeatureId,
        val: f64,
    ) -> Result<SanitizedValue, DiCoreError> {
        if !val.is_finite()
            || (val - 65535.0).abs() < 1e-3
            || (val + 10011.0).abs() < 1e-3
            || (val + 10013.0).abs() < 1e-3
        {
            return self.fail_range(feature, &format!("非有限浮点数或浮点哨兵脏值 {val}"));
        }

        match feature {
            BydFeatureId::VehicleSpeed if (0.0..=300.0).contains(&val) => {
                Ok(SanitizedValue::SpeedKmh(val))
            }
            BydFeatureId::BatterySoc if (0.0..=100.0).contains(&val) => {
                Ok(SanitizedValue::SocPercent(val))
            }
            BydFeatureId::CabinTemp | BydFeatureId::OutsideTemp
                if (-55.0..=85.0).contains(&val) =>
            {
                Ok(SanitizedValue::TemperatureC(val))
            }
            BydFeatureId::AcTargetTemp if (15.0..=33.0).contains(&val) => {
                Ok(SanitizedValue::TemperatureC(val))
            }
            BydFeatureId::TirePressureFrontLeft
            | BydFeatureId::TirePressureFrontRight
            | BydFeatureId::TirePressureRearLeft
            | BydFeatureId::TirePressureRearRight => {
                let kpa_f = if (0.5..=5.5).contains(&val) {
                    (val * 100.0).round()
                } else {
                    val.round()
                };
                if !(0.0..=550.0).contains(&kpa_f) {
                    return self.fail_range(feature, &format!("浮点胎压越界 {kpa_f} kPa"));
                }
                #[allow(clippy::cast_possible_truncation, clippy::cast_sign_loss)]
                Ok(SanitizedValue::TirePressureKpa(kpa_f as u16))
            }
            _ => self.fail_range(feature, &format!("浮点数值越界或不支持浮点回退 {val}")),
        }
    }

    fn fail_dirty<T>(
        &mut self,
        code: &str,
        feature: BydFeatureId,
        msg: &str,
    ) -> Result<T, DiCoreError> {
        self.dropped_dirty_count = self.dropped_dirty_count.saturating_add(1);
        Err(DiCoreError::DirtySignal {
            code: code.to_string(),
            reason: format!("{:?}: {msg}", feature),
        })
    }

    fn fail_range<T>(&mut self, feature: BydFeatureId, msg: &str) -> Result<T, DiCoreError> {
        self.fail_dirty("OUT_OF_PHYSICAL_RANGE", feature, msg)
    }
}
