//! OTA Ed25519 清单密码学签名校验与 APK 文件流式 SHA-256 恒定时间摘要核验器。

use std::fs::File;
use std::io::Read;
use std::path::Path;

use dicore_protocol::DiCoreError;
use ed25519_dalek::{Signature, VerifyingKey};
use sha2::{Digest, Sha256};

use crate::manifest::OtaManifest;

/// 内置默认正式版永久 OTA Ed25519 公钥（32 字节 / 64 位小写 hex；与离线永久密钥保险箱严格配对，编译期未注入 `DICORE_OTA_PUBKEY_HEX` 时生效）。
pub const DEFAULT_OTA_PUBKEY_HEX: &str =
    "1d50131b9dae441b1a627f5aa872763d74ecb739ced30acfa7f4fffc13df04e8";

/// APK 标准 ZIP 文件魔数头（`PK\x03\x04`）。
const APK_ZIP_MAGIC: [u8; 4] = [0x50, 0x4B, 0x03, 0x04];

/// 流式校验分块大小（16 KB，兼顾车机闪存顺序读吞吐与极低栈内存开销）。
const STREAM_CHUNK_BYTES: usize = 16 * 1024;

/// 读取当前生效的编译期或默认内置 32 字节 Ed25519 公钥（64 位十六进制字符串）。
pub fn active_ota_pubkey_hex() -> &'static str {
    match option_env!("DICORE_OTA_PUBKEY_HEX") {
        Some(raw) if !raw.trim().is_empty() => raw.trim(),
        _ => DEFAULT_OTA_PUBKEY_HEX,
    }
}

/// 使用编译期固化（或回退默认）的 Ed25519 公钥校验 `OtaManifest` 密码学签名。
pub fn verify_manifest_signature(manifest: &OtaManifest) -> Result<(), DiCoreError> {
    verify_manifest_signature_with_key(manifest, active_ota_pubkey_hex())
}

/// 使用指定的 64 位 hex Ed25519 公钥严格校验 `OtaManifest` 规范化 12 段原文签名（`verify_strict` 防可塑性伪造）。
pub fn verify_manifest_signature_with_key(
    manifest: &OtaManifest,
    pubkey_hex: &str,
) -> Result<(), DiCoreError> {
    manifest.validate_structure()?;

    let pub_vec = decode_exact_hex(pubkey_hex.trim(), 32, "Ed25519 公钥")?;
    let mut pub_bytes = [0u8; 32];
    pub_bytes.copy_from_slice(&pub_vec);

    let verifying_key =
        VerifyingKey::from_bytes(&pub_bytes).map_err(|_| DiCoreError::InvalidPayload {
            reason: "OTA Ed25519 公钥不是有效的曲线点".to_string(),
        })?;

    let sig_vec = decode_exact_hex(manifest.signature_ed25519.trim(), 64, "signatureEd25519")?;
    let mut sig_bytes = [0u8; 64];
    sig_bytes.copy_from_slice(&sig_vec);
    let signature = Signature::from_bytes(&sig_bytes);

    let canonical = manifest.canonical_signing_payload();
    verifying_key
        .verify_strict(canonical.as_bytes(), &signature)
        .map_err(|_| DiCoreError::InvalidPayload {
            reason: "升级清单 Ed25519 数字签名校验失败，清单元数据可能已被篡改或签名密钥不匹配"
                .to_string(),
        })
}

/// 计算内存字节切片的小写 64 位十六进制 SHA-256 摘要。
pub fn compute_sha256_hex(data: &[u8]) -> String {
    let digest = Sha256::digest(data);
    encode_lower_hex(&digest)
}

/// 恒定时间字节数组相等性比对（无提前短路分支，阻断摘要侧信道时序探测）。
pub fn constant_time_eq_bytes(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() {
        return false;
    }
    let mut diff = 0u8;
    for (&lhs, &rhs) in a.iter().zip(b.iter()) {
        diff |= lhs ^ rhs;
    }
    diff == 0
}

/// 解码两个 64 位十六进制 SHA-256 摘要并以恒定时间比对原始 32 字节。
pub fn verify_sha256_hex_constant_time(
    expected_hex: &str,
    actual_hex: &str,
) -> Result<(), DiCoreError> {
    let exp_bytes = decode_exact_hex(expected_hex.trim(), 32, "期望 SHA-256")?;
    let act_bytes = decode_exact_hex(actual_hex.trim(), 32, "实际 SHA-256")?;
    if !constant_time_eq_bytes(&exp_bytes, &act_bytes) {
        return Err(DiCoreError::InvalidPayload {
            reason: "升级包 SHA-256 完整性校验未通过，文件可能损坏或被篡改".to_string(),
        });
    }
    Ok(())
}

