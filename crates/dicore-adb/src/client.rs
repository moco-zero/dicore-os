//! 对齐原版 `LocalAdbShell.java` 的本机 `127.0.0.1:5555` ADB 握手与 Shell 命令执行器。

use std::net::{IpAddr, Shutdown, SocketAddr, TcpStream};
use std::time::{Duration, Instant};

use dicore_protocol::DiCoreError;
use serde::{Deserialize, Serialize};

use crate::protocol::{
    build_sha1_digest_info, AdbPacket, ADB_MAX_PAYLOAD, ADB_PROTOCOL_VERSION,
    AUTH_TYPE_RSAPUBLICKEY, AUTH_TYPE_SIGNATURE, AUTH_TYPE_TOKEN, CMD_AUTH, CMD_CLSE, CMD_CNXN,
    CMD_OKAY, CMD_OPEN, CMD_WRTE,
};

/// 车机本机无线调试默认监听地址（`127.0.0.1:5555`）。
pub const DEFAULT_LOCAL_ADB_ADDR: &str = "127.0.0.1:5555";
/// Shell 命令退出码回传边界标记前缀。
const RC_MARKER_PREFIX: &str = "__CAROS_RC_";
/// 单次 Shell 执行允许捕获的最大标准输出字节数（32 KB）。
const MAX_OUTPUT_BYTES: usize = 32_000;
/// 输出超 32 KB 截断时用于保留末尾退出码标记的滑动窗口大小（字节）。
const RC_TAIL_WINDOW_BYTES: usize = 128;

/// 本机 ADB Shell 命令执行结果。
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AdbExecResult {
    /// 命令退出码是否为 `0`。
    pub ok: bool,
    /// 执行通道标识（固定 `"local_adb"`）。
    pub mode: String,
    /// Shell 真实退出状态码。
    pub exit_code: i32,
    /// 剥离退出码标记后的命令标准输出与错误合并文本。
    pub output: String,
}

/// 供宿主 AndroidKeyStore 或单测注入的 ADB `AUTH` 挑战签名接口。
pub trait AdbTokenSigner {
    /// 对 35 字节 ASN.1 SHA-1 DigestInfo 执行 RSA PKCS#1 v1.5 私钥签名。
    fn sign_digest_info(&self, digest_info: &[u8; 35]) -> Result<Vec<u8>, DiCoreError>;

    /// 可选提供用于首次配对弹窗的 `AUTH(3)` 公钥负载（静默后台执行时返回 `None` 确保零弹窗）。
    fn enroll_public_key(&self) -> Option<Vec<u8>> {
        None
    }
}

/// 免认证或未持密钥时的默认空签名器。
#[derive(Debug, Default, Clone, Copy)]
pub struct NoAuthSigner;

impl AdbTokenSigner for NoAuthSigner {
    fn sign_digest_info(&self, _digest_info: &[u8; 35]) -> Result<Vec<u8>, DiCoreError> {
        Err(DiCoreError::PermissionDenied {
            plugin_id: "local_adb".to_string(),
            required_domain: "adb.keystore_identity".to_string(),
        })
    }
}

/// 强制校验目标套接字地址严格位于本机回环边界（仅允许 IPv4 `127.0.0.0/8` 或 IPv6 `[::1]`，且端口非 `0`）。
///
/// 硬拦截未指定地址（`0.0.0.0` / `[::]`）、局域网私网、链路本地、公网地址以及 IPv4-mapped IPv6（`[::ffff:...]`），
/// 杜绝 `jni_adb` 或 `LocalAdbClient` 被滥用于向外部主机发起 TCP 探测或发送 `AndroidKeyStore` RSA 认证签名。
pub fn ensure_loopback_adb_addr(addr: SocketAddr) -> Result<SocketAddr, DiCoreError> {
    let is_strict_loopback = match addr.ip() {
        IpAddr::V4(v4) => v4.is_loopback(),
        IpAddr::V6(v6) => v6.is_loopback(),
    };
    if !is_strict_loopback {
        return Err(DiCoreError::PermissionDenied {
            plugin_id: "local_adb".to_string(),
            required_domain: format!("adb.loopback_only(rejected={addr})"),
        });
    }
    if addr.port() == 0 {
        return Err(DiCoreError::InvalidPayload {
            reason: format!("非法本机 ADB 端口 0: '{addr}'"),
        });
    }
    Ok(addr)
}

