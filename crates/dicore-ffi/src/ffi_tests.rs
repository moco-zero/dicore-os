//! `dicore-ffi` L2 跨语言契约一致性与 Panic 零闪退防火墙单元测试。

use dicore_protocol::{ControlCommand, MediaTrackState};

use crate::guard::{trigger_controlled_panic_json, FfiEnvelope};
use crate::runtime::{DiCoreRuntime, KernelInitOptions, PluginCommandEnvelope};

#[test]
fn test_l2_chinese_lyrics_emoji_empty_and_128kb_payload_lossless_roundtrip() {
    let mut rt = DiCoreRuntime::new();
    let _ = rt.init_with_options(KernelInitOptions::default());

    // 构造包含中文歌词、复杂多字节 Emoji 歌名与 128KB 超长扩展歌词的极端负载
    let huge_verse = "星河滚烫 迪核领航 🎶 ".repeat(6_000);
    assert!(huge_verse.len() > 128 * 1024);

    let track = MediaTrackState {
        title: "🚗💨 夜曲 (比亚迪 DiLink 杜比全景声臻享版) 🎵✨🔥".to_string(),
        artist: "".to_string(), // 空字段契约测试
        current_lyric: format!("故事的小黄花 从出生那年就飘着 | {huge_verse}"),
        playing: true,
    };

    let req = PluginCommandEnvelope {
        plugin_id: "cc.dicore.card.media".to_string(),
        command: ControlCommand::SyncMediaTrack {
            track: track.clone(),
        },
    };
    let req_json = serde_json::to_string(&req).unwrap_or_default();

    // 跨 FFI JSON 入口执行同步
    let resp_json = rt.execute_plugin_command_guarded(&req_json, 1_000);
    let parsed: Result<FfiEnvelope<serde_json::Value>, _> = serde_json::from_str(&resp_json);
    assert!(parsed.is_ok());
    if let Ok(env) = parsed {
        assert!(env.ok);
    }

    // 拉取增量状态快照，验证中文、Emoji、空字段与 >128KB 超大文本零截断、零乱码
    let event = rt.poll_event_at(1_060);
    assert!(event.state_diff.is_some());
    if let Some(diff) = event.state_diff {
        assert_eq!(diff.media, Some(track));
    }
}

#[test]
fn test_l2_forced_panic_probe_100_percent_isolated_without_sigabrt() {
    // 1. 触发内部 panic!("test_panic...") 探针
    let panic_json = trigger_controlled_panic_json(true);
    let parsed: Result<FfiEnvelope<serde_json::Value>, _> = serde_json::from_str(&panic_json);
    assert!(parsed.is_ok());
    if let Ok(env) = parsed {
        assert!(!env.ok);
        assert_eq!(env.error_code.as_deref(), Some("FFI_PANIC_ISOLATED"));
        assert!(env.message.unwrap_or_default().contains("test_panic"));
    }

    // 2. 验证 Panic 被隔离后后续常规调用完全健康，无死锁或状态损坏
    let healthy_json = trigger_controlled_panic_json(false);
    assert!(healthy_json.contains("\"ok\":true"));
    assert!(healthy_json.contains("healthy"));
}
