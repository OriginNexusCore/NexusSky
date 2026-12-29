#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""发布配置齐备性门禁。

为什么需要它
------------
本批修的缺陷本质是「**发布链路整段缺失**」：
`scripts/publish-maven.sh` 调 `mvn deploy -P release`，而 `release` profile、
`maven-gpg-plugin`、`distributionManagement` **全都不存在** ⇒ 那条命令必然失败；
`docs/RELEASE.md` 还在让人「取消 pom 里被注释的插件的注释」——那些注释根本不存在。

而这类缺陷**不会被任何现有门禁发现**：常规构建不需要发布配置（gpg 插件只在
profile 内、默认构建不解析它），所以「发布配置缺失」在 CI 上是全绿的，直到某天
真要发布才发现。本脚本把「发布配置齐备」变成会红的断言。

2026-12-27 的外部评审又证伪了一次「发布链已就绪」：发布工作流自建立起零运行，
于是三处**只有真发布才会暴露**的断点一直躺着——本脚本把它们一并钉住（第 5–7 项）。

检查项：
1. `sdk-java/pom.xml` 的 `release` profile 里**同时**有 `maven-gpg-plugin` 与
   `distributionManagement`（缺一个 ⇒ `mvn -P release deploy` 都不成）；
2. `release` profile 里的 gpg 插件版本走根 pom 的版本台账（不写字面量）；
3. `.github/workflows/release.yml` 存在，且引用了版本校验脚本
   （tag 与版本不一致时必须在**构建之前**失败）；
4. `release.yml` 复用已钉版本的 trivy-action 出 SBOM（不引浮动 ref）；
5. `verify-ci` 的等待窗口 ≥ CI 墙钟 × 1.5，且 job 超时比窗口更长
   （原窗口 30 分钟 < CI 实测 47–50.5 分钟 ⇒ 给「CI 还没跑完」的提交打 tag 必然超时）；
6. 镜像仓库前缀三处一致，且都是 CI 实际推送的仓库
   （通用生产 compose 原先只写 `nexussky/<模块>` ⇒ 去 Docker Hub 拉一个从未发布过的镜像）；
7. release notes 由 `scripts/extract-release-notes.py` 提取
   （原内嵌 awk 用带 v 的 tag 去匹配不带 v 的 `## [X.Y.Z]` 小节，从未命中过）；
8. master 推送的镜像做 cosign keyless 签名（id-token: write + 钉版本的 cosign-installer）；
9. 缺 Maven Central 凭据时跳过 deploy（`have_creds=false` 分支 + deploy 步骤的 if 门）；
10. SBOM 步骤用 `scan-type: rootfs` 且带「SBOM 非空」硬断言
   （v1.0.8 演练：trivy fs 按设计跳过 jar，产出 components=[] 的空 SBOM，JSON 合法所以静默通过）。

用法：
    python scripts/check-release-config.py [--root .] [--self-test]
