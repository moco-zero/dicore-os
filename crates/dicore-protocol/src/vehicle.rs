//! 车辆核心领域状态模型定义（车速、挡位、SOC、续航、胎压、温控、转向灯、车门与媒体状态）。

use serde::{Deserialize, Serialize};

/// 车辆变速箱挡位状态。
#[derive(Debug, Default, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum GearPosition {
    /// P 驻车挡。
    #[default]
    Park,
    /// R 倒车挡。
    Reverse,
    /// N 空挡。
    Neutral,
    /// D 前进挡。
    Drive,
    /// S 运动挡。
    Sport,
    /// 未知过渡状态。
    Unknown,
}

/// 转向灯及双闪脉冲语义状态。
#[derive(Debug, Default, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum TurnSignalState {
    /// 转向灯关闭（对应总线值 0）。
    #[default]
    Off,
    /// 左转向灯脉冲点亮（对应比亚迪总线值 2 或通用值 1）。
    Left,
    /// 右转向灯脉冲点亮（对应比亚迪总线值 4 或通用值 3）。
    Right,
    /// 双闪危险报警灯点亮（对应比亚迪总线值 6）。
    Hazard,
}

/// 整车电源生命周期及 STR 休眠状态。
#[derive(Debug, Default, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum PowerMode {
    /// 整车下电熄火。
    Off,
    /// ACC 附件供电模式。
    Acc,
    /// OK / ON 正常上电行驶模式。
    #[default]
    On,
    /// STR（Suspend-To-RAM）浅休眠待机模式（触发桌面零待机功耗挂起）。
    StrSleep,
}

/// 四轮胎压实时监测状态（单位：kPa）。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub struct TirePressureState {
    /// 左前轮胎压（kPa）。
    pub front_left_kpa: u16,
    /// 右前轮胎压（kPa）。
    pub front_right_kpa: u16,
    /// 左后轮胎压（kPa）。
    pub rear_left_kpa: u16,
    /// 右后轮胎压（kPa）。
    pub rear_right_kpa: u16,
}

impl Default for TirePressureState {
    fn default() -> Self {
        Self {
            front_left_kpa: 240,
            front_right_kpa: 240,
            rear_left_kpa: 240,
            rear_right_kpa: 240,
        }
    }
}

/// 车载空调子系统运行状态。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct AcState {
    /// 空调总电源开关。
    pub power_on: bool,
    /// 主驾设定目标温度（℃）。
    pub target_temp_c: f64,
    /// 鼓风机风量挡位（0 ~ 7 挡）。
    pub fan_level: u8,
    /// AUTO 自动恒温模式开关。
    pub auto_mode: bool,
}

impl Default for AcState {
    fn default() -> Self {
        Self {
            power_on: true,
            target_temp_c: 24.0,
            fan_level: 2,
            auto_mode: true,
        }
    }
}

/// 四门及前后舱盖开闭状态（`true` 表示开启未闭合）。
#[derive(Debug, Default, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub struct DoorHoodState {
    /// 主驾（左前）车门是否开启。
    pub front_left_open: bool,
    /// 副驾（右前）车门是否开启。
    pub front_right_open: bool,
    /// 左后车门是否开启。
    pub rear_left_open: bool,
    /// 右后车门是否开启。
    pub rear_right_open: bool,
    /// 后备厢尾门是否开启。
    pub trunk_open: bool,
    /// 前机舱盖是否开启。
    pub hood_open: bool,
}

impl DoorHoodState {
    /// 判断全车是否存在任意车门、后备厢或前机舱盖未关闭。
    pub fn any_open(&self) -> bool {
        self.front_left_open
            || self.front_right_open
            || self.rear_left_open
            || self.rear_right_open
            || self.trunk_open
            || self.hood_open
    }
}

/// 桌面右侧媒体卡片曲目与同步歌词状态。
#[derive(Debug, Default, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct MediaTrackState {
    /// 歌曲标题（支持多语种字符与 Emoji）。
    pub title: String,
    /// 艺术家/歌手名称。
    pub artist: String,
    /// 当前滚动同步歌词行。
    pub current_lyric: String,
    /// 是否正在播放。
    pub playing: bool,
}

/// DiCore 核心全量车况状态树。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct VehicleState {
    /// 实时车速（km/h，合法物理区间 0.0 ~ 300.0）。
    pub speed_kmh: f64,
    /// 当前变速箱挡位。
    pub gear: GearPosition,
    /// 动力电池剩余电量 SOC（%，合法物理区间 0.0 ~ 100.0）。
    pub soc_percent: f64,
    /// 纯电剩余续航里程（km）。
    pub ev_range_km: u32,
    /// 综合剩余续航里程（km）。
    pub total_range_km: u32,
    /// 四轮胎压状态（kPa）。
    pub tire_pressure: TirePressureState,
    /// 车内实测温度（℃）。
    pub cabin_temp_c: f64,
    /// 车外环境温度（℃）。
    pub outside_temp_c: f64,
    /// 空调运行状态。
    pub ac_state: AcState,
    /// 左右转向灯及双闪脉冲状态。
    pub turn_signal: TurnSignalState,
    /// 四门与舱盖开闭状态。
    pub doors: DoorHoodState,
    /// 整车电源生命周期状态。
    pub power_mode: PowerMode,
    /// 当前媒体曲目与实时歌词状态。
    pub media: MediaTrackState,
    /// 最近一次状态变更的逻辑毫秒时间戳。
    pub timestamp_ms: u64,
}

impl Default for VehicleState {
    fn default() -> Self {
        Self {
            speed_kmh: 0.0,
            gear: GearPosition::Park,
            soc_percent: 85.0,
            ev_range_km: 420,
            total_range_km: 1050,
            tire_pressure: TirePressureState::default(),
            cabin_temp_c: 25.0,
            outside_temp_c: 26.0,
            ac_state: AcState::default(),
            turn_signal: TurnSignalState::Off,
            doors: DoorHoodState::default(),
            power_mode: PowerMode::On,
            media: MediaTrackState::default(),
            timestamp_ms: 0,
        }
    }
}
