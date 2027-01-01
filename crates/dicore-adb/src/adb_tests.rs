//! L1 单元测试：`dicore-adb` 本机回环 Mock `adbd` 握手、AUTH 挑战签名、Shell 退出码解析与自授权脚本。

use std::net::TcpListener;
use std::thread;

use dicore_protocol::DiCoreError;

use crate::authorize::{
    build_default_dicore_authorize_script, build_toggle_wireless_adb_script, DICORE_PACKAGE_NAME,
};
use crate::client::{probe_local_adb_port, AdbTokenSigner, LocalAdbClient, NoAuthSigner};
use crate::protocol::{
    AdbPacket, ADB_MAX_PAYLOAD, ADB_PROTOCOL_VERSION, AUTH_TYPE_SIGNATURE, AUTH_TYPE_TOKEN,
    CMD_AUTH, CMD_CLSE, CMD_CNXN, CMD_OKAY, CMD_OPEN, CMD_WRTE,
};

struct MockKeySigner;

impl AdbTokenSigner for MockKeySigner {
    fn sign_digest_info(&self, digest_info: &[u8; 35]) -> Result<Vec<u8>, DiCoreError> {
        let mut fake_sig = b"MOCK_RSA_SIG:".to_vec();
        fake_sig.extend_from_slice(&digest_info[15..]);
        Ok(fake_sig)
    }
}

#[test]
fn test_l1_local_adb_mock_handshake_and_shell_execution() {
    let listener = TcpListener::bind("127.0.0.1:0").expect("绑定回环临时端口应成功");
    let addr = listener.local_addr().expect("读取本地监听地址应成功");

    let server_handle = thread::spawn(move || {
        let (mut sock, _) = listener.accept().expect("接收客户端连接应成功");
        // 1. 接收 CNXN 并直接回复 CNXN（免认证已信任连接）
        let cnxn = AdbPacket::read_from(&mut sock).expect("读取 CNXN 应成功");
        assert_eq!(cnxn.command, CMD_CNXN);
        AdbPacket::new(
            CMD_CNXN,
            ADB_PROTOCOL_VERSION,
            ADB_MAX_PAYLOAD,
            b"device::ro.product.name=DiLink\0".to_vec(),
        )
        .write_to(&mut sock)
        .expect("发送设备 CNXN 应成功");

        // 2. 接收 OPEN("shell:...")
        let open = AdbPacket::read_from(&mut sock).expect("读取 OPEN 应成功");
        assert_eq!(open.command, CMD_OPEN);
        let client_id = open.arg0;
        let open_str = String::from_utf8_lossy(&open.payload);
        assert!(open_str.starts_with("shell:(id)"));

        let remote_id = 42;
        AdbPacket::new(CMD_OKAY, remote_id, client_id, Vec::new())
            .write_to(&mut sock)
            .expect("发送 OKAY 应成功");

        // 3. 分两帧发送标准输出与退出码标记
        AdbPacket::new(
            CMD_WRTE,
            remote_id,
            client_id,
            b"uid=2000(shell) gid=2000(shell)".to_vec(),
        )
        .write_to(&mut sock)
        .expect("发送第一帧 WRTE 应成功");
        let ack1 = AdbPacket::read_from(&mut sock).expect("接收客户端 OKAY 1 应成功");
        assert_eq!(ack1.command, CMD_OKAY);

        AdbPacket::new(CMD_WRTE, remote_id, client_id, b"\n__CAROS_RC_0\n".to_vec())
            .write_to(&mut sock)
            .expect("发送退出码 WRTE 应成功");
        let ack2 = AdbPacket::read_from(&mut sock).expect("接收客户端 OKAY 2 应成功");
        assert_eq!(ack2.command, CMD_OKAY);

        AdbPacket::new(CMD_CLSE, remote_id, client_id, Vec::new())
            .write_to(&mut sock)
            .expect("发送 CLSE 应成功");
    });

    let probe_listener = TcpListener::bind("127.0.0.1:0").expect("绑定探测监听端口应成功");
    let probe_addr = probe_listener.local_addr().expect("读取探测地址应成功");
    assert!(probe_local_adb_port(&probe_addr.to_string(), 350));
    drop(probe_listener);

    let client = LocalAdbClient::new(addr);
    let res = client
        .exec_shell("id", 5_000, &NoAuthSigner)
        .expect("Shell 执行应成功");
    assert!(res.ok);
    assert_eq!(res.mode, "local_adb");
    assert_eq!(res.exit_code, 0);
    assert_eq!(res.output, "uid=2000(shell) gid=2000(shell)");

    server_handle.join().expect("Mock adbd 线程应正常退出");
}

