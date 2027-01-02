//! 对齐原版 `HostConfig.java` 与 `AiApiSettings.java` 的 23 项核心配置与同源密钥脱敏持久化管理器。

use std::fs::{self, File};
use std::io::Write;
use std::path::{Path, PathBuf};

use dicore_protocol::DiCoreError;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};

use crate::api_rules::{
    extract_url_host, normalize_llm_base, normalize_speech_base, origin_of, validate_api_key,
};

/// 默认大模型网关基础地址。
pub const DEFAULT_LLM_BASE_URL: &str = "https://api.deepseek.com";
/// 默认语音合成/识别基础地址。
pub const DEFAULT_SPEECH_BASE_URL: &str = "https://openspeech.bytedance.com";
/// 默认大模型名称。
pub const DEFAULT_CHAT_MODEL: &str = "deepseek-flash";
/// 默认车载语音电话陪伴人设提示词。
pub const DEFAULT_PHONE_PERSONA: &str =
    "你是用户的专属车载语音电话陪伴助手，回答简洁自然、温和体贴，适合驾驶途中使用。";

/// 磁盘持久化配置记录（含内部脱敏保管的密钥与绑定源，绝不直接向前端原样序列化）。
#[derive(Debug, Clone, Serialize, Deserialize)]
struct PersistedCoreData {
    base_url: String,
    api_key: String,
    api_key_origin: String,
    chat_model: String,
    phone_model: String,
    builder_model: String,
    volc_tts_speaker: String,
    volc_tts_rate: i32,
    volc_speech_base: String,
    volc_speech_key: String,
    volc_speech_key_origin: String,
    wake_word: String,
    vad_threshold: i32,
    wake_enabled: bool,
    barge_in_enabled: bool,
    oem_voice_auto: bool,
    voice_keycode: i32,
    phone_keycode: i32,
    home_address: String,
    company_address: String,
    nav_map: String,
    theme_mode: String,
    phone_persona: String,
}

impl Default for PersistedCoreData {
    fn default() -> Self {
        Self {
            base_url: DEFAULT_LLM_BASE_URL.to_string(),
            api_key: String::new(),
            api_key_origin: String::new(),
            chat_model: DEFAULT_CHAT_MODEL.to_string(),
            phone_model: DEFAULT_CHAT_MODEL.to_string(),
            builder_model: DEFAULT_CHAT_MODEL.to_string(),
            volc_tts_speaker: "zh_female_vv_uranus_bigtts".to_string(),
            volc_tts_rate: 0,
            volc_speech_base: DEFAULT_SPEECH_BASE_URL.to_string(),
            volc_speech_key: String::new(),
            volc_speech_key_origin: String::new(),
            wake_word: "你好小迪".to_string(),
            vad_threshold: 950,
            wake_enabled: true,
            barge_in_enabled: true,
            oem_voice_auto: false,
            voice_keycode: 304,
            phone_keycode: 0,
            home_address: String::new(),
            company_address: String::new(),
            nav_map: "baidu".to_string(),
            theme_mode: "light".to_string(),
            phone_persona: DEFAULT_PHONE_PERSONA.to_string(),
        }
    }
}

/// DiCore 宿主核心配置与密钥安全管理器。
#[derive(Debug, Clone, Default)]
pub struct HostConfigStore {
    data: PersistedCoreData,
    storage_path: Option<PathBuf>,
}

impl HostConfigStore {
    /// 创建纯内存默认配置存储。
    pub fn new() -> Self {
        Self::default()
    }

    /// 绑定持久化文件路径并加载已有配置。
    pub fn load_or_default(path: impl Into<PathBuf>) -> Self {
        let p = path.into();
        let data = fs::read_to_string(&p)
            .ok()
            .and_then(|s| serde_json::from_str::<PersistedCoreData>(&s).ok())
            .unwrap_or_default();
        Self {
            data,
            storage_path: Some(p),
        }
    }

