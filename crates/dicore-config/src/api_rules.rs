//! 对齐原版 `ApiEndpointRules.java` 与 `StudioKeyRules.java` 的 API 地址规范化、同源作用域与密钥脱敏校验器。

use dicore_protocol::DiCoreError;

/// 规范化大模型 Base URL（强制外网 `https`，仅本机回环允许 `http`，自动剥离 `/chat/completions` 后缀）。
pub fn normalize_llm_base(raw: &str) -> Result<String, DiCoreError> {
    normalize_base_internal(raw, false, &["/chat/completions"])
}

/// 规范化语音引擎 Base URL（支持 `https`/`wss`，本机回环允许 `http`/`ws`，剥离 TTS/ASR 具体路径后缀）。
pub fn normalize_speech_base(raw: &str) -> Result<String, DiCoreError> {
    normalize_base_internal(
        raw,
        true,
        &[
            "/api/v3/plan/tts/unidirectional",
            "/api/v3/plan/sauc/bigmodel_async",
        ],
    )
}

/// 根据 Base URL 派生标准 OpenAI 兼容对话接口地址。
pub fn llm_endpoint(base: &str) -> Result<String, DiCoreError> {
    let norm = normalize_llm_base(base)?;
    Ok(format!("{norm}/chat/completions"))
}

/// 根据 Base URL 派生候选模型列表探测接口集合。
pub fn models_endpoints(base: &str) -> Result<Vec<String>, DiCoreError> {
    let norm = normalize_llm_base(base)?;
    if norm.ends_with("/v1") || norm.contains("/v1/") {
        Ok(vec![format!("{norm}/models")])
    } else {
        Ok(vec![format!("{norm}/models"), format!("{norm}/v1/models")])
    }
}

/// 计算用于密钥隔离绑定的标准源标识（`tls://host:port` 或 `tcp://host:port`）。
pub fn origin_of(raw: &str) -> Result<String, DiCoreError> {
    let parsed = parse_and_validate_url(raw, true)?;
    let transport = if parsed.secure { "tls" } else { "tcp" };
    Ok(format!("{transport}://{}:{}", parsed.host, parsed.port))
}

/// 校验 API 密钥合法性（仅允许可见 ASCII，禁止空白/中文/控制字符，官方 DeepSeek 强制 `sk-` 前缀）。
pub fn validate_api_key(host: Option<&str>, key: &str) -> Result<(), DiCoreError> {
    if key.is_empty() {
        return Ok(());
    }
    if key.len() > 4096 {
        return Err(DiCoreError::InvalidPayload {
            reason: "密钥过长".to_string(),
        });
    }
    if !key.bytes().all(|b| (0x21..=0x7E).contains(&b)) {
        return Err(DiCoreError::InvalidPayload {
            reason: "密钥只能包含英文、数字和符号，不能有空格、中文或换行".to_string(),
        });
    }
    if let Some(h) = host {
        if h.eq_ignore_ascii_case("api.deepseek.com") && (!key.starts_with("sk-") || key.len() <= 3)
        {
            return Err(DiCoreError::InvalidPayload {
                reason: "DeepSeek 官方接口密钥必须以 sk- 开头".to_string(),
            });
        }
    }
    Ok(())
}

/// 判断 KV 键名是否包含敏感凭据关键词（防止 Studio 工具或日志读取敏感项）。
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

struct ParsedUrl {
    scheme: String,
    secure: bool,
    host: String,
    port: u16,
    default_port: u16,
    path: String,
}

fn normalize_base_internal(
    raw: &str,
    allow_ws: bool,
    strip_suffixes: &[&str],
) -> Result<String, DiCoreError> {
    let mut parsed = parse_and_validate_url(raw, allow_ws)?;
    while parsed.path.ends_with('/') {
        parsed.path.pop();
    }
    for suffix in strip_suffixes {
        if let Some(stripped) = parsed.path.strip_suffix(suffix) {
            parsed.path = stripped.trim_end_matches('/').to_string();
        }
    }
    let port_part = if parsed.port == parsed.default_port {
        String::new()
    } else {
        format!(":{}", parsed.port)
    };
    Ok(format!(
        "{}://{}{}{}",
        parsed.scheme, parsed.host, port_part, parsed.path
    ))
}

