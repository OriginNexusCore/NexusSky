#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""仓库卫生门禁：把"别再犯"的规矩变成能自动拦的门禁。

为什么需要这个
--------------
这个仓库是多 agent 并行改的，同一份文件被不同会话各改一次再合并，很容易留下几类
**静默损坏**——它们不会让 CI 变红，但会把别的门禁变成假绿：

1. **merge 冲突标记进了仓库**：CHANGELOG / README 里若带着 `<<<<<<< HEAD`，
   `check-test-count-docs.py` 仍可能"核对了"（它按行号改数字，标记行不影响它读数），
   于是计数门禁看起来在工作，实际可能核的是错的行。
2. **CHANGELOG 自相矛盾**：正文小节数与头部说明、版本索引表声称的数字不一致。
   而且"写法"本身也要对 —— 曾经出现过「共有 159 158 个」这种（字符串手术插坏的），
   老的宽松正则会**整个跳过检查**，反而放行。
3. **疑似回退式改动**：把一大块已经修好的内容静撤回去（见
   `check-revert-looking-diff.py`）。这类改动不违反任何断言，门禁看不出来。

实测过的真实事故
----------------
* 2026-10-20：一次 stash pop 冲突后直接提交，CHANGELOG 里带了 3 处冲突标记，
  且正文 156 节 / 头部声称 154 —— 本门禁就是照着这两条写的。
* 2026-10-12：一份被 merge 冲突污染的 CHANGELOG 带着 42 处标记进了 master，
  当时只是靠人肉记得去 `git grep`。
* 2026-10-20：某个工作树把 CHANGELOG 撤掉 559 行、并把已修好的脚本退回成有 bug 的版本。
* 2026-10-20：同一天我自己的字符串手术把头部写成「共有 159 158 个」，
  宽松的门禁**没抓住** —— 于是把解析口径改成"整段必须是单个整数"。
* 2026-11-08/09（两次复发，见检查项 6）：`#263` 的 squash 合并（`d7256aa6`）把 9 份
  商业文档的计数行复制成双份（`#270` 顺带清掉）；**次日 `#269` 的合并（`d9f9ebd4`）
  又把同一批文档复制成最多 11 份**。两次都**全绿通过全部门禁**——计数门禁只核"值"
  （重复行的值都对）、冲突标记检查看不见它，而读者看到的是同一句话重复十一遍的文档。

检查项
------
1. 被跟踪的文件里不得有 merge 冲突标记行（`<<<<<<< ` / `>>>>>>> ` / `=======`）。
2. CHANGELOG 结构（2026-12-30 归档后）：顶层 `## ` 小节 ≤2（只留 `## [Unreleased]` 与最新版本
   `## [X.Y.Z]`），必含 `## [Unreleased]`，且归档文件 `docs/CHANGELOG-ARCHIVE.md` 存在。
   （归档前是「`[Unreleased]` 小节数必须与头部说明、版本索引表两处声称一致」——396 节平铺
   时间线的计数税；历史条目整体移入归档后该计数取消，见 CHANGELOG 结构说明。）
3. 不得提交 `*.orig` / `*.rej` / `*.bak` 这类合并残留。
4. 不得提交构建产物 / 依赖目录 / 本地报告（`target/`、`node_modules/`、`dist/`、
   `vitest-report.json`、`data/`、`.env`）。
5. 不得有"疑似回退式改动"（删除远多于新增），除非确认过。
6. 不得有"复制粘贴式"连续重复行（同一非空行相邻出现 ≥2 次），见 `check_duplicate_lines`。

用法：
    python scripts/check-repo-hygiene.py              # 查本仓库
    python scripts/check-repo-hygiene.py --self-test  # 用合成夹具自证
