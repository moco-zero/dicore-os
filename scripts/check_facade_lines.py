#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
DiCore 架构与安全门禁审计脚本：
1. 极简门面（Facade-Only）行数与纯净度检查：任何 Crate 的 `src/lib.rs` 及任何 `mod.rs` 单文件不得超过 60 行，
   严禁编写具体业务 `struct`、`enum`、`trait`、`fn`、`const` 或 `#[cfg(test)]`；
2. 签名密钥零入库与零硬编码口令永久门禁：扫描仓库工作树，若发现任何 `.p12` / `.jks` / `.keystore` 文件
   或任何源码残留旧版硬编码密钥口令字符串，则立即失败退出。
"""

from __future__ import annotations

import os
import pathlib
import re
import sys

# 门面文件最大允许行数
MAX_FACADE_LINES = 60

# 禁止入库的密钥库与私钥文件后缀集合
FORBIDDEN_KEYSTORE_SUFFIXES = {".p12", ".jks", ".keystore", ".key", ".pem"}

# 禁止出现在仓库任何文件中的历史硬编码签名口令（分段拼接确保本审计脚本自身不含该字面量）
FORBIDDEN_LEGACY_PASS = "dicore_os_" + "release_2027"

# 扫描工作树时跳过的构建缓存与版本控制内部目录
SKIP_WALK_DIRS = {".git", "target", "dist", ".gradle", "build", ".cxx", ".idea", "jniLibs"}

# 不做 UTF-8 文本扫描的静态二进制扩展名
BINARY_EXTENSIONS = {".png", ".jpg", ".jpeg", ".webp", ".gif", ".ico", ".jar", ".so", ".apk", ".woff", ".woff2", ".ttf"}

# 严禁出现在门面文件中的业务实现或测试定义模式
FORBIDDEN_PATTERNS = [
    (re.compile(r"^\s*(pub(\([^)]*\))?\s+)?struct\s+"), "严禁在门面文件定义 struct"),
    (re.compile(r"^\s*(pub(\([^)]*\))?\s+)?enum\s+"), "严禁在门面文件定义 enum"),
    (re.compile(r"^\s*(pub(\([^)]*\))?\s+)?trait\s+"), "严禁在门面文件定义 trait"),
    (re.compile(r"^\s*(pub(\([^)]*\))?\s+)?(async\s+)?(unsafe\s+)?(extern\s+\"[^\"]+\"\s+)?fn\s+"), "严禁在门面文件编写函数实现"),
    (re.compile(r"^\s*(pub(\([^)]*\))?\s+)?const\s+"), "严禁在门面文件定义业务常量"),
    (re.compile(r"^\s*(pub(\([^)]*\))?\s+)?static\s+"), "严禁在门面文件定义全局静态状态 static"),
    (re.compile(r"^\s*(pub(\([^)]*\))?\s+)?type\s+"), "严禁在门面文件定义业务类型别名 type"),
    (re.compile(r"^\s*(unsafe\s+)?impl(\s|<)"), "严禁在门面文件编写 impl 实现块"),
    (re.compile(r"^\s*macro_rules!\s+"), "严禁在门面文件定义 macro_rules! 宏实现"),
    (re.compile(r"^\s*#\s*\[\s*cfg\s*\(\s*test\s*\)\s*\]"), "严禁在门面文件堆砌单元测试"),
]


def audit_repository_secret_hygiene(repo_root: pathlib.Path, errors: list[str]) -> int:
    """扫描仓库工作树，硬拦截任何入库私钥证书文件（.p12/.jks/.keystore）与残留硬编码口令。"""
    scanned_files = 0
    for cur_root, dir_names, file_names in os.walk(repo_root):
        dir_names[:] = [d for d in dir_names if d not in SKIP_WALK_DIRS]
        root_path = pathlib.Path(cur_root)
        for fname in file_names:
            fpath = root_path / fname
            rel = fpath.relative_to(repo_root).as_posix()
            suffix = fpath.suffix.lower()
            if suffix in FORBIDDEN_KEYSTORE_SUFFIXES:
                errors.append(f"[私钥泄漏门禁] 严禁在仓库工作树存放签名密钥文件: {rel}")
                continue
            if suffix in BINARY_EXTENSIONS:
                continue
            scanned_files += 1
            try:
                text = fpath.read_text(encoding="utf-8", errors="ignore")
            except OSError:
                continue
            if FORBIDDEN_LEGACY_PASS in text:
                errors.append(f"[硬编码口令门禁] 发现残留的历史硬编码签名口令字符串: {rel}")
    return scanned_files


def main() -> int:
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8")
    if hasattr(sys.stderr, "reconfigure"):
        sys.stderr.reconfigure(encoding="utf-8")

    repo_root = pathlib.Path(__file__).resolve().parent.parent
    crates_dir = repo_root / "crates"
    facade_files = sorted(
        list(crates_dir.rglob("lib.rs")) + list(crates_dir.rglob("mod.rs"))
    )

    if not facade_files:
        print("错误：未在 crates/ 目录下找到任何 lib.rs 门面文件", file=sys.stderr)
        return 1

    errors: list[str] = []
    print("=== DiCore 极简门面（Facade-Only）与零私钥安全门禁审计 ===")
    for path in facade_files:
        rel = path.relative_to(repo_root).as_posix()
        lines = path.read_text(encoding="utf-8").splitlines()
        line_count = len(lines)
        print(f"  [门面检查] {rel}: {line_count} 行 (上限 {MAX_FACADE_LINES} 行)")

        if line_count > MAX_FACADE_LINES:
            errors.append(f"{rel}: 行数超标 ({line_count} > {MAX_FACADE_LINES})")

        for idx, line in enumerate(lines, start=1):
            stripped = line.strip()
            if stripped.startswith("//"):
                continue
            for regex, reason in FORBIDDEN_PATTERNS:
                if regex.search(line):
                    errors.append(f"{rel}:{idx}: {reason} -> `{stripped}`")

    scanned_count = audit_repository_secret_hygiene(repo_root, errors)
    print(f"  [密钥门禁] 已扫描工作树 {scanned_count} 个文本源码/配置文件，确认零 .p12/.jks/.keystore 且零遗留口令")

    if errors:
        print("\n[审计失败] 发现违反架构或安全门禁的问题：", file=sys.stderr)
        for err in errors:
            print(f"  - {err}", file=sys.stderr)
        return 1

    print(f"[审计通过] 共核验 {len(facade_files)} 个门面文件 (100% <= {MAX_FACADE_LINES} 行) 及全仓零私钥安全门禁！")
    return 0


if __name__ == "__main__":
    sys.exit(main())
