//! 对齐原版 `StudioWindow` 与 `StudioKeyRules` 的插件工作室独立模型配置与草稿密钥暂存器。

use std::fs;
use std::path::PathBuf;

use dicore_protocol::DiCoreError;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};

use crate::api_rules::{normalize_llm_base, validate_api_key};
use crate::core_config::{save_atomic_json, DEFAULT_LLM_BASE_URL};

/// Studio 默认代码生成模型名称。
pub const DEFAULT_STUDIO_MODEL: &str = "deepseek-chat";

#[derive(Debug, Clone, Serialize, Deserialize)]
struct PersistedStudioModel {
    url: String,
    model: String,
    api_key: String,
    privileged: bool,
}

impl Default for PersistedStudioModel {
    fn default() -> Self {
        Self {
            url: DEFAULT_LLM_BASE_URL.to_string(),
            model: DEFAULT_STUDIO_MODEL.to_string(),
            api_key: String::new(),
            privileged: false,
        }
    }
}

/// 插件工作室（`window.Studio`）专用模型与密钥草稿状态机。
#[derive(Debug, Clone, Default)]
pub struct StudioModelStore {
    persisted: PersistedStudioModel,
    staged_url: Option<String>,
    staged_key: Option<String>,
    storage_path: Option<PathBuf>,
}

impl StudioModelStore {
    /// 创建默认内存 Studio 模型配置器。
    pub fn new() -> Self {
        Self::default()
    }

    /// 绑定持久化文件路径并加载已有配置。
    pub fn set_storage_path(&mut self, path: impl Into<PathBuf>) {
        let p = path.into();
        if let Ok(raw) = fs::read_to_string(&p) {
            if let Ok(loaded) = serde_json::from_str::<PersistedStudioModel>(&raw) {
                self.persisted = loaded;
            }
        }
        self.storage_path = Some(p);
    }

    /// 导出 `Studio.model()` 标准脱敏 JSON。
    pub fn dump_model_json(&self) -> Value {
        json!({
            "url": self.persisted.url,
            "model": self.persisted.model,
            "defaultModel": DEFAULT_STUDIO_MODEL,
            "officialDeepSeekModel": DEFAULT_STUDIO_MODEL,
            "builtinUrl": DEFAULT_LLM_BASE_URL,
            "hasKey": !self.persisted.api_key.is_empty(),
            "privileged": self.persisted.privileged,
        })
    }

    /// 暂存来自原生密钥输入弹窗的草稿密钥（尚未落盘提交）。
    pub fn stage_key(&mut self, url: &str, key: &str) {
        let norm_url = if url.trim().is_empty() {
            DEFAULT_LLM_BASE_URL.to_string()
        } else {
            normalize_llm_base(url).unwrap_or_else(|_| url.trim().to_string())
        };
        self.staged_url = Some(norm_url);
        self.staged_key = Some(key.trim().to_string());
    }

    /// 丢弃未提交的草稿密钥（对应 `Studio.discardKey()`）。
    pub fn discard_key(&mut self) {
        self.staged_url = None;
        self.staged_key = None;
    }

    /// 查询指定 URL 下的密钥长度、变更状态与格式合法性（对应 `Studio.keyState(url)`）。
    pub fn key_state_json(&self, url: &str) -> Value {
        let norm = normalize_llm_base(url).unwrap_or_else(|_| DEFAULT_LLM_BASE_URL.to_string());
        let host = extract_host(&norm);
        let (candidate, changed) = match (&self.staged_url, &self.staged_key) {
            (Some(su), Some(sk)) if su == &norm => (sk.as_str(), sk != &self.persisted.api_key),
            _ => (self.persisted.api_key.as_str(), false),
        };
        let valid = !candidate.is_empty() && validate_api_key(host.as_deref(), candidate).is_ok();
        json!({
            "length": candidate.len(),
            "changed": changed,
            "valid": valid,
        })
    }

    /// 校验并提交保存 Studio 模型配置（成功返回空字符串 `""`，失败返回中文错误说明）。
    pub fn configure(&mut self, url: &str, model: &str, privileged: bool) -> String {
        let target_url = if url.trim().is_empty() {
            DEFAULT_LLM_BASE_URL.to_string()
        } else {
            match normalize_llm_base(url) {
                Ok(u) => u,
                Err(e) => return e.to_string(),
            }
        };
        let target_model = model.trim();
        if target_model.is_empty() {
            return "模型名称不能为空".to_string();
        }

        let effective_key = match (&self.staged_url, &self.staged_key) {
            (Some(su), Some(sk)) if su == &target_url => sk.clone(),
            (Some(_), Some(_)) => return "接口地址已更改，请重新编辑并确认对应密钥".to_string(),
            _ => self.persisted.api_key.clone(),
        };

        let host = extract_host(&target_url);
        if let Err(e) = validate_api_key(host.as_deref(), &effective_key) {
            return e.to_string();
        }
        if host
            .as_deref()
            .map(|h| h.eq_ignore_ascii_case("api.deepseek.com"))
            .unwrap_or(false)
            && effective_key.is_empty()
        {
            return "使用 DeepSeek 官方接口时必须配置 sk- 密钥".to_string();
        }

        self.persisted.url = target_url;
        self.persisted.model = target_model.to_string();
        self.persisted.api_key = effective_key;
        self.persisted.privileged = privileged;
        self.discard_key();

        if let Err(e) = self.save_if_bound() {
            return e.to_string();
        }
        String::new()
    }

    /// 供宿主内部调用 Studio AI 任务时获取有效（BaseURL, Model, ApiKey, Privileged）。
    pub fn active_credentials(&self) -> (&str, &str, &str, bool) {
        (
            &self.persisted.url,
            &self.persisted.model,
            &self.persisted.api_key,
            self.persisted.privileged,
        )
    }

    /// 供宿主在用户尚未点击「保存」前测试模型列表时读取当前暂存的（StagedURL, StagedKey）。
    pub fn staged_credentials(&self) -> (Option<&str>, Option<&str>) {
        (self.staged_url.as_deref(), self.staged_key.as_deref())
    }

    fn save_if_bound(&self) -> Result<(), DiCoreError> {
        if let Some(ref p) = self.storage_path {
            save_atomic_json(p, &self.persisted)?;
        }
        Ok(())
    }
}

fn extract_host(norm_url: &str) -> Option<String> {
    let (_, rest) = norm_url.split_once("://")?;
    let authority = rest.split('/').next()?;
    let host = authority.split(':').next()?;
    Some(host.to_string())
}
