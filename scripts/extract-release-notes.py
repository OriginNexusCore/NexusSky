#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""从 CHANGELOG.md 提取某个版本的 release notes 小节。

为什么需要它
------------
``release.yml`` 原先内嵌一段 awk：``$0 ~ "^## .*"tag""``，想取「CHANGELOG 里对应 tag 的小节」。
两个缺陷让它**从未命中过**：

1. 本仓 CHANGELOG 的小节标题形如 ``## [Unreleased] — …`` / ``## [1.2.3] — …``——方括号里是
   **不带 v** 的版本号，而 tag 是 ``v1.2.3``；``^## .*v1.2.3`` 永远匹配不上 ``## [1.2.3]``。
2. tag 里的点没有转义（正则里 ``.`` 匹配任意字符），即使标题格式对也会误配 ``v1x2y3``。

而且那段 awk 没有被任何测试执行过——发布工作流自 2026-12-02 建立至今**零运行**
（``gh run list --workflow release.yml`` 为空），缺陷一直没机会暴露。本脚本把同一件事做成
可自测的命令：发布时由 workflow 调用，平时由 ``check-release-config`` 钉住「workflow 必须调用它」。

口径
----
- 小节标题 = 行首 ``## [<版本>]``；<版本> 是去掉 v 前缀的 tag，按**字面**匹配（正则元字符转义）。
- 小节正文 = 从该标题行（含）到下一条不在代码围栏内的 ``## `` 标题行（不含）；结尾空行修剪。
- 找不到 → 退出码 3 且不输出正文（调用方据此回退 GitHub 自动汇总），而不是静默产出空 notes。

用法：
    python3 scripts/extract-release-notes.py --tag v1.2.3 [--changelog CHANGELOG.md] [--output FILE]
    python3 scripts/extract-release-notes.py --self-test

