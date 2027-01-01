//! `KvStore` 异步防抖合并落盘器（Write-Behind Flusher）。
//!
//! 设计目标（v0.2.3 零锁竞争与车机 eMMC 寿命保护）：
//! 1. `KvStore::set_kv` 仅在内存更新键值并向本落盘器投递快照（`< 1us`，绝不在持有全局 `DiCoreRuntime` 锁期间执行 `sync_all()`）；
//! 2. 独立后台单线程按 `800ms` 尾沿防抖窗口自动合并连续高频写入，仅执行 1 次 `.tmp + sync_all + rename` 原子落盘；
//! 3. 支持 `flush_now()`（对应 `MainActivity.onStop()` / `onDestroy()`）立即唤醒后台线程同步落盘，确保熄火/切后台零丢数据。

use std::collections::BTreeMap;
use std::path::PathBuf;
use std::sync::{Arc, Condvar, Mutex, MutexGuard};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

use dicore_protocol::DiCoreError;

use crate::core_config::save_atomic_json;

/// 默认 KV 异步防抖合并时间窗口（800 毫秒）。
pub const DEFAULT_KV_DEBOUNCE_MS: u64 = 800;

#[derive(Debug)]
struct PendingSnapshot {
    path: PathBuf,
    entries: BTreeMap<String, String>,
    deadline: Instant,
    generation: u64,
}

#[derive(Debug, Default)]
struct FlusherState {
    pending: Option<PendingSnapshot>,
    write_gen: u64,
    in_flight_gen: u64,
    completed_gen: u64,
    flush_count: u64,
    last_error: Option<String>,
    shutdown: bool,
    worker_exited: bool,
}

#[derive(Debug, Default)]
struct FlusherShared {
    state: Mutex<FlusherState>,
    condvar: Condvar,
}

/// 单线程尾沿防抖合并原子落盘器。
#[derive(Debug)]
pub struct KvWriteBehindFlusher {
    shared: Arc<FlusherShared>,
    worker: Mutex<Option<JoinHandle<()>>>,
    debounce_ms: u64,
}

impl Default for KvWriteBehindFlusher {
    fn default() -> Self {
        Self::new(DEFAULT_KV_DEBOUNCE_MS)
    }
}

impl KvWriteBehindFlusher {
    /// 创建指定防抖窗口毫秒数的异步落盘器（懒启动后台线程：无磁盘绑定时零线程开销）。
    pub fn new(debounce_ms: u64) -> Self {
        Self {
            shared: Arc::new(FlusherShared::default()),
            worker: Mutex::new(None),
            debounce_ms: debounce_ms.max(10),
        }
    }

    /// 投递最新 KV 内存快照进入防抖队列（连续调用自动合并并顺延防抖截止时间）。
    pub fn schedule_flush(
        &self,
        path: PathBuf,
        snapshot: BTreeMap<String, String>,
    ) -> Result<(), DiCoreError> {
        if !self.ensure_worker_started() {
            // 极端系统线程资源耗尽时安全退化为同步原子落盘，绝不丢失数据或 Panic
            save_atomic_json(&path, &snapshot)?;
            let mut st = lock_unpoisoned(&self.shared.state);
            st.flush_count = st.flush_count.saturating_add(1);
            return Ok(());
        }

        let mut st = lock_unpoisoned(&self.shared.state);
        st.write_gen = st.write_gen.wrapping_add(1);
        let gen = st.write_gen;
        let deadline = Instant::now() + Duration::from_millis(self.debounce_ms);
        st.pending = Some(PendingSnapshot {
            path,
            entries: snapshot,
            deadline,
            generation: gen,
        });
        self.shared.condvar.notify_all();
        Ok(())
    }