/// 解析并校验本机回环 ADB 目标地址（空串自动回退为默认 `127.0.0.1:5555`）。
pub fn parse_loopback_adb_addr(raw_addr: &str) -> Result<SocketAddr, DiCoreError> {
    let target_str = if raw_addr.trim().is_empty() {
        DEFAULT_LOCAL_ADB_ADDR
    } else {
        raw_addr.trim()
    };
    let parsed = target_str
        .parse::<SocketAddr>()
        .map_err(|e| DiCoreError::InvalidPayload {
            reason: format!("非法本机 ADB 地址 '{target_str}': {e}"),
        })?;
    ensure_loopback_adb_addr(parsed)
}

/// 快速探测本机回环 `127.0.0.1:5555`（或指定回环端口）ADB 是否在 `timeout_ms`（默认 350ms）内可达；非回环地址直接返回 `false`。
pub fn probe_local_adb_port(addr_str: &str, timeout_ms: u64) -> bool {
    let Ok(addr) = parse_loopback_adb_addr(addr_str) else {
        return false;
    };
    TcpStream::connect_timeout(&addr, Duration::from_millis(timeout_ms.clamp(50, 3_000))).is_ok()
}

/// 零弹窗、不拉起 `shell:` 子进程的本机回环 ADB `CMD_AUTH` 真实授信探针。
///
/// 仅执行 `CMD_CNXN -> (可选 CMD_AUTH(1) -> CMD_AUTH(2)) -> CMD_CNXN` 握手并在确认后立即关闭 TCP 连接，
/// 严禁发送 `AUTH_RSAPUBLICKEY`（零车机配对弹窗）与 `CMD_OPEN`（零 Shell 进程开销），
/// 用于消除 App 冷启动、车机重启或配对取消后的 `uid2000Ready` 假阳。
pub fn verify_local_adb_auth(
    addr_str: &str,
    timeout_ms: u64,
    signer: &dyn AdbTokenSigner,
) -> Result<(), DiCoreError> {
    let addr = parse_loopback_adb_addr(addr_str)?;
    LocalAdbClient::new(addr).verify_auth(timeout_ms, signer)
}

/// 屏蔽 `enroll_public_key` 的只读签名包装器，确保状态探针在任何签名器实现下均不可能触发配对弹窗。
struct VerifyOnlySigner<'a>(&'a dyn AdbTokenSigner);

impl AdbTokenSigner for VerifyOnlySigner<'_> {
    fn sign_digest_info(&self, digest_info: &[u8; 35]) -> Result<Vec<u8>, DiCoreError> {
        self.0.sign_digest_info(digest_info)
    }

    fn enroll_public_key(&self) -> Option<Vec<u8>> {
        None
    }
}

/// 纯 Rust 本机 ADB TCP 客户端。
#[derive(Debug, Clone)]
pub struct LocalAdbClient {
    target_addr: SocketAddr,
    connect_timeout: Duration,
}

impl LocalAdbClient {
    /// 创建连接指定套接字地址的本机 ADB 客户端。
    pub fn new(target_addr: SocketAddr) -> Self {
        Self {
            target_addr,
            connect_timeout: Duration::from_millis(1_200),
        }
    }

    /// 创建连接默认 `127.0.0.1:5555` 的客户端。
    pub fn localhost_default() -> Result<Self, DiCoreError> {
        let addr = parse_loopback_adb_addr(DEFAULT_LOCAL_ADB_ADDR)?;
        Ok(Self::new(addr))
    }

    /// 零弹窗、零 `shell:` 子进程核验当前密钥是否已获本机 `adbd` 真实授信（拿到 `CMD_CNXN` 即刻关闭连接）。
    pub fn verify_auth(
        &self,
        timeout_ms: u64,
        signer: &dyn AdbTokenSigner,
    ) -> Result<(), DiCoreError> {
        let rw_timeout = Duration::from_millis(timeout_ms.clamp(300, 5_000));
        let verify_signer = VerifyOnlySigner(signer);
        let stream = self.connect_and_authenticate(rw_timeout, &verify_signer, false)?;
        let _ = stream.shutdown(Shutdown::Both);
        Ok(())
    }

