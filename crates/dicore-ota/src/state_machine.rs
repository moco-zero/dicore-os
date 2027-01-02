//! 纯确定性主动在线升级（OTA）六态状态机与驻车 `P` 挡行车安全门禁联锁。

use dicore_protocol::DiCoreError;
use serde::{Deserialize, Serialize};

use crate::manifest::{OtaManifestEvaluation, OtaPackageAsset, OtaPackageVariant};

/// 驻车态允许执行覆盖安装的最大车速阈值（`km/h`，超过 `0.1 km/h` 立即判定为车辆移动阻断安装）。
pub const MAX_PARKED_SPEED_KMH: f64 = 0.1;

/// 驻车 `P` 挡安装安全门禁判定枚举。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum OtaInstallGateState {
    /// 已处于 `P` 挡或静止驻车态（`speed == 0`），放行覆盖安装。
    ReadyToInstall,
    /// 当前处于 `D / R / N` 等非驻车挡位或车速 `> 0.1 km/h`，暂缓安装等待挂入 `P` 挡。
    WaitingParkGear,
}

impl OtaInstallGateState {
    /// 返回状态标识字符串。
    pub fn as_str(self) -> &'static str {
        match self {
            Self::ReadyToInstall => "ReadyToInstall",
            Self::WaitingParkGear => "WaitingParkGear",
        }
    }
}

/// 驻车 `P` 挡安全门禁校验结果（含放行标记、规范化挡位、车速与面向车主展示的中文原因）。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct OtaParkGateDecision {
    /// 当前是否允许立即触发 APK 覆盖安装。
    pub allowed: bool,
    /// 门禁状态枚举（`ReadyToInstall` | `WaitingParkGear`）。
    pub state: OtaInstallGateState,
    /// 对应前端状态面板阶段标识（`"ready_to_install"` | `"waiting_park_gear"`）。
    pub phase: String,
    /// 规范化挡位字符串（如 `"P"`、`"D"`、`"R"`、`"N"`）。
    pub gear: String,
    /// 当前核验车速（`km/h`）。
    pub speed_kmh: f64,
    /// 中文提示或拦截说明。
    pub reason: String,
}

/// 纯函数校验驻车 `P` 挡安全门禁：
/// - 当挡位为 `D / R / N`（及 `S / M` 行车挡）或 `speed_kmh > 0.1`（含负数/`NaN` 异常值）时严禁安装，
///   返回 [`OtaInstallGateState::WaitingParkGear`] 及中文原因；
/// - 当处于 `P` 挡（或无挡位总线的静止驻车态）且 `0.0 <= speed_kmh <= 0.1` 时放行安装。
pub fn evaluate_park_gear_gate(raw_gear: &str, speed_kmh: f64) -> OtaParkGateDecision {
    let trimmed = raw_gear.trim().to_ascii_uppercase();
    let norm_gear = if trimmed.is_empty() || trimmed == "--" || trimmed == "UNKNOWN" {
        "P".to_string()
    } else {
        trimmed.clone()
    };

    let is_non_park_gear = matches!(
        trimmed.as_str(),
        "D" | "R" | "N" | "S" | "M" | "DRIVE" | "REVERSE" | "NEUTRAL"
    ) || (!trimmed.is_empty()
        && trimmed != "P"
        && trimmed != "PARK"
        && trimmed != "--"
        && trimmed != "UNKNOWN");

    let speed_unsafe = !speed_kmh.is_finite() || !(0.0..=MAX_PARKED_SPEED_KMH).contains(&speed_kmh);

    if is_non_park_gear || speed_unsafe {
        let display_speed = if speed_kmh.is_finite() && speed_kmh >= 0.0 {
            speed_kmh
        } else {
            0.0
        };
        let reason = if is_non_park_gear && speed_unsafe {
            format!(
                "当前处于 {} 挡且车速 {:.1} km/h，行车途中暂缓安装以防中断导航，挂入 P 挡停稳后自动解锁",
                trimmed, display_speed
            )
        } else if is_non_park_gear {
            format!(
                "当前处于 {} 挡未挂入驻车挡，行车途中暂缓安装以防中断导航，挂入 P 挡后自动解锁",
                trimmed
            )
        } else {
            format!(
                "检测到车辆移动（车速 {:.1} km/h > 0.1 km/h），为保障行车安全已暂缓安装，停稳挂入 P 挡后自动解锁",
                display_speed
            )
        };
        return OtaParkGateDecision {
            allowed: false,
            state: OtaInstallGateState::WaitingParkGear,
            phase: "waiting_park_gear".to_string(),
            gear: if trimmed.is_empty() {
                "UNKNOWN".to_string()
            } else {
                trimmed
            },
            speed_kmh: display_speed,
            reason,
        };
    }

    OtaParkGateDecision {
        allowed: true,
        state: OtaInstallGateState::ReadyToInstall,
        phase: "ready_to_install".to_string(),
        gear: if norm_gear == "PARK" {
            "P".to_string()
        } else {
            norm_gear
        },
        speed_kmh,
        reason: "P 挡驻车静止安全校验通过，保留全部桌面配置与插件数据即可覆盖升级".to_string(),
    }
}

