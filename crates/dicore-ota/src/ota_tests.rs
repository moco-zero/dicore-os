//! `dicore-ota` L1/L2 全链路单元测试：Ed25519 验签、防篡改、URL 解耦、防降级、双变体智能选包、流式 SHA-256 与 D/R/N -> P 挡驻车门禁。

use std::env;
use std::fs;
use std::time::{SystemTime, UNIX_EPOCH};

use ed25519_dalek::{Signer, SigningKey};

use crate::{
    active_ota_pubkey_hex, compute_sha256_hex, constant_time_eq_bytes, evaluate_park_gear_gate,
    evaluate_verified_manifest, parse_ota_manifest, select_package_variant, verify_apk_file_digest,
    verify_manifest_signature_with_key, verify_sha256_hex_constant_time,
    verify_upgrade_version_gate, OtaInstallGateState, OtaManifest, OtaPackageAsset, OtaPackageSet,
    OtaPackageVariant, OtaPhase, OtaStateMachine, DEFAULT_OTA_PUBKEY_HEX,
};

fn test_signing_key() -> SigningKey {
    // 仅用于 L1/L2 离线密码学验签单测的固定 32 字节确定性种子（非任何生产密钥）
    SigningKey::from_bytes(&[0x42; 32])
}

fn encode_hex(bytes: &[u8]) -> String {
    let mut s = String::with_capacity(bytes.len() * 2);
    for &b in bytes {
        s.push_str(&format!("{b:02x}"));
    }
    s
}

fn build_signed_sample_manifest(
    signing_key: &SigningKey,
    version_code: u32,
) -> (String, OtaManifest) {
    let pubkey_hex = encode_hex(signing_key.verifying_key().as_bytes());
    let mut manifest = OtaManifest {
        schema_version: 1,
        version_code,
        version_name: format!("0.2.{}-sim", version_code.saturating_sub(200)),
        min_compatible_code: 200,
        published_at: "2027-01-02T23:00:00+08:00".to_string(),
        changelog: vec![
            "新增设置页左侧栏「关于」页面与纯手动主动在线升级闭环".to_string(),
            "新增 Rust dicore-ota 独立模块（Ed25519 清单验签、防降级与 P 挡驻车安全联锁）"
                .to_string(),
            "打通无特权直装免拦截覆盖与 UID 2000 零弹窗静默升级双通道".to_string(),
        ],
        packages: OtaPackageSet {
            byd_direct: OtaPackageAsset {
                file_name: "cc.dicore.caros-v0.2.9-sim-byd-direct.apk".to_string(),
                size: 6_890_000,
                sha256: "a".repeat(64),
                urls: vec![
                    "https://127.0.0.1:18443/apks/cc.dicore.caros-v0.2.9-sim-byd-direct.apk"
                        .to_string(),
                ],
            },
            standard_launcher: OtaPackageAsset {
                file_name: "cc.dicore.caros-v0.2.9-sim-standard-launcher.apk".to_string(),
                size: 6_890_100,
                sha256: "b".repeat(64),
                urls: vec![
                    "https://127.0.0.1:18443/apks/cc.dicore.caros-v0.2.9-sim-standard-launcher.apk"
                        .to_string(),
                ],
            },
        },
        signature_ed25519: "0".repeat(128),
    };

    let canonical = manifest.canonical_signing_payload();
    let sig = signing_key.sign(canonical.as_bytes());
    manifest.signature_ed25519 = encode_hex(&sig.to_bytes());
    (pubkey_hex, manifest)
}

#[test]
fn valid_ed25519_signature_passes_and_url_mirror_override_preserves_signature() {
    let sk = test_signing_key();
    let (pubkey_hex, mut manifest) = build_signed_sample_manifest(&sk, 209);

    assert!(!active_ota_pubkey_hex().is_empty());
    assert_eq!(DEFAULT_OTA_PUBKEY_HEX.len(), 64);

    let raw_json = serde_json::to_string_pretty(&manifest).expect("序列化测试清单应成功");
    let parsed = parse_ota_manifest(&raw_json).expect("解析合法 latest.json 应成功");
    assert!(verify_manifest_signature_with_key(&parsed, &pubkey_hex).is_ok());

    // 动态替换 CDN / PC 模拟器本地 HTTPS 回环下载地址后，规范化元数据签名依然 100% 验证通过
    manifest.packages.byd_direct.urls = vec![
        "https://objects.githubusercontent.com/dicore/cc.dicore.caros-v0.2.9-sim-byd-direct.apk"
            .to_string(),
        "https://127.0.0.1:18443/apks/cc.dicore.caros-v0.2.9-sim-byd-direct.apk".to_string(),
    ];
    assert!(verify_manifest_signature_with_key(&manifest, &pubkey_hex).is_ok());
}

