//! L1 单元测试：LRC 逐行歌词时间轴解析、`+150ms` 前瞻窗口与宋PLUS DM-i 方向盘实体键映射及未绑定放行判定。

use crate::lrc_parser::{
    clean_track_title, compute_playback_position_ms, lyric_window_at, parse_lrc,
};
use crate::steering_keys::{
    has_any_bound_action, resolve_bound_action, resolve_byd_steering_key, SteeringKeySlot,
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
fn test_l1_byd_song_plus_steering_wheel_key_slots_exclusions_and_bound_action_guard() {
    // 1. 0x130 (304) -> Voice, 0x125 (293) -> Center, 312 -> Voice 专用长按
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

    // 2. 宋PLUS DM-i 键码校准（对齐 core-settings-studio/plugin.js）：288/305 -> Rotate，294/351/502 -> Rm，300 -> Blank
    for rot_code in [288, 305] {
        assert_eq!(
            resolve_byd_steering_key(rot_code, 0, 0, 0).map(|m| (m.slot, m.dedicated_long_press)),
            Some((SteeringKeySlot::Rotate, false)),
            "键码 {rot_code} 必须映射为 Rotate 旋转屏槽位"
        );
    }
    for rm_code in [294, 351, 502] {
        assert_eq!(
            resolve_byd_steering_key(rm_code, 0, 0, 0).map(|m| (m.slot, m.dedicated_long_press)),
            Some((SteeringKeySlot::Rm, false)),
            "键码 {rm_code} 必须映射为 Rm 右侧 * 自定义键槽位"
        );
    }
    assert_eq!(
        resolve_byd_steering_key(300, 0, 0, 0).map(|m| (m.slot, m.dedicated_long_press)),
        Some((SteeringKeySlot::Blank, false))
    );

    // 3. 音量滚轮上下 291/292、系统音量 24/25、电源 26、系统导航 3/4 严格硬排除 return None（即使误录为自定义键码亦硬排除）
    for excluded in [291, 292, 24, 25, 26, 4, 3] {
        assert_eq!(
            resolve_byd_steering_key(excluded, excluded, excluded, excluded),
            None,
            "系统核心键码 {excluded} 必须保持硬排除 None"
        );
    }

    // 4. 验证 has_any_bound_action 未绑定必放行判定
    let empty_or_none =
        r#"{"singleRotate":"none","doubleRotate":"","longRotate":"none","singleVoice":"none"}"#;
    assert!(!has_any_bound_action("{}", SteeringKeySlot::Rotate, false));
    assert!(!has_any_bound_action(
        empty_or_none,
        SteeringKeySlot::Rotate,
        false
    ));
    assert!(!has_any_bound_action(
        empty_or_none,
        SteeringKeySlot::Voice,
        false
    ));
    assert!(!has_any_bound_action(
        empty_or_none,
        SteeringKeySlot::Rm,
        false
    ));

    let bindings =
        r#"{"singleRotate":"go_home","doubleRm":"music_play_pause","longCenter":"ac_toggle"}"#;
    assert_eq!(
        resolve_bound_action(bindings, SteeringKeySlot::Rotate, "single"),
        Some("go_home".to_string())
    );
    assert_eq!(
        resolve_bound_action(bindings, SteeringKeySlot::Center, "long"),
        Some("ac_toggle".to_string())
    );
    assert!(
        has_any_bound_action(bindings, SteeringKeySlot::Rotate, false),
        "singleRotate 已绑定 go_home，普通扫描码应返回 has_any_bound_action=true"
    );
    assert!(
        !has_any_bound_action(bindings, SteeringKeySlot::Rotate, true),
        "专用长按扫描码 (dedicated_long_press=true) 在 longRotate 未绑定时必须返回 false 原样放行"
    );
    assert!(has_any_bound_action(bindings, SteeringKeySlot::Rm, false));
    assert!(has_any_bound_action(
        bindings,
        SteeringKeySlot::Center,
        false
    ));
    assert!(!has_any_bound_action(
        bindings,
        SteeringKeySlot::Voice,
        false
    ));
    assert!(!has_any_bound_action(
        bindings,
        SteeringKeySlot::Phone,
        false
    ));
}
