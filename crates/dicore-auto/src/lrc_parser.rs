//! 对齐原版 `LyricEngine.java` 的车载 LRC 逐行歌词时间轴解析器、`+150ms` 前瞻窗口与播放进度插值器。

use serde::{Deserialize, Serialize};

/// 解析后的单行时间轴歌词条目。
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LrcLine {
    /// 该行歌词起唱毫秒时间戳。
    pub time_ms: u64,
    /// 剥离时间标签与卡拉 OK 逐字标签后的纯歌词文本。
    pub text: String,
}

/// 面向前端 `core-music-card`（`music.state`）的三行滚动歌词窗口。
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LyricWindow {
    /// 当前命中歌词行下标。
    pub index: usize,
    /// 上一句歌词（首句时为空字符串）。
    pub prev: String,
    /// 当前高亮歌词。
    pub current: String,
    /// 下一句预告歌词（末句时为空字符串）。
    pub next: String,
}

/// 清洗曲目标题（剥离常见车机播放器前置的 `"<歌手> - "` 冗余前缀）。
pub fn clean_track_title(title: &str, artist: &str) -> String {
    let t = title.trim();
    let a = artist.trim();
    if a.is_empty() {
        return t.to_string();
    }
    let with_spaces = format!("{a} - ");
    if let Some(rest) = t.strip_prefix(&with_spaces) {
        return rest.trim().to_string();
    }
    let compact = format!("{a}-");
    if let Some(rest) = t.strip_prefix(&compact) {
        return rest.trim().to_string();
    }
    t.to_string()
}

/// 解析完整 LRC 歌词文本（支持 UTF-8 BOM、`[offset:+-ms]`、同行多时间标签、毫秒 1~3 位精度与 `<mm:ss.xx>` 过滤）。
pub fn parse_lrc(raw: &str) -> Vec<LrcLine> {
    let text = raw.strip_prefix('\u{FEFF}').unwrap_or(raw);
    let offset_ms = extract_offset_ms(text);

    let mut lines: Vec<LrcLine> = Vec::new();
    for raw_row in text.lines() {
        let row = raw_row.trim();
        if row.is_empty() || is_metadata_tag_row(row) {
            continue;
        }
        let (timestamps, body) = split_leading_timestamps(row);
        if timestamps.is_empty() {
            continue;
        }
        let clean_body = strip_inline_karaoke_tags(body).trim().to_string();
        if clean_body.is_empty() {
            continue;
        }
        for raw_ts in timestamps {
            let adjusted = (raw_ts as i64 - offset_ms).max(0) as u64;
            lines.push(LrcLine {
                time_ms: adjusted,
                text: clean_body.clone(),
            });
        }
    }
    lines.sort_by_key(|item| item.time_ms);
    lines
}

/// 根据当前播放进度（含 `+150ms` 视觉前瞻补偿）定位三行滚动歌词窗口。
pub fn lyric_window_at(lines: &[LrcLine], pos_ms: u64) -> LyricWindow {
    if lines.is_empty() {
        return LyricWindow::default();
    }
    let target = pos_ms.saturating_add(150);
    let idx = match lines.binary_search_by_key(&target, |l| l.time_ms) {
        Ok(mut i) => {
            while i + 1 < lines.len() && lines[i + 1].time_ms <= target {
                i += 1;
            }
            i
        }
        Err(0) => 0,
        Err(ins) => ins - 1,
    };

    LyricWindow {
        index: idx,
        prev: if idx > 0 {
            lines[idx - 1].text.clone()
        } else {
            String::new()
        },
        current: lines[idx].text.clone(),
        next: if idx + 1 < lines.len() {
            lines[idx + 1].text.clone()
        } else {
            String::new()
        },
    }
}

