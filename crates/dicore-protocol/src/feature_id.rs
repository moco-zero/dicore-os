//! 比亚迪特征总线 `FeatureId` 编码表、安全域分类与底盘禁区常量定义。

use serde::{Deserialize, Serialize};

/// 底盘制动扭矩危险特征码常量（严禁写入，专用于验证安全防火墙硬拦截）。
pub const FORBIDDEN_FEATURE_BRAKE_TORQUE: u32 = 0x9001_0001;
/// 转向力矩危险特征码常量（严禁写入，专用于验证安全防火墙硬拦截）。
pub const FORBIDDEN_FEATURE_STEERING_TORQUE: u32 = 0x9002_0001;
/// 驱动电机动力请求危险特征码常量（严禁写入，专用于验证安全防火墙硬拦截）。
pub const FORBIDDEN_FEATURE_POWERTRAIN_REQUEST: u32 = 0x9003_0001;

/// 特征码安全访问等级分类。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum FeatureSafetyClass {
    /// 只读车况遥测信号（禁止写入）。
    TelemetryReadOnly,
    /// 白名单允许的座舱舒适域与桌面辅助写特征（空调、座椅通风、360 视图触发、音量压低）。
    ComfortWhitelistedWrite,
    /// 底盘制动、转向、动力系统及未知特征编码（硬件防火墙 100% 拒绝写入）。
    ForbiddenOrUnknown,
}

/// 比亚迪车况总线与座舱受控特征强类型编码枚举。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, PartialOrd, Ord, Serialize, Deserialize)]
#[repr(u32)]
pub enum BydFeatureId {
    /// 实时车速信号（km/h）。
    VehicleSpeed = 0x1001_0001,
    /// 变速箱挡位信号。
    GearboxLevel = 0x1002_0001,
    /// 动力电池剩余电量 SOC（%）。
    BatterySoc = 0x1003_0001,
    /// 纯电剩余续航里程（km）。
    EvRangeKm = 0x1003_0002,
    /// 综合剩余续航里程（km）。
    TotalRangeKm = 0x1003_0003,
    /// 左前轮胎压（kPa）。
    TirePressureFrontLeft = 0x1004_0001,
    /// 右前轮胎压（kPa）。
    TirePressureFrontRight = 0x1004_0002,
    /// 左后轮胎压（kPa）。
    TirePressureRearLeft = 0x1004_0003,
    /// 右后轮胎压（kPa）。
    TirePressureRearRight = 0x1004_0004,
    /// 车内实测温度（℃）。
    CabinTemp = 0x1005_0001,
    /// 车外环境温度（℃）。
    OutsideTemp = 0x1005_0002,
    /// 转向灯闪烁脉冲信号（0=关闭, 2=左脉冲, 4=右脉冲, 6=双闪）。
    TurnIndicator = 0x1006_0001,
    /// 主驾（左前）车门开闭状态。
    DoorFrontLeft = 0x1007_0001,
    /// 副驾（右前）车门开闭状态。
    DoorFrontRight = 0x1007_0002,
    /// 左后车门开闭状态。
    DoorRearLeft = 0x1007_0003,
    /// 右后车门开闭状态。
    DoorRearRight = 0x1007_0004,
    /// 后备厢尾门开闭状态。
    TrunkDoor = 0x1007_0005,
    /// 前机舱盖开闭状态。
    HoodDoor = 0x1007_0006,
    /// 整车电源生命周期及 STR 休眠信号（0=Off, 1=Acc, 2=On, 3=StrSleep）。
    PowerLifecycle = 0x1008_0001,
    /// 空调总电源开关（舒适域白名单可读写特征）。
    AcPowerSwitch = 0x2001_0001,
    /// 空调主驾设定目标温度（舒适域白名单可读写特征）。
    AcTargetTemp = 0x2001_0002,
    /// 空调鼓风机风量挡位（舒适域白名单可读写特征）。
    AcFanLevel = 0x2001_0003,
    /// 空调 AUTO 自动恒温模式（舒适域白名单可读写特征）。
    AcAutoMode = 0x2001_0004,
    /// 360 全景/侧视盲区影像触发开关（舒适辅助白名单写特征）。
    AvmBlindSpotTrigger = 0x2002_0001,
    /// 主驾座椅通风挡位调节（舒适域白名单写特征）。
    SeatVentilationLevel = 0x2002_0002,
    /// 媒体临时压低音量比例（桌面音频辅助白名单写特征）。
    MediaDuckVolume = 0x2003_0001,
}

impl BydFeatureId {
    /// 将原始 32 位特征编码安全解析为强类型枚举。
    pub fn from_code(code: u32) -> Option<Self> {
        match code {
            0x1001_0001 => Some(Self::VehicleSpeed),
            0x1002_0001 => Some(Self::GearboxLevel),
            0x1003_0001 => Some(Self::BatterySoc),
            0x1003_0002 => Some(Self::EvRangeKm),
            0x1003_0003 => Some(Self::TotalRangeKm),
            0x1004_0001 => Some(Self::TirePressureFrontLeft),
            0x1004_0002 => Some(Self::TirePressureFrontRight),
            0x1004_0003 => Some(Self::TirePressureRearLeft),
            0x1004_0004 => Some(Self::TirePressureRearRight),
            0x1005_0001 => Some(Self::CabinTemp),
            0x1005_0002 => Some(Self::OutsideTemp),
            0x1006_0001 => Some(Self::TurnIndicator),
            0x1007_0001 => Some(Self::DoorFrontLeft),
            0x1007_0002 => Some(Self::DoorFrontRight),
            0x1007_0003 => Some(Self::DoorRearLeft),
            0x1007_0004 => Some(Self::DoorRearRight),
            0x1007_0005 => Some(Self::TrunkDoor),
            0x1007_0006 => Some(Self::HoodDoor),
            0x1008_0001 => Some(Self::PowerLifecycle),
            0x2001_0001 => Some(Self::AcPowerSwitch),
            0x2001_0002 => Some(Self::AcTargetTemp),
            0x2001_0003 => Some(Self::AcFanLevel),
            0x2001_0004 => Some(Self::AcAutoMode),
            0x2002_0001 => Some(Self::AvmBlindSpotTrigger),
            0x2002_0002 => Some(Self::SeatVentilationLevel),
            0x2003_0001 => Some(Self::MediaDuckVolume),
            _ => None,
        }
    }

    /// 获取该枚举项对应的 32 位特征编码。
    pub fn code(self) -> u32 {
        self as u32
    }

    /// 判断当前特征是否属于白名单允许写入的舒适域辅助特征。
    pub fn is_whitelisted_writable(self) -> bool {
        matches!(
            self,
            Self::AcPowerSwitch
                | Self::AcTargetTemp
                | Self::AcFanLevel
                | Self::AcAutoMode
                | Self::AvmBlindSpotTrigger
                | Self::SeatVentilationLevel
                | Self::MediaDuckVolume
        )
    }
}

/// 对任意原始 32 位特征编码执行安全域分级审计。
pub fn classify_feature_code(code: u32) -> FeatureSafetyClass {
    match BydFeatureId::from_code(code) {
        Some(f) if f.is_whitelisted_writable() => FeatureSafetyClass::ComfortWhitelistedWrite,
        Some(_) => FeatureSafetyClass::TelemetryReadOnly,
        None => FeatureSafetyClass::ForbiddenOrUnknown,
    }
}