退出码：0=找到并写出；2=参数或文件错误；3=该版本在 CHANGELOG 里没有小节。
"""
from __future__ import annotations

import argparse
import io
import os
import re
import sys
import tempfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
DEFAULT_CHANGELOG = os.path.join(ROOT, "CHANGELOG.md")

# 与 scripts/set-release-version.py 接受的格式同源：X.Y.Z 或带 -后缀 / +构建元数据。
VERSION_RE = re.compile(r"^\d+\.\d+\.\d+(?:-[0-9A-Za-z.-]+)?(?:\+[0-9A-Za-z.-]+)?$")
EXIT_NO_SECTION = 3
EXIT_USAGE = 2
FENCE = "`" * 3


def normalize_version(tag: str) -> str:
    """tag → CHANGELOG 方括号里的版本串：去掉前导 v，并校验格式。"""
    version = tag[1:] if tag[:1] in ("v", "V") else tag
    if not VERSION_RE.match(version):
        raise ValueError("tag 不是 vX.Y.Z[-后缀][+元数据] 形式：%s" % tag)
    return version


def extract(changelog_text: str, version: str):
    """返回该版本小节的原文（含标题行）；没有则返回 None。

    版本按字面匹配：标题行必须恰好以「## [<version>]」开头，点号等元字符不具正则含义。
    代码围栏里的「## 」不当作小节边界。
    """
    header = re.compile(r"^## \[" + re.escape(version) + r"\]")
    lines = changelog_text.splitlines(keepends=True)
    start = None
    for index, line in enumerate(lines):
        if header.match(line):
            start = index
            break
    if start is None:
        return None
    collected = [lines[start]]
    in_fence = False
    for line in lines[start + 1:]:
        if line.lstrip().startswith(FENCE):
            in_fence = not in_fence
        if not in_fence and line.startswith("## "):
            break
        collected.append(line)
    # 结尾的 rstrip 同时吃掉小节之间的分隔空行：它们不属于 notes 正文
    return "".join(collected).rstrip("\n") + "\n"


def write_output(text: str, output_path):
    if output_path:
        with io.open(output_path, "w", encoding="utf-8", newline="\n") as handle:
            handle.write(text)
        return
    # 不依赖控制台编码：CI runner 与 Windows 本机都要能原样输出中文
    sys.stdout.buffer.write(text.encode("utf-8"))


def self_test() -> int:
    """合成夹具自证：取对、不误配、找不到要说找不到。"""
    # 夹具刻意覆盖三种边界：围栏内顶格的「## 」（不是小节边界）、下一个带方括号的小节、
    # 以及**不带方括号**的二级标题（同样是边界）——自测的变异实证（2026-12-27）抓到过：
    # 围栏行若带缩进、或夹具里所有标题都带方括号，删掉围栏识别 / 把边界改成「## [」都能存活。
    changelog = "\n".join([
        "# 变更日志",
        "",
        "## [Unreleased] — fix(a): 甲",
        "",
        "- 甲一",
        "",
        "## [1.2.3] — feat: 乙版本",
        "",
        "- 乙一",
        FENCE,
        "## 这行在代码围栏里，不是小节边界",
        FENCE,
        "### 子标题",
        "- 乙二",
        "",
        "",
        "## [1.2.3-rc.1] — 预发布",
        "",
        "- 预一",
        "",
        "## [1x2y3] — 用来证明点号按字面匹配",
        "",
        "- 丙一",
        "",
        "## 不带方括号的二级标题",
        "",
        "- 丁一",
        "",
    ])
    expected = "\n".join([
        "## [1.2.3] — feat: 乙版本",
        "",
        "- 乙一",
        FENCE,
        "## 这行在代码围栏里，不是小节边界",
        FENCE,
        "### 子标题",
        "- 乙二",
    ]) + "\n"
    results = []

    got = extract(changelog, "1.2.3")
    results.append(("精确取出目标小节（含围栏内的 ## 行，不含下一个小节）", got == expected, got))

    got_pre = extract(changelog, "1.2.3-rc.1")
    results.append(("预发布版本按各自小节取，不串到下一节",
                    got_pre is not None and got_pre.startswith("## [1.2.3-rc.1]")
                    and "- 预一" in got_pre and "丙一" not in got_pre, got_pre))

    got_lit = extract(changelog, "1x2y3")
    miss = extract("## [1x2y3] — x\n\n- a\n", "1.2.3")
    results.append(("版本号按字面匹配（1.2.3 不匹配 [1x2y3]，反之亦然），"
                    "且不带方括号的二级标题同样是小节边界",
                    got_lit is not None and "丙一" in got_lit and "丁一" not in got_lit
                    and miss is None, got_lit))

    got_none = extract(changelog, "9.9.9")
    results.append(("没有小节时返回 None（调用方回退自动汇总）", got_none is None, got_none))

    ok_ver = normalize_version("v1.2.3") == "1.2.3" and normalize_version("1.2.3-rc.1") == "1.2.3-rc.1"
    rejected = False
    try:
        normalize_version("v1.2")
    except ValueError:
        rejected = True
    results.append(("tag 去 v 并校验格式（v1.2 被拒）", ok_ver and rejected, None))

    # 端到端：写到文件再读回，中文原样；无小节退出码 3
    # （无小节那一路会按设计往 stderr 报一行，自测输出里不展示这条预期噪声）
    saved_stderr, sys.stderr = sys.stderr, io.StringIO()
    try:
        with tempfile.TemporaryDirectory() as tmp:
            path = os.path.join(tmp, "CHANGELOG.md")
            out = os.path.join(tmp, "notes.md")
            io.open(path, "w", encoding="utf-8", newline="\n").write(changelog)
            rc_hit = main(["--tag", "v1.2.3", "--changelog", path, "--output", out])
            read_back = io.open(out, encoding="utf-8").read()
            rc_miss = main(["--tag", "v9.9.9", "--changelog", path, "--output", out])
    finally:
        sys.stderr = saved_stderr
    results.append(("命令行端到端：写出文件内容一致；无小节退出码 3",
                    rc_hit == 0 and read_back == expected and rc_miss == EXIT_NO_SECTION,
                    (rc_hit, rc_miss)))

    good = True
    for label, ok, detail in results:
        print("  [PASS] " + label if ok else "  [FAIL] " + label + " -> %r" % (detail,))
        good = good and ok
    print("self-check OK" if good else "self-check FAILED")
    return 0 if good else 1


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description="从 CHANGELOG 提取指定版本的 release notes 小节")
    parser.add_argument("--tag", help="发布 tag，如 v1.2.3（取其不带 v 的版本在 CHANGELOG 的小节）")
    parser.add_argument("--changelog", default=DEFAULT_CHANGELOG, help="CHANGELOG 路径")
    parser.add_argument("--output", help="输出文件；缺省写到 stdout")
    parser.add_argument("--self-test", action="store_true", help="跑合成夹具自测")
    args = parser.parse_args(argv)

    if args.self_test:
        return self_test()
    if not args.tag:
        parser.error("需要 --tag（或 --self-test）")
    try:
        version = normalize_version(args.tag)
    except ValueError as exc:
        print("extract-release-notes: %s" % exc, file=sys.stderr)
        return EXIT_USAGE
    try:
        text = io.open(args.changelog, encoding="utf-8").read()
    except OSError as exc:
        print("extract-release-notes: 读不到 %s：%s" % (args.changelog, exc), file=sys.stderr)
        return EXIT_USAGE

    section = extract(text, version)
    if section is None:
        print("extract-release-notes: %s 里没有 [%s] 小节" % (args.changelog, version),
              file=sys.stderr)
        return EXIT_NO_SECTION
    write_output(section, args.output)
    return 0


if __name__ == "__main__":
    sys.exit(main())