fn parse_and_validate_url(raw: &str, allow_ws: bool) -> Result<ParsedUrl, DiCoreError> {
    let s = raw.trim();
    if s.is_empty() || s.len() > 2048 {
        return Err(DiCoreError::InvalidPayload {
            reason: "API 地址不能为空或超过 2048 字符".to_string(),
        });
    }
    if !s.bytes().all(|b| (0x21..=0x7E).contains(&b)) {
        return Err(DiCoreError::InvalidPayload {
            reason: "API 地址仅允许标准 ASCII 可见字符".to_string(),
        });
    }
    if s.contains('?') || s.contains('#') {
        return Err(DiCoreError::InvalidPayload {
            reason: "API 基础地址不允许包含 ? 查询参数或 # 锚点".to_string(),
        });
    }

    let Some((raw_scheme, rest)) = s.split_once("://") else {
        return Err(DiCoreError::InvalidPayload {
            reason: "API 地址缺少协议头（如 https://）".to_string(),
        });
    };
    let scheme = raw_scheme.to_ascii_lowercase();
    let allowed = if allow_ws {
        matches!(scheme.as_str(), "https" | "http" | "wss" | "ws")
    } else {
        matches!(scheme.as_str(), "https" | "http")
    };
    if !allowed {
        return Err(DiCoreError::InvalidPayload {
            reason: format!("不支持的 API 协议头: {scheme}"),
        });
    }

    let (authority, raw_path) = match rest.find('/') {
        Some(idx) => (&rest[..idx], &rest[idx..]),
        None => (rest, ""),
    };
    if authority.is_empty() || authority.contains('@') {
        return Err(DiCoreError::InvalidPayload {
            reason: "API 地址主机名非法或禁止包含用户信息(@)".to_string(),
        });
    }

    let (host, port_opt) = split_host_port(authority)?;
    let secure = scheme == "https" || scheme == "wss";
    if !secure && !is_loopback_host(&host) {
        return Err(DiCoreError::InvalidPayload {
            reason: "非本机回环地址强制要求使用 HTTPS/WSS 加密传输".to_string(),
        });
    }

    let default_port = if secure { 443 } else { 80 };
    let port = port_opt.unwrap_or(default_port);
    if port == 0 {
        return Err(DiCoreError::InvalidPayload {
            reason: "端口号超出 1..=65535 合法范围".to_string(),
        });
    }

    if raw_path.contains("//")
        || raw_path.contains("/../")
        || raw_path.contains("/./")
        || raw_path.ends_with("/..")
        || raw_path.ends_with("/.")
    {
        return Err(DiCoreError::InvalidPayload {
            reason: "API 路径包含非法目录穿越序列".to_string(),
        });
    }

    Ok(ParsedUrl {
        scheme,
        secure,
        host,
        port,
        default_port,
        path: raw_path.to_string(),
    })
}

fn split_host_port(authority: &str) -> Result<(String, Option<u16>), DiCoreError> {
    if authority.starts_with('[') {
        let Some(end_bracket) = authority.find(']') else {
            return Err(DiCoreError::InvalidPayload {
                reason: "IPv6 主机格式错误".to_string(),
            });
        };
        let host = authority[..=end_bracket].to_ascii_lowercase();
        let after = &authority[end_bracket + 1..];
        if after.is_empty() {
            return Ok((host, None));
        }
        let Some(port_str) = after.strip_prefix(':') else {
            return Err(DiCoreError::InvalidPayload {
                reason: "IPv6 端口分隔格式错误".to_string(),
            });
        };
        let port = port_str
            .parse::<u16>()
            .map_err(|_| DiCoreError::InvalidPayload {
                reason: "非法的端口号".to_string(),
            })?;
        return Ok((host, Some(port)));
    }

    if let Some((h, p)) = authority.rsplit_once(':') {
        if h.is_empty() || h.contains(':') {
            return Err(DiCoreError::InvalidPayload {
                reason: "主机名格式错误".to_string(),
            });
        }
        let port = p.parse::<u16>().map_err(|_| DiCoreError::InvalidPayload {
            reason: "非法的端口号".to_string(),
        })?;
        Ok((h.to_ascii_lowercase(), Some(port)))
    } else {
        Ok((authority.to_ascii_lowercase(), None))
    }
}

fn is_loopback_host(host: &str) -> bool {
    if host == "localhost" || host == "::1" || host == "[::1]" {
        return true;
    }
    let parts: Vec<&str> = host.split('.').collect();
    if parts.len() == 4 && parts[0] == "127" {
        return parts.iter().all(|seg| seg.parse::<u8>().is_ok());
    }
    false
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
