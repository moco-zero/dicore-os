//! OTA 升级清单（`latest.json`）模型反序列化、12 段规范化签名原文拼接、防降级校验与比亚迪双变体智能选包策略。

use dicore_protocol::DiCoreError;
use serde::{Deserialize, Serialize};

/// 当前冻结对齐的 `latest.json` 清单 Schema 版本号。
pub const OTA_MANIFEST_SCHEMA_VERSION: u32 = 1;

/// Ed25519 规范化签名原文固定协议前缀。
pub const OTA_CANONICAL_PREFIX: &str = "dicore-ota-v1";

/// 单包最大允许字节数（250 MB），防止恶意超大体积溢出。
const MAX_OTA_PACKAGE_BYTES: u64 = 250 * 1024 * 1024;

/// 比亚迪双 Flavor 安装包变体类型枚举。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum OtaPackageVariant {
    /// 比亚迪宋PLUS DM-i / DiLink 免拦截直装版（二进制 Manifest 零 `CATEGORY_HOME`）。
    #[serde(rename = "bydDirect")]
    BydDirect,
    /// 标准系统桌面版（含 `CATEGORY_HOME` 与 `HOME_ONLY`，需 `UID 2000` 免拦截覆盖或标准 Android 桌面环境）。
    #[serde(rename = "standardLauncher")]
    StandardLauncher,
}

impl OtaPackageVariant {
    /// 返回与 `latest.json` 键名一致的标准变体字符串标识。
    pub fn as_str(self) -> &'static str {
        match self {
            Self::BydDirect => "bydDirect",
            Self::StandardLauncher => "standardLauncher",
        }
    }
}

/// 单个构建变体的 APK 包资产元数据。
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct OtaPackageAsset {
    /// 标准安装包文件名（如 `cc.dicore.caros-v0.2.9-sim-byd-direct.apk`）。
    pub file_name: String,
    /// 安装包精确字节大小。
    pub size: u64,
    /// 64 位十六进制 SHA-256 摘要（规范化签名与校验时统一转为小写）。
    pub sha256: String,
    /// 可动态替换的 HTTPS 镜像或模拟器本地回环下载地址列表（与 Ed25519 元数据签名解耦）。
    pub urls: Vec<String>,
}

/// `latest.json` 中同时携带的双变体安装包集合。
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct OtaPackageSet {
    /// 免拦截车机直装版包信息。
    pub byd_direct: OtaPackageAsset,
    /// 标准系统桌面版包信息。
    pub standard_launcher: OtaPackageAsset,
}

/// 与车机仿真及公网分发源冻结对齐的 `latest.json` 标准升级清单结构。
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct OtaManifest {
    /// 清单协议版本（当前固定为 `1`）。
    pub schema_version: u32,
    /// 目标构建整数版本号（如 `209`）。
    pub version_code: u32,
    /// 目标可读版本名（如 `"0.2.9-sim"`）。
    pub version_name: String,
    /// 允许直接在线升级的最低宿主 `versionCode`（如 `200`）。
    pub min_compatible_code: u32,
    /// ISO-8601 发布时间戳字符串。
    pub published_at: String,
    /// 面向车主展示的中文更新日志条目列表。
    pub changelog: Vec<String>,
    /// 双变体安装包元数据。
    pub packages: OtaPackageSet,
    /// 128 位小写十六进制（64 字节）Ed25519 密码学签名。
    pub signature_ed25519: String,
}

/// 经签名校验与宿主上下文评估后的升级决策快照。
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct OtaManifestEvaluation {
    /// 是否存在高于当前宿主版本的可升级新版（`manifest.version_code > current_code`）。
    pub has_update: bool,
    /// 是否与当前已安装版本完全一致（`manifest.version_code == current_code`）。
    pub up_to_date: bool,
    /// 本次按特权状态与当前宿主变体智能选定的目标包变体。
    pub selected_variant: OtaPackageVariant,
    /// 是否允许前端展示「借特权通道切换为标准系统桌面版」复选框（`uid2000_ready && current_is_byd_direct`）。
    pub can_switch_to_standard_launcher: bool,
    /// 选定目标包变体的完整下载与摘要信息。
    pub selected_package: OtaPackageAsset,
    /// 原始已验签清单快照。
    pub manifest: OtaManifest,
}