/// 面向设置页「关于」三卡片面板的确定性 OTA 升级阶段枚举。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum OtaPhase {
    /// 初始待命态（尚未发起网络检查，零自动联网）。
    Idle,
    /// 用户主动点击「检查更新」正在请求并验签清单。
    Checking,
    /// 已检查确认当前版本即为最新。
    UpToDate,
    /// 发现更高版本的合法签名升级包，等待用户确认下载。
    UpdateAvailable,
    /// 正在后台断点续传下载安装包。
    Downloading,
    /// 下载完成正在执行大小、SHA-256 与包签名三重核验。
    Verifying,
    /// 升级包已三重校验就绪，但当前处于 `D/R/N` 挡或车速 `> 0.1 km/h` 行车保护锁死态。
    WaitingParkGear,
    /// 升级包已校验就绪且处于 `P` 挡静止态，允许立即安装。
    ReadyToInstall,
    /// 正在调起系统安装器或 `UID 2000` 静默覆盖安装。
    Installing,
    /// 网络、签名、防降级、证书不一致或校验异常态。
    Error,
}

impl OtaPhase {
    /// 返回与前端 `ota.state` 严格对应的阶段标识字符串。
    pub fn as_str(self) -> &'static str {
        match self {
            Self::Idle => "idle",
            Self::Checking => "checking",
            Self::UpToDate => "up_to_date",
            Self::UpdateAvailable => "update_available",
            Self::Downloading => "downloading",
            Self::Verifying => "verifying",
            Self::WaitingParkGear => "waiting_park_gear",
            Self::ReadyToInstall => "ready_to_install",
            Self::Installing => "installing",
            Self::Error => "error",
        }
    }
}

/// 纯确定性 OTA 升级状态机（不持有线程或网络句柄，100% 支持离线单元测试回放）。
#[derive(Debug, Clone)]
pub struct OtaStateMachine {
    phase: OtaPhase,
    evaluation: Option<OtaManifestEvaluation>,
    active_package: Option<OtaPackageAsset>,
    active_variant: Option<OtaPackageVariant>,
    downloaded_bytes: u64,
    total_bytes: u64,
    verified_apk_path: Option<String>,
    park_decision: Option<OtaParkGateDecision>,
    last_error: Option<String>,
}

impl Default for OtaStateMachine {
    fn default() -> Self {
        Self::new()
    }
}

impl OtaStateMachine {
    /// 创建初始待命态（`Idle`）升级状态机。
    pub fn new() -> Self {
        Self {
            phase: OtaPhase::Idle,
            evaluation: None,
            active_package: None,
            active_variant: None,
            downloaded_bytes: 0,
            total_bytes: 0,
            verified_apk_path: None,
            park_decision: None,
            last_error: None,
        }
    }

    /// 当前所处升级阶段。
    pub fn phase(&self) -> OtaPhase {
        self.phase
    }

    /// 最近一次错误描述（若处于 `Error` 态）。
    pub fn last_error(&self) -> Option<&str> {
        self.last_error.as_deref()
    }

    /// 当前下载进度百分比（`0..=100`）。
    pub fn progress_percent(&self) -> u8 {
        if self.total_bytes == 0 {
            return 0;
        }
        let pct = (self.downloaded_bytes.saturating_mul(100)) / self.total_bytes;
        pct.min(100) as u8
    }

    /// 用户手动点击「检查更新」进入 `Checking` 阶段。
    pub fn begin_check(&mut self) {
        self.phase = OtaPhase::Checking;
        self.last_error = None;
    }

    /// 应用已验签清单评估结果，流转至 `UpToDate` 或 `UpdateAvailable`。
    pub fn apply_evaluation(&mut self, eval: OtaManifestEvaluation) {
        self.last_error = None;
        self.verified_apk_path = None;
        self.downloaded_bytes = 0;
        self.total_bytes = eval.selected_package.size;
        self.active_variant = Some(eval.selected_variant);
        self.active_package = Some(eval.selected_package.clone());
        self.phase = if eval.has_update {
            OtaPhase::UpdateAvailable
        } else {
            OtaPhase::UpToDate
        };
        self.evaluation = Some(eval);
    }

