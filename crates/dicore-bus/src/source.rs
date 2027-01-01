//! 车况信号源与底层双类型反射探针抽象 Trait 定义。

use dicore_protocol::BydFeatureId;

use crate::throttler::VehicleBus;

/// 底层原始 `BYDAutoDeviceManager` 反射双类型读取抽象 Trait。
pub trait RawBusProbe {
    /// 调用底层 `getInt(deviceType, featureId)` 获取原始整型返回值。
    fn read_int(&self, feature: BydFeatureId) -> i32;

    /// 调用底层 `getDouble(deviceType, featureId)` 获取原始浮点返回值。
    fn read_double(&self, feature: BydFeatureId) -> f64;
}

/// 统一车况数据源抽象 Trait（支持真车反射源与离线 `MockVehicleEngine` 无缝切换）。
pub trait SignalSource: Send {
    /// 推进一个采样周期并将清洗后的有效车况写入总线。
    fn sample_tick(&mut self, delta_ms: u64, bus: &mut VehicleBus);

    /// 返回当前信号源标识名称。
    fn source_name(&self) -> &'static str;
}
