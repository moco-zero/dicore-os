#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
DiCore v2.0 L4 APK 产物静态审计与 SHA-256 清单生成脚本。

在 GitHub Actions 组装完成签名 Release APK 后强制校验五大质量与性能红线：
1. 包名必须精确为 `cc.dicore.caros`，且通过 `apksigner verify` V1/V2/V3 签名校验；
2. APK 内必须同时包含 `lib/arm64-v8a/libdicore_jni.so` 与 `lib/armeabi-v7a/libdicore_jni.so`；
3. `.so` 动态库必须已剥离调试符号表（无 `.symtab` / `.debug_*`），导出 v2.0 核心 JNI 符号，且 `arm64-v8a` 满足 16KB (`0x4000`) 页对齐；
4. 前端 1:1 资源完整性硬门禁：必须完整包含 `assets/dashboard/{index.html,runtime.js,studio.html}`、`assets/themes/themes_data.js`
   以及全部 14 个 `assets/builtin_plugins/core-*/{manifest.json,plugin.js}`，且标题已替换为 `DiCore / 迪核 CarOS`；
5. 含 12 套主题高清壁纸的通用双架构签名 APK 总体积必须控制在 `<= 8.50 MB` 红线以内，并输出 `SHA256SUMS.txt` 与审计报告。
"""

from __future__ import annotations

import hashlib
import os
import pathlib
import shutil
import struct
import subprocess
import sys
import zipfile

EXPECTED_PACKAGE = "cc.dicore.caros"
REQUIRED_ABIS = [
    "lib/arm64-v8a/libdicore_jni.so",
    "lib/armeabi-v7a/libdicore_jni.so",
]
REQUIRED_JNI_SYMBOLS = [
    b"Java_cc_dicore_caros_ffi_RustCoreBridge_nativeInit",
    b"Java_cc_dicore_caros_ffi_RustCoreBridge_nativeGetBydTelemetry",
    b"Java_cc_dicore_caros_ffi_RustCoreBridge_nativePluginsList",
]
REQUIRED_CORE_ASSETS = [
    "assets/dashboard/index.html",
    "assets/dashboard/runtime.js",
    "assets/dashboard/studio.html",
    "assets/dashboard/core-studio.js",
    "assets/themes/themes_data.js",
]
REQUIRED_BUILTIN_PLUGINS = [
    "core-ai-voice",
    "core-energy-trip",
    "core-music-card",
    "core-quick-seats",
    "core-settings-studio",
    "core-soc-card",
    "core-speed-rpm",
    "core-steering-keys",
    "core-time-weather",
    "core-top-bar",
    "core-trip-reports",
    "core-tyre-compass",
    "core-virtual-navbar",
    "core-wiper-linkage",
]
PAGE_ALIGN_16KB = 16384
MAX_APK_BYTES = int(8.5 * 1024 * 1024)  # 8.5 MB = 8,912,896 字节


def find_sdk_tool(tool_name: str) -> str:
    """在 Android SDK build-tools 目录或系统 PATH 中定位 aapt2 / apksigner 工具。"""
    on_path = shutil.which(tool_name)
    if on_path:
        return on_path

    sdk_root = os.environ.get("ANDROID_SDK_ROOT") or os.environ.get("ANDROID_HOME")
    if sdk_root:
        bt_dir = pathlib.Path(sdk_root) / "build-tools"
        if bt_dir.is_dir():
            for ver_dir in sorted(bt_dir.iterdir(), reverse=True):
                for candidate_name in (tool_name, f"{tool_name}.exe", f"{tool_name}.bat"):
                    candidate = ver_dir / candidate_name
                    if candidate.is_file():
                        return str(candidate)
    raise FileNotFoundError(f"未找到 Android SDK 构建审计工具: {tool_name}")


def inspect_elf_binary(raw_bytes: bytes, label: str) -> tuple[int, list[str]]:
    """解析 ELF 二进制程序头表与节表，返回最小 PT_LOAD p_align 及发现的未剥离调试节列表。"""
    if len(raw_bytes) < 64 or raw_bytes[:4] != b"\x7fELF":
        raise ValueError(f"{label} 不是有效的 ELF 动态库文件")

    ei_class = raw_bytes[4]
    ei_data = raw_bytes[5]
    if ei_data != 1:
        raise ValueError(f"{label} 非小端序 ARM ELF 文件")

    load_aligns: list[int] = []
    forbidden_sections: list[str] = []

    if ei_class == 2:
        e_phoff, e_shoff = struct.unpack_from("<QQ", raw_bytes, 32)
        e_phentsize, e_phnum, e_shentsize, e_shnum, e_shstrndx = struct.unpack_from(
            "<HHHHH", raw_bytes, 54
        )
        for i in range(e_phnum):
            off = e_phoff + i * e_phentsize
            p_type = struct.unpack_from("<I", raw_bytes, off)[0]
            p_align = struct.unpack_from("<Q", raw_bytes, off + 48)[0]
            if p_type == 1:
                load_aligns.append(p_align)

        if e_shoff > 0 and e_shnum > 0 and e_shstrndx < e_shnum:
            str_hdr_off = e_shoff + e_shstrndx * e_shentsize
            str_tab_off, str_tab_size = struct.unpack_from("<QQ", raw_bytes, str_hdr_off + 24)
            str_tab = raw_bytes[str_tab_off : str_tab_off + str_tab_size]
            for i in range(e_shnum):
                sh_off = e_shoff + i * e_shentsize
                sh_name_idx = struct.unpack_from("<I", raw_bytes, sh_off)[0]
                end = str_tab.find(b"\x00", sh_name_idx)
                sec_name = str_tab[sh_name_idx:end].decode("utf-8", errors="replace")
                if sec_name == ".symtab" or sec_name.startswith(".debug_"):
                    forbidden_sections.append(sec_name)
    elif ei_class == 1:
        e_phoff, e_shoff = struct.unpack_from("<II", raw_bytes, 28)
        e_phentsize, e_phnum, e_shentsize, e_shnum, e_shstrndx = struct.unpack_from(
            "<HHHHH", raw_bytes, 42
        )
        for i in range(e_phnum):
            off = e_phoff + i * e_phentsize
            p_type = struct.unpack_from("<I", raw_bytes, off)[0]
            p_align = struct.unpack_from("<I", raw_bytes, off + 28)[0]
            if p_type == 1:
                load_aligns.append(p_align)

        if e_shoff > 0 and e_shnum > 0 and e_shstrndx < e_shnum:
            str_hdr_off = e_shoff + e_shstrndx * e_shentsize
            str_tab_off, str_tab_size = struct.unpack_from("<II", raw_bytes, str_hdr_off + 16)
            str_tab = raw_bytes[str_tab_off : str_tab_off + str_tab_size]
            for i in range(e_shnum):
                sh_off = e_shoff + i * e_shentsize
                sh_name_idx = struct.unpack_from("<I", raw_bytes, sh_off)[0]
                end = str_tab.find(b"\x00", sh_name_idx)
                sec_name = str_tab[sh_name_idx:end].decode("utf-8", errors="replace")
                if sec_name == ".symtab" or sec_name.startswith(".debug_"):
                    forbidden_sections.append(sec_name)
    else:
        raise ValueError(f"{label} 未知的 ELF 位宽类别: {ei_class}")

    if not load_aligns:
        raise ValueError(f"{label} 未找到任何 PT_LOAD 程序段")

    return min(load_aligns), forbidden_sections


def main() -> int:
    repo_root = pathlib.Path(__file__).resolve().parent.parent
    release_dir = repo_root / "android-host" / "app" / "build" / "outputs" / "apk" / "release"
    apks = sorted(release_dir.glob("*.apk"))
    if not apks:
        print(f"错误：未在 {release_dir} 下找到构建产出的 Release APK", file=sys.stderr)
        return 1

    src_apk = apks[0]
    dist_dir = repo_root / "dist"
    dist_dir.mkdir(parents=True, exist_ok=True)
    target_apk_name = "cc.dicore.caros-v0.2.1-universal-release.apk"
    target_apk = dist_dir / target_apk_name
    shutil.copy2(src_apk, target_apk)

    # 1. 校验体积红线 (<= 8.50 MB)
    apk_bytes = target_apk.stat().st_size
    apk_mb = apk_bytes / (1024 * 1024)
    if apk_bytes > MAX_APK_BYTES:
        print(
            f"错误：APK 体积 {apk_mb:.2f} MB 超出 8.50 MB 性能红线！",
            file=sys.stderr,
        )
        return 1

    # 2. 校验包名与签名
    aapt2 = find_sdk_tool("aapt2")
    badging = subprocess.check_output([aapt2, "dump", "badging", str(target_apk)], text=True)
    if f"package: name='{EXPECTED_PACKAGE}'" not in badging:
        print(f"错误：APK 包名不匹配，期望 {EXPECTED_PACKAGE}\n{badging[:400]}", file=sys.stderr)
        return 1

    apksigner = find_sdk_tool("apksigner")
    sign_out = subprocess.check_output(
        [apksigner, "verify", "--verbose", str(target_apk)], text=True
    )

    # 3. 校验双 ABI .so、strip 符号剥离、16KB 页对齐与 1:1 原版前端资产完整性
    so_metrics: dict[str, tuple[int, int]] = {}
    wallpaper_count = 0
    with zipfile.ZipFile(target_apk, "r") as zf:
        names = set(zf.namelist())

        for req_so in REQUIRED_ABIS:
            if req_so not in names:
                print(f"错误：APK 缺失必需的动态库条目 {req_so}", file=sys.stderr)
                return 1
            raw_so = zf.read(req_so)
            for sym in REQUIRED_JNI_SYMBOLS:
                if sym not in raw_so:
                    print(
                        f"错误：{req_so} 未导出必需的 v2.0 JNI 符号 {sym.decode('ascii')}",
                        file=sys.stderr,
                    )
                    return 1
            min_align, debug_secs = inspect_elf_binary(raw_so, req_so)
            if debug_secs:
                print(
                    f"错误：{req_so} 存在未剥离的调试符号节 {debug_secs}",
                    file=sys.stderr,
                )
                return 1
            if "arm64-v8a" in req_so and min_align < PAGE_ALIGN_16KB:
                print(
                    f"错误：{req_so} ELF PT_LOAD 对齐仅为 {min_align} 字节，未满足 Android 15+ 16KB 要求！",
                    file=sys.stderr,
                )
                return 1
            so_metrics[req_so] = (len(raw_so), min_align)

        # 强制校验原版前端核心文件与 12 套主题壁纸
        for core_asset in REQUIRED_CORE_ASSETS:
            if core_asset not in names:
                print(f"错误：APK 缺失原版前端核心资源文件 {core_asset}", file=sys.stderr)
                return 1

        index_html = zf.read("assets/dashboard/index.html").decode("utf-8", errors="replace")
        if "<title>DiCore / 迪核 CarOS</title>" not in index_html:
            print("错误：assets/dashboard/index.html 未完成 DiCore / 迪核 CarOS 品牌标题替换", file=sys.stderr)
            return 1

        for slot_idx in range(12):
            wp = f"assets/themes/wp_{slot_idx}.jpg"
            if wp not in names:
                print(f"错误：APK 缺失第 {slot_idx} 套主题壁纸 {wp}", file=sys.stderr)
                return 1
            wallpaper_count += 1

        # 强制校验全部 14 个 core-* 内置插件清单与脚本完整性
        for plugin_id in REQUIRED_BUILTIN_PLUGINS:
            for fname in ("manifest.json", "plugin.js"):
                entry = f"assets/builtin_plugins/{plugin_id}/{fname}"
                if entry not in names:
                    print(f"错误：APK 缺失核心内置插件资源 {entry}", file=sys.stderr)
                    return 1

    # 4. 生成 SHA256SUMS.txt 与结构化 Markdown 审计报告
    sha256_hex = hashlib.sha256(target_apk.read_bytes()).hexdigest()
    sha_file = dist_dir / "SHA256SUMS.txt"
    sha_file.write_text(f"{sha256_hex}  {target_apk_name}\n", encoding="utf-8")

    arm64_size, arm64_align = so_metrics["lib/arm64-v8a/libdicore_jni.so"]
    armv7_size, armv7_align = so_metrics["lib/armeabi-v7a/libdicore_jni.so"]

    report_md = "\n".join(
        [
            "## DiCore (迪核 CarOS v2.0 / Release v0.2.1) L4 APK 产物静态审计报告",
            "",
            "| 审计维度 | 实测结果 | 红线门禁 | 状态 |",
            "| :--- | :--- | :--- | :--- |",
            f"| Android 应用包名 | `{EXPECTED_PACKAGE}` | `cc.dicore.caros` | PASS |",
            f"| APK V1/V2/V3 签名校验 | `{sign_out.splitlines()[0].strip()}` | `Verified` | PASS |",
            f"| 通用双架构 APK 总体积 | `{apk_mb:.2f} MB` (`{apk_bytes}` B) | `<= 8.50 MB` | PASS |",
            f"| `arm64-v8a/libdicore_jni.so` | `{arm64_size / 1024:.1f} KB` / ELF 对齐 `{arm64_align}` B (`0x{arm64_align:x}`) | 符号已剥离 & `>= 16384` B (16KB) | PASS |",
            f"| `armeabi-v7a/libdicore_jni.so` | `{armv7_size / 1024:.1f} KB` / ELF 对齐 `{armv7_align}` B (`0x{armv7_align:x}`) | 符号已剥离 & 已打包 | PASS |",
            f"| 1:1 原版前端与主题完整性 | `dashboard` + `{wallpaper_count}` 套主题壁纸 + `{len(REQUIRED_BUILTIN_PLUGINS)}` 个 `core-*` 插件 | 100% 完整且品牌白名单合规 | PASS |",
            f"| SHA-256 校验摘要 | `{sha256_hex}` | 已写入 `SHA256SUMS.txt` | PASS |",
            "",
        ]
    )

    report_path = dist_dir / "audit-report.md"
    report_path.write_text(report_md, encoding="utf-8")
    print(report_md)

    step_summary = os.environ.get("GITHUB_STEP_SUMMARY")
    if step_summary:
        with open(step_summary, "a", encoding="utf-8") as sf:
            sf.write(report_md + "\n")

    return 0


if __name__ == "__main__":
    sys.exit(main())
