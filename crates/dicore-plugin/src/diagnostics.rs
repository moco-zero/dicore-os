//! 对齐原版 `StudioDiagnostics.java` 的插件挂载状态、异常日志与 WebView 控制台环形诊断缓冲区。

use std::collections::{BTreeMap, VecDeque};

use dicore_protocol::redact_sensitive_text;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};

/// WebView Console 环形缓冲最大保留条数。
pub const MAX_CONSOLE_ENTRIES: usize = 80;
/// 插件运行时异常环形缓冲最大保留条数。
pub const MAX_ERROR_ENTRIES: usize = 30;
/// 插件挂载状态表最大保留插件数。
pub const MAX_MOUNT_RECORDS: usize = 200;
/// 单条诊断文本截断上限（字符数）。
const MAX_DIAG_TEXT_CHARS: usize = 2_000;

/// 单个插件最近一次挂载状态记录。
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PluginMountRecord {
    /// 是否成功完成挂载。
    pub mounted: bool,
    /// 阶段或错误详情描述。
    pub detail: String,
    /// 状态更新毫秒时间戳。
    pub updated_at: u64,
}

/// 单条插件异常记录。
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PluginErrorEntry {
    /// 发生毫秒时间戳。
    pub ts: u64,
    /// 归属插件 ID。
    pub plugin_id: String,
    /// 生命周期阶段（如 `"mount"`、`"event"`、`"unmount"`）。
    pub phase: String,
    /// 脱敏后的错误堆栈或消息。
    pub error: String,
}

/// 单条 WebView Console 输出记录。
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ConsoleLogEntry {
    /// 发生毫秒时间戳。
    pub ts: u64,
    /// 日志级别（如 `"LOG"`、`"WARN"`、`"ERROR"`）。
    pub level: String,
    /// 脱敏后的消息正文。
    pub message: String,
    /// 来源脚本位置（如 `"file:///.../plugin.js:12"`）。
    pub source: String,
}

/// Studio 插件诊断与热重载异常收集器。
#[derive(Debug, Clone, Default)]
pub struct StudioDiagnostics {
    mount_order: VecDeque<String>,
    mounted: BTreeMap<String, PluginMountRecord>,
    errors: VecDeque<PluginErrorEntry>,
    console: VecDeque<ConsoleLogEntry>,
}

impl StudioDiagnostics {
    /// 创建空的诊断收集器。
    pub fn new() -> Self {
        Self::default()
    }

    /// 记录一条来自 `WebChromeClient.onConsoleMessage` 的控制台消息（自动截断与密钥脱敏）。
    pub fn record_console(&mut self, level: &str, message: &str, source: &str, ts_ms: u64) {
        if self.console.len() >= MAX_CONSOLE_ENTRIES {
            self.console.pop_front();
        }
        self.console.push_back(ConsoleLogEntry {
            ts: ts_ms,
            level: sanitize_diag_field(level, 32),
            message: sanitize_diag_field(message, MAX_DIAG_TEXT_CHARS),
            source: sanitize_diag_field(source, 256),
        });
    }

    /// 接收前端 `reportPluginDiagnostics(pluginId, phase, mounted, error)` 上报的状态与异常。
    pub fn report_plugin_diagnostics(
        &mut self,
        plugin_id: &str,
        phase: &str,
        mounted: bool,
        error: &str,
        ts_ms: u64,
    ) {
        let id = plugin_id.trim();
        if id.is_empty() {
            return;
        }
        let clean_err = sanitize_diag_field(error, MAX_DIAG_TEXT_CHARS);
        let detail = if clean_err.is_empty() {
            sanitize_diag_field(phase, 64)
        } else {
            clean_err.clone()
        };

        if !self.mounted.contains_key(id) {
            if self.mount_order.len() >= MAX_MOUNT_RECORDS {
                if let Some(oldest) = self.mount_order.pop_front() {
                    self.mounted.remove(&oldest);
                }
            }
            self.mount_order.push_back(id.to_string());
        }
        self.mounted.insert(
            id.to_string(),
            PluginMountRecord {
                mounted,
                detail,
                updated_at: ts_ms,
            },
        );

        if !clean_err.is_empty() {
            if self.errors.len() >= MAX_ERROR_ENTRIES {
                self.errors.pop_front();
            }
            self.errors.push_back(PluginErrorEntry {
                ts: ts_ms,
                plugin_id: id.to_string(),
                phase: sanitize_diag_field(phase, 64),
                error: clean_err,
            });
        }
    }

    /// 导出供 Studio `get_diagnostics` 工具与日志收集使用的标准 JSON 快照。
    pub fn snapshot_json(&self) -> Value {
        json!({
            "mounted": self.mounted,
            "errors": self.errors,
            "console": self.console,
        })
    }
}

fn sanitize_diag_field(raw: &str, max_chars: usize) -> String {
    let redacted = redact_sensitive_text(raw.trim(), &[]);
    if redacted.chars().count() <= max_chars {
        redacted
    } else {
        let truncated: String = redacted.chars().take(max_chars).collect();
        format!("{truncated}…")
    }
}
