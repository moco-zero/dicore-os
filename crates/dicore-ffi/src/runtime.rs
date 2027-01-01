//! DiCore 微内核运行时单例协调器：串联车况总线、模拟源、联动状态机与 7 域插件权限网关。

use std::sync::{Mutex, OnceLock};

use dicore_auto::{AutomationConfig, AutomationEngine, Clock, SystemClock};
use dicore_bus::{MockVehicleEngine, SignalSource, VehicleBus, DEFAULT_THROTTLE_WINDOW_MS};
use dicore_plugin::{CapabilityGateway, PluginManifest};
use dicore_protocol::{
    AutoAction, BydFeatureId, ControlCommand, DiCoreError, KernelEvent, DICORE_PROTOCOL_VERSION,
};
use serde::{Deserialize, Serialize};

use crate::guard::run_guarded_json;

/// 全局线程安全微内核单例实例。
static GLOBAL_RUNTIME: OnceLock<Mutex<DiCoreRuntime>> = OnceLock::new();

/// 访问全局微内核单例（即使曾发生异常也能通过 `into_inner` 自愈恢复，绝不二次 Panic）。
pub fn with_global_runtime<R, F: FnOnce(&mut DiCoreRuntime) -> R>(f: F) -> R {
    let mutex = GLOBAL_RUNTIME.get_or_init(|| Mutex::new(DiCoreRuntime::new()));
    let mut guard = match mutex.lock() {
        Ok(g) => g,
        Err(poisoned) => poisoned.into_inner(),
    };
    f(&mut guard)
}

/// 微内核初始化配置参数（由 Android 宿主 `nativeInit` 传入 JSON）。
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct KernelInitOptions {
    /// 增量状态推送时间窗（ms，默认 60ms）。
    pub throttle_window_ms: u64,
    /// 是否默认启用离线 `MockVehicleEngine` 模拟车况源。
    pub use_mock_source: bool,
    /// 可选联动规则阈值配置。
    #[serde(default)]
    pub automation: AutomationConfig,
}

impl Default for KernelInitOptions {
    fn default() -> Self {
        Self {
            throttle_window_ms: DEFAULT_THROTTLE_WINDOW_MS,
            use_mock_source: true,
            automation: AutomationConfig::default(),
        }
    }
}

/// 跨 FFI 插件指令请求信封。
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PluginCommandEnvelope {
    /// 发起调用的插件 ID。
    pub plugin_id: String,
    /// 请求执行的控制指令。
    pub command: ControlCommand,
}

/// DiCore 微内核运行时总协调器。
pub struct DiCoreRuntime {
    /// 车况信号清洗与增量节流总线。
    bus: VehicleBus,
    /// 非比亚迪环境无缝接管的离线模拟车况源。
    mock_engine: MockVehicleEngine,
    /// 当前是否处于模拟车况源驱动模式。
    use_mock_source: bool,
    /// 条件联动状态机引擎。
    auto_engine: AutomationEngine,
    /// 7 域细粒度插件能力权限网关。
    gateway: CapabilityGateway,
    /// 暂存尚未被宿主拉取的自动化联动动作队列。
    pending_actions: Vec<AutoAction>,
    /// 生产环境默认系统时钟。
    sys_clock: SystemClock,
}

impl Default for DiCoreRuntime {
    fn default() -> Self {
        Self::new()
    }
}

impl DiCoreRuntime {
    /// 创建具备内置卡片权限的微内核运行时实例。
    pub fn new() -> Self {
        Self {
            bus: VehicleBus::new(DEFAULT_THROTTLE_WINDOW_MS),
            mock_engine: MockVehicleEngine::new(),
            use_mock_source: true,
            auto_engine: AutomationEngine::new(),
            gateway: CapabilityGateway::with_builtin_cards(),
            pending_actions: Vec::new(),
            sys_clock: SystemClock,
        }
    }

    /// 使用配置参数重置并初始化微内核。
    pub fn init_with_options(&mut self, opts: KernelInitOptions) -> serde_json::Value {
        self.bus = VehicleBus::new(opts.throttle_window_ms);
        self.mock_engine = MockVehicleEngine::new();
        self.use_mock_source = opts.use_mock_source;
        self.auto_engine = AutomationEngine::with_config(opts.automation);
        self.gateway = CapabilityGateway::with_builtin_cards();
        self.pending_actions.clear();
        serde_json::json!({
            "protocol_version": DICORE_PROTOCOL_VERSION,
            "use_mock_source": self.use_mock_source,
            "registered_plugins": self.gateway.registered_count(),
        })
    }