    /// 立即唤醒后台落盘线程并阻塞等待当前挂起快照完成磁盘 `sync_all` + `rename` 原子持久化。
    pub fn flush_now(&self) -> Result<(), DiCoreError> {
        let mut st = lock_unpoisoned(&self.shared.state);
        let target_gen = if let Some(ref mut pending) = st.pending {
            pending.deadline = Instant::now();
            let gen = pending.generation.max(st.in_flight_gen);
            self.shared.condvar.notify_all();
            gen
        } else if st.in_flight_gen > st.completed_gen {
            st.in_flight_gen
        } else {
            return Ok(());
        };

        while st.completed_gen < target_gen && !st.worker_exited {
            st = wait_unpoisoned(&self.shared.condvar, st);
        }

        if let Some(ref err_reason) = st.last_error {
            return Err(DiCoreError::IoFailure {
                reason: err_reason.clone(),
            });
        }
        Ok(())
    }

    /// 返回已完成实际磁盘原子写入的累计次数（供防抖合并效率单测断言）。
    pub fn flush_count(&self) -> u64 {
        lock_unpoisoned(&self.shared.state).flush_count
    }

    /// 查询当前是否存在尚未落盘的待合并快照。
    pub fn has_pending(&self) -> bool {
        let st = lock_unpoisoned(&self.shared.state);
        st.pending.is_some() || st.in_flight_gen > st.completed_gen
    }

    fn ensure_worker_started(&self) -> bool {
        let mut worker_slot = lock_unpoisoned(&self.worker);
        if worker_slot.is_some() {
            return true;
        }
        let shared = Arc::clone(&self.shared);
        let spawned = thread::Builder::new()
            .name("dicore-kv-flusher".to_string())
            .spawn(move || run_flusher_loop(&shared));
        match spawned {
            Ok(handle) => {
                *worker_slot = Some(handle);
                true
            }
            Err(_) => false,
        }
    }
}

impl Drop for KvWriteBehindFlusher {
    fn drop(&mut self) {
        {
            let mut st = lock_unpoisoned(&self.shared.state);
            st.shutdown = true;
            self.shared.condvar.notify_all();
        }
        let handle = lock_unpoisoned(&self.worker).take();
        if let Some(h) = handle {
            let _ = h.join();
        }
    }
}

fn run_flusher_loop(shared: &FlusherShared) {
    let mut st = lock_unpoisoned(&shared.state);
    loop {
        if st.pending.is_none() {
            if st.shutdown {
                st.worker_exited = true;
                shared.condvar.notify_all();
                break;
            }
            st = wait_unpoisoned(&shared.condvar, st);
            continue;
        }

        if !st.shutdown {
            if let Some(ref p) = st.pending {
                let now = Instant::now();
                if p.deadline > now {
                    let wait_dur = p.deadline.saturating_duration_since(now);
                    st = wait_timeout_unpoisoned(&shared.condvar, st, wait_dur);
                    continue;
                }
            }
        }

        let Some(task) = st.pending.take() else {
            continue;
        };
        st.in_flight_gen = task.generation;
        drop(st);

        // 在释放内部互斥锁后执行耗时磁盘 sync_all + rename I/O
        let write_res = save_atomic_json(&task.path, &task.entries);

        st = lock_unpoisoned(&shared.state);
        st.completed_gen = st.completed_gen.max(task.generation);
        match write_res {
            Ok(()) => {
                st.flush_count = st.flush_count.saturating_add(1);
                st.last_error = None;
            }
            Err(e) => {
                st.last_error = Some(e.to_string());
            }
        }
        shared.condvar.notify_all();
    }
}

fn lock_unpoisoned<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    match mutex.lock() {
        Ok(guard) => guard,
        Err(poisoned) => poisoned.into_inner(),
    }
}

fn wait_unpoisoned<'a, T>(condvar: &Condvar, guard: MutexGuard<'a, T>) -> MutexGuard<'a, T> {
    match condvar.wait(guard) {
        Ok(g) => g,
        Err(poisoned) => poisoned.into_inner(),
    }
}

fn wait_timeout_unpoisoned<'a, T>(
    condvar: &Condvar,
    guard: MutexGuard<'a, T>,
    dur: Duration,
) -> MutexGuard<'a, T> {
    match condvar.wait_timeout(guard, dur) {
        Ok((g, _)) => g,
        Err(poisoned) => poisoned.into_inner().0,
    }
}