    fn connect_and_authenticate(
        &self,
        handshake_timeout: Duration,
        signer: &dyn AdbTokenSigner,
        allow_enroll: bool,
    ) -> Result<TcpStream, DiCoreError> {
        let loopback_addr = ensure_loopback_adb_addr(self.target_addr)?;
        let conn_timeout = self.connect_timeout.min(handshake_timeout);
        let mut stream = TcpStream::connect_timeout(&loopback_addr, conn_timeout).map_err(|e| {
            DiCoreError::IoFailure {
                reason: format!("连接本机 adbd ({loopback_addr}) 失败: {e}"),
            }
        })?;
        let _ = stream.set_nodelay(true);
        let _ = stream.set_read_timeout(Some(handshake_timeout));
        let _ = stream.set_write_timeout(Some(handshake_timeout));

        // 1. 发送 CNXN 握手并处理可选的 AUTH(1) 挑战
        AdbPacket::new(
            CMD_CNXN,
            ADB_PROTOCOL_VERSION,
            ADB_MAX_PAYLOAD,
            b"host::\0".to_vec(),
        )
        .write_to(&mut stream)?;

        let first_reply = AdbPacket::read_from(&mut stream)?;
        if first_reply.command == CMD_AUTH && first_reply.arg0 == AUTH_TYPE_TOKEN {
            let digest = build_sha1_digest_info(&first_reply.payload)?;
            let sig = signer.sign_digest_info(&digest)?;
            AdbPacket::new(CMD_AUTH, AUTH_TYPE_SIGNATURE, 0, sig).write_to(&mut stream)?;

            let second_reply = AdbPacket::read_from(&mut stream)?;
            if second_reply.command == CMD_AUTH && second_reply.arg0 == AUTH_TYPE_TOKEN {
                let pubkey_opt = if allow_enroll {
                    signer.enroll_public_key()
                } else {
                    None
                };
                if let Some(pubkey) = pubkey_opt {
                    let _ = stream.set_read_timeout(Some(Duration::from_secs(120)));
                    if AdbPacket::new(CMD_AUTH, AUTH_TYPE_RSAPUBLICKEY, 0, pubkey)
                        .write_to(&mut stream)
                        .is_err()
                    {
                        return Err(DiCoreError::PermissionDenied {
                            plugin_id: "local_adb".to_string(),
                            required_domain: "adb.enroll_rejected".to_string(),
                        });
                    }
                    // 实车用户在授权框点击“取消/拒绝”或 120s 超时未确认时，AOSP adbd 会直接关闭 TCP 连接（EOF）
                    // 或使读超时失败，必须统一归一为 adb.enroll_rejected，严禁泄漏为普通 IoFailure 导致假阳
                    match AdbPacket::read_from(&mut stream) {
                        Ok(enrolled) if enrolled.command == CMD_CNXN => {}
                        Ok(_) | Err(_) => {
                            return Err(DiCoreError::PermissionDenied {
                                plugin_id: "local_adb".to_string(),
                                required_domain: "adb.enroll_rejected".to_string(),
                            });
                        }
                    }
                } else {
                    return Err(DiCoreError::PermissionDenied {
                        plugin_id: "local_adb".to_string(),
                        required_domain: "adb.key_not_trusted".to_string(),
                    });
                }
            } else if second_reply.command != CMD_CNXN {
                return Err(DiCoreError::IoFailure {
                    reason: format!("ADB AUTH 后未收到 CNXN: {:#010x}", second_reply.command),
                });
            }
        } else if first_reply.command != CMD_CNXN {
            return Err(DiCoreError::IoFailure {
                reason: format!("ADB 握手预期 CNXN，实际收到 {:#010x}", first_reply.command),
            });
        }
        Ok(stream)
    }