#[test]
fn tampering_any_signed_field_immediately_fails_ed25519_verification() {
    let sk = test_signing_key();
    let (pubkey_hex, base_manifest) = build_signed_sample_manifest(&sk, 209);

    // 1. 篡改 bydDirect SHA-256 哈希
    let mut tampered_hash = base_manifest.clone();
    tampered_hash.packages.byd_direct.sha256 = format!("c{}", "a".repeat(63));
    assert!(verify_manifest_signature_with_key(&tampered_hash, &pubkey_hex).is_err());

    // 2. 篡改 standardLauncher 文件大小
    let mut tampered_size = base_manifest.clone();
    tampered_size.packages.standard_launcher.size += 1;
    assert!(verify_manifest_signature_with_key(&tampered_size, &pubkey_hex).is_err());

    // 3. 篡改 versionCode / versionName
    let mut tampered_ver = base_manifest.clone();
    tampered_ver.version_code = 210;
    assert!(verify_manifest_signature_with_key(&tampered_ver, &pubkey_hex).is_err());

    let mut tampered_name = base_manifest.clone();
    tampered_name.version_name = "0.2.9-tampered".to_string();
    assert!(verify_manifest_signature_with_key(&tampered_name, &pubkey_hex).is_err());

    // 4. 篡改更新日志文本
    let mut tampered_log = base_manifest.clone();
    tampered_log.changelog.push("植入未签名日志行".to_string());
    assert!(verify_manifest_signature_with_key(&tampered_log, &pubkey_hex).is_err());

    // 5. 使用不匹配的默认公钥验签必须拒绝
    assert!(verify_manifest_signature_with_key(&base_manifest, DEFAULT_OTA_PUBKEY_HEX).is_err());
}

#[test]
fn rejects_downgrade_same_version_install_and_incompatible_min_version() {
    let sk = test_signing_key();

    // 安装门禁严格拒绝低版本降级与同版本重复覆盖
    assert!(verify_upgrade_version_gate(207, 208, 200).is_err());
    assert!(verify_upgrade_version_gate(208, 208, 200).is_err());
    assert!(verify_upgrade_version_gate(209, 199, 200).is_err());
    assert!(verify_upgrade_version_gate(209, 208, 200).is_ok());

    // 清单评估：低版本 207 < 208 立即按防降级攻击报错拦截
    let (_, old_manifest) = build_signed_sample_manifest(&sk, 207);
    let downgrade_err = evaluate_verified_manifest(old_manifest, 208, true, false, false);
    assert!(downgrade_err.is_err());

    // 清单评估：同版本 208 == 208 标记 up_to_date=true, has_update=false
    let (_, same_manifest) = build_signed_sample_manifest(&sk, 208);
    let same_eval = evaluate_verified_manifest(same_manifest, 208, true, false, false)
        .expect("同版本检查应返回已是最新状态");
    assert!(!same_eval.has_update);
    assert!(same_eval.up_to_date);

    // 清单评估：新版本 209 > 208 但当前版本低于 minCompatibleCode (195 < 200) -> 拒绝直升
    let (_, next_manifest) = build_signed_sample_manifest(&sk, 209);
    assert!(evaluate_verified_manifest(next_manifest, 195, true, false, false).is_err());
}

#[test]
fn dual_variant_package_selection_respects_uid2000_and_host_flavor() {
    // 1. !uid2000_ready 时，无论当前变体或 prefer_standard_launcher 如何，强制锁定 BydDirect 免拦截包
    assert_eq!(
        select_package_variant(true, false, false),
        OtaPackageVariant::BydDirect
    );
    assert_eq!(
        select_package_variant(true, false, true),
        OtaPackageVariant::BydDirect
    );
    assert_eq!(
        select_package_variant(false, false, false),
        OtaPackageVariant::BydDirect
    );

    // 2. uid2000_ready == true 且当前为直装版：默认保持 BydDirect，勾选切换时选 StandardLauncher
    assert_eq!(
        select_package_variant(true, true, false),
        OtaPackageVariant::BydDirect
    );
    assert_eq!(
        select_package_variant(true, true, true),
        OtaPackageVariant::StandardLauncher
    );

    // 3. uid2000_ready == true 且当前已是标准桌面版：保持 StandardLauncher
    assert_eq!(
        select_package_variant(false, true, false),
        OtaPackageVariant::StandardLauncher
    );
    assert_eq!(
        select_package_variant(false, true, true),
        OtaPackageVariant::StandardLauncher
    );
}