    /// 动态注册第三方或扩展插件清单。
    pub fn register_plugin(&mut self, manifest: PluginManifest) -> Result<(), DiCoreError> {
        self.gateway.register_plugin(manifest)
    }

    /// 启动或暂停遥测轮询（切入后台或息屏时挂起，确保静止待机 CPU `< 1%`）。
    pub fn set_telemetry_active(&mut self, active: bool) -> bool {
        self.bus.set_standby_suspended(!active);
        !self.bus.is_standby_suspended()
    }

    /// 注入一条原始比亚迪总线信号，并自动推进条件联动状态机。
    pub fn inject_raw_signal_at(
        &mut self,
        feature_code: u32,
        raw_int: i32,
        double_fallback: Option<f64>,
        now_ms: u64,
    ) -> Result<Vec<AutoAction>, DiCoreError> {
        let feature =
            BydFeatureId::from_code(feature_code).ok_or_else(|| DiCoreError::InvalidPayload {
                reason: format!("未知的总线遥测特征编码: {feature_code:#010x}"),
            })?;
        let _ = self
            .bus
            .ingest_raw_signal(feature, raw_int, double_fallback, now_ms)?;
        let actions = self.auto_engine.evaluate_at(self.bus.state(), now_ms);
        self.pending_actions.extend(actions.clone());
        Ok(actions)
    }

    /// 推进模拟车况源（当 `use_mock_source == true` 时）与联动引擎，返回合并事件帧。
    pub fn tick_mock_and_auto(&mut self, delta_ms: u64, now_ms: u64) -> KernelEvent {
        if self.use_mock_source && !self.bus.is_standby_suspended() {
            self.mock_engine.sample_tick(delta_ms, &mut self.bus);
            let actions = self.auto_engine.evaluate_at(self.bus.state(), now_ms);
            self.pending_actions.extend(actions);
        }
        self.poll_event_at(now_ms)
    }

    /// 执行经 7 域权限网关与底盘防火墙校验的插件控制指令（带 `catch_unwind` JSON 保护）。
    pub fn execute_plugin_command_guarded(&mut self, request_json: &str, now_ms: u64) -> String {
        run_guarded_json(|| self.execute_plugin_command_raw(request_json, now_ms))
    }

    /// 执行经 7 域权限网关校验的插件指令。
    pub fn execute_plugin_command_raw(
        &mut self,
        request_json: &str,
        now_ms: u64,
    ) -> Result<serde_json::Value, DiCoreError> {
        let req: PluginCommandEnvelope =
            serde_json::from_str(request_json).map_err(|e| DiCoreError::InvalidPayload {
                reason: format!("插件请求 JSON 解析失败: {e}"),
            })?;

        let domain = self.gateway.authorize(&req.plugin_id, &req.command)?;
        match req.command {
            ControlCommand::ReadVehicleSnapshot => Ok(serde_json::json!({
                "granted_domain": domain.as_str(),
                "vehicle": self.bus.state(),
            })),
            ControlCommand::WriteBydFeature {
                feature_code,
                target_value,
            } => {
                if let Some(fid) = BydFeatureId::from_code(feature_code) {
                    let _ = self.bus.ingest_raw_signal(fid, target_value, None, now_ms);
                }
                Ok(serde_json::json!({
                    "granted_domain": domain.as_str(),
                    "written_feature": feature_code,
                    "value": target_value,
                }))
            }
            ControlCommand::SyncMediaTrack { track } => {
                let updated = self.bus.update_media_track(track, now_ms);
                Ok(serde_json::json!({
                    "granted_domain": domain.as_str(),
                    "media_updated": updated,
                }))
            }
            _ => Ok(serde_json::json!({
                "granted_domain": domain.as_str(),
                "accepted": true,
            })),
        }
    }

    /// 在指定时间戳拉取合并增量状态快照与暂存联动动作队列。
    pub fn poll_event_at(&mut self, now_ms: u64) -> KernelEvent {
        let state_diff = self.bus.poll_coalesced_diff(now_ms);
        let actions = std::mem::take(&mut self.pending_actions);
        KernelEvent {
            state_diff,
            actions,
            standby_suspended: self.bus.is_standby_suspended(),
        }
    }

    /// 获取当前生产系统时间戳（ms）。
    pub fn now_system_ms(&self) -> u64 {
        self.sys_clock.now_ms()
    }

    /// 获取当前车辆实时状态树只读引用（供集成测试断言）。
    pub fn current_vehicle_state(&self) -> &dicore_protocol::VehicleState {
        self.bus.state()
    }

    /// 查询当前总线是否已处于低功耗待机挂起状态。
    pub fn is_standby_suspended(&self) -> bool {
        self.bus.is_standby_suspended()
    }
}