    /// 执行一条本机 ADB Shell 命令并解析真实退出码（强制校验回环地址，超时钳位 `2000..=25000 ms`）。
    pub fn exec_shell(
        &self,
        command: &str,
        timeout_ms: u64,
        signer: &dyn AdbTokenSigner,
    ) -> Result<AdbExecResult, DiCoreError> {
        let _ = ensure_loopback_adb_addr(self.target_addr)?;
        let cmd_trimmed = command.trim();
        if cmd_trimmed.is_empty() {
            return Err(DiCoreError::InvalidPayload {
                reason: "ADB Shell 命令不能为空".to_string(),
            });
        }

        let safe_timeout = Duration::from_millis(timeout_ms.clamp(2_000, 25_000));
        let mut stream =
            self.connect_and_authenticate(Duration::from_millis(3_000), signer, true)?;

        // 2. 发送 OPEN("shell:...") 打开流通道（local_id = 1）
        let _ = stream.set_read_timeout(Some(safe_timeout));
        let _ = stream.set_write_timeout(Some(safe_timeout));
        let local_id: u32 = 1;
        let open_payload =
            format!("shell:({cmd_trimmed}) 2>&1; printf '\\n{RC_MARKER_PREFIX}%d\\n' $?\0");
        AdbPacket::new(CMD_OPEN, local_id, 0, open_payload.into_bytes()).write_to(&mut stream)?;

        let mut remote_id: u32 = 0;
        let mut raw_buf: Vec<u8> = Vec::new();
        let mut tail_buf: Vec<u8> = Vec::with_capacity(RC_TAIL_WINDOW_BYTES);
        let mut output_truncated = false;
        let deadline = Instant::now() + safe_timeout;

        loop {
            let now = Instant::now();
            if now >= deadline {
                return Err(DiCoreError::IoFailure {
                    reason: "本机 ADB Shell 命令执行超时".to_string(),
                });
            }
            let remain = (deadline - now).max(Duration::from_millis(200));
            let _ = stream.set_read_timeout(Some(remain));

            let pkt = match AdbPacket::read_from(&mut stream) {
                Ok(p) => p,
                Err(_) if !raw_buf.is_empty() => break,
                Err(e) => return Err(e),
            };

            match pkt.command {
                CMD_OKAY => {
                    if remote_id == 0 {
                        remote_id = pkt.arg0;
                    }
                }
                CMD_WRTE => {
                    if remote_id == 0 {
                        remote_id = pkt.arg0;
                    }
                    if raw_buf.len() < MAX_OUTPUT_BYTES {
                        let space = MAX_OUTPUT_BYTES - raw_buf.len();
                        let take = space.min(pkt.payload.len());
                        raw_buf.extend_from_slice(&pkt.payload[..take]);
                        if take < pkt.payload.len() {
                            output_truncated = true;
                        }
                    } else if !pkt.payload.is_empty() {
                        output_truncated = true;
                    }
                    append_rolling_tail(&mut tail_buf, &pkt.payload);
                    AdbPacket::new(CMD_OKAY, local_id, remote_id, Vec::new())
                        .write_to(&mut stream)?;
                }
                CMD_CLSE => {
                    let _ = AdbPacket::new(CMD_CLSE, local_id, remote_id, Vec::new())
                        .write_to(&mut stream);
                    break;
                }
                _ => {}
            }
        }

        let text = String::from_utf8_lossy(&raw_buf);
        let (clean_out, exit_code) = if output_truncated {
            let tail_text = String::from_utf8_lossy(&tail_buf);
            let (_, rc) = extract_exit_code_marker(&tail_text);
            (text.trim_end_matches(&['\r', '\n'][..]).to_string(), rc)
        } else {
            extract_exit_code_marker(&text)
        };
        Ok(AdbExecResult {
            ok: exit_code == 0,
            mode: "local_adb".to_string(),
            exit_code,
            output: clean_out,
        })
    }
}

fn append_rolling_tail(tail_buf: &mut Vec<u8>, chunk: &[u8]) {
    if chunk.is_empty() {
        return;
    }
    if chunk.len() >= RC_TAIL_WINDOW_BYTES {
        tail_buf.clear();
        tail_buf.extend_from_slice(&chunk[chunk.len() - RC_TAIL_WINDOW_BYTES..]);
        return;
    }
    let total = tail_buf.len() + chunk.len();
    if total > RC_TAIL_WINDOW_BYTES {
        let drop_len = total - RC_TAIL_WINDOW_BYTES;
        tail_buf.drain(..drop_len);
    }
    tail_buf.extend_from_slice(chunk);
}

fn extract_exit_code_marker(raw: &str) -> (String, i32) {
    if let Some(pos) = raw.rfind(RC_MARKER_PREFIX) {
        let after = &raw[pos + RC_MARKER_PREFIX.len()..];
        let digits: String = after
            .chars()
            .take_while(|c| c.is_ascii_digit() || *c == '-')
            .collect();
        let rc = digits.parse::<i32>().unwrap_or(-1);
        let output = raw[..pos].trim_end_matches(&['\r', '\n'][..]).to_string();
        (output, rc)
    } else {
        // 未捕获到退出码边界标记（如流中途异常断开或进程被强杀），严禁伪装为 0 成功退出码
        (raw.trim_end_matches(&['\r', '\n'][..]).to_string(), -1)
    }
}