#[test]
fn streaming_apk_digest_verifier_checks_zip_magic_size_and_constant_time_sha256() {
    assert!(constant_time_eq_bytes(b"dicore-ota", b"dicore-ota"));
    assert!(!constant_time_eq_bytes(b"dicore-ota", b"dicore-otb"));

    let mut fake_apk = Vec::from(&b"PK\x03\x04"[..]);
    fake_apk.extend_from_slice(&vec![0x5Au8; 40_000]);
    let expected_sha = compute_sha256_hex(&fake_apk);
    assert!(verify_sha256_hex_constant_time(&expected_sha, &expected_sha.to_uppercase()).is_ok());

    let stamp = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_nanos())
        .unwrap_or(0);
    let tmp_apk = env::temp_dir().join(format!("dicore_ota_test_{stamp}.apk"));
    fs::write(&tmp_apk, &fake_apk).expect("写入临时测试 APK 应成功");

    let verified_hex = verify_apk_file_digest(&tmp_apk, fake_apk.len() as u64, &expected_sha)
        .expect("合法 APK 应通过");
    assert_eq!(verified_hex, expected_sha);

    // 大小不匹配或哈希篡改均须拒绝
    assert!(verify_apk_file_digest(&tmp_apk, fake_apk.len() as u64 + 1, &expected_sha).is_err());
    let wrong_sha = "f".repeat(64);
    assert!(verify_apk_file_digest(&tmp_apk, fake_apk.len() as u64, &wrong_sha).is_err());

    let _ = fs::remove_file(&tmp_apk);
}

#[test]
fn state_machine_blocks_driving_gears_and_unlocks_immediately_on_park_gear() {
    // D / R / N 挡位（即使车速为 0）及 P 挡车速 > 0.1 km/h 一律返回 WaitingParkGear
    for (gear, speed) in [("D", 0.0), ("R", 0.0), ("N", 0.0), ("D", 45.5), ("P", 0.2)] {
        let gate = evaluate_park_gear_gate(gear, speed);
        assert!(!gate.allowed, "挡位 {gear} 车速 {speed} 必须严禁安装");
        assert_eq!(gate.state, OtaInstallGateState::WaitingParkGear);
        assert_eq!(gate.phase, "waiting_park_gear");
        assert!(gate.reason.contains("P 挡"));
    }

    // P 挡静止或无挡位静止驻车态（speed == 0）放行安装
    for (gear, speed) in [("P", 0.0), ("p", 0.05), ("", 0.0), ("--", 0.0)] {
        let gate = evaluate_park_gear_gate(gear, speed);
        assert!(gate.allowed, "挡位 '{gear}' 车速 {speed} 应放行安装");
        assert_eq!(gate.state, OtaInstallGateState::ReadyToInstall);
        assert_eq!(gate.phase, "ready_to_install");
    }

    // 状态机完整流转：Idle -> Checking -> UpdateAvailable -> Downloading -> Verifying -> WaitingParkGear (D挡) -> ReadyToInstall (挂回P挡)
    let sk = test_signing_key();
    let (_, manifest) = build_signed_sample_manifest(&sk, 209);
    let eval = evaluate_verified_manifest(manifest, 208, true, true, true)
        .expect("208 -> 209 升级评估应通过");
    assert_eq!(eval.selected_variant, OtaPackageVariant::StandardLauncher);

    let mut sm = OtaStateMachine::new();
    assert_eq!(sm.phase(), OtaPhase::Idle);
    sm.begin_check();
    assert_eq!(sm.phase(), OtaPhase::Checking);
    sm.apply_evaluation(eval);
    assert_eq!(sm.phase(), OtaPhase::UpdateAvailable);

    sm.begin_download(OtaPackageVariant::StandardLauncher, 0)
        .expect("启动下载应成功");
    assert_eq!(sm.phase(), OtaPhase::Downloading);
    sm.update_download_progress(3_445_050, 6_890_100);
    assert_eq!(sm.progress_percent(), 50);

    sm.begin_verifying();
    assert_eq!(sm.phase(), OtaPhase::Verifying);

    // 校验完成时正处于 D 挡 32 km/h -> 自动进入 WaitingParkGear 且安装请求被阻断
    let d_gate =
        sm.mark_package_verified("/data/user/0/cc.dicore.caros/files/ota/next.apk", "D", 32.0);
    assert!(!d_gate.allowed);
    assert_eq!(sm.phase(), OtaPhase::WaitingParkGear);
    assert!(sm.confirm_install_gate("D", 15.0).is_err());

    // 实时收到 car.telemetry 挂入 P 挡且车速 0 -> 秒级解锁为 ReadyToInstall 并放行安装
    let p_gate = sm
        .on_vehicle_telemetry("P", 0.0)
        .expect("已校验态收到遥测应刷新驻车门禁");
    assert!(p_gate.allowed);
    assert_eq!(sm.phase(), OtaPhase::ReadyToInstall);
    let install_path = sm
        .confirm_install_gate("P", 0.0)
        .expect("P 挡静止应放行安装");
    assert!(install_path.ends_with("next.apk"));
    assert_eq!(sm.phase(), OtaPhase::Installing);
}
