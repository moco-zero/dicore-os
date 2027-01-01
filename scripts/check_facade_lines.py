#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
DiCore 架构门禁审计脚本：极简门面（Facade-Only）行数与纯净度检查器。

强制规则（《DiCore 架构与测试总纲 v1.0》一.2 & 二.2.1）：
1. 任何 Crate 的 `src/lib.rs` 及任何 `mod.rs` 单文件不得超过 60 行；
2. `lib.rs` 与 `mod.rs` 严禁编写具体业务 `struct`、`enum`、`trait`、`fn`、`const` 或 `#[cfg(test)]`。
"""

from __future__ import annotations

import pathlib
import re
import sys

# 门面文件最大允许行数
MAX_FACADE_LINES = 60

# 严禁出现在门面文件中的业务实现或测试定义模式
FORBIDDEN_PATTERNS = [
    (re.compile(r"^\s*(pub\s+)?struct\s+"), "严禁在门面文件定义 struct"),
    (re.compile(r"^\s*(pub\s+)?enum\s+"), "严禁在门面文件定义 enum"),
    (re.compile(r"^\s*(pub\s+)?trait\s+"), "严禁在门面文件定义 trait"),
    (re.compile(r"^\s*(pub\s+)?(async\s+)?(extern\s+\"[^\"]+\"\s+)?fn\s+"), "严禁在门面文件编写函数实现"),
    (re.compile(r"^\s*(pub\s+)?const\s+"), "严禁在门面文件定义业务常量"),
    (re.compile(r"^\s*#\s*\[\s*cfg\s*\(\s*test\s*\)\s*\]"), "严禁在门面文件堆砌单元测试"),
]


def main() -> int:
    repo_root = pathlib.Path(__file__).resolve().parent.parent
    crates_dir = repo_root / "crates"
    facade_files = sorted(
        list(crates_dir.rglob("lib.rs")) + list(crates_dir.rglob("mod.rs"))
    )

    if not facade_files:
        print("错误：未在 crates/ 目录下找到任何 lib.rs 门面文件", file=sys.stderr)
        return 1

    errors: list[str] = []
    print("=== DiCore 极简门面（Facade-Only）架构合规审计 ===")
    for path in facade_files:
        rel = path.relative_to(repo_root).as_posix()
        lines = path.read_text(encoding="utf-8").splitlines()
        line_count = len(lines)
        print(f"  [检查] {rel}: {line_count} 行 (上限 {MAX_FACADE_LINES} 行)")

        if line_count > MAX_FACADE_LINES:
            errors.append(f"{rel}: 行数超标 ({line_count} > {MAX_FACADE_LINES})")

        for idx, line in enumerate(lines, start=1):
            stripped = line.strip()
            if stripped.startswith("//"):
                continue
            for regex, reason in FORBIDDEN_PATTERNS:
                if regex.search(line):
                    errors.append(f"{rel}:{idx}: {reason} -> `{stripped}`")

    if errors:
        print("\n[审计失败] 发现违反极简门面规范的代码：", file=sys.stderr)
        for err in errors:
            print(f"  - {err}", file=sys.stderr)
        return 1

    print(f"[审计通过] 共核验 {len(facade_files)} 个门面文件，100% 满足 <= {MAX_FACADE_LINES} 行零业务堆砌红线！")
    return 0


if __name__ == "__main__":
    sys.exit(main())