#[test]
fn test_l1_local_adb_auth_token_challenge_and_nonzero_exit() {
    let listener = TcpListener::bind("127.0.0.1:0").expect("绑定回环临时端口应成功");
    let addr = listener.local_addr().expect("读取本地监听地址应成功");

    let server_handle = thread::spawn(move || {
        let (mut sock, _) = listener.accept().expect("接收连接应成功");
        let cnxn = AdbPacket::read_from(&mut sock).expect("读取 CNXN 应成功");
        assert_eq!(cnxn.command, CMD_CNXN);

        // 下发 20 字节 AUTH(1) 挑战 Token
        let token = [0x5Au8; 20];
        AdbPacket::new(CMD_AUTH, AUTH_TYPE_TOKEN, 0, token.to_vec())
            .write_to(&mut sock)
            .expect("下发 AUTH Token 应成功");

        let auth_resp = AdbPacket::read_from(&mut sock).expect("读取 AUTH(2) 签名应成功");
        assert_eq!(auth_resp.command, CMD_AUTH);
        assert_eq!(auth_resp.arg0, AUTH_TYPE_SIGNATURE);
        assert!(auth_resp.payload.starts_with(b"MOCK_RSA_SIG:"));
        assert_eq!(&auth_resp.payload[13..], &token);

        AdbPacket::new(
            CMD_CNXN,
            ADB_PROTOCOL_VERSION,
            ADB_MAX_PAYLOAD,
            b"device::\0".to_vec(),
        )
        .write_to(&mut sock)
        .expect("认证通过后回复 CNXN 应成功");

        let open = AdbPacket::read_from(&mut sock).expect("读取 OPEN 应成功");
        AdbPacket::new(CMD_OKAY, 7, open.arg0, Vec::new())
            .write_to(&mut sock)
            .expect("回复 OKAY 应成功");
        AdbPacket::new(
            CMD_WRTE,
            7,
            open.arg0,
            b"sh: bad_cmd: not found\n__CAROS_RC_127\n".to_vec(),
        )
        .write_to(&mut sock)
        .expect("回复错误输出应成功");
        let _ = AdbPacket::read_from(&mut sock);
        AdbPacket::new(CMD_CLSE, 7, open.arg0, Vec::new())
            .write_to(&mut sock)
            .expect("回复 CLSE 应成功");
    });

    let client = LocalAdbClient::new(addr);
    let res = client
        .exec_shell("bad_cmd", 5_000, &MockKeySigner)
        .expect("认证握手与执行应返回结构化退出码");
    assert!(!res.ok);
    assert_eq!(res.exit_code, 127);
    assert_eq!(res.output, "sh: bad_cmd: not found");

    server_handle.join().expect("Mock adbd 线程应正常退出");
}

#[test]
fn test_l1_authorize_and_wireless_adb_scripts() {
    let script = build_default_dicore_authorize_script();
    assert!(script.contains(DICORE_PACKAGE_NAME));
    assert!(!script.contains("com.xiaodi.caros"));
    assert!(script.contains("CarAccessibilityService"));
    assert!(script.contains("MediaNotificationService"));
    assert!(script.ends_with("echo AUTH_DONE"));

    assert!(build_toggle_wireless_adb_script(true).contains("5555"));
    assert!(build_toggle_wireless_adb_script(true).contains("ADB_ON"));
    assert!(build_toggle_wireless_adb_script(false).contains("-1"));
    assert!(build_toggle_wireless_adb_script(false).contains("ADB_OFF"));
}
