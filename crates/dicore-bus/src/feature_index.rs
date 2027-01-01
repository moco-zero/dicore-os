//! `BYDAutoFeatureIds` 全量特征索引与 `bydSearchFids` 多关键词 `|` 搜索引擎。

use dicore_protocol::FeatureEntry;

/// 预置比亚迪车机核心常用 `BYDAutoFeatureIds` 特征目录（离线模拟态开箱可搜，真车反射后可全量注入 2860+ 项）。
const BUILTIN_BYD_FEATURES: &[(&str, i32)] = &[
    ("SPEED_AUTO_SPEED", 0x1001_0001),
    ("GEARBOX_AUTO_MODE_TYPE", 0x1002_0001),
    ("STATISTIC_ELEC_PERCENTAGE", 0x1003_0001),
    ("STATISTIC_ELEC_DRIVING_RANGE", 0x1003_0002),
    ("STATISTIC_FUEL_DRIVING_RANGE", 0x1003_0003),
    ("STATISTIC_FUEL_PERCENTAGE", 0x1003_0004),
    ("STATISTIC_TOTAL_MILEAGE", 0x1003_0010),
    ("STATISTIC_MILEAGE_HEV", 0x1003_0011),
    ("STATISTIC_MILEAGE_EV", 0x1003_0012),
    ("STATISTIC_TOTAL_ELEC_CONSUMPTION", 0x1003_0020),
    ("STATISTIC_TOTAL_FUEL_CONSUMPTION", 0x1003_0021),
    ("STATISTIC_TOTAL_ELEC_CON_PHM", 0x1003_0022),
    ("STATISTIC_TOTAL_FUEL_CON_PHM", 0x1003_0023),
    ("STATISTIC_LAST_ELEC_CON_PHM", 0x1003_0024),
    ("STATISTIC_LAST_FUEL_CON_PHM", 0x1003_0025),
    ("TYRE_PRESSURE_VALUE_LEFT_FRONT", 0x1004_0001),
    ("TYRE_PRESSURE_VALUE_RIGHT_FRONT", 0x1004_0002),
    ("TYRE_PRESSURE_VALUE_LEFT_REAR", 0x1004_0003),
    ("TYRE_PRESSURE_VALUE_RIGHT_REAR", 0x1004_0004),
    ("AC_POWER_STATE", 0x1DE0_0001),
    ("AC_POWER_STATE_SET", 0x1DE0_0002),
    ("AC_TEMP_MAIN", 0x1DE0_0003),
    ("AC_TEMP_MAIN_SET", 0x1DE0_0004),
    ("AC_TEMP_DEPUTY", 0x1DE0_0005),
    ("AC_TEMP_DEPUTY_SET", 0x1DE0_0006),
    ("AC_WIND_LEVEL", 0x1DE0_0007),
    ("AC_WIND_LEVEL_SET", 0x1DE0_0008),
    ("AC_WIND_MODE", 0x1DE0_0009),
    ("AC_WIND_MODE_SET", 0x1DE0_000A),
    ("AC_COMPRESSOR_MODE", 0x1DE0_000B),
    ("AC_COMPRESSOR_MODE_SET", 0x1DE0_000C),
    ("AC_CYCLE_MODE", 0x1DE0_000D),
    ("AC_CYCLE_MODE_SET", 0x1DE0_000E),
    ("AC_TEMP_INSIDE", 0x1DE0_0010),
    ("AC_TEMP_OUT", 0x1DE0_0011),
    ("AC_DEFROST_FRONT_STATE", 0x1DE0_001A),
    ("AC_DEFROST_FRONT_STATE_SET", 0x1DE0_001B),
    ("AC_DEFROST_REAR_STATE", 0x1DE0_001C),
    ("AC_DEFROST_REAR_STATE_SET", 0x1DE0_001D),
    ("AC_CTRL_SOURCE_SET", 0x1DE0_0040),
    ("SET_DRIVER_SEAT_HEATING_STATE", 0x4E30_0010),
    ("SET_DRIVER_SEAT_HEATING_STATE_SET", 0x4E30_0011),
    ("SET_DRIVER_SEAT_VENTILATING_STATE", 0x4E30_0012),
    ("SET_DRIVER_SEAT_VENTILATING_STATE_SET", 0x4E30_0013),
    ("SET_PASSENGER_SEAT_HEATING_STATE", 0x4E30_0014),
    ("SET_PASSENGER_SEAT_HEATING_STATE_SET", 0x4E30_0015),
    ("SET_PASSENGER_SEAT_VENTILATING_STATE", 0x4E30_0016),
    ("SET_PASSENGER_SEAT_VENTILATING_STATE_SET", 0x4E30_0017),
    ("SET_DR_ENERGY_FB", 0x4E30_0024),
    ("SET_DR_ENERGY_FB_SET", 0x4E30_0025),
    ("SET_DR_SOC_TARGET", 0x4E30_0037),
    ("SET_DR_SOC_TARGET_SET", 0x4E30_0038),
    ("CHARGING_SOC_SAVE_SWITCH", 0x2EA0_0007),
    ("CHARGING_SOC_SAVE_SWITCH_SET", 0x2EA0_0008),
    ("CHARGING_VTOL_DISCHARGE_SWITCH_SET", 0x2EA0_000B),
    ("ADAS_HMA_SWITCH_SET", 0x3850_0020),
    ("SET_CMD_HEADLAMP_HEIGHT_LEVEL", 0x4310_0023),
    ("SET_CMD_HEADLAMP_HEIGHT_LEVEL_SET", 0x4310_0024),
    ("LIGHT_LOW_BEAM_LIGHT", 0x4310_0010),
    ("LIGHT_DAY_RUNNING_LIGHT_AUTO_STATE", 0x4310_0045),
    ("LIGHT_DAY_RUNNING_LIGHT_AUTO_STATE_SET", 0x4310_0046),
    ("BODYWORK_STEERING_WHEEL_ANGEL", 0x1005_0080),
    ("BODYWORK_WINDOW_LEFT_FRONT_PERCENT", 0x1005_0021),
    ("BODYWORK_WINDOW_RIGHT_FRONT_PERCENT", 0x1005_0022),
    ("BODYWORK_WINDOW_LEFT_REAR_PERCENT", 0x1005_0023),
    ("BODYWORK_WINDOW_RIGHT_REAR_PERCENT", 0x1005_0024),
    ("INSTRUMENT_DD_LEFT_FRONT_DOOR_STATE", 0x1005_0011),
    ("INSTRUMENT_DD_RIGHT_FRONT_DOOR_STATE", 0x1005_0012),
    ("INSTRUMENT_DD_LEFT_REAR_DOOR_STATE", 0x1005_0013),
    ("INSTRUMENT_DD_RIGHT_REAR_DOOR_STATE", 0x1005_0014),
    ("INSTRUMENT_MAINTENANCE_MILEAGE", 0x1007_0031),
    ("INSTRUMENT_MAINTENANCE_TIME", 0x1007_0032),
    ("INSTRUMENT_2IN1_CURRENT_JOURNEY_DRIVE_MILEAGE", 0x1007_0040),
    ("ENGINE_SPEED", 0x1002_0010),
    ("ENGINE_FRONT_MOTOR_SPEED", 0x1002_0012),
    ("ENGINE_REAR_MOTOR_SPEED", 0x1002_0013),
    ("WIPER_FRONT_WIPER_LEVEL", 0x1017_0001),
    ("WIPER_AREA_FRONT_STATE", 0x1017_0002),
    ("SAFETY_BELT_COMMAND_AREA_MAIN", 0x1012_0001),
    ("SENSOR_AUTO_SLOPE", 0x1013_0001),
];