    /// 动态绑定持久化路径并合并磁盘数据。
    pub fn set_storage_path(&mut self, path: impl Into<PathBuf>) {
        let p = path.into();
        if let Ok(raw) = fs::read_to_string(&p) {
            if let Ok(loaded) = serde_json::from_str::<PersistedCoreData>(&raw) {
                self.data = loaded;
            }
        }
        self.storage_path = Some(p);
    }

    /// 导出面向前端 `CarOSNative.getConfig()` 的 24 项标准脱敏 JSON 对象（仅暴露 `*_key_set` 布尔值，绝不回传明文 Key）。
    pub fn dump_public_json(&self) -> Value {
        json!({
            "base_url": self.data.base_url,
            "default_base_url": DEFAULT_LLM_BASE_URL,
            "api_key_set": self.effective_llm_api_key().is_some(),
            "chat_model": self.data.chat_model,
            "default_chat_model": DEFAULT_CHAT_MODEL,
            "phone_model": self.data.phone_model,
            "builder_model": self.data.builder_model,
            "volc_tts_speaker": self.data.volc_tts_speaker,
            "volc_tts_rate": self.data.volc_tts_rate,
            "volc_speech_base": self.data.volc_speech_base,
            "default_volc_speech_base": DEFAULT_SPEECH_BASE_URL,
            "volc_speech_key_set": self.effective_speech_api_key().is_some(),
            "wake_word": self.data.wake_word,
            "vad_threshold": self.data.vad_threshold.clamp(200, 6000),
            "wake_enabled": self.data.wake_enabled,
            "barge_in_enabled": self.data.barge_in_enabled,
            "oem_voice_auto": self.data.oem_voice_auto,
            "voice_keycode": self.data.voice_keycode,
            "phone_keycode": self.data.phone_keycode,
            "home_address": self.data.home_address,
            "company_address": self.data.company_address,
            "nav_map": self.data.nav_map,
            "theme_mode": self.data.theme_mode,
            "phone_persona": if self.data.phone_persona.trim().is_empty() {
                DEFAULT_PHONE_PERSONA
            } else {
                &self.data.phone_persona
            },
        })
    }

    /// 仅供宿主内部发起 HTTPS 请求时读取当前同源匹配的 LLM API 密钥。
    pub fn effective_llm_api_key(&self) -> Option<&str> {
        if self.data.api_key.is_empty() {
            return None;
        }
        let cur_origin = origin_of(&self.data.base_url).unwrap_or_default();
        if !cur_origin.is_empty() && cur_origin == self.data.api_key_origin {
            Some(self.data.api_key.as_str())
        } else {
            None
        }
    }

    /// 仅供宿主内部发起语音连接时读取当前同源匹配的语音密钥。
    pub fn effective_speech_api_key(&self) -> Option<&str> {
        if self.data.volc_speech_key.is_empty() {
            return None;
        }
        let cur_origin = origin_of(&self.data.volc_speech_base).unwrap_or_default();
        if !cur_origin.is_empty() && cur_origin == self.data.volc_speech_key_origin {
            Some(self.data.volc_speech_key.as_str())
        } else {
            None
        }
    }

    /// 获取当前规范化后的 LLM Base URL。
    pub fn base_url(&self) -> &str {
        &self.data.base_url
    }

    /// 判断指定配置键是否属于禁止通过 `setConfig`/`setConfigFor` 直接写入的敏感密钥或网关地址字段。
    pub fn is_forbidden_bridge_config_key(key: &str) -> bool {
        matches!(
            key.trim(),
            "api_key" | "volc_speech_key" | "base_url" | "volc_speech_base"
        )
    }

