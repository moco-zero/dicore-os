//! L1 单元测试：LRC 逐行歌词时间轴解析、`+150ms` 前瞻窗口与方向盘 `0x130`/`0x125` 实体键映射。

use crate::lrc_parser::{
    clean_track_title, compute_playback_position_ms, lyric_window_at, parse_lrc,
};
use crate::steering_keys::{
    resolve_bound_action, resolve_byd_steering_key, SteeringKeySlot,
    BYD_VOLUME_ROLLER_PRESS_KEYCODE, DEFAULT_BYD_VOICE_KEYCODE,
};

#[test]
fn test_l1_lrc_parser_multi_tags_offset_karaoke_and_150ms_lookahead() {
    assert_eq!(clean_track_title("周杰伦 - 晴天", "周杰伦"), "晴天");

    let sample_lrc = "\u{FEFF}[ti:夜曲]\n[ar:周杰伦]\n[offset:100]\n\
                      [00:01.00]第一句前奏\n\
                      [00:05.50][00:25.50]重复副歌<00:06.10>卡拉OK标签\n\
                      [00:10.050]第三句结尾\n";
    let lines = parse_lrc(sample_lrc);
    assert_eq!(lines.len(), 4);
    assert_eq!(lines[0].time_ms, 900);
    assert_eq!(lines[0].text, "第一句前奏");
    assert_eq!(lines[1].time_ms, 5_400);
    assert_eq!(lines[1].text, "重复副歌卡拉OK标签");
    assert_eq!(lines[2].time_ms, 9_950);
    assert_eq!(lines[3].time_ms, 25_400);

    // 验证 +150ms 前瞻窗口：在 5260ms (+150 = 5410 >= 5400) 时提前高亮第二句
    let win = lyric_window_at(&lines, 5_260);
    assert_eq!(win.index, 1);
    assert_eq!(win.prev, "第一句前奏");
    assert_eq!(win.current, "重复副歌卡拉OK标签");
    assert_eq!(win.next, "第三句结尾");

    // 验证秒级时长自适应与倍速进度插值
    let pos = compute_playback_position_ms(10, 1_000, 1.0, true, 3_500, 240);
    assert_eq!(pos, 12_500);
}

#[test]
fn test_l1_byd_steering_wheel_key_slots_and_exclusions() {
    // 0x130 (304) -> Voice, 0x125 (293) -> Center, 312 -> Voice 专用长按
    let voice = resolve_byd_steering_key(DEFAULT_BYD_VOICE_KEYCODE, 0, 0, 0);
    assert_eq!(
        voice.map(|m| (m.slot, m.dedicated_long_press)),
        Some((SteeringKeySlot::Voice, false))
    );

    let roller = resolve_byd_steering_key(BYD_VOLUME_ROLLER_PRESS_KEYCODE, 0, 0, 0);
    assert_eq!(
        roller.map(|m| (m.slot, m.dedicated_long_press)),
        Some((SteeringKeySlot::Center, false))
    );

    let mcu_lp = resolve_byd_steering_key(312, 0, 0, 0);
    assert_eq!(
        mcu_lp.map(|m| (m.slot, m.dedicated_long_press)),
        Some((SteeringKeySlot::Voice, true))
    );

    // 音量增减滚轮 291/292 与 360 全景物理键 288 严禁拦截
    for excluded in [291, 292, 288, 26, 4, 3] {
        assert_eq!(resolve_byd_steering_key(excluded, 0, 0, 0), None);
    }

    let bindings = r#"{"singleRotate":"go_home","longCenter":"ac_toggle"}"#;
    assert_eq!(
        resolve_bound_action(bindings, SteeringKeySlot::Rotate, "single"),
        Some("go_home".to_string())
    );
    assert_eq!(
        resolve_bound_action(bindings, SteeringKeySlot::Center, "long"),
        Some("ac_toggle".to_string())
    );
}