impl OtaManifest {
    /// 校验清单基础结构合法性（防换行符字段注入、防路径穿越文件名、强制 `https://` 地址与合法十六进制长度）。
    pub fn validate_structure(&self) -> Result<(), DiCoreError> {
        if self.schema_version != OTA_MANIFEST_SCHEMA_VERSION {
            return Err(DiCoreError::InvalidPayload {
                reason: format!(
                    "不支持的升级清单 schemaVersion={}，当前仅支持版本 {}",
                    self.schema_version, OTA_MANIFEST_SCHEMA_VERSION
                ),
            });
        }
        if self.version_code == 0 {
            return Err(DiCoreError::InvalidPayload {
                reason: "升级清单 versionCode 必须大于 0".to_string(),
            });
        }
        validate_single_line_field(&self.version_name, "versionName")?;
        validate_single_line_field(&self.published_at, "publishedAt")?;
        validate_package_asset(&self.packages.byd_direct, "packages.bydDirect")?;
        validate_package_asset(
            &self.packages.standard_launcher,
            "packages.standardLauncher",
        )?;

        let sig = self.signature_ed25519.trim();
        if sig.len() != 128 || !sig.bytes().all(|b| b.is_ascii_hexdigit()) {
            return Err(DiCoreError::InvalidPayload {
                reason: "升级清单 signatureEd25519 必须为 128 位十六进制字符串".to_string(),
            });
        }
        Ok(())
    }

    /// 按冻结契约拼接 12 段 UTF-8 规范化签名原文（解耦 `urls` 数组以支持 CDN 与模拟器本地 HTTPS 动态镜像）。
    ///
    /// 格式：
    /// `dicore-ota-v1\n{versionCode}\n{versionName}\n{minCompatibleCode}\n{publishedAt}\n{bydDirect.fileName}\n{bydDirect.size}\n{bydDirect.sha256}\n{standardLauncher.fileName}\n{standardLauncher.size}\n{standardLauncher.sha256}\n{changelog各行以\n连接}`
    pub fn canonical_signing_payload(&self) -> String {
        format!(
            "{}\n{}\n{}\n{}\n{}\n{}\n{}\n{}\n{}\n{}\n{}\n{}",
            OTA_CANONICAL_PREFIX,
            self.version_code,
            self.version_name,
            self.min_compatible_code,
            self.published_at,
            self.packages.byd_direct.file_name,
            self.packages.byd_direct.size,
            self.packages.byd_direct.sha256.trim().to_ascii_lowercase(),
            self.packages.standard_launcher.file_name,
            self.packages.standard_launcher.size,
            self.packages
                .standard_launcher
                .sha256
                .trim()
                .to_ascii_lowercase(),
            self.changelog.join("\n"),
        )
    }

    /// 按选定变体读取对应的安装包资产元数据。
    pub fn package_for_variant(&self, variant: OtaPackageVariant) -> &OtaPackageAsset {
        match variant {
            OtaPackageVariant::BydDirect => &self.packages.byd_direct,
            OtaPackageVariant::StandardLauncher => &self.packages.standard_launcher,
        }
    }
}

/// 反序列化并校验 `latest.json` 基础结构（尚未执行密码学验签）。
pub fn parse_ota_manifest(manifest_json: &str) -> Result<OtaManifest, DiCoreError> {
    let manifest: OtaManifest =
        serde_json::from_str(manifest_json).map_err(|e| DiCoreError::InvalidPayload {
            reason: format!("升级清单 JSON 解析失败: {e}"),
        })?;
    manifest.validate_structure()?;
    Ok(manifest)
}

/// 严格升级版本防降级与最低兼容基线校验（用于下载与安装前置硬门禁：同版本与低版本一律拒绝）。
pub fn verify_upgrade_version_gate(
    target_version_code: u32,
    current_version_code: u32,
    min_compatible_code: u32,
) -> Result<(), DiCoreError> {
    if target_version_code < current_version_code {
        return Err(DiCoreError::Conflict {
            reason: format!(
                "安全防降级拦截：远端版本 (Build {target_version_code}) 低于当前已安装版本 (Build {current_version_code})，严禁降级覆盖"
            ),
        });
    }
    if target_version_code == current_version_code {
        return Err(DiCoreError::Conflict {
            reason: format!(
                "当前已安装最新版本 (Build {current_version_code})，拒绝重复覆盖同版本安装包"
            ),
        });
    }
    if current_version_code < min_compatible_code {
        return Err(DiCoreError::Conflict {
            reason: format!(
                "当前版本 (Build {current_version_code}) 低于目标版本最低在线升级基线 (Build {min_compatible_code})，请使用手机扫码快传升级"
            ),
        });
    }
    Ok(())
}

/// 比亚迪双变体智能选包策略：
/// 1. `!uid2000_ready` 时强制锁定 `bydDirect`（彻底规避车机原生安装器拦截含 `CATEGORY_HOME` 的桌面包）；
/// 2. `uid2000_ready` 时默认保持与当前宿主同变体，仅当 `prefer_standard_launcher == true`（或当前已是 `standardLauncher`）时选用 `standardLauncher`。
pub fn select_package_variant(
    current_is_byd_direct: bool,
    uid2000_ready: bool,
    prefer_standard_launcher: bool,
) -> OtaPackageVariant {
    if !uid2000_ready {
        OtaPackageVariant::BydDirect
    } else if prefer_standard_launcher || !current_is_byd_direct {
        OtaPackageVariant::StandardLauncher
    } else {
        OtaPackageVariant::BydDirect
    }
}