    /// 面向宿主前端桥接（`CarOSNative.setConfigFor`）的受控配置项写入入口：
    /// 硬拦截 `api_key`、`volc_speech_key`、`base_url`、`volc_speech_base` 直接覆写，强制密钥与网关修改统一走 `save_ai_settings_payload`。
    pub fn set_bridge_config(&mut self, key: &str, value: &str) -> Result<(), DiCoreError> {
        let trimmed = key.trim();
        if Self::is_forbidden_bridge_config_key(trimmed) {
            return Err(DiCoreError::PermissionDenied {
                plugin_id: "host_config".to_string(),
                required_domain: format!("config.secret_or_gateway_locked({trimmed})"),
            });
        }
        self.set_config(trimmed, value)
    }

    /// 更新单项核心配置（内部 Clone-on-Write 存储方法，供受控表单保存与同源校验调用）。
    pub fn set_config(&mut self, key: &str, value: &str) -> Result<(), DiCoreError> {
        let mut draft = Self {
            data: self.data.clone(),
            storage_path: None,
        };
        draft.apply_config_in_memory(key, value)?;
        if let Some(ref path) = self.storage_path {
            save_atomic_json(path, &draft.data)?;
        }
        self.data = draft.data;
        Ok(())
    }

    /// 仅在纯内存草稿上校验并应用单项核心配置变更，中途零磁盘写入。
    fn apply_config_in_memory(&mut self, key: &str, value: &str) -> Result<(), DiCoreError> {
        let v = value.trim();
        match key {
            "api_key_origin"
            | "volc_speech_key_origin"
            | "default_base_url"
            | "default_chat_model"
            | "default_volc_speech_base"
            | "api_key_set"
            | "volc_speech_key_set" => return Ok(()),
            "base_url" => {
                let norm = if v.is_empty() {
                    DEFAULT_LLM_BASE_URL.to_string()
                } else {
                    normalize_llm_base(v)?
                };
                self.data.base_url = norm;
            }
            "api_key" => {
                let llm_host = extract_url_host(&self.data.base_url);
                validate_api_key(llm_host.as_deref(), v)?;
                if v.is_empty() {
                    self.data.api_key.clear();
                    self.data.api_key_origin.clear();
                } else {
                    let orig = origin_of(&self.data.base_url)?;
                    self.data.api_key = v.to_string();
                    self.data.api_key_origin = orig;
                }
            }
            "volc_speech_base" => {
                let norm = if v.is_empty() {
                    DEFAULT_SPEECH_BASE_URL.to_string()
                } else {
                    normalize_speech_base(v)?
                };
                self.data.volc_speech_base = norm;
            }
            "volc_speech_key" => {
                let speech_host = extract_url_host(&self.data.volc_speech_base);
                validate_api_key(speech_host.as_deref(), v)?;
                if v.is_empty() {
                    self.data.volc_speech_key.clear();
                    self.data.volc_speech_key_origin.clear();
                } else {
                    let orig = origin_of(&self.data.volc_speech_base)?;
                    self.data.volc_speech_key = v.to_string();
                    self.data.volc_speech_key_origin = orig;
                }
            }
            "chat_model" => {
                self.data.chat_model = if v.is_empty() {
                    DEFAULT_CHAT_MODEL.to_string()
                } else {
                    v.to_string()
                };
            }
            "phone_model" => self.data.phone_model = v.to_string(),
            "builder_model" => self.data.builder_model = v.to_string(),
            "volc_tts_speaker" => self.data.volc_tts_speaker = v.to_string(),
            "volc_tts_rate" => {
                if let Ok(rate) = v.parse::<i32>() {
                    self.data.volc_tts_rate = rate;
                }
            }
            "wake_word" => {
                if !v.is_empty() {
                    self.data.wake_word = v.to_string();
                }
            }
            "vad_threshold" => {
                if let Ok(th) = v.parse::<i32>() {
                    self.data.vad_threshold = th.clamp(200, 6000);
                }
            }
            "wake_enabled" => self.data.wake_enabled = parse_bool_str(v),
            "barge_in_enabled" => self.data.barge_in_enabled = parse_bool_str(v),
            "oem_voice_auto" => self.data.oem_voice_auto = parse_bool_str(v),
            "voice_keycode" => {
                if let Ok(kc) = v.parse::<i32>() {
                    self.data.voice_keycode = kc;
                }
            }
            "phone_keycode" => {
                if let Ok(kc) = v.parse::<i32>() {
                    self.data.phone_keycode = kc;
                }
            }
            "home_address" => self.data.home_address = v.to_string(),
            "company_address" => self.data.company_address = v.to_string(),
            "nav_map" => {
                if v == "amap" || v == "baidu" {
                    self.data.nav_map = v.to_string();
                }
            }
            "theme_mode" => {
                if v == "dark" || v == "light" {
                    self.data.theme_mode = v.to_string();
                }
            }
            "phone_persona" => {
                self.data.phone_persona = if v.is_empty() {
                    DEFAULT_PHONE_PERSONA.to_string()
                } else {
                    v.to_string()
                };
            }
            _ => {}
        }
        Ok(())
    }