/// 比亚迪 `BYDAutoFeatureIds` 高性能内存索引器。
#[derive(Debug, Clone)]
pub struct FeatureIndex {
    /// 保序特征表 `(大写名称, 原始名称, 有符号特征 ID)`。
    entries: Vec<(String, String, i32)>,
}

impl Default for FeatureIndex {
    fn default() -> Self {
        Self::with_builtin_catalog()
    }
}

impl FeatureIndex {
    /// 创建包含内置常用特征目录的索引实例。
    pub fn with_builtin_catalog() -> Self {
        let entries = BUILTIN_BYD_FEATURES
            .iter()
            .map(|(name, id)| (name.to_ascii_uppercase(), (*name).to_string(), *id))
            .collect();
        Self { entries }
    }

    /// 批量加载真车反射扫描到的全量 2860+ 项 `BYDAutoFeatureIds`。
    pub fn load_reflected_catalog(&mut self, pairs: Vec<(String, i32)>) {
        if pairs.is_empty() {
            return;
        }
        self.entries = pairs
            .into_iter()
            .map(|(name, id)| (name.to_ascii_uppercase(), name, id))
            .collect();
    }

    /// 返回当前索引中的特征总条数。
    pub fn len(&self) -> usize {
        self.entries.len()
    }

    /// 判断索引是否为空。
    pub fn is_empty(&self) -> bool {
        self.entries.is_empty()
    }

    /// 将特征常量名、十六进制字符串（`"0x..."`）或十进制字符串解析为有符号 32 位 `fid`。
    pub fn resolve_id(&self, key_or_hex: &str) -> Option<i32> {
        let trimmed = key_or_hex.trim();
        if trimmed.is_empty() {
            return None;
        }
        if let Some(hex) = trimmed
            .strip_prefix("0x")
            .or_else(|| trimmed.strip_prefix("0X"))
        {
            if let Ok(parsed_u64) = u64::from_str_radix(hex, 16) {
                #[allow(clippy::cast_possible_truncation, clippy::cast_possible_wrap)]
                return Some(parsed_u64 as u32 as i32);
            }
            return None;
        }
        if let Ok(dec) = trimmed.parse::<i32>() {
            return Some(dec);
        }
        let upper = trimmed.to_ascii_uppercase();
        self.entries
            .iter()
            .find(|(up, _, _)| up == &upper)
            .map(|(_, _, id)| *id)
    }

    /// 支持 `|` 多关键词或逻辑的 `bydSearchFids(keyword, limit)` 检索（`limit` 钳位 `10..=200`）。
    pub fn search_fids(&self, keyword: &str, limit: usize) -> Vec<FeatureEntry> {
        let cap = limit.clamp(10, 200);
        let kw = keyword.trim().to_ascii_uppercase();
        let tokens: Vec<&str> = if kw.is_empty() {
            Vec::new()
        } else {
            kw.split('|').filter(|p| !p.is_empty()).collect()
        };

        let mut results = Vec::with_capacity(cap.min(self.entries.len()));
        for (upper_name, orig_name, id) in &self.entries {
            let matched = tokens.is_empty() || tokens.iter().any(|tok| upper_name.contains(tok));
            if matched {
                #[allow(clippy::cast_sign_loss)]
                let hex = format!("0x{:x}", *id as u32);
                results.push(FeatureEntry {
                    key: orig_name.clone(),
                    hex,
                    id: *id,
                });
                if results.len() >= cap {
                    break;
                }
            }
        }
        results
    }
}
