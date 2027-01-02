//! 对齐原版 `StudioWindow` 与 `StudioKeyRules` 的插件工作室独立模型配置与草稿密钥暂存器。

use std::fs;
use std::path::PathBuf;

use dicore_protocol::DiCoreError;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};

use crate::api_rules::{extract_url_host, normalize_llm_base, origin_of, validate_api_key};
use crate::core_config::{save_atomic_json, DEFAULT_LLM_BASE_URL};

/// Studio 默认代码生成模型名称。
pub const DEFAULT_STUDIO_MODEL: &str = "deepseek-chat";

#[derive(Debug, Clone, Serialize, Deserialize)]
struct PersistedStudioModel {
    url: String,
    model: String,
    api_key: String,
    #[serde(default)]
    api_key_origin: String,
    privileged: bool,
}

impl Default for PersistedStudioModel {
    fn default() -> Self {
        Self {
            url: DEFAULT_LLM_BASE_URL.to_string(),
            model: DEFAULT_STUDIO_MODEL.to_string(),
            api_key: String::new(),
            api_key_origin: String::new(),
            privileged: false,
        }
    }
}

/// 插件工作室（`window.Studio`）专用模型与密钥草稿状态机（强制 `api_key_origin` 同源密钥隔离）。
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

    /// 绑定持久化文件路径并加载已有配置（对历史无 `api_key_origin` 的旧版磁盘 JSON 自动按 `origin_of(url)` 向后兼容补齐）。
    pub fn set_storage_path(&mut self, path: impl Into<PathBuf>) {
        let p = path.into();
        if let Ok(raw) = fs::read_to_string(&p) {
            if let Ok(mut loaded) = serde_json::from_str::<PersistedStudioModel>(&raw) {
                if loaded.api_key.is_empty() {
                    loaded.api_key_origin.clear();
                } else if loaded.api_key_origin.is_empty() {
                    loaded.api_key_origin = origin_of(&loaded.url).unwrap_or_default();
                }
                self.persisted = loaded;
            }
        }
        self.storage_path = Some(p);
    }

    /// 仅当已保存密钥非空且当前 `persisted.url` 的源标识与 `api_key_origin` 非空且严格一致时才暴露密钥。
    pub fn effective_api_key(&self) -> Option<&str> {
        if self.persisted.api_key.is_empty() {
            return None;
        }
        let cur_origin = origin_of(&self.persisted.url).unwrap_or_default();
        if !cur_origin.is_empty() && cur_origin == self.persisted.api_key_origin {
            Some(self.persisted.api_key.as_str())
        } else {
            None
        }
    }

    /// 导出 `Studio.model()` 标准脱敏 JSON。
    pub fn dump_model_json(&self) -> Value {
        json!({
            "url": self.persisted.url,
            "model": self.persisted.model,
            "defaultModel": DEFAULT_STUDIO_MODEL,
            "officialDeepSeekModel": DEFAULT_STUDIO_MODEL,
            "builtinUrl": DEFAULT_LLM_BASE_URL,
            "hasKey": self.effective_api_key().is_some(),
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

    /// 查询指定 URL 下的密钥长度、变更状态与格式合法性（对应 `Studio.keyState(url)`，严格按 `origin_of` 同源隔离且兼容原版 `core-studio.js` 空态显示）。
    pub fn key_state_json(&self, url: &str) -> Value {
        let norm = if url.trim().is_empty() {
            DEFAULT_LLM_BASE_URL.to_string()
        } else {
            match normalize_llm_base(url) {
                Ok(u) => u,
                Err(_) => {
                    return json!({
                        "length": 0,
                        "changed": false,
                        "valid": true,
                    });
                }
            }
        };
        let Ok(target_origin) = origin_of(&norm) else {
            return json!({
                "length": 0,
                "changed": false,
                "valid": true,
            });
        };
        let persisted_same_origin_key = if !self.persisted.api_key.is_empty()
            && !self.persisted.api_key_origin.is_empty()
            && self.persisted.api_key_origin == target_origin
        {
            self.persisted.api_key.as_str()
        } else {
            ""
        };
        let (candidate, changed) = match (&self.staged_url, &self.staged_key) {
            (Some(su), Some(sk))
                if origin_of(su).ok().as_deref() == Some(target_origin.as_str()) =>
            {
                (sk.as_str(), sk.as_str() != persisted_same_origin_key)
            }
            _ => (persisted_same_origin_key, false),
        };
        let host = extract_url_host(&norm);
        let valid = candidate.is_empty() || validate_api_key(host.as_deref(), candidate).is_ok();
        json!({
            "length": candidate.len(),
            "changed": changed,
            "valid": valid,
        })
    }

    /// 校验并提交保存 Studio 模型配置（成功返回空字符串 `""`，跨源未重填密钥或格式错误返回中文说明）。
    pub fn configure(&mut self, url: &str, model: &str, privileged: bool) -> String {
        let is_restore_default_url = url.trim().is_empty();
        let target_url = if is_restore_default_url {
            DEFAULT_LLM_BASE_URL.to_string()
        } else {
            match normalize_llm_base(url) {
                Ok(u) => u,
                Err(e) => return e.to_string(),
            }
        };
        let target_origin = match origin_of(&target_url) {
            Ok(orig) => orig,
            Err(e) => return e.to_string(),
        };
        let trimmed_model = model.trim();
        let target_model = if trimmed_model.is_empty() {
            DEFAULT_STUDIO_MODEL
        } else {
            trimmed_model
        };

        let effective_key = match (&self.staged_url, &self.staged_key) {
            (Some(su), Some(sk))
                if origin_of(su).ok().as_deref() == Some(target_origin.as_str()) =>
            {
                sk.clone()
            }
            (Some(_), Some(_)) => {
                return "接口地址已更改，请重新编辑并确认对应密钥".to_string();
            }
            _ => {
                if !self.persisted.api_key.is_empty()
                    && self.persisted.api_key_origin != target_origin
                {
                    if is_restore_default_url {
                        String::new()
                    } else {
                        return "更换 Studio 接口地址后，请重新点击密钥设置录入新地址对应的密钥"
                            .to_string();
                    }
                } else {
                    self.persisted.api_key.clone()
                }
            }
        };

        let host = extract_url_host(&target_url);
        if let Err(e) = validate_api_key(host.as_deref(), &effective_key) {
            return e.to_string();
        }

        let next_key_origin = if effective_key.is_empty() {
            String::new()
        } else {
            target_origin
        };

        self.persisted.url = target_url;
        self.persisted.model = target_model.to_string();
        self.persisted.api_key = effective_key;
        self.persisted.api_key_origin = next_key_origin;
        self.persisted.privileged = privileged;
        self.discard_key();

        if let Err(e) = self.save_if_bound() {
            return e.to_string();
        }
        String::new()
    }

    /// 供宿主内部调用 Studio AI 任务时获取同源校验后的有效（BaseURL, Model, ApiKey, Privileged）。
    pub fn active_credentials(&self) -> (&str, &str, &str, bool) {
        (
            &self.persisted.url,
            &self.persisted.model,
            self.effective_api_key().unwrap_or(""),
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