/// 计算带秒级单位自适应与倍速插值的实时播放毫秒位置（对齐 `LyricEngine.computePositionMs`）。
pub fn compute_playback_position_ms(
    base_pos_ms: u64,
    last_update_elapsed_ms: u64,
    playback_speed: f64,
    playing: bool,
    now_elapsed_ms: u64,
    duration_ms: u64,
) -> u64 {
    let (mut pos, dur) = if duration_ms > 0 && duration_ms < 500 {
        let p = if base_pos_ms > 0 && base_pos_ms < 500 {
            base_pos_ms * 1000
        } else {
            base_pos_ms
        };
        (p, duration_ms * 1000)
    } else {
        (base_pos_ms, duration_ms)
    };

    if playing && now_elapsed_ms > last_update_elapsed_ms {
        let elapsed = now_elapsed_ms - last_update_elapsed_ms;
        if elapsed < 3_600_000 {
            let rate = if playback_speed.is_finite() && playback_speed > 0.05 {
                playback_speed
            } else {
                1.0
            };
            #[allow(clippy::cast_possible_truncation, clippy::cast_sign_loss)]
            let delta = (elapsed as f64 * rate).round() as u64;
            pos = pos.saturating_add(delta);
        }
    }
    if dur > 0 {
        pos.min(dur)
    } else {
        pos
    }
}

fn extract_offset_ms(text: &str) -> i64 {
    for line in text.lines() {
        let s = line.trim();
        if s.len() > 9 && s.starts_with('[') && s.ends_with(']') {
            let inner = &s[1..s.len() - 1];
            if let Some((k, v)) = inner.split_once(':') {
                if k.trim().eq_ignore_ascii_case("offset") {
                    if let Ok(ms) = v.trim().parse::<i64>() {
                        return ms;
                    }
                }
            }
        }
    }
    0
}

fn is_metadata_tag_row(row: &str) -> bool {
    if !(row.starts_with('[') && row.ends_with(']')) || row.matches('[').count() != 1 {
        return false;
    }
    let inner = &row[1..row.len() - 1];
    let Some((tag, _)) = inner.split_once(':') else {
        return false;
    };
    matches!(
        tag.trim().to_ascii_lowercase().as_str(),
        "ti" | "ar" | "al" | "by" | "id" | "hash" | "sign" | "qq" | "total" | "offset" | "language"
    )
}

fn split_leading_timestamps(mut rest: &str) -> (Vec<u64>, &str) {
    let mut out = Vec::new();
    while let Some(after_open) = rest.strip_prefix('[') {
        let Some(close_idx) = after_open.find(']') else {
            break;
        };
        let token = &after_open[..close_idx];
        let Some(ms) = parse_timestamp_token(token) else {
            break;
        };
        out.push(ms);
        rest = &after_open[close_idx + 1..];
    }
    (out, rest)
}

fn parse_timestamp_token(token: &str) -> Option<u64> {
    let (min_str, sec_rest) = token.split_once(':')?;
    if min_str.is_empty() || min_str.len() > 3 || !min_str.chars().all(|c| c.is_ascii_digit()) {
        return None;
    }
    let mins = min_str.parse::<u64>().ok()?;

    let (sec_str, frac_opt) = if let Some((s, f)) = sec_rest.split_once('.') {
        (s, Some(f))
    } else if let Some((s, f)) = sec_rest.split_once(':') {
        (s, Some(f))
    } else {
        (sec_rest, None)
    };

    if sec_str.len() != 2 || !sec_str.chars().all(|c| c.is_ascii_digit()) {
        return None;
    }
    let secs = sec_str.parse::<u64>().ok()?;
    let millis = match frac_opt {
        None => 0,
        Some(f) if f.is_empty() || f.len() > 3 || !f.chars().all(|c| c.is_ascii_digit()) => {
            return None;
        }
        Some(f) => {
            let raw = f.parse::<u64>().ok()?;
            match f.len() {
                1 => raw * 100,
                2 => raw * 10,
                _ => raw,
            }
        }
    };
    Some(mins * 60_000 + secs * 1_000 + millis)
}

fn strip_inline_karaoke_tags(body: &str) -> String {
    let mut out = String::with_capacity(body.len());
    let mut rest = body;
    while let Some(lt) = rest.find('<') {
        out.push_str(&rest[..lt]);
        let after_lt = &rest[lt + 1..];
        if let Some(gt) = after_lt.find('>') {
            let candidate = &after_lt[..gt];
            if parse_timestamp_token(candidate).is_some() {
                rest = &after_lt[gt + 1..];
                continue;
            }
        }
        out.push('<');
        rest = after_lt;
    }
    out.push_str(rest);
    out
}