    /// 批量保存设置页 `saveAiApiSettingsForAsync` 提交的 JSON 配置表单（全事务 Clone-on-Write，任一校验失败零内存/磁盘污染）。
    ///
    /// 同时兼容前端 `core-settings-studio` 提交的嵌套 `{ llm: { base, key, model, reset }, speech: { base, key, reset } }`
    /// 契约以及扁平顶层字段（`base_url` / `api_key` / `chat_model` / `volc_speech_base` / `volc_speech_key` / `reset`）。
    pub fn save_ai_settings_payload(&mut self, payload: &Value) -> Result<Value, DiCoreError> {
        let mut draft = Self {
            data: self.data.clone(),
            storage_path: None,
        };

        let llm_obj = payload.get("llm").and_then(Value::as_object);
        let speech_obj = payload.get("speech").and_then(Value::as_object);
        let top_reset = payload
            .get("reset")
            .and_then(Value::as_bool)
            .unwrap_or(false);

        if top_reset && llm_obj.is_none() && speech_obj.is_none() {
            draft.reset_llm_to_default();
            if let Some(ref path) = self.storage_path {
                save_atomic_json(path, &draft.data)?;
            }
            self.data = draft.data;
            return Ok(json!({
                "ok": true,
                "config": self.dump_public_json()
            }));
        }

        let llm_reset = llm_obj
            .and_then(|o| o.get("reset"))
            .and_then(Value::as_bool)
            .unwrap_or(top_reset);
        if llm_reset {
            draft.reset_llm_to_default();
        } else {
            let raw_base = llm_obj
                .and_then(|o| o.get("base"))
                .and_then(Value::as_str)
                .or_else(|| payload.get("base_url").and_then(Value::as_str));
            let raw_key = llm_obj
                .and_then(|o| o.get("key"))
                .and_then(Value::as_str)
                .or_else(|| payload.get("api_key").and_then(Value::as_str));

            if let Some(base_str) = raw_base {
                if !base_str.trim().is_empty() {
                    let norm = normalize_llm_base(base_str)?;
                    let new_origin = origin_of(&norm)?;
                    let typed_key = raw_key.unwrap_or("").trim();
                    if typed_key.is_empty()
                        && !draft.data.api_key.is_empty()
                        && draft.data.api_key_origin != new_origin
                    {
                        return Err(DiCoreError::InvalidPayload {
                            reason:
                                "更换大模型接口地址后，请填写新地址对应的密钥（或点击恢复默认）"
                                    .to_string(),
                        });
                    }
                    draft.data.base_url = norm;
                }
            }
            if let Some(key_str) = raw_key {
                let trimmed = key_str.trim();
                if !trimmed.is_empty() {
                    draft.apply_config_in_memory("api_key", trimmed)?;
                }
            }
            let raw_model = llm_obj
                .and_then(|o| o.get("model"))
                .and_then(Value::as_str)
                .or_else(|| payload.get("chat_model").and_then(Value::as_str));
            if let Some(model_str) = raw_model {
                draft.apply_config_in_memory("chat_model", model_str)?;
            }
        }

        let speech_reset = speech_obj
            .and_then(|o| o.get("reset"))
            .and_then(Value::as_bool)
            .unwrap_or(false);
        if speech_reset {
            draft.reset_speech_to_default();
        } else {
            let raw_speech_base = speech_obj
                .and_then(|o| o.get("base"))
                .and_then(Value::as_str)
                .or_else(|| payload.get("volc_speech_base").and_then(Value::as_str));
            let raw_speech_key = speech_obj
                .and_then(|o| o.get("key"))
                .and_then(Value::as_str)
                .or_else(|| payload.get("volc_speech_key").and_then(Value::as_str));

            if let Some(sb_str) = raw_speech_base {
                if !sb_str.trim().is_empty() {
                    let norm = normalize_speech_base(sb_str)?;
                    let new_origin = origin_of(&norm)?;
                    let typed_key = raw_speech_key.unwrap_or("").trim();
                    if typed_key.is_empty()
                        && !draft.data.volc_speech_key.is_empty()
                        && draft.data.volc_speech_key_origin != new_origin
                    {
                        return Err(DiCoreError::InvalidPayload {
                            reason: "更换语音接口地址后，请填写新地址对应的密钥（或点击恢复默认）"
                                .to_string(),
                        });
                    }
                    draft.data.volc_speech_base = norm;
                }
            }
            if let Some(sk_str) = raw_speech_key {
                let trimmed = sk_str.trim();
                if !trimmed.is_empty() {
                    draft.apply_config_in_memory("volc_speech_key", trimmed)?;
                }
            }
        }

        for field in [
            "phone_model",
            "builder_model",
            "volc_tts_speaker",
            "wake_word",
            "phone_persona",
        ] {
            if let Some(s) = payload.get(field).and_then(Value::as_str) {
                draft.apply_config_in_memory(field, s)?;
            }
        }

        if let Some(ref path) = self.storage_path {
            save_atomic_json(path, &draft.data)?;
        }
        self.data = draft.data;
        Ok(json!({
            "ok": true,
            "config": self.dump_public_json()
        }))
    }

