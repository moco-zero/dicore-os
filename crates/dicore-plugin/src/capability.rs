//! 7 大细粒度插件能力权限域枚举与控制指令映射契约。

use dicore_protocol::{ControlCommand, DiCoreError};
use serde::{Deserialize, Serialize};

/// DiCore 7 大正交插件能力权限域枚举。
#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash, Serialize, Deserialize)]
pub enum CapabilityDomain {
    /// 只读访问清洗后的比亚迪车况状态树（`byd.read`）。
    BydRead,
    /// 写入白名单允许的座舱舒适域特征（`byd.write`）。
    BydWrite,
    /// 访问行程数据库与能耗统计数据提供者（`car.provider`）。
    CarProvider,
    /// 系统级桌面交互、媒体歌词同步与音量辅助控制（`sys.control`）。
    SysControl,
    /// 受限本机 ADB 诊断与特权自愈命令（`sys.shell`）。
    SysShell,
    /// 局域网投屏发现与外部网络资源访问（`net.access`）。
    NetAccess,
    /// 插件生命周期管理与热重载控制（`plugin.manage`）。
    PluginManage,
}

/// 全部 7 个标准权限域常量数组（用于正交权限矩阵全覆盖校验）。
pub const ALL_CAPABILITY_DOMAINS: [CapabilityDomain; 7] = [
    CapabilityDomain::BydRead,
    CapabilityDomain::BydWrite,
    CapabilityDomain::CarProvider,
    CapabilityDomain::SysControl,
    CapabilityDomain::SysShell,
    CapabilityDomain::NetAccess,
    CapabilityDomain::PluginManage,
];

impl CapabilityDomain {
    /// 返回该权限域在插件清单与错误审计中的标准点分字符串标识。
    pub fn as_str(self) -> &'static str {
        match self {
            Self::BydRead => "byd.read",
            Self::BydWrite => "byd.write",
            Self::CarProvider => "car.provider",
            Self::SysControl => "sys.control",
            Self::SysShell => "sys.shell",
            Self::NetAccess => "net.access",
            Self::PluginManage => "plugin.manage",
        }
    }

    /// 将清单声明的权限字符串严格解析为强类型权限域（拒绝未知域与底盘危险域）。
    pub fn parse_strict(raw: &str) -> Result<Self, DiCoreError> {
        match raw.trim().to_ascii_lowercase().as_str() {
            "byd.read" => Ok(Self::BydRead),
            "byd.write" => Ok(Self::BydWrite),
            "car.provider" => Ok(Self::CarProvider),
            "sys.control" => Ok(Self::SysControl),
            "sys.shell" => Ok(Self::SysShell),
            "net.access" => Ok(Self::NetAccess),
            "plugin.manage" => Ok(Self::PluginManage),
            other => Err(DiCoreError::InvalidPayload {
                reason: format!("非法或禁止开放的插件权限域声明: '{other}'"),
            }),
        }
    }

    /// 返回面向设置页权限分发矩阵的短中文标签。
    pub fn label(self) -> &'static str {
        match self {
            Self::BydRead => "读车况",
            Self::BydWrite => "控车写",
            Self::CarProvider => "原车数据",
            Self::SysControl => "系统控制",
            Self::SysShell => "特权Shell",
            Self::NetAccess => "联网AI",
            Self::PluginManage => "插件管理",
        }
    }

    /// 返回面向设置页权限分发矩阵的详细中文说明。
    pub fn description(self) -> &'static str {
        match self {
            Self::BydRead => "读取遥测与 Shizuku 比亚迪全量 FeatureId",
            Self::BydWrite => "执行空调/灯光/座椅等车控及底层 FeatureId 写入",
            Self::CarProvider => "通过框架只读查询车机 ContentProvider 与系统属性",
            Self::SysControl => "按键注入(息屏/亮屏)、读写系统 Settings 与应用拉起",
            Self::SysShell => "通过框架 Shizuku / 本机 ADB (UID 2000) 执行命令",
            Self::NetAccess => "使用宿主 HTTP、实时搜索与大模型对话接口（密钥不出宿主）",
            Self::PluginManage => "安装、修改、启停其他插件及调整权限分发",
        }
    }

    /// 返回权限域风险等级（`"low"` | `"medium"` | `"high"`）。
    pub fn risk(self) -> &'static str {
        match self {
            Self::BydRead | Self::CarProvider | Self::NetAccess => "low",
            Self::BydWrite | Self::SysControl => "medium",
            Self::SysShell | Self::PluginManage => "high",
        }
    }
}

/// 计算执行指定 [`ControlCommand`] 所需的唯一权限域。
pub fn required_domain_for_command(cmd: &ControlCommand) -> CapabilityDomain {
    match cmd {
        ControlCommand::ReadVehicleSnapshot => CapabilityDomain::BydRead,
        ControlCommand::WriteBydFeature { .. } => CapabilityDomain::BydWrite,
        ControlCommand::QueryTripSummary => CapabilityDomain::CarProvider,
        ControlCommand::SyncMediaTrack { .. } => CapabilityDomain::SysControl,
        ControlCommand::RunPrivilegedDiag { .. } => CapabilityDomain::SysShell,
        ControlCommand::FetchNetworkResource { .. } => CapabilityDomain::NetAccess,
        ControlCommand::ReloadPlugin { .. } => CapabilityDomain::PluginManage,
    }
}
