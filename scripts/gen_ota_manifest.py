#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
DiCore 在线升级清单（`latest.json`）生成、Ed25519 密码学签发与完整性自检脚本。

核心契约（与 Rust `crates/dicore-ota` 及车机仿真测试平台 100% 冻结对齐）：
1. 支持生成单次构建临时 Ed25519 密钥种子（`--keygen-priv-out`，绝不在标准输出回显私钥）或从种子派生 64 位小写 hex 公钥（`--derive-pubkey`）；
2. 对双 Flavor 目标升级 APK（`bydDirect` 免拦截直装版 + `standardLauncher` 标准系统桌面版）执行流式 `SHA-256` 计算、ZIP 魔数校验与体积上限核验（`<= 8.50 MB`）；
3. 若传入 `--baseline-apk`（如 `0.2.8-sim` 基线包）且环境具备 Android SDK `apksigner` / `aapt2`，自动交叉核验：
   - 目标 `0.2.9-sim` 双包与 `0.2.8-sim` 基线包使用 **100% 同一把签名证书**（`cert_sha256` 完全一致）；
   - 目标双包二进制 `AndroidManifest.xml` 中 `versionCode` / `versionName` 与清单声明完全一致，且 `bydDirect` 零 `CATEGORY_HOME`、`standardLauncher` 含 `CATEGORY_HOME`；
4. 按 12 段规范化原文（解耦 `urls` 镜像数组）执行 Ed25519 确定性签名：
   `dicore-ota-v1\n{versionCode}\n{versionName}\n{minCompatibleCode}\n{publishedAt}\n{bydDirect.fileName}\n{bydDirect.size}\n{bydDirect.sha256}\n{standardLauncher.fileName}\n{standardLauncher.size}\n{standardLauncher.sha256}\n{changelog各行以\n连接}`
