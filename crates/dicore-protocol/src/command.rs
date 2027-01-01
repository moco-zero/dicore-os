//! 自动化联动输出动作与跨层控车/系统指令契约。

use serde::{Deserialize, Serialize};

use crate::vehicle::MediaTrackState;

/// 360 盲区侧视影像开启方向。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum BlindSpotSide {
    /// 左侧盲区侧视画面。
    Left,
    /// 右侧盲区侧视画面。
    Right,
}

/// 360 盲区侧视影像自动解除原因。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum BlindSpotCloseReason {
    /// 转向灯连续熄灭超过防抖保持窗口（正常转向结束）。
    TurnSignalEnded,
    /// 实时车速超过安全阈值（如 > 35 km/h 强制退出浮窗）。
    SpeedExceededThreshold,
    /// 挂入 P 挡或进入 STR 休眠态。
    VehicleParkedOrSleeping,
}

/// 媒体音量自动临时压低触发原因。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum VolumeDuckReason {
    /// 挂入 R 倒车挡，压低音乐以便听清倒车雷达提示音。
    ReverseGearEngaged,
    /// 车门或后备厢开启，执行开门迎宾/安全降音。
    DoorOpened,
}

/// 自动化状态机输出的确定性联动动作契约。
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub enum AutoAction {
    /// 触发低速转向 360 盲区侧视浮窗。
    OpenBlindSpotCamera {
        /// 盲区摄像头朝向。
        side: BlindSpotSide,
    },
    /// 关闭低速转向 360 盲区侧视浮窗。
    CloseBlindSpotCamera {
        /// 关闭触发原因。
        reason: BlindSpotCloseReason,
    },
    /// 临时压低媒体音量至指定百分比。
    DuckMediaVolume {
        /// 目标音量百分比（0 ~ 100）。
        target_percent: u8,
        /// 压低原因。
        reason: VolumeDuckReason,
    },
    /// 恢复压低前的常规媒体音量。
    RestoreMediaVolume,
    /// 高温座舱自动调整主驾座椅通风挡位。
    SetSeatVentilation {
        /// 目标通风挡位（0 ~ 3）。
        level: u8,
    },
    /// 整车进入 STR 浅休眠，通知宿主立即冻结 UI 帧循环与后台轮询。
    EnterLowPowerStandby,
}

/// 上层卡片或插件发起的受权限网关管控的控制指令契约。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub enum ControlCommand {
    /// 读取当前清洗后的车况快照（需 `byd.read` 权限域）。
    ReadVehicleSnapshot,
    /// 写入舒适域车控特征整型值（需 `byd.write` 权限域且通过安全白名单校验）。
    WriteBydFeature {
        /// 目标特征 32 位编码。
        feature_code: u32,
        /// 待写入目标值。
        target_value: i32,
    },
    /// 查询行程与能耗数据提供者（需 `car.provider` 权限域）。
    QueryTripSummary,
    /// 同步媒体播放卡片歌词或触发桌面级系统控制（需 `sys.control` 权限域）。
    SyncMediaTrack {
        /// 最新曲目与歌词负载。
        track: MediaTrackState,
    },
    /// 执行受限本机 ADB 诊断命令（需 `sys.shell` 权限域）。
    RunPrivilegedDiag {
        /// 诊断子命令标签。
        subcommand: String,
    },
    /// 发起局域网投屏发现或天气网络请求（需 `net.access` 权限域）。
    FetchNetworkResource {
        /// 目标端点标识。
        endpoint: String,
    },
    /// 热重载或管理已安装插件状态（需 `plugin.manage` 权限域）。
    ReloadPlugin {
        /// 目标插件 ID。
        target_plugin_id: String,
    },
}
