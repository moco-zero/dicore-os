//! L1 单元测试：`dicore-adb` 本机回环 Mock `adbd` 握手、AUTH 挑战签名、Shell 退出码解析与自授权脚本。

use std::net::TcpListener;
use std::thread;

use dicore_protocol::DiCoreError;

use crate::authorize::{
    build_default_dicore_authorize_script, build_toggle_wireless_adb_script, DICORE_PACKAGE_NAME,
};
use crate::client::{probe_local_adb_port, AdbTokenSigner, LocalAdbClient, NoAuthSigner};
use crate::protocol::{
    AdbPacket, ADB_MAX_PAYLOAD, ADB_PROTOCOL_VERSION, AUTH_TYPE_RSAPUBLICKEY, AUTH_TYPE_SIGNATURE,
    AUTH_TYPE_TOKEN, CMD_AUTH, CMD_CLSE, CMD_CNXN, CMD_OKAY, CMD_OPEN, CMD_WRTE,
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
fn test_l1_authorize_and_wireless_adb_scripts_propagate_real_failure_code() {
    let script = build_default_dicore_authorize_script();
    assert!(script.contains(DICORE_PACKAGE_NAME));
    assert!(!script.contains("com.xiaodi.caros"));
    assert!(
        !script.contains("CarAccessibilityService")
            && !script.contains("enabled_accessibility_services")
            && !script.contains("accessibility_enabled"),
        "连接 Shizuku / LocalADB 时严禁静默偷开无障碍服务"
    );
    assert!(
        !script.contains("set-home-activity") && !script.contains("add-role-holder"),
        "自授权脚本严禁静默锁定默认桌面 ROLE_HOME"
    );
    assert!(script.contains("MediaNotificationService"));
    assert!(
        script.contains("cmd deviceidle whitelist +cc.dicore.caros"),
        "自授权脚本必须包含比亚迪 Doze 电池白名单保活赋权"
    );
    assert!(
        script.contains("appops set cc.dicore.caros RUN_IN_BACKGROUND allow")
            && script.contains("appops set cc.dicore.caros RUN_ANY_IN_BACKGROUND allow"),
        "自授权脚本必须包含后台运行与后台启动豁免赋权"
    );
    assert!(
        script.starts_with("rc=0;"),
        "自授权脚本必须初始化退出码跟踪变量 rc=0"
    );
    assert!(
        !script.ends_with("; echo AUTH_DONE"),
        "严禁在末尾无条件执行 echo AUTH_DONE 掩盖失败退出码"
    );
    assert!(script.contains("|| rc=$?;"));
    assert!(script.contains("exit \"$rc\""));

    let toggle_on = build_toggle_wireless_adb_script(true);
    assert!(toggle_on.contains("5555"));
    assert!(toggle_on.contains("ADB_ON"));
    assert!(toggle_on.contains("exit \"$rc\""));

    let toggle_off = build_toggle_wireless_adb_script(false);
    assert!(toggle_off.contains("-1"));
    assert!(toggle_off.contains("ADB_OFF"));
    assert!(toggle_off.contains("exit \"$rc\""));
}

struct EnrollCapableMockSigner;

impl AdbTokenSigner for EnrollCapableMockSigner {
    fn sign_digest_info(&self, digest_info: &[u8; 35]) -> Result<Vec<u8>, DiCoreError> {
        let mut sig = b"UNTRUSTED_KEY_SIG:".to_vec();
        sig.extend_from_slice(&digest_info[15..]);
        Ok(sig)
    }

    fn enroll_public_key(&self) -> Option<Vec<u8>> {
        Some(b"MOCK_BASE64_PUBKEY dicore@caros\0".to_vec())
    }
}

#[test]
fn test_l1_ro_adb_secure_noauth_rejected_and_pubkey_enroll_propagates_nonzero_rc() {
    // 1. ro.adb.secure=1 下 NoAuthSigner 收到 CMD_AUTH 必须显式返回 PermissionDenied，绝不静默成功
    let listener1 = TcpListener::bind("127.0.0.1:0").expect("绑定回环端口应成功");
    let addr1 = listener1.local_addr().expect("读取地址应成功");
    let server1 = thread::spawn(move || {
        let (mut sock, _) = listener1.accept().expect("接收连接应成功");
        let _ = sock.set_read_timeout(Some(std::time::Duration::from_millis(500)));
        let _ = AdbPacket::read_from(&mut sock).expect("读取 CNXN 应成功");
        AdbPacket::new(CMD_AUTH, AUTH_TYPE_TOKEN, 0, vec![0xAA; 20])
            .write_to(&mut sock)
            .expect("下发 AUTH Token 应成功");
        let _ = sock.shutdown(std::net::Shutdown::Write);
        let _ = AdbPacket::read_from(&mut sock);
    });
    let err = LocalAdbClient::new(addr1)
        .exec_shell("id", 3_000, &NoAuthSigner)
        .expect_err("ro.adb.secure=1 下 NoAuthSigner 必须失败");
    assert_eq!(err.error_code(), "PERMISSION_DENIED");
    server1.join().expect("Mock adbd 1 应正常退出");

    // 2. 首次配对：签名未信任 -> 下发第二次 AUTH(1) -> 客户端发送 AUTH(3) 公钥 -> 通过后执行失败命令透传 255
    let listener2 = TcpListener::bind("127.0.0.1:0").expect("绑定回环端口应成功");
    let addr2 = listener2.local_addr().expect("读取地址应成功");
    let server2 = thread::spawn(move || {
        let (mut sock, _) = listener2.accept().expect("接收连接应成功");
        let _ = AdbPacket::read_from(&mut sock).expect("读取 CNXN 应成功");
        AdbPacket::new(CMD_AUTH, AUTH_TYPE_TOKEN, 0, vec![0x11; 20])
            .write_to(&mut sock)
            .expect("下发首次 AUTH(1) 应成功");
        let sig_pkt = AdbPacket::read_from(&mut sock).expect("读取 AUTH(2) 应成功");
        assert_eq!(sig_pkt.command, CMD_AUTH);
        assert_eq!(sig_pkt.arg0, AUTH_TYPE_SIGNATURE);

        // 模拟密钥尚未录入 adb_keys，二次下发 AUTH(1) 请求公钥
        AdbPacket::new(CMD_AUTH, AUTH_TYPE_TOKEN, 0, vec![0x22; 20])
            .write_to(&mut sock)
            .expect("下发二次 AUTH(1) 应成功");
        let pub_pkt = AdbPacket::read_from(&mut sock).expect("读取 AUTH(3) 公钥应成功");
        assert_eq!(pub_pkt.command, CMD_AUTH);
        assert_eq!(pub_pkt.arg0, AUTH_TYPE_RSAPUBLICKEY);
        assert!(pub_pkt.payload.ends_with(b" dicore@caros\0"));

        AdbPacket::new(
            CMD_CNXN,
            ADB_PROTOCOL_VERSION,
            ADB_MAX_PAYLOAD,
            b"device::\0".to_vec(),
        )
        .write_to(&mut sock)
        .expect("信任公钥后回复 CNXN 应成功");

        let open = AdbPacket::read_from(&mut sock).expect("读取 OPEN 应成功");
        AdbPacket::new(CMD_OKAY, 9, open.arg0, Vec::new())
            .write_to(&mut sock)
            .expect("回复 OKAY 应成功");
        AdbPacket::new(
            CMD_WRTE,
            9,
            open.arg0,
            b"SecurityException: Neither user 10188 nor current process has WRITE_SECURE_SETTINGS\nAUTH_FAILED:255\n__CAROS_RC_255\n".to_vec(),
        )
        .write_to(&mut sock)
        .expect("回复授权失败输出应成功");
        let _ = AdbPacket::read_from(&mut sock);
        AdbPacket::new(CMD_CLSE, 9, open.arg0, Vec::new())
            .write_to(&mut sock)
            .expect("回复 CLSE 应成功");
    });

    let res = LocalAdbClient::new(addr2)
        .exec_shell(
            &build_default_dicore_authorize_script(),
            5_000,
            &EnrollCapableMockSigner,
        )
        .expect("配对握手与命令执行应返回结构化结果");
    assert!(!res.ok);
    assert_eq!(res.exit_code, 255);
    assert!(res.output.contains("AUTH_FAILED:255"));
    server2.join().expect("Mock adbd 2 应正常退出");
}

#[test]
fn test_l1_truncated_32kb_output_preserves_rc_and_missing_marker_returns_minus_one() {
    // 1. 输出超过 32KB 截断上限时，末尾滑动窗口仍须准确提取非零退出码
    let listener1 = TcpListener::bind("127.0.0.1:0").expect("绑定回环端口应成功");
    let addr1 = listener1.local_addr().expect("读取地址应成功");
    let server1 = thread::spawn(move || {
        let (mut sock, _) = listener1.accept().expect("接收连接应成功");
        let _ = AdbPacket::read_from(&mut sock).expect("读取 CNXN 应成功");
        AdbPacket::new(
            CMD_CNXN,
            ADB_PROTOCOL_VERSION,
            ADB_MAX_PAYLOAD,
            b"device::\0".to_vec(),
        )
        .write_to(&mut sock)
        .expect("回复 CNXN 应成功");
        let open = AdbPacket::read_from(&mut sock).expect("读取 OPEN 应成功");
        AdbPacket::new(CMD_OKAY, 3, open.arg0, Vec::new())
            .write_to(&mut sock)
            .expect("回复 OKAY 应成功");

        for _ in 0..10 {
            AdbPacket::new(CMD_WRTE, 3, open.arg0, vec![b'X'; 4_000])
                .write_to(&mut sock)
                .expect("发送大块输出应成功");
            let _ = AdbPacket::read_from(&mut sock);
        }
        AdbPacket::new(CMD_WRTE, 3, open.arg0, b"\n__CAROS_RC_17\n".to_vec())
            .write_to(&mut sock)
            .expect("发送退出码标记应成功");
        let _ = AdbPacket::read_from(&mut sock);
        AdbPacket::new(CMD_CLSE, 3, open.arg0, Vec::new())
            .write_to(&mut sock)
            .expect("回复 CLSE 应成功");
    });

    let res1 = LocalAdbClient::new(addr1)
        .exec_shell("big_fail_cmd", 5_000, &NoAuthSigner)
        .expect("超长输出命令应返回结构化结果");
    assert!(!res1.ok);
    assert_eq!(res1.exit_code, 17);
    assert_eq!(res1.output.len(), 32_000);
    server1.join().expect("Mock adbd 大输出线程应正常退出");

    // 2. 流中途断开缺失 __CAROS_RC_ 标记时，严禁伪装为 exit_code=0
    let listener2 = TcpListener::bind("127.0.0.1:0").expect("绑定回环端口应成功");
    let addr2 = listener2.local_addr().expect("读取地址应成功");
    let server2 = thread::spawn(move || {
        let (mut sock, _) = listener2.accept().expect("接收连接应成功");
        let _ = AdbPacket::read_from(&mut sock).expect("读取 CNXN 应成功");
        AdbPacket::new(
            CMD_CNXN,
            ADB_PROTOCOL_VERSION,
            ADB_MAX_PAYLOAD,
            b"device::\0".to_vec(),
        )
        .write_to(&mut sock)
        .expect("回复 CNXN 应成功");
        let open = AdbPacket::read_from(&mut sock).expect("读取 OPEN 应成功");
        AdbPacket::new(CMD_OKAY, 5, open.arg0, Vec::new())
            .write_to(&mut sock)
            .expect("回复 OKAY 应成功");
        AdbPacket::new(
            CMD_WRTE,
            5,
            open.arg0,
            b"partial output before crash".to_vec(),
        )
        .write_to(&mut sock)
        .expect("发送半截输出应成功");
        let _ = AdbPacket::read_from(&mut sock);
        AdbPacket::new(CMD_CLSE, 5, open.arg0, Vec::new())
            .write_to(&mut sock)
            .expect("提前关闭流应成功");
    });

    let res2 = LocalAdbClient::new(addr2)
        .exec_shell("aborted_cmd", 5_000, &NoAuthSigner)
        .expect("缺失标记的流关闭应返回非零退出码");
    assert!(!res2.ok);
    assert_eq!(res2.exit_code, -1);
    server2.join().expect("Mock adbd 提前断开线程应正常退出");
}

#[test]
fn test_l1_local_adb_enforces_strict_loopback_boundary_on_parse_probe_and_exec() {
    use crate::client::{ensure_loopback_adb_addr, parse_loopback_adb_addr};
    use std::net::SocketAddr;

    // 1. 合法本机回环地址（空串默认 127.0.0.1:5555、IPv4 127.0.0.0/8、IPv6 [::1]）均应通过解析校验
    for allowed in ["", "   ", "127.0.0.1:5555", "127.0.0.2:5555", "[::1]:5555"] {
        assert!(
            parse_loopback_adb_addr(allowed).is_ok(),
            "合法回环地址应通过边界核验: '{allowed}'"
        );
    }

    // 2. 非回环地址（未指定 0.0.0.0/[::]、局域网 RFC1918、链路本地、公网 IP、IPv4-mapped IPv6）与 0 端口必须 100% 拦截
    let forbidden_addrs = [
        "0.0.0.0:5555",
        "[::]:5555",
        "192.168.1.50:5555",
        "10.0.0.8:5555",
        "172.16.0.1:5555",
        "169.254.10.20:5555",
        "8.8.8.8:5555",
        "[::ffff:192.168.1.50]:5555",
        "[::ffff:127.0.0.1]:5555",
        "127.0.0.1:0",
    ];

    for bad in forbidden_addrs {
        assert!(
            parse_loopback_adb_addr(bad).is_err(),
            "非回环或 0 端口地址必须被拒绝: '{bad}'"
        );
        assert!(
            !probe_local_adb_port(bad, 100),
            "probe_local_adb_port 严禁探测非回环目标: '{bad}'"
        );
        let sock: SocketAddr = bad.parse().expect("测试集均为语法合法的 SocketAddr");
        assert!(ensure_loopback_adb_addr(sock).is_err());
        let exec_res = LocalAdbClient::new(sock).exec_shell("id", 2_000, &NoAuthSigner);
        assert!(
            exec_res.is_err(),
            "LocalAdbClient::exec_shell 必须在发起 TCP 连接前阻断非回环目标: '{bad}'"
        );
    }
}

#[test]
fn test_l1_enroll_cancel_eof_returns_enroll_rejected_and_verify_auth_zero_popup() {
    use crate::client::verify_local_adb_auth;

    // 1. 模拟实车弹出 USB/无线调试授权框后用户点击“取消”：adbd 收到 AUTH_RSAPUBLICKEY 后直接关闭 TCP 连接（EOF），
    //    必须精准返回 PermissionDenied("adb.enroll_rejected")，绝不能返回 IoFailure
    let listener_eof = TcpListener::bind("127.0.0.1:0").expect("绑定回环端口应成功");
    let addr_eof = listener_eof.local_addr().expect("读取地址应成功");
    let server_eof = thread::spawn(move || {
        let (mut sock, _) = listener_eof.accept().expect("接收连接应成功");
        let _ = AdbPacket::read_from(&mut sock).expect("读取 CNXN 应成功");
        AdbPacket::new(CMD_AUTH, AUTH_TYPE_TOKEN, 0, vec![0x41; 20])
            .write_to(&mut sock)
            .expect("下发首次 AUTH(1) 应成功");
        let sig_pkt = AdbPacket::read_from(&mut sock).expect("读取 AUTH(2) 签名应成功");
        assert_eq!(sig_pkt.command, CMD_AUTH);
        assert_eq!(sig_pkt.arg0, AUTH_TYPE_SIGNATURE);

        // 密钥未授信，二次下发 AUTH(1) 请求公钥
        AdbPacket::new(CMD_AUTH, AUTH_TYPE_TOKEN, 0, vec![0x42; 20])
            .write_to(&mut sock)
            .expect("下发二次 AUTH(1) 应成功");
        let pub_pkt = AdbPacket::read_from(&mut sock).expect("读取 AUTH(3) 公钥应成功");
        assert_eq!(pub_pkt.command, CMD_AUTH);
        assert_eq!(pub_pkt.arg0, AUTH_TYPE_RSAPUBLICKEY);

        // 模拟用户在车机屏幕上点“取消/拒绝” -> adbd 直接 drop 关闭连接产生 EOF
        drop(sock);
    });

    let cancel_err = LocalAdbClient::new(addr_eof)
        .exec_shell("id", 3_000, &EnrollCapableMockSigner)
        .expect_err("用户点击取消导致 adbd EOF 必须判定为失败");
    assert_eq!(cancel_err.error_code(), "PERMISSION_DENIED");
    assert!(
        cancel_err.to_string().contains("adb.enroll_rejected"),
        "配对取消 EOF 必须映射为 adb.enroll_rejected，实际: {cancel_err}"
    );
    server_eof.join().expect("Mock adbd EOF 线程应正常退出");

    // 2. verify_local_adb_auth 负向：密钥未授信时，即便传入具备 enroll_public_key 的签名器，也严禁发送 AUTH(3) 弹窗，直接返回 adb.key_not_trusted
    let listener_untrusted = TcpListener::bind("127.0.0.1:0").expect("绑定回环端口应成功");
    let addr_untrusted = listener_untrusted.local_addr().expect("读取地址应成功");
    let server_untrusted = thread::spawn(move || {
        let (mut sock, _) = listener_untrusted.accept().expect("接收连接应成功");
        let _ = AdbPacket::read_from(&mut sock).expect("读取 CNXN 应成功");
        AdbPacket::new(CMD_AUTH, AUTH_TYPE_TOKEN, 0, vec![0x51; 20])
            .write_to(&mut sock)
            .expect("下发首次 AUTH(1) 应成功");
        let _ = AdbPacket::read_from(&mut sock).expect("读取 AUTH(2) 签名应成功");
        AdbPacket::new(CMD_AUTH, AUTH_TYPE_TOKEN, 0, vec![0x52; 20])
            .write_to(&mut sock)
            .expect("下发二次 AUTH(1) 应成功");
        // 客户端不得发送 AUTH_RSAPUBLICKEY，而应直接断开连接
        assert!(
            AdbPacket::read_from(&mut sock).is_err(),
            "verify_local_adb_auth 严禁发送 AUTH_RSAPUBLICKEY 触发弹窗"
        );
    });

    let probe_err =
        verify_local_adb_auth(&addr_untrusted.to_string(), 1_200, &EnrollCapableMockSigner)
            .expect_err("未授信密钥应被零弹窗探针识别为未信任");
    assert_eq!(probe_err.error_code(), "PERMISSION_DENIED");
    assert!(probe_err.to_string().contains("adb.key_not_trusted"));
    server_untrusted
        .join()
        .expect("Mock adbd 未授信探针线程应正常退出");

    // 3. verify_local_adb_auth 正向：密钥已授信时拿到 CMD_CNXN 即刻关闭，绝不发送 CMD_OPEN("shell:...")
    let listener_ok = TcpListener::bind("127.0.0.1:0").expect("绑定回环端口应成功");
    let addr_ok = listener_ok.local_addr().expect("读取地址应成功");
    let server_ok = thread::spawn(move || {
        let (mut sock, _) = listener_ok.accept().expect("接收连接应成功");
        let _ = AdbPacket::read_from(&mut sock).expect("读取 CNXN 应成功");
        AdbPacket::new(CMD_AUTH, AUTH_TYPE_TOKEN, 0, vec![0x61; 20])
            .write_to(&mut sock)
            .expect("下发 AUTH(1) 应成功");
        let sig_pkt = AdbPacket::read_from(&mut sock).expect("读取 AUTH(2) 应成功");
        assert_eq!(sig_pkt.command, CMD_AUTH);
        assert_eq!(sig_pkt.arg0, AUTH_TYPE_SIGNATURE);
        AdbPacket::new(
            CMD_CNXN,
            ADB_PROTOCOL_VERSION,
            ADB_MAX_PAYLOAD,
            b"device::\0".to_vec(),
        )
        .write_to(&mut sock)
        .expect("回复已授信 CNXN 应成功");
        // 探针收到 CNXN 后必须立即关闭连接，不得下发 CMD_OPEN
        assert!(
            AdbPacket::read_from(&mut sock).is_err(),
            "verify_local_adb_auth 确认授信后不得拉起任何 shell 子进程"
        );
    });

    verify_local_adb_auth(&addr_ok.to_string(), 1_200, &MockKeySigner)
        .expect("已授信密钥通过 verify_local_adb_auth 应返回 Ok");
    server_ok.join().expect("Mock adbd 正向探针线程应正常退出");
}