5. 写出 `latest.json` 后立即重新从磁盘读取，执行 Schema 字段校验、公钥签名反验及篡改负向自检。
"""

from __future__ import annotations

import argparse
import datetime
import hashlib
import hmac
import json
import os
import pathlib
import re
import secrets
import shutil
import subprocess
import sys

from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives.asymmetric.ed25519 import (
    Ed25519PrivateKey,
    Ed25519PublicKey,
)
from cryptography.hazmat.primitives.serialization import Encoding, PublicFormat

# 清单协议固定常量
OTA_SCHEMA_VERSION = 1
OTA_CANONICAL_PREFIX = "dicore-ota-v1"
APK_ZIP_MAGIC = b"PK\x03\x04"
MAX_APK_BYTES = int(8.5 * 1024 * 1024)  # 8.50 MB 红线
HOME_CATEGORY = "android.intent.category.HOME"
HOME_ONLY_CATEGORY = "android.intent.category.HOME_ONLY"

# 默认中文更新日志条目（对齐 v0.2.8 正式版实车 3 大 P0 修复与主动在线升级 OTA）
DEFAULT_CHANGELOG = [
    "实车触控死锁根治：移除离屏音频虚拟屏与画中画焦点劫持，保障实车导航空洞穿透与全屏触控零阻塞",
    "实车桌面与原车按键纯净共生：废除无障碍原车桌面劫持与静默锁死默认桌面，按需动态挂载物理按键过滤并 100% 放行未绑定原车按键",
    "新增设置页左侧栏「关于」与纯手动主动在线升级（OTA）：内置 Rust dicore-ota Ed25519 验签、防降级、P 挡驻车联锁与双通道无损覆盖升级",
]


def decode_exact_hex(hex_str: str, expected_bytes: int, label: str) -> bytes:
    """严格解码固定字节长度的十六进制字符串。"""
    cleaned = hex_str.strip()
    if len(cleaned) != expected_bytes * 2:
        raise ValueError(
            f"{label} 十六进制长度非法：期望 {expected_bytes * 2} 字符，实际 {len(cleaned)} 字符"
        )
    try:
        return bytes.fromhex(cleaned)
    except ValueError as exc:
        raise ValueError(f"{label} 含非法十六进制字符") from exc


def load_private_key_from_args(privkey_hex_file: str | None) -> Ed25519PrivateKey:
    """优先从隔离临时文件读取 32 字节 Ed25519 私钥种子，其次读取环境变量 DICORE_OTA_ED25519_PRIV_HEX。"""
    raw_hex = ""
    if privkey_hex_file:
        seed_path = pathlib.Path(privkey_hex_file)
        if not seed_path.is_file():
            raise FileNotFoundError(f"未找到 Ed25519 私钥种子文件: {seed_path}")
        raw_hex = seed_path.read_text(encoding="utf-8").strip()
    else:
        raw_hex = os.environ.get("DICORE_OTA_ED25519_PRIV_HEX", "").strip()

    if not raw_hex:
        raise RuntimeError(
            "缺少 Ed25519 签名私钥：请通过 --privkey-hex-file 或环境变量 DICORE_OTA_ED25519_PRIV_HEX 提供 64 位 hex 种子"
        )
    seed_bytes = decode_exact_hex(raw_hex, 32, "Ed25519 私钥种子")
    return Ed25519PrivateKey.from_private_bytes(seed_bytes)


def derive_pubkey_hex(priv_key: Ed25519PrivateKey) -> str:
    """从 Ed25519 私钥对象导出 64 位小写十六进制原始公钥（32 字节）。"""
    pub_raw = priv_key.public_key().public_bytes(
        encoding=Encoding.Raw,
        format=PublicFormat.Raw,
    )
    return pub_raw.hex().lower()


def compute_apk_size_and_sha256(apk_path: pathlib.Path) -> tuple[int, str]:
    """流式核验 APK ZIP 魔数、体积红线并计算 64 位小写 SHA-256 摘要。"""
    if not apk_path.is_file():
        raise FileNotFoundError(f"未找到目标 APK 文件: {apk_path}")

    hasher = hashlib.sha256()
    total_size = 0
    header = b""
    with apk_path.open("rb") as fp:
        while True:
            chunk = fp.read(16 * 1024)
            if not chunk:
                break
            if len(header) < 4:
                need = 4 - len(header)
                header += chunk[:need]
            total_size += len(chunk)
            hasher.update(chunk)

    if header != APK_ZIP_MAGIC:
        raise ValueError(f"{apk_path.name} 不是合法的 ZIP/APK 二进制包（魔数不匹配）")
    if total_size > MAX_APK_BYTES:
        raise ValueError(
            f"{apk_path.name} 体积超出 8.50 MB 红线：{total_size} 字节 > {MAX_APK_BYTES} 字节"
        )
    return total_size, hasher.hexdigest().lower()


def build_canonical_signing_payload(manifest: dict) -> str:
    """按 12 段规范拼接 Ed25519 UTF-8 签名原文（解耦 urls 数组）。"""
    pkgs = manifest["packages"]
    byd = pkgs["bydDirect"]
    std = pkgs["standardLauncher"]
    changelog_joined = "\n".join(str(item) for item in manifest["changelog"])
    return "\n".join(
        [
            OTA_CANONICAL_PREFIX,
            str(manifest["versionCode"]),
            str(manifest["versionName"]),
            str(manifest["minCompatibleCode"]),
            str(manifest["publishedAt"]),
            str(byd["fileName"]),
            str(byd["size"]),
            str(byd["sha256"]).strip().lower(),
            str(std["fileName"]),
            str(std["size"]),
            str(std["sha256"]).strip().lower(),
            changelog_joined,
        ]
    )


def find_optional_sdk_tool(tool_name: str) -> str | None:
    """尝试在 ANDROID_SDK_ROOT / ANDROID_HOME build-tools 中定位 apksigner 或 aapt2。"""
    candidates: list[pathlib.Path] = []
    for key in ("ANDROID_SDK_ROOT", "ANDROID_HOME"):
        val = os.environ.get(key, "").strip()
        if val:
            candidates.append(pathlib.Path(val))
    local_app_data = os.environ.get("LOCALAPPDATA", "").strip()
    if local_app_data:
        candidates.append(pathlib.Path(local_app_data) / "Android" / "Sdk")
    candidates.append(pathlib.Path.home() / "Android" / "Sdk")

    for root in candidates:
        bt = root / "build-tools"
        if bt.is_dir():
            for ver_dir in sorted(bt.iterdir(), reverse=True):
                if not ver_dir.is_dir():
                    continue
                for name in (tool_name, f"{tool_name}.exe", f"{tool_name}.bat"):
                    p = ver_dir / name
                    if p.is_file():
                        return str(p)
    return shutil.which(tool_name)


def extract_apk_cert_sha256(apksigner: str, apk_path: pathlib.Path) -> str:
    """调用 apksigner verify --print-certs 提取签名证书 64 位小写 SHA-256 指纹（兼容带冒号与无冒号格式）。"""
    proc = subprocess.run(
        [apksigner, "verify", "--verbose", "--print-certs", str(apk_path)],
        capture_output=True,
        encoding="utf-8",
        errors="replace",
    )
    combined_out = f"{proc.stdout}\n{proc.stderr}"
    if proc.returncode != 0:
        raise RuntimeError(f"[{apk_path.name}] apksigner 签名验证失败:\n{combined_out}")
    match = re.search(
        r"certificate SHA-256 digest:\s*([0-9a-fA-F:]+)",
        combined_out,
        re.IGNORECASE,
    )
    if not match:
        raise RuntimeError(
            f"[{apk_path.name}] 未能从 apksigner 输出提取证书 SHA-256 指纹:\n{combined_out}"
        )
    cert_hex = match.group(1).replace(":", "").strip().lower()
    if len(cert_hex) != 64:
        raise RuntimeError(
            f"[{apk_path.name}] 提取到的证书 SHA-256 指纹长度异常 ({len(cert_hex)}): {cert_hex}"
        )
    return cert_hex


def verify_same_cert_and_manifest_against_baseline(
    baseline_apk: pathlib.Path,
    byd_apk: pathlib.Path,
    std_apk: pathlib.Path,
    expected_code: int,
    expected_name: str,
) -> None:
    """交叉核验 OTA 目标双包与基线包同证书签名、目标版本号及双变体 HOME 类别隔离。"""
    if not baseline_apk.is_file():
        raise FileNotFoundError(f"未找到基线对比 APK: {baseline_apk}")

    apksigner = find_optional_sdk_tool("apksigner")
    aapt2 = find_optional_sdk_tool("aapt2")
    if not apksigner or not aapt2:
        raise RuntimeError("执行 --baseline-apk 同源证书交叉核验需要 Android SDK apksigner 与 aapt2")

    base_cert = extract_apk_cert_sha256(apksigner, baseline_apk)
    byd_cert = extract_apk_cert_sha256(apksigner, byd_apk)
    std_cert = extract_apk_cert_sha256(apksigner, std_apk)

    if not hmac.compare_digest(base_cert, byd_cert) or not hmac.compare_digest(base_cert, std_cert):
        raise RuntimeError(
            f"OTA 目标包与基线包签名证书不一致！baseline={base_cert}, byd={byd_cert}, std={std_cert}"
        )

    for apk, forbid_home in ((byd_apk, True), (std_apk, False)):
        proc = subprocess.run(
            [aapt2, "dump", "badging", str(apk)],
            capture_output=True,
            encoding="utf-8",
            errors="replace",
        )
        if proc.returncode != 0:
            raise RuntimeError(f"[{apk.name}] aapt2 dump badging 失败:\n{proc.stderr}")
        badging = proc.stdout
        if f"versionCode='{expected_code}'" not in badging:
            raise RuntimeError(f"[{apk.name}] versionCode 不匹配，期望 '{expected_code}'")
        if f"versionName='{expected_name}'" not in badging:
            raise RuntimeError(f"[{apk.name}] versionName 不匹配，期望 '{expected_name}'")

        xml_proc = subprocess.run(
            [aapt2, "dump", "xmltree", str(apk), "--file", "AndroidManifest.xml"],
            capture_output=True,
            encoding="utf-8",
            errors="replace",
        )
        xml_text = xml_proc.stdout if xml_proc.returncode == 0 else ""
        if not xml_text:
            xml_proc2 = subprocess.run(
                [aapt2, "dump", "xmltree", str(apk), "AndroidManifest.xml"],
                capture_output=True,
                encoding="utf-8",
                errors="replace",
            )
            xml_text = xml_proc2.stdout
        has_home = HOME_CATEGORY in xml_text
        has_home_only = HOME_ONLY_CATEGORY in xml_text
        if forbid_home and (has_home or has_home_only):
            raise RuntimeError(f"[{apk.name}] 免拦截直装包严禁包含 HOME / HOME_ONLY 类别！")
        if not forbid_home and not (has_home and has_home_only):
            raise RuntimeError(f"[{apk.name}] 标准系统桌面包必须包含 HOME 与 HOME_ONLY 类别！")

    print(
        f"[同源证书核验通过] 基线包与 OTA 目标双包证书 SHA-256 完全一致 ({base_cert})，"
        f"版本 v{expected_name} ({expected_code}) 及双变体 HOME 隔离均核验通过！"
    )


def self_verify_written_manifest(
    output_path: pathlib.Path,
    expected_pubkey_hex: str,
    byd_apk: pathlib.Path,
    std_apk: pathlib.Path,
) -> None:
    """重新从磁盘读取 latest.json，独立执行结构合法性、文件哈希与 Ed25519 公钥密码学反验自检。"""
    loaded = json.loads(output_path.read_text(encoding="utf-8"))
    if loaded.get("schemaVersion") != OTA_SCHEMA_VERSION:
        raise AssertionError(f"schemaVersion 非法: {loaded.get('schemaVersion')}")
    if int(loaded["versionCode"]) <= 0:
        raise AssertionError("versionCode 必须大于 0")
    if int(loaded["minCompatibleCode"]) > int(loaded["versionCode"]):
        raise AssertionError("minCompatibleCode 不得高于 versionCode")

    for field_name in ("versionName", "publishedAt"):
        val = str(loaded[field_name])
        if not val or "\n" in val or "\r" in val:
            raise AssertionError(f"{field_name} 非法或包含换行符")

    for variant_key, apk_file in (("bydDirect", byd_apk), ("standardLauncher", std_apk)):
        pkg_obj = loaded["packages"][variant_key]
        actual_size, actual_sha = compute_apk_size_and_sha256(apk_file)
        if int(pkg_obj["size"]) != actual_size:
            raise AssertionError(f"{variant_key}.size 与磁盘文件大小不一致")
        if not hmac.compare_digest(str(pkg_obj["sha256"]), actual_sha):
            raise AssertionError(f"{variant_key}.sha256 与磁盘文件哈希不一致")
        urls = pkg_obj.get("urls") or []
        if not urls or any(not str(u).startswith("https://") for u in urls):
            raise AssertionError(f"{variant_key}.urls 必须非空且全部为 https:// 地址")

    pub_bytes = decode_exact_hex(expected_pubkey_hex, 32, "预期 Ed25519 公钥")
    sig_bytes = decode_exact_hex(str(loaded["signatureEd25519"]), 64, "signatureEd25519")
    pub_key = Ed25519PublicKey.from_public_bytes(pub_bytes)
    canonical = build_canonical_signing_payload(loaded)

    # 1. 正向验签必须通过
    pub_key.verify(sig_bytes, canonical.encode("utf-8"))

    # 2. 负向防篡改自检：篡改任意单字节原文必须立即抛出 InvalidSignature
    tampered = canonical + "!"
    try:
        pub_key.verify(sig_bytes, tampered.encode("utf-8"))
        raise AssertionError("Ed25519 负向防篡改自检异常：篡改原文后竟未拒绝")
    except InvalidSignature:
        pass


def default_shanghai_iso_now() -> str:
    """生成东八区（+08:00）ISO-8601 发布时间戳（秒级精度）。"""
    tz_cst = datetime.timezone(datetime.timedelta(hours=8))
    return datetime.datetime.now(tz=tz_cst).replace(microsecond=0).isoformat()


def handle_keygen(priv_out_str: str) -> int:
    """生成单次构建随机 32 字节 Ed25519 私钥种子文件（权限 0600），仅向 stdout 输出 64 位小写公钥 hex。"""
    priv_out = pathlib.Path(priv_out_str)
    priv_out.parent.mkdir(parents=True, exist_ok=True)
    seed = secrets.token_bytes(32)
    priv_out.write_text(seed.hex().lower() + "\n", encoding="utf-8")
    try:
        os.chmod(priv_out, 0o600)
    except OSError:
        pass
    priv_key = Ed25519PrivateKey.from_private_bytes(seed)
    print(derive_pubkey_hex(priv_key))
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(
        description="DiCore OTA latest.json 清单生成、Ed25519 签名与自检工具"
    )
    parser.add_argument(
        "--keygen-priv-out",
        help="生成随机 32 字节 Ed25519 私钥种子（64 位 hex）写入该路径，并仅向 stdout 打印对应 64 位公钥 hex",
    )
    parser.add_argument(
        "--derive-pubkey",
        action="store_true",
        help="从私钥种子派生并仅向 stdout 打印 64 位小写公钥 hex（绝不打印私钥）",
    )
    parser.add_argument("--privkey-hex-file", help="存放 64 位 hex Ed25519 私钥种子的隔离文件路径")
    parser.add_argument(
        "--expected-pubkey-hex",
        default=os.environ.get("DICORE_OTA_PUBKEY_HEX", "").strip(),
        help="编译进 libdicore_jni.so 的预期 64 位 hex 公钥（用于交叉核验公私钥严格配对）",
    )
    parser.add_argument("--version-code", type=int, help="目标升级包整数 versionCode（如 209）")
    parser.add_argument("--version-name", help="目标升级包版本名（如 0.2.9-sim）")
    parser.add_argument(
        "--min-compatible-code",
        type=int,
        default=200,
        help="最低允许直接在线升级的宿主 versionCode（默认 200）",
    )
    parser.add_argument(
        "--published-at",
        default="",
        help="ISO-8601 发布时间（默认取当前 +08:00 时间）",
    )
    parser.add_argument("--byd-apk", help="bydDirect 免拦截直装版 APK 文件路径")
    parser.add_argument("--std-apk", help="standardLauncher 标准系统桌面版 APK 文件路径")
    parser.add_argument(
        "--baseline-apk",
        default="",
        help="可选：基线版本 APK 路径（传入时自动执行同源签名证书与双变体 Manifest 交叉核验）",
    )
    parser.add_argument(
        "--base-url",
        default="https://127.0.0.1:18443/apks",
        help="升级包 HTTPS 下载前缀地址（默认模拟器本地 HTTPS 回环 https://127.0.0.1:18443/apks）",
    )
    parser.add_argument(
        "--changelog",
        action="append",
        default=[],
        help="更新日志条目（可重复传入多次；未指定时采用默认三项核心升级说明）",
    )
    parser.add_argument("--output", help="输出的 latest.json 文件路径")

    args = parser.parse_args()

    if args.keygen_priv_out:
        return handle_keygen(args.keygen_priv_out)

    priv_key = load_private_key_from_args(args.privkey_hex_file)
    derived_pub_hex = derive_pubkey_hex(priv_key)

    if args.derive_pubkey:
        print(derived_pub_hex)
        return 0

    if args.expected_pubkey_hex:
        expected_clean = args.expected_pubkey_hex.strip().lower()
        if not hmac.compare_digest(derived_pub_hex, expected_clean):
            raise RuntimeError(
                f"签名私钥派生的公钥 ({derived_pub_hex}) 与编译期 DICORE_OTA_PUBKEY_HEX ({expected_clean}) 不匹配！"
            )

    if not args.version_code or not args.version_name or not args.byd_apk or not args.std_apk or not args.output:
        parser.error("签发 latest.json 时必须指定 --version-code、--version-name、--byd-apk、--std-apk 与 --output")

    byd_path = pathlib.Path(args.byd_apk)
    std_path = pathlib.Path(args.std_apk)
    output_path = pathlib.Path(args.output)

    if args.baseline_apk:
        verify_same_cert_and_manifest_against_baseline(
            baseline_apk=pathlib.Path(args.baseline_apk),
            byd_apk=byd_path,
            std_apk=std_path,
            expected_code=args.version_code,
            expected_name=args.version_name.strip(),
        )

    byd_size, byd_sha256 = compute_apk_size_and_sha256(byd_path)
    std_size, std_sha256 = compute_apk_size_and_sha256(std_path)

    base_url = args.base_url.strip().rstrip("/")
    if not base_url.startswith("https://"):
        raise ValueError(f"--base-url 必须以 https:// 开头: {base_url}")

    published_at = args.published_at.strip() or default_shanghai_iso_now()
    changelog_items = [str(x).strip() for x in args.changelog if str(x).strip()] or list(DEFAULT_CHANGELOG)

    manifest: dict = {
        "schemaVersion": OTA_SCHEMA_VERSION,
        "versionCode": int(args.version_code),
        "versionName": args.version_name.strip(),
        "minCompatibleCode": int(args.min_compatible_code),
        "publishedAt": published_at,
        "changelog": changelog_items,
        "packages": {
            "bydDirect": {
                "fileName": byd_path.name,
                "size": byd_size,
                "sha256": byd_sha256,
                "urls": [f"{base_url}/{byd_path.name}"],
            },
            "standardLauncher": {
                "fileName": std_path.name,
                "size": std_size,
                "sha256": std_sha256,
                "urls": [f"{base_url}/{std_path.name}"],
            },
        },
        "signatureEd25519": "",
    }

    canonical_payload = build_canonical_signing_payload(manifest)
    signature_bytes = priv_key.sign(canonical_payload.encode("utf-8"))
    manifest["signatureEd25519"] = signature_bytes.hex().lower()

    output_path.parent.mkdir(parents=True, exist_ok=True)
    output_path.write_text(
        json.dumps(manifest, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
    )

    self_verify_written_manifest(
        output_path=output_path,
        expected_pubkey_hex=derived_pub_hex,
        byd_apk=byd_path,
        std_apk=std_path,
    )

    print(
        f"[OTA 清单签发与自检通过] output={output_path} | version=v{manifest['versionName']} ({manifest['versionCode']}) | "
        f"pubkey={derived_pub_hex} | bydDirect={byd_path.name} ({byd_size}B, sha256={byd_sha256[:16]}...) | "
        f"standardLauncher={std_path.name} ({std_size}B, sha256={std_sha256[:16]}...)"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