    fn reset_llm_to_default(&mut self) {
        self.data.base_url = DEFAULT_LLM_BASE_URL.to_string();
        self.data.api_key.clear();
        self.data.api_key_origin.clear();
        self.data.chat_model = DEFAULT_CHAT_MODEL.to_string();
    }

    fn reset_speech_to_default(&mut self) {
        self.data.volc_speech_base = DEFAULT_SPEECH_BASE_URL.to_string();
        self.data.volc_speech_key.clear();
        self.data.volc_speech_key_origin.clear();
    }
}

fn parse_bool_str(v: &str) -> bool {
    v.eq_ignore_ascii_case("true") || v == "1"
}

pub(crate) fn save_atomic_json<T: Serialize>(path: &Path, value: &T) -> Result<(), DiCoreError> {
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent).map_err(|e| DiCoreError::IoFailure {
            reason: format!("创建配置目录失败: {e}"),
        })?;
    }
    let tmp = path.with_extension("json.tmp");
    let bytes = serde_json::to_vec_pretty(value).map_err(|e| DiCoreError::InvalidPayload {
        reason: format!("序列化配置失败: {e}"),
    })?;
    let mut f = File::create(&tmp).map_err(|e| DiCoreError::IoFailure {
        reason: format!("创建临时配置文件失败: {e}"),
    })?;
    f.write_all(&bytes)
        .and_then(|()| f.sync_all())
        .map_err(|e| DiCoreError::IoFailure {
            reason: format!("落盘配置文件失败: {e}"),
        })?;
    drop(f);
    if fs::rename(&tmp, path).is_err() {
        let _ = fs::remove_file(path);
        fs::rename(&tmp, path).map_err(|e| DiCoreError::IoFailure {
            reason: format!("原子替换配置文件失败: {e}"),
        })?;
    }
    Ok(())
}
