#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""统一同步文档里的「计数声称」到实测值（12-27 报告 P2 项 9 的计数生成化）。

为什么需要它
------------
本仓有四道「文档声称数 = 实测数」门禁；每次改测试 / 端点 / 目录结构，PR 都要手工改
~15 处数字。此前只有 ``scripts/sync-test-counts.py``，且它只覆盖 Java + 前端测试数。
本脚本把四道计数门禁的输出统一解析成「文件:行号 声称 X → 实测 Y」并按行订正
（判据就是门禁自己的输出，不另写一套数字算法；门禁说哪里不一致，就改哪一行）：

  - ``check-test-count-docs.py``       Java 测试数 / 前端测试数 / 组件覆盖
  - ``check-python-test-count.py``     Python SDK 测试数（需 pytest 环境；无则跳过并说明）
  - ``check-claimed-endpoint-count.py`` 端点数 / @RestController 类数
  - ``check-doc-counts.py``            README 目录树（脚本数 / e2e 数 / 文档篇数）

用法：
    python scripts/gen-doc-counts.py [--check] [--frontend-json PATH]
    --check           只列出待订正项，不改文件；有差异退出码 1
    --frontend-json   传给 check-test-count-docs.py 的 vitest JSON 报告（可选）

退出码：0=一致（或订正后复核一致）；1=有差异 / 订正后复核仍不一致。

注意：``check-test-count-docs.py`` 读 surefire XML 报告，本地没跑过 ``mvn test`` 时
会报「产物过期」而不输出声称差异——此时先 ``mvn test``（或到 CI 的 Docs gate 看）再同步。
"""
from __future__ import annotations

import argparse
import io
import os
import re
import subprocess
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))

# 四道门禁在 2026-12-30 实测输出里的「文件:行号 … 声称 X … 实测 Y」形态。
PATTERNS = (
    # check-test-count-docs.py: "✗ file:line [tag] 声称 X，实测 Y"
    re.compile(r"✗\s+(\S+?):(\d+)\s+\[[^\]]+\]\s+声称\s+(\d+)，实测\s+(\d+)"),
    # check-python-test-count.py: "    <path>:<line> 声称 X 个用例，实测 Y"
    re.compile(r"^\s+(.+?):(\d+)\s+声称\s+(\d+)\s+个用例，实测\s+(\d+)\s*$"),
    # check-claimed-endpoint-count.py: "  - <file>:<line>  [label]声称 X，实测 Y"
    re.compile(r"^\s+-\s+(\S+?):(\d+)\s+.*?声称\s+(\d+)，实测\s+(\d+)\s*$"),
    # check-doc-counts.py: "  - <file>:<line>  <desc>  声称 X / 实测 Y"
    re.compile(r"^\s+-\s+(\S+?):(\d+)\s+.*?声称\s+(\d+)\s+/\s+实测\s+(\d+)\s*$"),
)

GATES = (
    ("check-test-count-docs.py", "testcount"),
    ("check-python-test-count.py", "python"),
    ("check-claimed-endpoint-count.py", "endpoint"),
    ("check-doc-counts.py", "dircount"),
)


def _run_gate(script, extra_args=()):
    cmd = [sys.executable, os.path.join(ROOT, "scripts", script)] + list(extra_args)
    return subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                          text=True, encoding="utf-8", errors="replace", cwd=ROOT)


def collect(frontend_json=None):
    """跑四道计数门禁并解析出 [(相对路径, 行号, 声称, 实测)]。"""
    targets = []
    for script, _kind in GATES:
        extra = []
        if script == "check-test-count-docs.py" and frontend_json:
            extra = ["--frontend-json", frontend_json]
        proc = _run_gate(script, extra)
        out = proc.stdout or ""
        if proc.returncode == 2 and script == "check-python-test-count.py":
            first = out.strip().splitlines()[-1] if out.strip() else "?"
            print("  [skip] %s 前置不满足（需 pytest 环境）：%s" % (script, first[:120]))
            continue
        for line in out.splitlines():
            for pat in PATTERNS:
                m = pat.search(line)
                if not m:
                    continue
                path, lineno, old, new = m.group(1), int(m.group(2)), m.group(3), m.group(4)
                if os.path.isabs(path):
                    path = os.path.relpath(path, ROOT)
                path = path.replace("\\", "/")
                targets.append((path, lineno, old, new))
                break
    # 同一处可能被多道门禁同时报（如 python-test-count 与通用形态）：去重
    seen, out = set(), []
    for item in targets:
        if item in seen:
            continue
        seen.add(item)
        out.append(item)
    return out


def apply(targets):
    """按行订正：只替换该行里与声称值完全相同的数字 token。返回修改的文件数。"""
    by_file = {}
    for path, lineno, old, new in targets:
        by_file.setdefault(path, []).append((lineno, old, new))
    changed_files = 0
    for rel, items in sorted(by_file.items()):
        full = os.path.join(ROOT, rel.replace("/", os.sep))
        if not os.path.isfile(full):
            print("  [warn] 文件不存在，跳过：%s" % rel)
            continue
        with io.open(full, encoding="utf-8", newline="") as f:
            lines = f.read().split("\n")
        dirty = False
        for lineno, old, new in items:
            if not (1 <= lineno <= len(lines)):
                continue
            before = lines[lineno - 1]
            after = re.sub(r"(?<![\d])" + re.escape(old) + r"(?![\d])", new, before)
            if after != before:
                lines[lineno - 1] = after
                dirty = True
        if dirty:
            with io.open(full, "w", encoding="utf-8", newline="") as f:
                f.write("\n".join(lines))
            changed_files += 1
            print("  [改] %s (%d 处)" % (rel, len(items)))
    return changed_files


def main():
    ap = argparse.ArgumentParser(description="统一同步文档里的计数声称到实测值")
    ap.add_argument("--check", action="store_true", help="只报告待订正项，不改文件")
    ap.add_argument("--frontend-json", default=None,
                    help="vitest JSON 报告（可选，传给 check-test-count-docs.py）")
    args = ap.parse_args()

    targets = collect(args.frontend_json)
    if not targets:
        print("文档计数声称与实测一致（无需订正）")
        return 0
    print("待订正 %d 处：" % len(targets))
    for path, lineno, old, new in targets:
        print("  %s:%d  声称 %s → 实测 %s" % (path, lineno, old, new))
    if args.check:
        return 1
    changed = apply(targets)
    print("已订正 %d 个文件。" % changed)
    remaining = collect(args.frontend_json)
    if remaining:
        print("复核仍有 %d 处差异：" % len(remaining))
        for path, lineno, old, new in remaining:
            print("  %s:%d  声称 %s → 实测 %s" % (path, lineno, old, new))
        return 1
    print("复核通过：文档计数声称与实测一致")
    return 0


if __name__ == "__main__":
    sys.exit(main())
