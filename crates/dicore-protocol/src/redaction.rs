//! 跨模块通用敏感凭据键名识别与日志/错误文本脱敏原语（零 I/O、零第三方依赖）。
//!
//! 下沉至协议底座层 `dicore-protocol`，供 `dicore-config`、`dicore-plugin` 与 `dicore-ffi`
//! 共享单向依赖，彻底消除兄弟业务 Crate 之间的横向耦合。

/// 判断 KV 键名是否包含敏感凭据关键词（防止诊断工具或日志读取敏感项）。
pub fn is_sensitive_kv_key(key: &str) -> bool {
    let low = key.to_ascii_lowercase();
    low.contains("key")
        || low.contains("token")
        || low.contains("secret")
        || low.contains("password")
}

/// 对日志、诊断缓冲区与 HTTP 错误文本执行全量敏感凭据脱敏。
pub fn redact_sensitive_text(raw: &str, known_secrets: &[&str]) -> String {
    let mut text = raw.to_string();
    for secret in known_secrets {
        let s = secret.trim();
        if !s.is_empty() {
            text = text.replace(s, "***");
        }
    }
    text = mask_bearer_tokens(&text);
    mask_prefixed_tokens(&text)
}

fn mask_bearer_tokens(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    let bytes = input.as_bytes();
    let mut i = 0;
    while i < bytes.len() {
        if i + 7 <= bytes.len()
            && input[i..i + 6].eq_ignore_ascii_case("bearer")
            && bytes[i + 6].is_ascii_whitespace()
        {
            out.push_str("Bearer ***");
            i += 7;
            while i < bytes.len() && bytes[i].is_ascii_whitespace() {
                i += 1;
            }
            while i < bytes.len() && is_token_char(bytes[i]) {
                i += 1;
            }
        } else {
            let ch = input[i..].chars().next().unwrap_or('\0');
            out.push(ch);
            i += ch.len_utf8();
        }
    }
    out
}

fn mask_prefixed_tokens(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    let bytes = input.as_bytes();
    let mut i = 0;
    while i < bytes.len() {
        let prev_alnum = i > 0 && bytes[i - 1].is_ascii_alphanumeric();
        if !prev_alnum && i + 4 <= bytes.len() && input[i..i + 3].eq_ignore_ascii_case("sk-") {
            let prefix = &input[i..i + 2];
            out.push_str(prefix);
            out.push_str("-***");
            i += 3;
            while i < bytes.len() && is_key_char(bytes[i]) {
                i += 1;
            }
        } else if !prev_alnum
            && i + 5 <= bytes.len()
            && input[i..i + 4].eq_ignore_ascii_case("ark-")
        {
            let prefix = &input[i..i + 3];
            out.push_str(prefix);
            out.push_str("-***");
            i += 4;
            while i < bytes.len() && is_key_char(bytes[i]) {
                i += 1;
            }
        } else {
            let ch = input[i..].chars().next().unwrap_or('\0');
            out.push(ch);
            i += ch.len_utf8();
        }
    }
    out
}

fn is_token_char(b: u8) -> bool {
    b.is_ascii_alphanumeric() || matches!(b, b'.' | b'_' | b'~' | b'+' | b'/' | b'=' | b'-')
}

fn is_key_char(b: u8) -> bool {
    b.is_ascii_alphanumeric() || matches!(b, b'.' | b'_' | b'-')
}