/// 对已通过 Ed25519 验签的清单执行防重放降级检查与双变体智能选包评估。
///
/// - 若 `manifest.version_code < current_version_code`：立即按防降级攻击硬拒绝；
/// - 若 `manifest.version_code == current_version_code`：返回 `has_update = false, up_to_date = true`；
/// - 若 `manifest.version_code > current_version_code`：进一步核验 `min_compatible_code` 并输出目标升级包。
pub fn evaluate_verified_manifest(
    manifest: OtaManifest,
    current_version_code: u32,
    current_is_byd_direct: bool,
    uid2000_ready: bool,
    prefer_standard_launcher: bool,
) -> Result<OtaManifestEvaluation, DiCoreError> {
    if manifest.version_code < current_version_code {
        return Err(DiCoreError::Conflict {
            reason: format!(
                "安全防降级拦截：更新源清单版本 (Build {}) 低于当前已安装版本 (Build {})",
                manifest.version_code, current_version_code
            ),
        });
    }
    let selected_variant = select_package_variant(
        current_is_byd_direct,
        uid2000_ready,
        prefer_standard_launcher,
    );
    let mut selected_package = manifest.package_for_variant(selected_variant).clone();
    selected_package.sha256 = selected_package.sha256.trim().to_ascii_lowercase();

    if manifest.version_code == current_version_code {
        return Ok(OtaManifestEvaluation {
            has_update: false,
            up_to_date: true,
            selected_variant,
            can_switch_to_standard_launcher: uid2000_ready && current_is_byd_direct,
            selected_package,
            manifest,
        });
    }

    verify_upgrade_version_gate(
        manifest.version_code,
        current_version_code,
        manifest.min_compatible_code,
    )?;

    Ok(OtaManifestEvaluation {
        has_update: true,
        up_to_date: false,
        selected_variant,
        can_switch_to_standard_launcher: uid2000_ready && current_is_byd_direct,
        selected_package,
        manifest,
    })
}

fn validate_single_line_field(raw: &str, field_name: &str) -> Result<(), DiCoreError> {
    let trimmed = raw.trim();
    if trimmed.is_empty() || trimmed.len() > 128 {
        return Err(DiCoreError::InvalidPayload {
            reason: format!("升级清单字段 {field_name} 不能为空或超过 128 字符"),
        });
    }
    if raw.contains('\n') || raw.contains('\r') {
        return Err(DiCoreError::InvalidPayload {
            reason: format!("升级清单字段 {field_name} 严禁包含换行符"),
        });
    }
    Ok(())
}

fn validate_package_asset(asset: &OtaPackageAsset, label: &str) -> Result<(), DiCoreError> {
    let fname = asset.file_name.trim();
    if fname.is_empty()
        || fname.len() > 128
        || asset.file_name.contains('\n')
        || asset.file_name.contains('\r')
        || fname.contains('/')
        || fname.contains('\\')
        || fname.contains("..")
        || !fname.to_ascii_lowercase().ends_with(".apk")
    {
        return Err(DiCoreError::InvalidPayload {
            reason: format!("升级清单 {label}.fileName 非法，必须为纯 .apk 文件名"),
        });
    }
    if asset.size == 0 || asset.size > MAX_OTA_PACKAGE_BYTES {
        return Err(DiCoreError::InvalidPayload {
            reason: format!("升级清单 {label}.size 超出合法范围 (1 B ~ 250 MB)"),
        });
    }
    let sha = asset.sha256.trim();
    if sha.len() != 64 || !sha.bytes().all(|b| b.is_ascii_hexdigit()) {
        return Err(DiCoreError::InvalidPayload {
            reason: format!("升级清单 {label}.sha256 必须为 64 位十六进制摘要"),
        });
    }
    if asset.urls.is_empty() {
        return Err(DiCoreError::InvalidPayload {
            reason: format!("升级清单 {label}.urls 至少需包含 1 个 HTTPS 下载地址"),
        });
    }
    for url in &asset.urls {
        let u = url.trim();
        if !u.to_ascii_lowercase().starts_with("https://") || u.contains('\n') || u.contains('\r') {
            return Err(DiCoreError::InvalidPayload {
                reason: format!("升级清单 {label}.urls 仅允许 HTTPS 加密地址: {u}"),
            });
        }
    }
    Ok(())
}