退出码：0 干净；1 有问题（逐条打印）。
"""
import os
import re
import shutil
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))

# merge 冲突标记：行首的 <<<<<<< / >>>>>>> / =======
MARKER_RE = re.compile(r"^\s*(<<<<<<< |>>>>>>> |=======\s*$)")
# 合并残留文件
RESIDUE_EXT = (".orig", ".rej", ".bak")
# 不得入库的路径前缀 / 名字
FORBIDDEN_DIRS = ("target/", "node_modules/", "dist/", "build/", "data/", ".idea/", "__pycache__/")
FORBIDDEN_NAMES = ("vitest-report.json", ".env", "local.properties")


def git(*args, root=None):
    return subprocess.run(["git", "-C", root or ROOT] + list(args),
                          stdout=subprocess.PIPE,
                          stderr=subprocess.DEVNULL).stdout.decode("utf-8", "replace")


def check_changelog_structure(text):
    """核对 CHANGELOG 归档后的结构（2026-12-30 起）。返回问题列表。

    归档前 CHANGELOG 是 396 个 `## [Unreleased]` 平铺的时间线（25,659 行）：每加一个 PR 要手改
    头部说明 + 版本索引表两处小节数（人肉税），发布 notes 提取也被 400 个 `## ` 小节拖累。
    归档后（历史移入 docs/CHANGELOG-ARCHIVE.md）：CHANGELOG.md 顶层 `## ` 小节 ≤2 —— 只留
    `## [Unreleased]`（当前变更入口，新条目追加在 `### ` 子标题下）与最新版本 `## [X.Y.Z]`。
    本函数不再数「小节数 vs 两处声称」——那个计数本身已随归档取消。
    """
    problems = []
    in_fence = False
    h2 = []
    for line in text.replace("\r\n", "\n").split("\n"):
        if line.lstrip().startswith("```"):
            in_fence = not in_fence
            continue
        if not in_fence and line.startswith("## "):
            h2.append(line)
    if not any(x.startswith("## [Unreleased]") for x in h2):
        problems.append("CHANGELOG 缺 `## [Unreleased]` 顶层小节")
    if len(h2) > 2:
        problems.append(
            "CHANGELOG 顶层 `## ` 小节 %d 个（>2）：新增变更请追加到 `## [Unreleased]` 内"
            "（`### ` 子标题），历史小节移入 docs/CHANGELOG-ARCHIVE.md，不要新建 `## ` 顶层小节"
            % len(h2))
    return problems


# --- 5. HTTP 状态码完整性 ---
# 2026-10-25 实测事故：PR #159 为了把"前端 404 例"重驱动成 518，做了一次**全局数字替换**，
# 结果连带把 `docs/api-reference.md` 里 178 处 HTTP 404 换成了 518（README 3 处、
# `docs/todo.md` 1 行 2 处、`docs/demo-scenarios.md` 1 处、需求调研 2 处）。
# 计数门禁看不见它（它只核"N 例"这类句式），而**读者会照着契约文档实现客户端**——
# 一份写着"200 Telemetry / 518"的 API 参考比没有更坏。
# 所以这里钉的是**形状**：出现在"状态码位置"的三位数必须是真 HTTP 状态码。
ALLOWED_HTTP = {
    "200", "201", "202", "204", "301", "302", "304", "400", "401", "403", "404",
    "405", "406", "409", "410", "412", "415", "418", "422", "429", "500", "501",
    "502", "503", "504",
}

STATUS_CONTEXTS = [
    # 表格单元：`200 DroneDetail / 404`。要求 200 后面跟的是 **ASCII 类型名**——
    # 否则 GB28181 那种"200 报警输入/215 报警输出"的中文码表会被误判（真仓里就有这行）。
    re.compile(r"\b200\s+[A-Za-z{][A-Za-z0-9{}<>\[\],. ]{0,40}/\s*(\d{3})\b"),
    re.compile(r"[；;]\s*(\d{3})\s*[-－]"),         # 响应说明：`；404 - 无人机未注册`
    re.compile(r"(?:返回|必然|得到|命中)\s*(\d{3})\b"),  # 散文：`面板运行期必然 404`
    re.compile(r"渲染\s*/\s*(\d{3})\s*/"),           # 引用注记：`JS 渲染/404/内网页面`
]


def strip_code_lines(text):
    """逐行剥掉代码内容，但**保留行号对齐**（围栏块里的行换成空行，不删行）。

    必要性是当场撞出来的：本条规则上线后第一件事就是把它**自己的验收说明**判红
    （CHANGELOG 里那句 `复核 grep -rnE "返回 518|必然 518|…"` 正好命中"返回 518"形状）。
    被反引号包住的是"关于这个数的陈述"，不是"对客户端承诺的状态码"，不该进判定；
    而 `docs/api-reference.md` 的契约正文（`| 200 DroneDetail / 404 |`、`；404 - 未注册`）
    恰恰都在反引号**外面**，所以剥掉代码不影响它抓真问题。
    行号必须保住，否则报错会指到不存在的行。
    """
    out = []
    in_fence = False
    for line in text.replace("\r\n", "\n").split("\n"):
        if line.startswith("```"):
            in_fence = not in_fence
            out.append("")
            continue
        out.append("" if in_fence else re.sub(r"`[^`\n]*`", "", line))
    return out


def check_http_status(pairs):
    """pairs = [(相对路径, 文本)]；返回"状态码位置出现非 HTTP 状态码"的问题列表。"""
    out = []
    for rel, text in pairs:
        raw_lines = text.replace("\r\n", "\n").split("\n")
        for i, cleaned in enumerate(strip_code_lines(text), 1):
            for rex in STATUS_CONTEXTS:
                for m in rex.finditer(cleaned):
                    code = m.group(1)
                    if code not in ALLOWED_HTTP:
                        out.append("HTTP 状态码位置出现非法状态 %s:%d  %s  ←「%s」不是 HTTP 状态码，"
                                   "怀疑是被批量数字替换改坏的（状态码位置只该出现 404/500 这类真状态）"
                                   % (rel, i, raw_lines[i - 1].strip()[:72], code))
    return out


# --- 6. 连续重复行（复制粘贴式损坏）---
# 事故链（2026-11-08/09，两次复发）：#263 的合并把 9 份商业文档的计数行复制成双份，
# #270 顺带清掉；次日 #269 的合并又把同一批复制成最多 11 份。**两次都全绿通过所有门禁**：
# 计数门禁只核"值"（重复行携带的值都正确），冲突标记检查也看不见它。
# 判据取最保守的形状：相邻的非空行**逐字节相同**。干净仓库全量 .md 实测 0 处，
# 故用零容忍；空行不受限（本仓 CHANGELOG 等处允许连空两行）。
# 已知射程：交替型（A B A B…）不直接命中——但实测中它总是伴随相邻重复出现
# （11 份复制的区块里必然出现相邻全同行），先抓这个最容易抓、误报率为零的形状。
def check_duplicate_lines(pairs):
    """pairs = [(相对路径, 文本)]；返回"同一非空行相邻重复"的问题列表。"""
    out = []
    for rel, text in pairs:
        lines = text.replace("\r\n", "\n").split("\n")
        i = 0
        shown = 0
        while i < len(lines):
            j = i + 1
            while j < len(lines) and lines[j] == lines[i]:
                j += 1
            run = j - i
            if run >= 2 and lines[i].strip():
                out.append("重复行 %s:%d 同一非空行连续出现 %d 次 ← 复制粘贴型损坏"
                           "（merge/补丁重放事故；2026-11-08/09 两次把 9 份商业文档复制坏）：%s"
                           % (rel, i + 1, run, lines[i].strip()[:64]))
                shown += 1
                if shown >= 8:
                    out.append("重复行 %s：另有更多处未逐一列出" % rel)
                    break
            i = j
    return out


# --- 7. commit 摘要行误插入文档 ---
# 事故链（2026-12-02 清理）：某次提交把 `bc1081bc (feat(mavlink): …)` 这样的
# **commit 摘要行**插进了 9 份文档共 19 处。它不是内容，是"提交信息被当正文贴进去"的
# 机械损坏：CHANGELOG 自己写着"清理 10 份文档中误插入的 commit 摘要行（20 处）"，
# 实际还剩 19 处没清掉。
#
# 为什么现有门禁看不见它：它既不是冲突标记、也不是相邻重复行（19 处散布在 9 个文件里，
# 相邻的都不相同），而 HTTP 状态码/文档计数门禁只核"值"不看"这一行是什么"。
# 偏偏 README 里那处正好落在**单测数表格与总计行之间**，会破坏 Markdown 表格渲染。
#
# 判据：行首是 7–40 位十六进制 + 空格 + 左括号 —— 这是 git commit 摘要的形状。
# 干净仓库实测 0 处，故零容忍；正文里真要引用 commit 哈希，写成 `commit abc1234` 或
# 放进行内代码，不占行首。
COMMIT_SUMMARY_RE = re.compile(r"^[0-9a-f]{7,40}\s+\(")


def check_commit_summary_lines(pairs):
    """pairs = [(相对路径, 文本)]；返回"文档里混入 commit 摘要行"的问题列表。"""
    out = []
    for rel, text in pairs:
        lines = text.replace("\r\n", "\n").split("\n")
        shown = 0
        for i, line in enumerate(lines, 1):
            if COMMIT_SUMMARY_RE.match(line):
                out.append("commit 摘要行混入文档 %s:%d  %s"
                           " ← 这是提交信息被当正文贴进来的机械损坏（会破坏表格渲染）"
                           % (rel, i, line.strip()[:60]))
                shown += 1
                if shown >= 8:
                    out.append("commit 摘要行 %s：另有更多处未逐一列出" % rel)
                    break
    return out


def check_repo(root=None):
    """对指定目录做检查，返回问题列表。"""
    problems = []
    base = root or ROOT
    # --- 1. 冲突标记 ---
    for rel in [f for f in git("ls-files", root=base).split("\n") if f.strip()]:
        p = os.path.join(base, rel.replace("/", os.sep))
        if not os.path.isfile(p):
            continue
        try:
            with open(p, "rb") as f:
                if b"\x00" in f.read(4096):
                    continue  # 二进制跳过
            with open(p, "rb") as f:
                data = f.read().decode("utf-8", "replace")
        except OSError:
            continue
        for i, line in enumerate(data.replace("\r\n", "\n").split("\n"), 1):
            if MARKER_RE.match(line):
                problems.append("冲突标记 %s:%d  %s" % (rel, i, line.strip()[:60]))

    # --- 2. CHANGELOG 结构（2026-12-30 归档后：顶层 `## ` 小节 ≤2）---
    cl = os.path.join(base, "CHANGELOG.md")
    if os.path.isfile(cl):
        with open(cl, encoding="utf-8", newline="") as f:
            text = f.read()
        problems += check_changelog_structure(text)
        if not os.path.isfile(os.path.join(base, "docs", "CHANGELOG-ARCHIVE.md")):
            problems.append("缺 docs/CHANGELOG-ARCHIVE.md（CHANGELOG 归档文件；归档结构由第 2 项钉住）")

    # --- 2.5 pom 可解析 ---
    # 一个 pom 写坏（比如 XML 注释里出现 "--"，XML 语法不允许），Maven 在 CI 里
    # 全线 "Non-parseable POM"：缓存预热、Java 各版本编译、E2E、compose 一起红，
    # 而且要到 2.5 小时的队列里才暴露（2026-10-23 实测踩到）。这里秒级拦住。
    for rel in [f for f in git("ls-files", root=base).split("\n") if f.strip()]:
        norm = rel.replace("\\", "/")
        if norm != "pom.xml" and not norm.endswith("/pom.xml"):
            continue
        p = os.path.join(base, rel.replace("/", os.sep))
        if not os.path.isfile(p):
            continue
        with open(p, encoding="utf-8") as f:
            ptext = f.read()
        for m in re.finditer(r"<!--(.*?)-->", ptext, re.S):
            if "--" in m.group(1):
                problems.append("%s: XML 注释里含连续连字符（XML 不允许，整个 POM 会解析失败）" % norm)
                break
        try:
            ET.parse(p)
        except ET.ParseError as e:
            problems.append("%s 不是合法 XML：%s" % (norm, str(e)[:90]))

    # --- 3/4. 合并残留 / 构建产物 ---
    for rel in [f for f in git("ls-files", root=base).split("\n") if f.strip()]:
        if rel.lower().endswith(RESIDUE_EXT):
            problems.append("合并残留文件入库: %s" % rel)
        norm = rel.replace("\\", "/")
        if any(norm.startswith(d) or ("/" + d) in ("/" + norm) for d in FORBIDDEN_DIRS):
            problems.append("构建产物/依赖目录入库: %s" % rel)
        if os.path.basename(norm) in FORBIDDEN_NAMES:
            problems.append("本地报告/配置入库: %s" % rel)

    # --- 5. HTTP 状态码完整性（markdown 全扫，含 docs/）---
    md_pairs = []
    for rel in [f for f in git("ls-files", root=base).split("\n") if f.strip()]:
        if not rel.lower().endswith(".md"):
            continue
        p = os.path.join(base, rel.replace("/", os.sep))
        if not os.path.isfile(p):
            continue
        try:
            with open(p, encoding="utf-8", errors="replace") as f:
                md_pairs.append((rel, f.read()))
        except OSError:
            continue
    problems += check_http_status(md_pairs)

    # --- 6. 连续重复行（与 5 共用同一份 md 全扫结果）---
    problems += check_duplicate_lines(md_pairs)
    # --- 7. commit 摘要行混入文档（同一份 md 全扫结果）---
    problems += check_commit_summary_lines(md_pairs)
    return problems


def check_revert(base):
    """疑似回退式改动（内层脚本成功时静默，按退出码判定）。"""
    try:
        rr = subprocess.run([sys.executable, os.path.join(ROOT, "scripts", "check-revert-looking-diff.py"), base],
                            stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
        if rr.returncode != 0:
            return ("疑似回退式改动："
                    + rr.stdout.decode("utf-8", "replace").strip().replace("\n", " | ")[:240])
    except Exception:
        pass
    return None


def self_test():
    """合成夹具自证：真事故里的坏状态要能拦，干净状态不能误拦。"""
    tmp = tempfile.mkdtemp(prefix="hygiene-selftest-")
    try:
        # 夹具必须是 git 仓库：检查项 1/3/4 是按 `git ls-files` 取被跟踪文件的
        def run(*a):
            return subprocess.run(["git", "-C", tmp] + list(a), stdout=subprocess.PIPE,
                                  stderr=subprocess.DEVNULL).stdout.decode("utf-8", "replace")
        run("init", "-q")
        run("config", "user.email", "t@t")
        run("config", "user.name", "t")

        docdir = os.path.join(tmp, "docs")
        os.makedirs(docdir, exist_ok=True)
        archive = os.path.join(docdir, "CHANGELOG-ARCHIVE.md")
        with open(archive, "w", encoding="utf-8", newline="") as f:
            f.write("# 归档\n")

        clean = ("# 变更日志\n\n## [Unreleased]\n\n### A\n\nbody\n\n"
                 "## [1.0.8] — 版本\n\n- 条目\n")
        cl = os.path.join(tmp, "CHANGELOG.md")
        ok = {}

        with open(cl, "w", encoding="utf-8", newline="") as f:
            f.write(clean.replace("## [Unreleased]",
                                  "<<<<<<< HEAD\n## [Unreleased]\n=======\n>>>>>>> Stashed changes", 1))
        run("add", "-A")
        pr = check_repo(tmp)
        ok["冲突标记被拦"] = any("冲突标记" in x for x in pr)

        # 顶层 `## ` 小节 >2 必须拦（归档后只许 `## [Unreleased]` + 最新版本）
        with open(cl, "w", encoding="utf-8", newline="") as f:
            f.write(clean + "\n## [1.0.7] — 旧版本\n\n- 旧\n")
        run("add", "-A")
        pr = check_repo(tmp)
        ok["CHANGELOG 顶层小节 >2 被拦"] = any("顶层 `## ` 小节" in x for x in pr)

        with open(cl, "w", encoding="utf-8", newline="") as f:
            f.write("# 变更日志\n\n## [1.0.8] — 版本\n\n- 条目\n")
        run("add", "-A")
        pr = check_repo(tmp)
        ok["CHANGELOG 缺 [Unreleased] 被拦"] = any("缺 `## [Unreleased]`" in x for x in pr)

        os.remove(archive)
        with open(cl, "w", encoding="utf-8", newline="") as f:
            f.write(clean)
        run("add", "-A")
        pr = check_repo(tmp)
        ok["CHANGELOG 归档文件缺失被拦"] = any("CHANGELOG-ARCHIVE.md" in x for x in pr)
        with open(archive, "w", encoding="utf-8", newline="") as f:
            f.write("# 归档\n")

        with open(cl, "w", encoding="utf-8", newline="") as f:
            f.write(clean)
        run("add", "-A")
        pr = check_repo(tmp)
        ok["干净不误拦"] = (pr == [])

        # --- 新增检查项 5 的自证：坏形状必拦、真数字不误伤 ---
        docdir = os.path.join(tmp, "docs")
        os.makedirs(docdir, exist_ok=True)
        dp = os.path.join(docdir, "api.md")
        bad = ("| GET | /x | 详情 | - | 200 Detail / 518 |\n"
               "- 响应: 200 - 详情；518 - 未注册\n"
               "面板运行期必然 518——\n"
               "（JS 渲染/518/内网页面无法直抓）\n")
        with open(dp, "w", encoding="utf-8", newline="") as f:
            f.write(bad)
        run("add", "-A")
        pr = check_repo(tmp)
        hits = [x for x in pr if "HTTP 状态码位置" in x]
        # 四种形状各抓一次：漏一种就是"门禁只防了它想起来的那一种"
        ok["状态码 518 的四种形状都被拦"] = len(hits) == 4

        good = ("| CAMERA_INFORMATION | 259 | 237 | 92 | MAV_CMD 518 / 512(param1=259) |\n"
                '- 透传通道：`{"type":"raw","cmd":518,"p1".."p7"}`\n'
                "| GET | /x | 详情 | - | 200 Detail / 404 |\n"
                "- 响应: 200 - 详情；404 - 未注册\n"
                "前端测试覆盖 518 例\n"
                "- 说明文字里引用 `必然 518` 这种形状不算对客户端的声称\n"
                "```\n"
                "日志原文引用：200 Telemetry / 518\n"
                "```\n")
        with open(dp, "w", encoding="utf-8", newline="") as f:
            f.write(good)
        run("add", "-A")
        pr = check_repo(tmp)
        ok["MAV_CMD 518 / 用例数 518 / 代码引用都不误伤"] = not any("HTTP 状态码位置" in x for x in pr)
        with open(dp, "w", encoding="utf-8", newline="") as f:
            f.write("")
        run("add", "-A")

        # --- 检查项 6 自证：复制粘贴式连续重复行 ---
        dupdoc = os.path.join(docdir, "dup.md")
        with open(dupdoc, "w", encoding="utf-8", newline="") as f:
            f.write("# T\n\n| 模块 | 单测数 |\n|---|---|\n"
                    "| `a` | 1 |\n| `a` | 1 |\n| `a` | 1 |\n\ntail\n")
        run("add", "-A")
        pr = check_repo(tmp)
        dup_hits = [x for x in pr if "重复行" in x]
        ok["连续重复行被拦（3 连只报一处）"] = len(dup_hits) == 1

        # 合法形态不误伤：远距离同名行（非相邻）、连空两行、分隔行相隔
        with open(dupdoc, "w", encoding="utf-8", newline="") as f:
            f.write("# T\n\n| `a` | 1 |\n\n\n| `a` | 1 |\n\nmid\n\n| `a` | 1 |\n")
        run("add", "-A")
        pr = check_repo(tmp)
        ok["远距离重复与连空两行不误伤"] = not any("重复行" in x for x in pr)
        os.remove(dupdoc)
        run("add", "-A")

        # pom 的 XML 注释里出现 "--"：2026-10-23 实测把 7 个 CI job 一起带红
        mod = os.path.join(tmp, "mod")
        os.makedirs(mod, exist_ok=True)
        pom = os.path.join(mod, "pom.xml")
        with open(pom, "w", encoding="utf-8", newline="") as f:
            f.write("<project><!-- 传 --strict 参数 --><x/></project>")
        run("add", "-A")
        pr = check_repo(tmp)
        ok["pom 注释里的连续连字符被拦"] = any("连续连字符" in x for x in pr)

        with open(pom, "w", encoding="utf-8", newline="") as f:
            f.write("<project><x>")
        run("add", "-A")
        pr = check_repo(tmp)
        ok["非法 XML 的 pom 被拦"] = any("不是合法 XML" in x for x in pr)

        os.remove(pom)
        run("add", "-A")
        pr = check_repo(tmp)
        ok["pom 修好后不误拦"] = (pr == [])

        for k, v in ok.items():
            print("  [%s] %s" % ("PASS" if v else "FAIL", k))
        return 0 if all(ok.values()) else 1
    finally:
        shutil.rmtree(tmp, ignore_errors=True)


def main():
    if "--self-test" in sys.argv:
        return self_test()
    problems = check_repo()
    rev = check_revert(os.environ.get("HYGIENE_BASE", "origin/master"))
    if rev:
        problems.append(rev)
    if problems:
        print("仓库卫生门禁：%d 项不合规" % len(problems))
        for p in problems[:40]:
            print("  - " + p)
        if len(problems) > 40:
            print("  ... 其余 %d 项省略" % (len(problems) - 40))
        return 1
    print("仓库卫生门禁：通过（无冲突标记、CHANGELOG 自洽、pom 可解析、无合并残留、无构建产物入库、"
          "无连续重复行、无疑似回退式改动）")
    return 0


if __name__ == "__main__":
    sys.exit(main())
