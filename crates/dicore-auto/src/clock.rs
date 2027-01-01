//! 统一时间抽象 Trait（`Clock`），支持生产系统时钟与单测确定性毫秒级虚拟时钟。

use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{SystemTime, UNIX_EPOCH};

/// 毫秒时钟抽象 Trait，解耦操作系统时间以便在单测与剧本回放中精确推进时间戳。
pub trait Clock: Send + Sync {
    /// 获取当前单调或逻辑毫秒时间戳。
    fn now_ms(&self) -> u64;
}

/// 生产环境真实系统时钟实现。
#[derive(Debug, Default, Clone, Copy)]
pub struct SystemClock;

impl Clock for SystemClock {
    fn now_ms(&self) -> u64 {
        SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| u64::try_from(d.as_millis()).unwrap_or(u64::MAX))
            .unwrap_or(0)
    }
}

/// 面向单元测试与行车剧本回放的线程安全确定性虚拟时钟。
#[derive(Debug, Default)]
pub struct VirtualClock {
    /// 当前逻辑毫秒计数器。
    current_ms: AtomicU64,
}

impl VirtualClock {
    /// 以指定的初始毫秒时间创建虚拟时钟。
    pub fn new(initial_ms: u64) -> Self {
        Self {
            current_ms: AtomicU64::new(initial_ms),
        }
    }

    /// 向前推进指定的毫秒增量并返回最新时间戳。
    pub fn advance_ms(&self, delta_ms: u64) -> u64 {
        self.current_ms
            .fetch_add(delta_ms, Ordering::SeqCst)
            .saturating_add(delta_ms)
    }

    /// 直接设定当前逻辑毫秒时间戳。
    pub fn set_ms(&self, timestamp_ms: u64) {
        self.current_ms.store(timestamp_ms, Ordering::SeqCst);
    }
}

impl Clock for VirtualClock {
    fn now_ms(&self) -> u64 {
        self.current_ms.load(Ordering::SeqCst)
    }
}
