//! 本机 ADB TCP 24 字节小端序帧编解码与 RSA SHA-1 DigestInfo 签名摘要封装协议。

use std::io::{Read, Write};

use dicore_protocol::DiCoreError;

/// ADB `CNXN` 握手指令魔数（`"CNXN"` 小端）。
pub const CMD_CNXN: u32 = 0x4E58_4E43;
/// ADB `AUTH` 密钥挑战/响应指令魔数（`"AUTH"` 小端）。
pub const CMD_AUTH: u32 = 0x4854_5541;
/// ADB `OPEN` 打开流通道指令魔数（`"OPEN"` 小端）。
pub const CMD_OPEN: u32 = 0x4E45_504F;
/// ADB `OKAY` 流确认指令魔数（`"OKAY"` 小端）。
pub const CMD_OKAY: u32 = 0x5941_4B4F;
/// ADB `WRTE` 流数据写入指令魔数（`"WRTE"` 小端）。
pub const CMD_WRTE: u32 = 0x4554_5257;
/// ADB `CLSE` 流关闭指令魔数（`"CLSE"` 小端）。
pub const CMD_CLSE: u32 = 0x4553_4C43;

/// 标准 ADB 协议版本号（`0x01000000`）。
pub const ADB_PROTOCOL_VERSION: u32 = 0x0100_0000;
/// 本机回环握手声明的最大单帧数据负载字节数。
pub const ADB_MAX_PAYLOAD: u32 = 4096;
/// 接收端允许的最大安全单帧负载上限（64 KiB，防止畸形帧内存耗尽）。
const MAX_ALLOWED_READ_PAYLOAD: usize = 65_536;

/// `AUTH_TOKEN` 挑战包类型（`arg0 = 1`）。
pub const AUTH_TYPE_TOKEN: u32 = 1;
/// `AUTH_SIGNATURE` 签名响应包类型（`arg0 = 2`）。
pub const AUTH_TYPE_SIGNATURE: u32 = 2;
/// `AUTH_RSAPUBLICKEY` 公钥注册包类型（`arg0 = 3`）。
pub const AUTH_TYPE_RSAPUBLICKEY: u32 = 3;

/// PKCS#1 v1.5 `NONEwithRSA` 签名所需的 15 字节 ASN.1 SHA-1 DigestInfo 头部。
const ASN1_SHA1_DIGEST_INFO_PREFIX: [u8; 15] = [
    0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2B, 0x0E, 0x03, 0x02, 0x1A, 0x05, 0x00, 0x04, 0x14,
];

/// 计算 ADB 数据负载字节累加校验和。
pub fn payload_checksum(data: &[u8]) -> u32 {
    data.iter()
        .fold(0u32, |acc, &b| acc.wrapping_add(u32::from(b)))
}

/// 将 `adbd` 下发的 20 字节挑战 Token 封装为 35 字节 ASN.1 SHA-1 DigestInfo 待签名消息。
pub fn build_sha1_digest_info(token: &[u8]) -> Result<[u8; 35], DiCoreError> {
    if token.len() != 20 {
        return Err(DiCoreError::InvalidPayload {
            reason: format!("ADB AUTH Token 长度必须为 20 字节，实际为 {}", token.len()),
        });
    }
    let mut buf = [0u8; 35];
    buf[..15].copy_from_slice(&ASN1_SHA1_DIGEST_INFO_PREFIX);
    buf[15..].copy_from_slice(token);
    Ok(buf)
}

/// 单条 ADB 传输层协议帧。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AdbPacket {
    /// 指令魔数（`CNXN` / `AUTH` / `OPEN` / `OKAY` / `WRTE` / `CLSE`）。
    pub command: u32,
    /// 参数 0（如本地流 ID、协议版本或 AUTH 子类型）。
    pub arg0: u32,
    /// 参数 1（如远端流 ID 或最大负载长度）。
    pub arg1: u32,
    /// 二进制数据负载。
    pub payload: Vec<u8>,
}

impl AdbPacket {
    /// 构造一条新的 ADB 协议帧。
    pub fn new(command: u32, arg0: u32, arg1: u32, payload: impl Into<Vec<u8>>) -> Self {
        Self {
            command,
            arg0,
            arg1,
            payload: payload.into(),
        }
    }

    /// 序列化为 24 字节小端头 + 负载字节数组。
    pub fn encode(&self) -> Vec<u8> {
        #[allow(clippy::cast_possible_truncation)]
        let len = self.payload.len() as u32;
        let sum = payload_checksum(&self.payload);
        let magic = !self.command;

        let mut out = Vec::with_capacity(24 + self.payload.len());
        out.extend_from_slice(&self.command.to_le_bytes());
        out.extend_from_slice(&self.arg0.to_le_bytes());
        out.extend_from_slice(&self.arg1.to_le_bytes());
        out.extend_from_slice(&len.to_le_bytes());
        out.extend_from_slice(&sum.to_le_bytes());
        out.extend_from_slice(&magic.to_le_bytes());
        out.extend_from_slice(&self.payload);
        out
    }

    /// 将编码后的帧完整写入字节流并刷新。
    pub fn write_to<W: Write>(&self, writer: &mut W) -> Result<(), DiCoreError> {
        let raw = self.encode();
        writer
            .write_all(&raw)
            .and_then(|()| writer.flush())
            .map_err(|e| DiCoreError::IoFailure {
                reason: format!("ADB 协议帧写入失败: {e}"),
            })
    }

    /// 从字节流读取并校验单条 ADB 协议帧（含魔数反码校验与负载累加和校验）。
    pub fn read_from<R: Read>(reader: &mut R) -> Result<Self, DiCoreError> {
        let mut hdr = [0u8; 24];
        reader
            .read_exact(&mut hdr)
            .map_err(|e| DiCoreError::IoFailure {
                reason: format!("读取 ADB 24 字节帧头失败: {e}"),
            })?;

        let command = u32::from_le_bytes([hdr[0], hdr[1], hdr[2], hdr[3]]);
        let arg0 = u32::from_le_bytes([hdr[4], hdr[5], hdr[6], hdr[7]]);
        let arg1 = u32::from_le_bytes([hdr[8], hdr[9], hdr[10], hdr[11]]);
        let size = u32::from_le_bytes([hdr[12], hdr[13], hdr[14], hdr[15]]) as usize;
        let expected_sum = u32::from_le_bytes([hdr[16], hdr[17], hdr[18], hdr[19]]);
        let magic = u32::from_le_bytes([hdr[20], hdr[21], hdr[22], hdr[23]]);

        if magic != !command {
            return Err(DiCoreError::InvalidPayload {
                reason: format!(
                    "ADB 帧头魔数反码校验失败(cmd={command:#010x}, magic={magic:#010x})"
                ),
            });
        }
        if size > MAX_ALLOWED_READ_PAYLOAD {
            return Err(DiCoreError::InvalidPayload {
                reason: format!("ADB 帧负载超限: {size} > {MAX_ALLOWED_READ_PAYLOAD}"),
            });
        }

        let mut payload = vec![0u8; size];
        if size > 0 {
            reader
                .read_exact(&mut payload)
                .map_err(|e| DiCoreError::IoFailure {
                    reason: format!("读取 ADB 帧负载失败: {e}"),
                })?;
        }
        let actual_sum = payload_checksum(&payload);
        if actual_sum != expected_sum {
            return Err(DiCoreError::InvalidPayload {
                reason: format!(
                    "ADB 负载校验和不匹配(expected={expected_sum}, actual={actual_sum})"
                ),
            });
        }

        Ok(Self {
            command,
            arg0,
            arg1,
            payload,
        })
    }
}