    /// 用户点击「立即下载更新」进入 `Downloading` 阶段。
    pub fn begin_download(
        &mut self,
        variant: OtaPackageVariant,
        resumed_bytes: u64,
    ) -> Result<OtaPackageAsset, DiCoreError> {
        let Some(ref eval) = self.evaluation else {
            return Err(DiCoreError::Conflict {
                reason: "尚未完成升级清单检查，无法启动下载".to_string(),
            });
        };
        if !eval.has_update {
            return Err(DiCoreError::Conflict {
                reason: "当前已是最新版本，无需下载升级包".to_string(),
            });
        }
        let pkg = eval.manifest.package_for_variant(variant).clone();
        self.active_variant = Some(variant);
        self.active_package = Some(pkg.clone());
        self.total_bytes = pkg.size;
        self.downloaded_bytes = resumed_bytes.min(pkg.size);
        self.verified_apk_path = None;
        self.last_error = None;
        self.phase = OtaPhase::Downloading;
        Ok(pkg)
    }

    /// 更新实时分块下载字节进度。
    pub fn update_download_progress(&mut self, downloaded_bytes: u64, total_bytes: u64) {
        if self.phase == OtaPhase::Downloading {
            if total_bytes > 0 {
                self.total_bytes = total_bytes;
            }
            self.downloaded_bytes = downloaded_bytes.min(self.total_bytes.max(downloaded_bytes));
        }
    }

    /// 用户主动取消下载，平滑退回 `UpdateAvailable`（或 `Idle`）。
    pub fn cancel_download(&mut self) {
        self.verified_apk_path = None;
        self.downloaded_bytes = 0;
        self.last_error = None;
        self.phase = match self.evaluation {
            Some(ref ev) if ev.has_update => OtaPhase::UpdateAvailable,
            _ => OtaPhase::Idle,
        };
    }

    /// 下载流结束进入 `Verifying` 三重校验阶段。
    pub fn begin_verifying(&mut self) {
        self.downloaded_bytes = self.total_bytes;
        self.phase = OtaPhase::Verifying;
    }

    /// 安装包通过 SHA-256 与签名证书核验后，立即结合当前挡位与车速落入 `WaitingParkGear` 或 `ReadyToInstall`。
    pub fn mark_package_verified(
        &mut self,
        apk_path: impl Into<String>,
        gear: &str,
        speed_kmh: f64,
    ) -> OtaParkGateDecision {
        self.verified_apk_path = Some(apk_path.into());
        self.last_error = None;
        let decision = evaluate_park_gear_gate(gear, speed_kmh);
        self.phase = if decision.allowed {
            OtaPhase::ReadyToInstall
        } else {
            OtaPhase::WaitingParkGear
        };
        self.park_decision = Some(decision.clone());
        decision
    }

    /// 实时响应 `car.telemetry` 挡位与车速变化：在已校验待装态下实现 `D/R/N <-> P` 秒级自动加锁与解锁。
    pub fn on_vehicle_telemetry(
        &mut self,
        gear: &str,
        speed_kmh: f64,
    ) -> Option<OtaParkGateDecision> {
        self.verified_apk_path.as_ref()?;
        if !matches!(
            self.phase,
            OtaPhase::WaitingParkGear | OtaPhase::ReadyToInstall
        ) {
            return None;
        }
        let decision = evaluate_park_gear_gate(gear, speed_kmh);
        self.phase = if decision.allowed {
            OtaPhase::ReadyToInstall
        } else {
            OtaPhase::WaitingParkGear
        };
        self.park_decision = Some(decision.clone());
        Some(decision)
    }

    /// 点击执行安装前的最终驻车门禁复核：若处于行车态则立即锁回 `WaitingParkGear` 并拒绝安装。
    pub fn confirm_install_gate(
        &mut self,
        gear: &str,
        speed_kmh: f64,
    ) -> Result<String, OtaParkGateDecision> {
        let Some(ref path) = self.verified_apk_path else {
            return Err(OtaParkGateDecision {
                allowed: false,
                state: OtaInstallGateState::WaitingParkGear,
                phase: "error".to_string(),
                gear: gear.trim().to_string(),
                speed_kmh,
                reason: "升级安装包尚未完成校验，请先下载并校验安装包".to_string(),
            });
        };
        let decision = evaluate_park_gear_gate(gear, speed_kmh);
        self.park_decision = Some(decision.clone());
        if !decision.allowed {
            self.phase = OtaPhase::WaitingParkGear;
            return Err(decision);
        }
        self.phase = OtaPhase::Installing;
        Ok(path.clone())
    }

    /// 记录异常原因并切入 `Error` 态。
    pub fn fail(&mut self, reason: impl Into<String>) {
        self.phase = OtaPhase::Error;
        self.last_error = Some(reason.into());
    }
}

#[cfg(test)]
#[path = "ota_tests.rs"]
mod ota_tests;