/// 对磁盘已下载的 APK 文件执行 `16 KB` 分块流式读取，依次校验：
/// 1. ZIP/APK 4 字节魔数头 `PK\x03\x04`；
/// 2. 实际总字节数等于 `expected_size`；
/// 3. 流式计算的 SHA-256 与 `expected_sha256_hex` 恒定时间比对一致。
pub fn verify_apk_file_digest(
    path: &Path,
    expected_size: u64,
    expected_sha256_hex: &str,
) -> Result<String, DiCoreError> {
    if expected_size < 4 {
        return Err(DiCoreError::InvalidPayload {
            reason: format!("期望 APK 字节大小非法 ({expected_size})"),
        });
    }
    let expected_raw = decode_exact_hex(expected_sha256_hex.trim(), 32, "期望 APK SHA-256")?;

    let mut file = File::open(path).map_err(|e| DiCoreError::IoFailure {
        reason: format!("无法打开待校验的升级安装包 {}: {e}", path.display()),
    })?;

    let mut hasher = Sha256::new();
    let mut buf = [0u8; STREAM_CHUNK_BYTES];
    let mut total_read: u64 = 0;
    let mut magic_buf = [0u8; 4];
    let mut magic_filled: usize = 0;

    loop {
        let n = file.read(&mut buf).map_err(|e| DiCoreError::IoFailure {
            reason: format!("读取待校验升级安装包失败: {e}"),
        })?;
        if n == 0 {
            break;
        }
        if magic_filled < 4 {
            let copy_len = (4 - magic_filled).min(n);
            magic_buf[magic_filled..magic_filled + copy_len].copy_from_slice(&buf[..copy_len]);
            magic_filled += copy_len;
            if magic_filled == 4 && magic_buf != APK_ZIP_MAGIC {
                return Err(DiCoreError::InvalidPayload {
                    reason: "下载文件不是合法的 APK (ZIP) 二进制安装包".to_string(),
                });
            }
        }
        total_read = total_read.saturating_add(n as u64);
        if total_read > expected_size {
            return Err(DiCoreError::InvalidPayload {
                reason: format!("升级包实际文件大小超出清单声明大小 (实际 > {expected_size} 字节)"),
            });
        }
        hasher.update(&buf[..n]);
    }

    if magic_filled < 4 || magic_buf != APK_ZIP_MAGIC {
        return Err(DiCoreError::InvalidPayload {
            reason: "下载文件长度不足或不是合法的 APK 安装包".to_string(),
        });
    }
    if total_read != expected_size {
        return Err(DiCoreError::InvalidPayload {
            reason: format!(
                "升级包字节大小不匹配：清单声明 {expected_size} 字节，实际下载 {total_read} 字节"
            ),
        });
    }

    let actual_digest = hasher.finalize();
    if !constant_time_eq_bytes(&expected_raw, &actual_digest) {
        return Err(DiCoreError::InvalidPayload {
            reason: "升级包 SHA-256 哈希校验不一致，已拒绝安装并丢弃损坏文件".to_string(),
        });
    }

    Ok(encode_lower_hex(&actual_digest))
}

fn decode_exact_hex(
    hex_str: &str,
    expected_byte_len: usize,
    label: &str,
) -> Result<Vec<u8>, DiCoreError> {
    if hex_str.len() != expected_byte_len * 2 {
        return Err(DiCoreError::InvalidPayload {
            reason: format!(
                "{label} 十六进制长度错误：期望 {} 字符，实际 {} 字符",
                expected_byte_len * 2,
                hex_str.len()
            ),
        });
    }
    let bytes = hex_str.as_bytes();
    let mut out = Vec::with_capacity(expected_byte_len);
    let mut idx = 0;
    while idx < bytes.len() {
        let hi = hex_nibble(bytes[idx]).ok_or_else(|| DiCoreError::InvalidPayload {
            reason: format!("{label} 包含非法十六进制字符"),
        })?;
        let lo = hex_nibble(bytes[idx + 1]).ok_or_else(|| DiCoreError::InvalidPayload {
            reason: format!("{label} 包含非法十六进制字符"),
        })?;
        out.push((hi << 4) | lo);
        idx += 2;
    }
    Ok(out)
}

fn hex_nibble(b: u8) -> Option<u8> {
    match b {
        b'0'..=b'9' => Some(b - b'0'),
        b'a'..=b'f' => Some(b - b'a' + 10),
        b'A'..=b'F' => Some(b - b'A' + 10),
        _ => None,
    }
}

fn encode_lower_hex(bytes: &[u8]) -> String {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut out = String::with_capacity(bytes.len() * 2);
    for &b in bytes {
        out.push(HEX[(b >> 4) as usize] as char);
        out.push(HEX[(b & 0x0F) as usize] as char);
    }
    out
}