退出码：0=齐备；1=有缺口。
"""

import argparse
import os
import re
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))

SDK_POM = os.path.join("sdk-java", "pom.xml")
ROOT_POM = "pom.xml"
WORKFLOW = os.path.join(".github", "workflows", "release.yml")
CI_WORKFLOW = os.path.join(".github", "workflows", "ci.yml")
VERSION_SCRIPT = "scripts/check-release-version.py"
NOTES_SCRIPT = "scripts/extract-release-notes.py"
DEPLOY_COMPOSE = os.path.join("deploy", "docker", "docker-compose.yml")
TRIAL_COMPOSE = os.path.join("deploy", "tencent-trial", "docker-compose.trial.yml")
HELM_VALUES = os.path.join("deploy", "helm", "nexussky", "values.yaml")
RUNBOOK = os.path.join("docs", "release-runbook.md")

# CI 墙钟实测（master push run，2026-12-26）：48.5 / 47.1 / 50.5 分钟，瓶颈是 Mutation baseline gate。
# 等待窗口取其 1.5 倍：CI 墙钟若发生量级变化，改这里（会在 PR diff 里显形），别去改 workflow 里的数字凑门禁。
CI_WALL_MINUTES = 50
SAFETY_FACTOR = 1.5
MIN_WAIT_MINUTES = int(CI_WALL_MINUTES * SAFETY_FACTOR)
# job 超时必须比轮询窗口更长，否则先被 job 超时杀掉，看不到脚本自己那句「Timed out waiting」。
TIMEOUT_MARGIN_MINUTES = 5

IMAGE_MODULES = ("cloud-backend", "drone-sim", "gcs-web")
# 行首 `image:` 后的第一个词。刻意不锚行尾：带行内注释的 `image: nexussky/x:latest  # pin` 也必须被看见
# （锚了行尾的话这种行会被静默跳过，等于给「不带前缀」留了一条不报的路）。
COMPOSE_IMAGE_RE = re.compile(r"^\s*image:\s*(\S+)", re.M)
# 仓库前缀 = `nexussky/<模块>` 之前的全部字符；既匹配字面量，也匹配 ${VAR:-默认值} 形式。
PREFIX_RE = re.compile(r"^(?P<prefix>.*?)nexussky/(?P<module>[\w.-]+)")
ENV_DEFAULT_RE = re.compile(r"^\$\{[A-Z_]+:-(?P<default>[^}]*)\}$")
OLD_AWK_RE = re.compile(r'\^## \.\*"tag""')


def _read(path):
    with open(path, encoding="utf-8") as handle:
        return handle.read()


def _release_profile_block(pom_text):
    """取 <profile>…</profile> 中 id 为 release 的那一段。"""
    for m in re.finditer(r"<profile>(.*?)</profile>", pom_text, re.S):
        if re.search(r"<id>\s*release\s*</id>", m.group(1)):
            return m.group(1)
    return None


def _job_block(workflow_text, job_name):
    """取某个 job 的正文：从「  <job>:」到下一个同级 job 键（两个空格缩进的「名字:」）为止。"""
    match = re.search(r"^  %s:\s*$\n(?P<body>.*?)(?=^  [A-Za-z0-9_-]+:\s*$|\Z)"
                      % re.escape(job_name), workflow_text, re.S | re.M)
    return match.group("body") if match else None


def _effective_prefix(reference):
    """镜像引用 → (仓库前缀, 模块)；前缀是字面量或 ${VAR:-默认值} 的默认值。不是 nexussky 模块返回 None。"""
    match = PREFIX_RE.match(reference)
    if not match:
        return None
    prefix = match.group("prefix")
    env = ENV_DEFAULT_RE.match(prefix)
    if env:
        prefix = env.group("default")
    return prefix, match.group("module")


def check_wait_window(workflow_text, problems):
    body = _job_block(workflow_text, "verify-ci")
    if body is None:
        return  # 「缺 verify-ci job」由既有检查报出
    timeout = re.search(r"timeout-minutes:\s*(\d+)", body)
    attempts = re.search(r"seq 1 (\d+)", body)
    sleep = re.search(r"sleep (\d+)", body)
    if not (timeout and attempts and sleep):
        problems.append(f"{WORKFLOW} 的 verify-ci 缺 timeout-minutes / seq 1 N / sleep S，无法判定等待窗口")
        return
    timeout_minutes = int(timeout.group(1))
    window_minutes = int(attempts.group(1)) * int(sleep.group(1)) / 60.0
    if window_minutes < MIN_WAIT_MINUTES:
        problems.append(
            f"{WORKFLOW} 的 verify-ci 等待窗口只有 {window_minutes:g} 分钟（{attempts.group(1)} 次 × "
            f"{sleep.group(1)}s），短于 CI 墙钟 {CI_WALL_MINUTES} 分钟 × {SAFETY_FACTOR} = "
            f"{MIN_WAIT_MINUTES} 分钟 ⇒ 给「CI 还没跑完」的提交打 tag，发布会被这里超时拦掉")
    if timeout_minutes < window_minutes + TIMEOUT_MARGIN_MINUTES:
        problems.append(
            f"{WORKFLOW} 的 verify-ci job 超时 {timeout_minutes} 分钟没有比等待窗口 "
            f"{window_minutes:g} 分钟多出 {TIMEOUT_MARGIN_MINUTES} 分钟 ⇒ 先被 job 超时杀掉，"
            f"看不到脚本自己的「Timed out waiting」提示")


def check_registry_consistency(root, problems):
    ci_path = os.path.join(root, CI_WORKFLOW)
    if not os.path.isfile(ci_path):
        problems.append(f"缺 {CI_WORKFLOW} —— 无法确定 CI 实际推送的镜像仓库")
        return
    ci_match = re.search(r"images:\s*([^\s#]+?)/nexussky/", _read(ci_path))
    if not ci_match:
        problems.append(f"{CI_WORKFLOW} 里找不到 docker/metadata-action 的 images（…/nexussky/…）"
                        f" ⇒ 无法确定镜像仓库前缀")
        return
    ci_prefix = ci_match.group(1) + "/"

    compose_path = os.path.join(root, DEPLOY_COMPOSE)
    if not os.path.isfile(compose_path):
        problems.append(f"缺 {DEPLOY_COMPOSE}")
    else:
        seen_modules = set()
        for reference in COMPOSE_IMAGE_RE.findall(_read(compose_path)):
            parsed = _effective_prefix(reference)
            if parsed is None:
                continue  # redis / postgres 等基础镜像
            prefix, module = parsed
            seen_modules.add(module.split(":")[0])
            if prefix != ci_prefix:
                shown = prefix or "（空：等于 docker.io）"
                problems.append(
                    f"{DEPLOY_COMPOSE} 的镜像 `{reference}` 的仓库前缀是 `{shown}`，"
                    f"而 CI 只推 `{ci_prefix}` ⇒ 拉取必然失败")
        missing = [m for m in IMAGE_MODULES if m not in seen_modules]
        if missing:
            problems.append(f"{DEPLOY_COMPOSE} 缺少这些模块的镜像引用：{', '.join(missing)}")

    helm_path = os.path.join(root, HELM_VALUES)
    if not os.path.isfile(helm_path):
        problems.append(f"缺 {HELM_VALUES}")
    else:
        helm = re.search(r'^imageRegistry:\s*"([^"]*)"\s*$', _read(helm_path), re.M)
        if not helm:
            problems.append(f"{HELM_VALUES} 里没有 imageRegistry 默认值")
        elif helm.group(1) != ci_prefix:
            problems.append(f"{HELM_VALUES} 的 imageRegistry 默认值是 `{helm.group(1)}`，"
                            f"与 CI 实际推送的 `{ci_prefix}` 不一致")

    trial_path = os.path.join(root, TRIAL_COMPOSE)
    if os.path.isfile(trial_path):
        for reference in COMPOSE_IMAGE_RE.findall(_read(trial_path)):
            parsed = _effective_prefix(reference)
            if parsed is not None and parsed[0] != ci_prefix:
                problems.append(f"{TRIAL_COMPOSE} 的镜像 `{reference}` 的仓库前缀与 CI 的 `{ci_prefix}` 不一致")

    runbook_path = os.path.join(root, RUNBOOK)
    if os.path.isfile(runbook_path):
        # 只看**行首的** `image:`（compose 片段）。行内提到的 `foo.image: nexussky/…` 是 helm values 的写法，
        # 那里的前缀由 imageRegistry 拼接，本来就对，不能误报。
        runbook_snippet = re.compile(r"^\s*image:\s*(\S+)", re.M)
        for reference in runbook_snippet.findall(_read(runbook_path)):
            if "nexussky/" not in reference:
                continue
            parsed = _effective_prefix(reference)
            if parsed is None or parsed[0] != ci_prefix:
                problems.append(f"{RUNBOOK} 的示意 `{reference}` 没带 CI 实际推送的仓库前缀 "
                                f"`{ci_prefix}` ⇒ 照抄会拉取失败")


def check_notes_extraction(root, workflow_text, problems):
    if NOTES_SCRIPT not in workflow_text:
        problems.append(f"{WORKFLOW} 没有调用 {NOTES_SCRIPT} 提取 release notes"
                        f" ⇒ 内嵌 awk 用带 v 的 tag 匹配不带 v 的 `## [X.Y.Z]` 小节，从未命中过")
    if OLD_AWK_RE.search(workflow_text):
        problems.append(f"{WORKFLOW} 里还残留旧的内嵌 awk（`^## .*` + tag）——它从未命中过任何小节，"
                        f"改用 {NOTES_SCRIPT}")
    if NOTES_SCRIPT in workflow_text and not os.path.isfile(os.path.join(root, NOTES_SCRIPT)):
        problems.append(f"{WORKFLOW} 调用的 {NOTES_SCRIPT} 不存在")


def check_image_signing(root, problems):
    """第 8 项（2026-12-29 补）：master 推镜像后必须做 cosign keyless 签名。

    12-27 评估报告确认「镜像无 cosign 签名」是发布/供应链侧剩余缺口：镜像推上 GHCR 后没有任何
    签名，部署方无法验证完整性与来源。签名做在 ci.yml 的 docker-build job（推送路径只在 master
    push 触发），需要 id-token: write（keyless 走 GitHub OIDC）与钉完整版本的 cosign-installer。
    """
    ci_path = os.path.join(root, CI_WORKFLOW)
    if not os.path.isfile(ci_path):
        problems.append(f"缺 {CI_WORKFLOW} —— 无法确认镜像签名步骤")
        return
    body = _job_block(_read(ci_path), "docker-build")
    if body is None:
        problems.append(f"{CI_WORKFLOW} 里找不到 docker-build job ⇒ 无法确认镜像签名步骤")
        return
    if not re.search(r"^\s+id-token:\s*write\s*$", body, re.M):
        problems.append(f"{CI_WORKFLOW} 的 docker-build job 缺 id-token: write"
                        " ⇒ cosign keyless 签名拿不到 OIDC token")
    if "sigstore/cosign-installer@v" not in body:
        problems.append(f"{CI_WORKFLOW} 的 docker-build job 没有钉版本的 sigstore/cosign-installer")
    elif re.search(r"cosign-installer@v\d+(?!\.)", body):
        problems.append(f"{CI_WORKFLOW} 的 cosign-installer 用了浮动 ref（@vN）—— 应钉完整版本号")
    if "cosign sign" not in body:
        problems.append(f"{CI_WORKFLOW} 的 docker-build job 没有 cosign sign 步骤"
                        " ⇒ 推上的镜像没有签名")


def check_sbom(workflow_text, problems):
    """第 10 项（2026-12-29 首次 tag 演练补）：release 的 SBOM 必须真的扫到包，且非空。

    v1.0.8 演练（2026-12-29）实测：SBOM 步骤用 `scan-type: fs` 扫 `sdk-java/target`，产出的是
    components=[] 的空 SBOM（985 字节，JSON 合法所以静默通过）。根因：trivy fs 按设计跳过
    .jar/.war/.ear（只扫 pom.xml / 锁文件）；jar 要用 rootfs 扫。改 rootfs 后 runner 探针
    （run 52487304810）扫到 library io.aerofleet:nexussky-sdk-java:1.0.8。门禁钉两件事：
    ① scan-type 必须是 rootfs；② 必须有「SBOM 非空」硬断言步骤（挡住下一次静默空 SBOM）。
    """
    if "scan-type: rootfs" not in workflow_text:
        problems.append(f"{WORKFLOW} 的 SBOM 步骤不是 rootfs 扫描"
                        " ⇒ trivy fs 按设计跳过 .jar/.war/.ear，扫 sdk-java/target 只会产出"
                        " components=[] 的空 SBOM（v1.0.8 演练实证）")
    if "Verify SBOM is non-empty" not in workflow_text or "components" not in workflow_text:
        problems.append(f"{WORKFLOW} 缺「SBOM 非空」硬断言步骤"
                        " ⇒ 空 SBOM（components=[]）会静默挂到 GitHub Release")


def collect(root):
    problems = []

    sdk_pom_path = os.path.join(root, SDK_POM)
    if not os.path.isfile(sdk_pom_path):
        problems.append(f"缺 {SDK_POM}")
    else:
        text = _read(sdk_pom_path)
        block = _release_profile_block(text)
        if block is None:
            problems.append(
                f"{SDK_POM} 里没有 release profile —— `mvn deploy -P release` 会直接失败"
                "（profile not found）")
        else:
            if "maven-gpg-plugin" not in block:
                problems.append(f"{SDK_POM} 的 release profile 里没有 maven-gpg-plugin"
                                " ⇒ 产物不会被签名")
            if "<distributionManagement>" not in block:
                problems.append(f"{SDK_POM} 的 release profile 里没有 distributionManagement"
                                " ⇒ `mvn deploy` 无处可发")
            if re.search(r"<artifactId>maven-gpg-plugin</artifactId>\s*<version>[0-9]", block):
                problems.append(f"{SDK_POM} 的 gpg 插件版本写死了字面量 —— "
                                "按本仓规矩应走根 pom 的版本台账")

    root_pom_path = os.path.join(root, ROOT_POM)
    if not os.path.isfile(root_pom_path):
        problems.append(f"缺 {ROOT_POM}")
    else:
        rtext = _read(root_pom_path)
        if "gpg-plugin.version" not in rtext:
            problems.append(f"{ROOT_POM} 的版本台账里没有 gpg-plugin.version"
                            " ⇒ gpg 插件版本无处统一管理")

    wf_path = os.path.join(root, WORKFLOW)
    if not os.path.isfile(wf_path):
        problems.append(f"缺 {WORKFLOW} —— 没有 tag 触发的发布通路")
        return problems
    wtext = _read(wf_path)
    if VERSION_SCRIPT not in wtext:
        problems.append(f"{WORKFLOW} 没有引用 {VERSION_SCRIPT}"
                        " ⇒ tag 与版本不一致时不会在构建前失败")
    if "trivy-action@v" not in wtext:
        problems.append(f"{WORKFLOW} 里没有钉版本的 trivy-action"
                        " ⇒ SBOM 步骤要么缺失、要么用了浮动 ref")
    elif re.search(r"trivy-action@(master|main|v\d+)(?![\d.])", wtext):
        problems.append(f"{WORKFLOW} 的 trivy-action 用了浮动 ref —— "
                        "上游当天合进什么，本仓当天就换成了什么")
    # tag 是 v1.2.3，而 set-release-version.py 只接受 1.2.3（见该脚本的格式校验）。
    # 把 github.ref_name 原样塞进 TAG_VERSION 会让发布第一步必败——2026-12-20 复核
    # 实测到这一条，故在配置门禁里钉住「先去 v 再调用」。
    if re.search(r"TAG_VERSION:\s*\$\{\{\s*github\.ref_name\s*\}\}", wtext):
        problems.append(f"{WORKFLOW} 把带 v 前缀的 github.ref_name 直接当 TAG_VERSION"
                        " ⇒ set-release-version.py 会以版本号格式不合法退出")
    if not re.search(r'TAG_VERSION="?\$\{TAG#v\}"?', wtext):
        problems.append(f"{WORKFLOW} 没有在调用 set-release-version.py 前执行 "
                        "TAG_VERSION=\"${TAG#v}\"（去掉 tag 的 v 前缀）")
    # 2026-12-20 复核：tag 推送会同时拉起 CI 与 release；只有等待同一 SHA 的 CI
    # 至少一条 success 才能发布，否则 CI 仍可能红着而 SDK 已不可撤回地发布出去。
    if "needs: verify-ci" not in wtext or "actions/workflows/ci.yml/runs" not in wtext:
        problems.append(f"{WORKFLOW} 没有等待同 SHA 的 CI 成功后发布"
                        "（缺 verify-ci job / needs: verify-ci / ci.yml runs API 轮询）")

    check_wait_window(wtext, problems)
    check_registry_consistency(root, problems)
    check_notes_extraction(root, wtext, problems)
    check_image_signing(root, problems)
    check_sbom(wtext, problems)
    # 2026-12-29：Maven Central 凭据可选——缺凭据时必须跳过 deploy（不判红），不能把 tag 发布卡死
    if "steps.maven-creds.outputs.have_creds == 'true'" not in wtext:
        problems.append(f"{WORKFLOW} 的 deploy 步骤缺「缺凭据跳过」把关"
                        "（缺 if: steps.maven-creds.outputs.have_creds == 'true'）"
                        " —— 没配 Maven Central 凭据时 tag 发布会失败")
    if "have_creds=false" not in wtext:
        problems.append(f"{WORKFLOW} 缺 have_creds=false 分支（缺 Maven 凭据时无法跳过 deploy）")
    return problems


def check(root):
    problems = collect(root)
    if problems:
        print("发布配置不齐备：", file=sys.stderr)
        for p in problems:
            print("  - " + p, file=sys.stderr)
        return 1
    print("发布配置齐备（release profile + gpg + distributionManagement + release.yml 接线 + "
          "等待窗口 + 镜像仓库一致 + notes 提取 + 镜像签名 + SBOM rootfs/非空）")
    return 0


# --------------------------------------------------------------------------- #
# 自测夹具
# --------------------------------------------------------------------------- #
GOOD_PROFILE = ("<project><profiles><profile><id>release</id>"
                "<build><plugins><plugin><artifactId>maven-gpg-plugin</artifactId>"
                "<version>${gpg-plugin.version}</version></plugin></plugins></build>"
                "<distributionManagement><repository><id>ossrh</id></repository>"
                "</distributionManagement></profile></profiles></project>")
PROFILE_WITHOUT_DM = ("<project><profiles><profile><id>release</id>"
                      "<build><plugins><plugin><artifactId>maven-gpg-plugin</artifactId>"
                      "<version>${gpg-plugin.version}</version></plugin></plugins></build>"
                      "</profile></profiles></project>")
POLL_LOOP = "          for attempt in $(seq 1 240); do\n            sleep 20\n          done\n"
NOTES_STEP = '      - run: python3 scripts/extract-release-notes.py --tag "${TAG}"\n'
SBOM_STEP = ("      - uses: aquasecurity/trivy-action@v0.36.0\n"
             "        with:\n"
             "          scan-type: rootfs\n"
             "          scan-ref: sdk-java/target\n")
SBOM_GUARD_STEP = ("      - name: Verify SBOM is non-empty\n"
                   "        run: |\n"
                   "          python3 - <<'PY'\n"
                   "          import json\n"
                   "          assert json.load(open(\"sbom.cdx.json\")).get(\"components\")\n"
                   "          PY\n")
GOOD_WORKFLOW = ("jobs:\n"
                 "  verify-ci:\n"
                 "    name: Verify CI on tag commit\n"
                 "    runs-on: ubuntu-24.04\n"
                 "    timeout-minutes: 90\n"
                 "    steps:\n"
                 "      - run: |\n" + POLL_LOOP +
                 "      - run: gh api repos/x/actions/workflows/ci.yml/runs\n"
                 "  release:\n"
                 "    needs: verify-ci\n"
                 "    env:\n"
                 "      TAG: ref\n"
                 "    steps:\n"
                 "      - run: |\n"
                 "          TAG_VERSION=\"${TAG#v}\"\n"
                 "      - run: python3 scripts/check-release-version.py --tag v1\n"
                 "      - name: Write Maven settings\n"
                 "        id: maven-creds\n"
                 "        run: echo \"have_creds=false\" >> \"$GITHUB_OUTPUT\"\n"
                 "      - name: deploy\n"
                 "        if: steps.maven-creds.outputs.have_creds == 'true'\n"
                 "        run: mvn deploy\n"
                 + NOTES_STEP + SBOM_STEP + SBOM_GUARD_STEP)


def _write(path, text):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w", encoding="utf-8", newline="\n") as handle:
        handle.write(text)


def _make_repo(root, workflow=GOOD_WORKFLOW, compose_prefix="ghcr.io/example/",
               helm_registry="ghcr.io/example/", ci_images="ghcr.io/example/nexussky/CLOUD",
               runbook_image="ghcr.io/example/nexussky/cloud-backend:latest"):
    _write(os.path.join(root, ROOT_POM),
           "<project><properties><gpg-plugin.version>3.2.4</gpg-plugin.version></properties></project>")
    _write(os.path.join(root, SDK_POM), GOOD_PROFILE)
    _write(os.path.join(root, WORKFLOW), workflow)
    _write(os.path.join(root, CI_WORKFLOW),
           "jobs:\n  docker-build:\n    permissions:\n      contents: read\n      packages: write\n"
           "      id-token: write\n    steps:\n      - uses: docker/metadata-action@v5\n"
           "        with:\n          images: " + ci_images + "\n"
           "      - uses: sigstore/cosign-installer@v4.1.4\n"
           "      - run: cosign sign --yes \"$REF\"\n")
    compose = "services:\n"
    for module in IMAGE_MODULES:
        compose += ("  " + module + ":\n"
                    "    image: ${NEXUSSKY_IMAGE_REGISTRY:-" + compose_prefix + "}nexussky/"
                    + module + ":${NEXUSSKY_IMAGE_TAG:-latest}\n")
    _write(os.path.join(root, DEPLOY_COMPOSE), compose)
    _write(os.path.join(root, HELM_VALUES), 'imageRegistry: "' + helm_registry + '"\n')
    _write(os.path.join(root, TRIAL_COMPOSE),
           "services:\n  cloud-backend:\n    image: " + ci_images.rsplit("/", 1)[0]
           + "/cloud-backend:${IMAGE_TAG:-latest}\n")
    _write(os.path.join(root, RUNBOOK), "```yaml\nimage: " + runbook_image + "\n```\n")
    _write(os.path.join(root, VERSION_SCRIPT), "# stub\n")
    _write(os.path.join(root, NOTES_SCRIPT), "# stub\n")


def _report(ok, label, detail=None):
    print(("  [PASS] " if ok else "  [FAIL] ") + label + ("" if ok else " -> %r" % (detail,)))
    return ok


def _expect(problems, needle, label):
    """坏情形必须报出**含 needle 的那一条**——只断言「有问题」的话，别的报错能顶替着通过。"""
    return _report(any(needle in p for p in problems), label, problems)


def self_test():
    """合成夹具自证：坏情形各自报出自己那条；齐备态零问题。"""
    import tempfile

    results = []
    with tempfile.TemporaryDirectory() as tmp:
        root = os.path.join(tmp, "repo")
        wf_path = os.path.join(root, WORKFLOW)

        # ---- 齐备态 ----
        _make_repo(root)
        clean = collect(root)
        results.append(_report(clean == [], "齐备态零问题", clean))

        # ---- 第 1–4 项（既有检查）----
        os.remove(wf_path)
        results.append(_expect(collect(root), "缺 " + WORKFLOW, "缺 release.yml 必须拦下"))

        _make_repo(root)
        _write(os.path.join(root, SDK_POM), "<project/>")
        results.append(_expect(collect(root), "没有 release profile", "缺 release profile 必须拦下"))

        _write(os.path.join(root, SDK_POM), PROFILE_WITHOUT_DM)
        results.append(_expect(collect(root), "没有 distributionManagement",
                               "缺 distributionManagement 必须拦下"))

        _make_repo(root)
        _write(wf_path, "jobs:\n  r:\n    steps:\n      - uses: aquasecurity/trivy-action@master\n")
        results.append(_expect(collect(root), "浮动 ref", "浮动 ref 必须拦下"))

        # 带 v 的 tag 原样传给 set-release-version：发布第一步必败。
        # 夹具里的表达式按片段拼出来——源码里不出现完整的两段花括号字面量。
        raw_tag_env = "TAG_VERSION: $" + "{{ github.ref_name }}"
        _write(wf_path, "jobs:\n  r:\n    env:\n      " + raw_tag_env + "\n    steps:\n"
                         "      - run: |\n          TAG_VERSION=\"${TAG#v}\"\n"
                         "      - run: python3 scripts/check-release-version.py --tag v1\n"
                         "      - uses: aquasecurity/trivy-action@v0.36.0\n")
        results.append(_expect(collect(root), "直接当 TAG_VERSION", "把带 v 的 tag 原样当版本必须拦下"))

        _make_repo(root)
        _write(wf_path, GOOD_WORKFLOW.replace("needs: verify-ci\n", ""))
        results.append(_expect(collect(root), "没有等待同 SHA 的 CI", "去掉 needs: verify-ci 必须拦下"))

        # ---- 第 5 项：等待窗口 ----
        _make_repo(root)
        _write(wf_path, GOOD_WORKFLOW.replace("seq 1 240", "seq 1 90"))
        results.append(_expect(collect(root), "等待窗口只有 30 分钟",
                               "原缺陷（90×20s=30 分钟 < 75）必须拦下"))

        _make_repo(root)
        _write(wf_path, GOOD_WORKFLOW.replace("timeout-minutes: 90", "timeout-minutes: 30"))
        results.append(_expect(collect(root), "job 超时 30 分钟没有比等待窗口",
                               "job 超时短于窗口必须拦下"))

        _make_repo(root)
        _write(wf_path, GOOD_WORKFLOW.replace(
            "          for attempt in $(seq 1 240); do\n", ""))
        results.append(_expect(collect(root), "缺 timeout-minutes / seq 1 N / sleep S",
                               "窗口要素缺失必须拦下"))

        # ---- 第 6 项：镜像仓库前缀 ----
        _make_repo(root)
        _write(os.path.join(root, DEPLOY_COMPOSE), _read(os.path.join(root, DEPLOY_COMPOSE)).replace(
            "${NEXUSSKY_IMAGE_REGISTRY:-ghcr.io/example/}nexussky/drone-sim", "nexussky/drone-sim"))
        results.append(_expect(collect(root), "`nexussky/drone-sim",
                               "compose 镜像不带仓库前缀必须拦下"))

        # 行内注释不能让一行镜像引用从门禁眼里消失
        _make_repo(root)
        _write(os.path.join(root, DEPLOY_COMPOSE), _read(os.path.join(root, DEPLOY_COMPOSE)).replace(
            "${NEXUSSKY_IMAGE_REGISTRY:-ghcr.io/example/}nexussky/drone-sim:${NEXUSSKY_IMAGE_TAG:-latest}",
            "nexussky/drone-sim:${NEXUSSKY_IMAGE_TAG:-latest}  # pinned by hand"))
        results.append(_expect(collect(root), "`nexussky/drone-sim:${NEXUSSKY_IMAGE_TAG:-latest}",
                               "带行内注释的不带前缀镜像行同样必须拦下"))

        # 注释里的历史写法不是引用：门禁只认行首的 image:，不误报
        _make_repo(root)
        _write(os.path.join(root, DEPLOY_COMPOSE), _read(os.path.join(root, DEPLOY_COMPOSE)) +
               "  legacy-note:\n    # 历史写法勿抄：image: nexussky/cloud-backend:1.0.0\n    image: redis:7-alpine\n")
        problems = collect(root)
        results.append(_report(problems == [], "compose 注释行里的 `image: nexussky/…` 不误报", problems))

        # 某个模块的镜像行整段丢了，同样要报（否则「删掉那行」就能绕过前缀检查）
        _make_repo(root)
        _write(os.path.join(root, DEPLOY_COMPOSE), "\n".join(
            line for line in _read(os.path.join(root, DEPLOY_COMPOSE)).splitlines()
            if "nexussky/gcs-web" not in line) + "\n")
        results.append(_expect(collect(root), "缺少这些模块的镜像引用：gcs-web",
                               "compose 丢掉某模块的镜像行必须拦下"))

        # verify-ci 自己缺 sleep 时，不能拿下一个 job 里的 sleep 来凑窗口
        _make_repo(root)
        _write(wf_path, GOOD_WORKFLOW.replace("            sleep 20\n", "")
               .replace('      - run: python3 scripts/check-release-version.py --tag v1\n',
                        '      - run: sleep 5\n      - run: python3 scripts/check-release-version.py --tag v1\n'))
        results.append(_expect(collect(root), "缺 timeout-minutes / seq 1 N / sleep S",
                               "verify-ci 缺要素时不得借用下一个 job 的 sleep"))

        _make_repo(root, compose_prefix="docker.io/nexus/")
        results.append(_expect(collect(root), DEPLOY_COMPOSE + " 的镜像",
                               "compose 前缀与 CI 不一致必须拦下"))

        _make_repo(root, helm_registry="docker.io/library/")
        results.append(_expect(collect(root), HELM_VALUES + " 的 imageRegistry",
                               "helm 前缀与 CI 不一致必须拦下"))

        _make_repo(root, runbook_image="nexussky/cloud-backend:latest")
        results.append(_expect(collect(root), RUNBOOK + " 的示意", "Runbook 示意不带前缀必须拦下"))

        # Runbook 的说明文字里提到 helm values 的写法（`cloudBackend.image: nexussky/…`）不是 compose 片段，不误报
        _make_repo(root)
        _write(os.path.join(root, RUNBOOK), _read(os.path.join(root, RUNBOOK)) +
               "示意片段是 helm values（`cloudBackend.image: nexussky/cloud-backend:latest`），前缀由 imageRegistry 拼接。\n")
        problems = collect(root)
        results.append(_report(problems == [], "Runbook 说明文字里的 `foo.image: nexussky/…` 不误报", problems))

        _make_repo(root, ci_images="ghcr.io/other-org/nexussky/CLOUD")
        results.append(_expect(collect(root), "而 CI 只推 `ghcr.io/other-org/`",
                               "CI 换了仓库而 compose 没跟 ⇒ 必须拦下"))

        _make_repo(root)
        _write(os.path.join(root, CI_WORKFLOW), "jobs:\n  x:\n    steps: []\n")
        results.append(_expect(collect(root), "找不到 docker/metadata-action 的 images",
                               "CI 里找不到 images 必须拦下"))

        # ---- 第 7 项：notes 提取 ----
        _make_repo(root)
        old_awk = ('      - run: |\n'
                   '          awk -v tag="${TAG}" \'\n'
                   '            $0 ~ "^## .*"tag"" {found=1; print; next}\n'
                   '          \' CHANGELOG.md\n')
        _write(wf_path, GOOD_WORKFLOW.replace(NOTES_STEP, old_awk))
        problems = collect(root)
        results.append(_expect(problems, "没有调用 " + NOTES_SCRIPT, "不调用 notes 提取脚本必须拦下"))
        results.append(_expect(problems, "残留旧的内嵌 awk", "旧 awk 写法残留必须拦下"))

        _make_repo(root)
        os.remove(os.path.join(root, NOTES_SCRIPT))
        results.append(_expect(collect(root), "调用的 " + NOTES_SCRIPT + " 不存在",
                               "调用的提取脚本不存在必须拦下"))

        # ---- 第 8 项：镜像签名（cosign keyless）----
        _make_repo(root)
        _write(os.path.join(root, CI_WORKFLOW), _read(os.path.join(root, CI_WORKFLOW)).replace(
            "      id-token: write\n", ""))
        results.append(_expect(collect(root), "缺 id-token: write",
                               "docker-build 缺 id-token: write 必须拦下"))

        _make_repo(root)
        _write(os.path.join(root, CI_WORKFLOW), _read(os.path.join(root, CI_WORKFLOW)).replace(
            "sigstore/cosign-installer@v4.1.4", "sigstore/cosign-installer@v4"))
        results.append(_expect(collect(root), "浮动 ref", "cosign-installer 浮动 ref 必须拦下"))

        _make_repo(root)
        _write(os.path.join(root, CI_WORKFLOW), _read(os.path.join(root, CI_WORKFLOW)).replace(
            "cosign sign", "echo skip"))
        results.append(_expect(collect(root), "没有 cosign sign", "缺 cosign sign 必须拦下"))

        # ---- 第 9 项：缺 Maven 凭据时跳过 deploy（Maven Central 凭据可选）----
        _make_repo(root)
        _write(wf_path, GOOD_WORKFLOW.replace(
            "        if: steps.maven-creds.outputs.have_creds == 'true'\n", ""))
        results.append(_expect(collect(root), "缺凭据跳过", "去掉 deploy 的凭据门必须拦下"))

        _make_repo(root)
        _write(wf_path, GOOD_WORKFLOW.replace("have_creds=false", "have_creds=true"))
        results.append(_expect(collect(root), "have_creds=false", "缺凭据分支缺失必须拦下"))

        # ---- 第 10 项：SBOM 必须 rootfs 且带非空断言（v1.0.8 演练：fs 产出空 SBOM）----
        _make_repo(root)
        _write(wf_path, GOOD_WORKFLOW.replace("scan-type: rootfs", "scan-type: fs"))
        results.append(_expect(collect(root), "不是 rootfs 扫描",
                               "SBOM 改回 fs（空 SBOM）必须拦下"))

        _make_repo(root)
        _write(wf_path, GOOD_WORKFLOW.replace(SBOM_GUARD_STEP, ""))
        results.append(_expect(collect(root), "SBOM 非空", "去掉 SBOM 非空断言步骤必须拦下"))

    good = all(results)
    print("self-check OK" if good else "self-check FAILED")
    return 0 if good else 1


def main():
    ap = argparse.ArgumentParser(description="发布配置齐备性门禁")
    ap.add_argument("--root", default=ROOT, help="仓库根（默认取脚本的上级目录）")
    ap.add_argument("--self-test", action="store_true", help="跑合成夹具自测")
    args = ap.parse_args()
    if args.self_test:
        return self_test()
    return check(args.root)


if __name__ == "__main__":
    sys.exit(main())
