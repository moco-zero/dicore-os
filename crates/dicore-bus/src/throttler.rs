//! 15~20Hz 时间窗合并增量节流器与车况信号总线总协调器。

use dicore_protocol::{
    BydFeatureId, DiCoreError, MediaTrackState, PowerMode, StateDiff, VehicleState,
};

use crate::sanitizer::BydSignalSanitizer;
use crate::source::RawBusProbe;
use crate::state_tree::VehicleStateTree;

/// 默认跨 JNI 增量推送节流时间窗口（60ms，约 16.6Hz，符合 50~66ms 性能红线）。
pub const DEFAULT_THROTTLE_WINDOW_MS: u64 = 60;

/// 增量 Diff 计算与时间窗合并节流器。
#[derive(Debug, Clone)]
pub struct CoalescedThrottler {
    /// 上一次向 UI 层成功推送的状态基线快照。
    last_emitted_state: VehicleState,
    /// 上一次发射增量快照的逻辑时间戳（ms）。
    last_emit_ms: Option<u64>,
    /// 最小推送合并时间窗口（ms）。
    window_ms: u64,
}

impl CoalescedThrottler {
    /// 以指定合并时间窗口与初始状态创建节流器。
    pub fn new(window_ms: u64, initial_state: VehicleState) -> Self {
        Self {
            last_emitted_state: initial_state,
            last_emit_ms: None,
            window_ms: window_ms.max(1),
        }
    }

    /// 检查时间窗口并对比当前状态树，仅在满窗且存在脏字段时产出合并 [`StateDiff`]。
    pub fn try_emit(&mut self, current: &VehicleState, now_ms: u64) -> Option<StateDiff> {
        if let Some(prev_ms) = self.last_emit_ms {
            if now_ms.saturating_sub(prev_ms) < self.window_ms {
                return None;
            }
        }
        let diff = StateDiff::between(&self.last_emitted_state, current, now_ms)?;
        self.last_emitted_state = current.clone();
        self.last_emit_ms = Some(now_ms);
        Some(diff)
    }
}

/// DiCore 车况信号总线：聚合信号清洗防火墙、实时状态树、合并节流器与零待机功耗挂起锁。
#[derive(Debug)]
pub struct VehicleBus {
    /// 脏值清洗与双类型回退缓存器。
    sanitizer: BydSignalSanitizer,
    /// 车辆实时全量状态树。
    tree: VehicleStateTree,
    /// 60ms 时间窗合并增量节流器。
    throttler: CoalescedThrottler,
    /// 零待机功耗挂起开关（切入后台、息屏或 STR 休眠时置为 `true`）。
    standby_suspended: bool,
}

impl Default for VehicleBus {
    fn default() -> Self {
        Self::new(DEFAULT_THROTTLE_WINDOW_MS)
    }
}

impl VehicleBus {
    /// 以指定增量合并窗口（ms）初始化车况总线。
    pub fn new(throttle_window_ms: u64) -> Self {
        let tree = VehicleStateTree::new();
        let throttler = CoalescedThrottler::new(throttle_window_ms, tree.snapshot().clone());
        Self {
            sanitizer: BydSignalSanitizer::new(),
            tree,
            throttler,
            standby_suspended: false,
        }
    }

    /// 获取当前最新车况状态树快照只读引用。
    pub fn state(&self) -> &VehicleState {
        self.tree.snapshot()
    }

    /// 获取内部信号清洗器只读引用。
    pub fn sanitizer(&self) -> &BydSignalSanitizer {
        &self.sanitizer
    }

    /// 查询总线当前是否处于零待机功耗挂起态。
    pub fn is_standby_suspended(&self) -> bool {
        self.standby_suspended
    }

    /// 显式切换遥测活跃/低功耗待机挂起状态。
    pub fn set_standby_suspended(&mut self, suspended: bool) {
        self.standby_suspended = suspended;
    }

    /// 更新媒体播放卡片曲目与实时歌词状态。
    pub fn update_media_track(&mut self, media: MediaTrackState, now_ms: u64) -> bool {
        self.tree.apply_media_track(media, now_ms)
    }

    /// 通过底层反射探针采集指定特征（自动执行 `-10011` 短路与 `-10013` 浮点回退）。
    pub fn probe_from_hardware(
        &mut self,
        probe: &dyn RawBusProbe,
        feature: BydFeatureId,
        now_ms: u64,
    ) -> Result<bool, DiCoreError> {
        let Some(clean) = self.sanitizer.probe_clean_value(probe, feature)? else {
            return Ok(false);
        };
        let _ = self.tree.apply_sanitized(feature, clean, now_ms);
        self.sync_power_standby(feature);
        Ok(true)
    }

    /// 直接注入一条原始特征观测值（支持 `-10013` 浮点回退值）。
    pub fn ingest_raw_signal(
        &mut self,
        feature: BydFeatureId,
        raw_int: i32,
        double_fallback: Option<f64>,
        now_ms: u64,
    ) -> Result<bool, DiCoreError> {
        let Some(clean) = self
            .sanitizer
            .sanitize_direct_pair(feature, raw_int, double_fallback)?
        else {
            return Ok(false);
        };
        let _ = self.tree.apply_sanitized(feature, clean, now_ms);
        self.sync_power_standby(feature);
        Ok(true)
    }

    /// 按时间窗合并策略拉取跨 JNI 增量状态快照（待机态、未满窗或无变更时均返回 `None`）。
    pub fn poll_coalesced_diff(&mut self, now_ms: u64) -> Option<StateDiff> {
        if self.standby_suspended {
            return None;
        }
        self.throttler.try_emit(self.tree.snapshot(), now_ms)
    }

    fn sync_power_standby(&mut self, feature: BydFeatureId) {
        if feature != BydFeatureId::PowerLifecycle {
            return;
        }
        match self.tree.snapshot().power_mode {
            PowerMode::StrSleep | PowerMode::Off => self.standby_suspended = true,
            PowerMode::On | PowerMode::Acc => self.standby_suspended = false,
        }
    }
}

#[cfg(test)]
#[path = "bus_tests.rs"]
mod tests;
