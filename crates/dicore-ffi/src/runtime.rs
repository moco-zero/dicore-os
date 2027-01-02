//! DiCore 微内核运行时单例总协调器：统一托管车况总线、SimCar 仿真、插件管理、7 域网关、核心配置/KV 与 Studio 状态。

use std::env;
use std::path::PathBuf;
use std::sync::{Mutex, OnceLock};

use dicore_auto::{AutomationConfig, AutomationEngine, Clock, SystemClock};
use dicore_bus::{
    FeatureIndex, MockVehicleEngine, SessionTripMeter, SignalSource, SimCar, VehicleBus,
    DEFAULT_THROTTLE_WINDOW_MS,
};
use dicore_config::{HostConfigStore, KvStore, StudioModelStore};
use dicore_plugin::{CapabilityGateway, PluginManager, PluginManifest, StudioDiagnostics};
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
    #[serde(default = "default_throttle_ms")]
    pub throttle_window_ms: u64,
    /// 是否默认启用离线模拟车况源（真车 `bydSdkAvailable == false` 时为 `true`）。
    #[serde(default = "default_true")]
    pub use_mock_source: bool,
    /// Android 宿主私有数据根目录（`Context.getFilesDir()`），用于绑定持久化 `sim_car.json`、`plugins/`、配置与 KV。
    #[serde(default)]
    pub files_dir: Option<String>,
    /// 可选联动规则阈值配置。
    #[serde(default)]
    pub automation: AutomationConfig,
}

fn default_throttle_ms() -> u64 {
    DEFAULT_THROTTLE_WINDOW_MS
}

fn default_true() -> bool {
    true
}

impl Default for KernelInitOptions {
    fn default() -> Self {
        Self {
            throttle_window_ms: DEFAULT_THROTTLE_WINDOW_MS,
            use_mock_source: true,
            files_dir: None,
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

/// DiCore v2.0 微内核运行时总协调器。
pub struct DiCoreRuntime {
    pub(crate) bus: VehicleBus,
    pub(crate) mock_engine: MockVehicleEngine,
    pub(crate) use_mock_source: bool,
    pub(crate) sim_car: SimCar,
    pub(crate) feature_index: FeatureIndex,
    pub(crate) trip_meter: SessionTripMeter,
    pub(crate) auto_engine: AutomationEngine,
    pub(crate) gateway: CapabilityGateway,
    pub(crate) plugin_manager: PluginManager,
    pub(crate) diagnostics: StudioDiagnostics,
    pub(crate) core_config: HostConfigStore,
    pub(crate) kv_store: KvStore,
    pub(crate) studio_model: StudioModelStore,
    pub(crate) last_pushed_telemetry: Option<dicore_protocol::TelemetrySnapshot>,
    pub(crate) last_pushed_peripheral_sig: String,
    pending_actions: Vec<AutoAction>,
    sys_clock: SystemClock,
}

impl Default for DiCoreRuntime {
    fn default() -> Self {
        Self::new()
    }
}

impl DiCoreRuntime {
    /// 创建具备 14 个核心内置插件默认授权与默认车况状态的微内核运行时实例。
    pub fn new() -> Self {
        let sys_clock = SystemClock;
        let boot_ms = sys_clock.now_ms();
        let default_plugins_dir = env::temp_dir().join("dicore_runtime_plugins");
        let feature_index = FeatureIndex::with_builtin_catalog();
        let mut sim_car = SimCar::new();
        sim_car.snapshot_mut().feature_count = feature_index.len();
        sim_car.snapshot_mut().trip_id = boot_ms.to_string();

        Self {
            bus: VehicleBus::new(DEFAULT_THROTTLE_WINDOW_MS),
            mock_engine: MockVehicleEngine::new(),
            use_mock_source: true,
            sim_car,
            feature_index,
            trip_meter: SessionTripMeter::new(boot_ms),
            auto_engine: AutomationEngine::new(),
            gateway: CapabilityGateway::with_builtin_cards(),
            plugin_manager: PluginManager::new(default_plugins_dir),
            diagnostics: StudioDiagnostics::new(),
            core_config: HostConfigStore::new(),
            kv_store: KvStore::new(),
            studio_model: StudioModelStore::new(),
            last_pushed_telemetry: None,
            last_pushed_peripheral_sig: String::new(),
            pending_actions: Vec::new(),
            sys_clock,
        }
    }

    /// 使用配置参数重置并初始化微内核，同时绑定宿主持久化目录（若提供 `files_dir`）。
    pub fn init_with_options(&mut self, opts: KernelInitOptions) -> serde_json::Value {
        let boot_ms = self.now_system_ms();
        self.bus = VehicleBus::new(opts.throttle_window_ms);
        self.mock_engine = MockVehicleEngine::new();
        self.use_mock_source = opts.use_mock_source;
        self.auto_engine = AutomationEngine::with_config(opts.automation);
        self.gateway = CapabilityGateway::with_builtin_cards();
        self.trip_meter = SessionTripMeter::new(boot_ms);
        self.last_pushed_telemetry = None;
        self.last_pushed_peripheral_sig.clear();
        self.pending_actions.clear();
        // 真车模式下先彻底重置为全新内存快照，绝不混入上次仿真遗留的 sim_car.json 存档
        self.sim_car = SimCar::new();

        if let Some(ref raw_dir) = opts.files_dir {
            let trimmed = raw_dir.trim();
            if !trimmed.is_empty() {
                self.bind_files_dir(PathBuf::from(trimmed));
            }
        }
        let real_car_mode = !self.use_mock_source;
        self.sim_car
            .snapshot_mut()
            .configure_hardware_mode(real_car_mode);
        self.sim_car.snapshot_mut().feature_count = self.feature_index.len();
        self.sim_car.snapshot_mut().trip_id = boot_ms.to_string();

        serde_json::json!({
            "protocol_version": DICORE_PROTOCOL_VERSION,
            "use_mock_source": self.use_mock_source,
            "registered_plugins": self.gateway.registered_count(),
            "feature_count": self.feature_index.len(),
        })
    }

    /// 将微内核下属全部持久化存储统一挂载至指定根目录（如 Android `<filesDir>`；仅模拟态挂载 `sim_car.json`）。
    pub fn bind_files_dir(&mut self, root: PathBuf) {
        if self.use_mock_source {
            self.sim_car.set_storage_path(root.join("sim_car.json"));
        } else {
            self.sim_car = SimCar::new();
        }
        self.plugin_manager = PluginManager::new(root.join("plugins"));
        self.gateway
            .set_overrides_storage_path(root.join("plugin_permissions.json"));
        self.core_config
            .set_storage_path(root.join("core_config.json"));
        self.kv_store.set_storage_path(root.join("kv_store.json"));
        self.studio_model
            .set_storage_path(root.join("studio_model.json"));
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

    /// 推进模拟车况源与联动引擎，返回合并事件帧。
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
