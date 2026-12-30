# 发布 Runbook（NexusSky）

面向运维/发布负责人的端到端发布手册。每一步都对应仓库里**已存在的脚本或 CI job**，
本手册不引入新工具，只把「按什么顺序、跑什么命令、看什么信号」写清楚。

> 口径：本手册描述的是**发布机制**，不是性能/可用性承诺。生产体量 RTO/RPO 见
> `docs/rollback-runbook.md`（待真实库规模演练后填实测值）。

---

## 1. 发布前（pre-flight，本地）

| 步骤 | 命令 | 通过信号 |
|---|---|---|
| 版本号对齐 | `python scripts/set-release-version.py <X.Y.Z> --dry-run` | 报告将要改的各模块 `pom.xml` 父版本、`sdk-python/setup.py`、`sdk-python/aerofleet_sdk/__init__.py::__version__`，无报错 |
| 版本一致性 | `python scripts/check-release-version.py --check` | 各处版本彼此一致 |
| 测试计数 | `python scripts/check-test-count-docs.py` | 「全部一致」 |
| 全部门禁 | 见 §2（与 CI `Repository gates` 对应） | 各脚本逐个返回 0 |
| CHANGELOG | 手动在 `CHANGELOG.md` `## [Unreleased]` 下补条目 | `check-repo-hygiene` 通过 |

`set-release-version.py` 会**先 dry-run 看影响面**，确认后再去掉 `--dry-run` 落盘。
tag 以 `v` 开头（`vX.Y.Z`），产物版本不带 `v`（脚本内部处理）。

---

## 2. 本地门禁（与 CI `Repository gates` 对应）

CI 的 `Repository gates` job 跑的本地对应物。发布前必须全绿：

```powershell
# 仓库根目录，PowerShell
$py = 'E:\dev-tools\python-3.14.3\python.exe'
& $py scripts/check-repo-hygiene.py
& $py scripts/check-test-count-docs.py
& $py scripts/check-claimed-endpoint-count.py
& $py scripts/check-doc-counts.py
& $py scripts/check-selftest-coverage.py
& $py scripts/check-positioning-facts.py
& $py scripts/check-empty-catch.py
& $py scripts/check-destructive-migration.py
& $py scripts/check-doc-endpoints.py
& $py scripts/check-doc-config-keys.py
& $py scripts/check-config-keys.py
& $py scripts/check-api-field-contract.py
& $py scripts/check-frontend-endpoints.py
& $py scripts/check-dependency-versions.py
& $py scripts/check-java-level.py --list
& $py scripts/check-npm-audit.py --self-test
& $py scripts/check-maven-incantations.py
```

完整清单位于 `scripts/` 目录与 `Repository gates` job（`.github/workflows/ci.yml:73` 起）；
多数脚本支持 `--self-test`（先证明门禁能拦真事故、不误拦干净态），少数（如
`check-maven-incantations.py`、`check-dependency-versions.py`）只有缺省调用。

> 计数类声称（测试数 / 端点数 / 目录数）不用手改：`python scripts/gen-doc-counts.py`
> 跑四道计数门禁并按它们的输出逐行订正（`--check` 只报告不改）——见 12-27 报告 P2 项 9。

> `check-test-count-docs.py` 读的是**本地 surefire 报告**。刚 rebase/merge 过、还没跑
> `mvn test` 时，产物比源码旧，门禁会报「不一致」——这是产物过期，不是代码问题。
> 先 `mvn -o test` 再跑，或直接以 CI 的 `Docs test-count gate`（fresh 构建）为准。

---

## 3. CI 流水线职责（`.github/workflows/ci.yml`）

| Job | 负责 |
|---|---|
| `Java cloud-backend` / `Java drone-sim` / `Java link-sim` / `Java mavlink-core` / `Java orchestration-core` / `Java regulator-sim` / `Java sdk-java` | 各模块编译 + 全量测试 |
| `GCS Web` / `GCS Web E2E (Playwright)` / `UI Audit (Headless Chrome)` | 前端构建 + E2E + UI 审计 |
| `Security Scan` | **npm audit 全量**（含 devDependencies，`--audit-level=high`）+ **Trivy fs 扫描**（`aquasecurity/trivy-action@v0.36.0`，severity CRITICAL,HIGH） |
| `Docker Build & Push (cloud-backend/drone-sim/gcs-web, ...)` | 三镜像构建 + 推注册表 |
| `Dependency Version Gate` / `Mutation baseline gate` / `Docs test-count gate` / `Compose artifacts consistency` / `E2E DB upgrade drill` 等 | 专项门禁 |
| `PR Title Check` | PR 标题符合 conventional commits（`amannn/action-semantic-pull-request@v5`） |

所有第三方 action **钉版本**（trivy-action 钉 `v0.36.0`，不再用 `@master`，理由见
`ci.yml:2191-2201` 的供应链注释）。

---

## 4. 镜像构建与标签

三个镜像，各自由独立 job 构建：

| 镜像 | Dockerfile | 服务（compose） |
|---|---|---|
| `ghcr.io/originnexuscore/nexussky/cloud-backend` | `deploy/docker/Dockerfile.cloud` | cloud-backend |
| `ghcr.io/originnexuscore/nexussky/drone-sim` | `deploy/docker/Dockerfile.sim` | drone-sim |
| `ghcr.io/originnexuscore/nexussky/gcs-web` | `deploy/docker/Dockerfile.web` | gcs-web |

**镜像仓库只有一个**：CI 只往 GHCR 推（`ci.yml` 里 `docker/metadata-action` 的 `images`），
**从未推过 Docker Hub**。任何不带仓库前缀的 `nexussky/<模块>` 引用都会去 Docker Hub 拉一个
不存在的镜像。三处默认值必须一致，由 `scripts/check-release-config.py` 钉住：

| 位置 | 变量 | 默认值 |
|---|---|---|
| `deploy/docker/docker-compose.yml` | `NEXUSSKY_IMAGE_REGISTRY` | `ghcr.io/originnexuscore/` |
| `deploy/helm/nexussky/values.yaml` | `imageRegistry` | `ghcr.io/originnexuscore/` |
| `deploy/tencent-trial/docker-compose.trial.yml` | （字面量） | `ghcr.io/originnexuscore/nexussky/<模块>` |

> 2026-12-27 修：通用生产编排原先三处都只写 `nexussky/<模块>`，按本节下文的「生产固定」设
> `NEXUSSKY_IMAGE_TAG=sha-xxx` 会直接拉取失败（helm 与 tencent-trial 当时是对的）。

**标签策略**（`ci.yml:2372-2374` 的 `docker/metadata-action@v5`）：

- `latest`：**仅** master push 时产生（`type=raw,value=latest,enable=${{ push && ref=='refs/heads/master' }}`）。
  历史上曾无条件推 `latest`，导致任意绿 PR 覆盖 master 的 `latest`（见 `ci.yml:2367-2371` 注释），已修。
- `sha-<short>`：每次构建（push 与 PR 都产生），**不可变**。

**本地复现构建**（验证 Dockerfile 能出镜像，不推注册表）：

```bash
docker buildx build -f deploy/docker/Dockerfile.web \
  --build-arg BASE_REGISTRY=docker.io/library \
  -t nexussky/gcs-web:dryrun --load .
# 另两个镜像把 -f 换成 Dockerfile.cloud / Dockerfile.sim，tag 换成对应名
```

> `--build-arg BASE_REGISTRY` 覆盖基础镜像前缀，交付默认 `docker.io/library`；
> CI 通过它切到公共镜像代理，规避共享 runner IP 的 Docker Hub 匿名拉取限流。

---

## 5. 镜像固定（生产不要用 latest）

`deploy/docker/docker-compose.yml` 已用环境变量形式（仓库前缀与标签各一个变量）：

```yaml
image: ${NEXUSSKY_IMAGE_REGISTRY:-ghcr.io/originnexuscore/}nexussky/cloud-backend:${NEXUSSKY_IMAGE_TAG:-latest}
```

**生产固定**：部署时设 `NEXUSSKY_IMAGE_TAG=sha-<short>`（取对应 master commit 的
`sha-` 标签），让部署可复现、可精确回滚。`latest` 只用于本地 `docker compose up`
的便利默认。

- **直接拉 CI 镜像**（生产路径）：先 `docker login ghcr.io`（私有包需要带 `read:packages`
  的令牌），再 `docker compose -f deploy/docker/docker-compose.yml up -d`（**不带** `--build`）。
- **本地构建**：`up --build` 会把构建产物打成同一个镜像名，离线也能起；此时不碰仓库。
- `docs/deployment-guide.md` 的示意片段是 helm values（`cloudBackend.image: nexussky/cloud-backend:latest`），
  前缀由 `imageRegistry` 拼接，写法本来就对，不要照搬 compose 的变量形式。

**镜像签名（cosign keyless，2026-12-29 补）**：master push 的 `docker-build` job 在推送镜像后
用 `sigstore/cosign-installer@v4.1.4` 安装的 cosign 做 **keyless** 签名（GitHub OIDC → Sigstore
Fulcio/Rekor，不引入长期私钥；签的是不可变 **digest**，不是可变 tag；`id-token: write` 权限已加在
该 job 上）。仅 master 推送的镜像有签名（PR 只构建、不推不签）。验证：

```bash
cosign verify ghcr.io/originnexuscore/nexussky/cloud-backend:sha-<short> \
  --certificate-identity-regexp '^https://github\.com/OriginNexusCore/NexusSky/\.github/workflows/ci\.yml@refs/heads/master$' \
  --certificate-oidc-issuer https://token.actions.githubusercontent.com
```

> `sha-<short>` 与 `latest` 指向同一 digest——验任意一个标签即可（输出里 `Critical` 的
> `docker-manifest-digest` 即签名锚点）。

---

## 6. SDK 发布（`.github/workflows/release.yml`）

打 `v*` tag 触发，按顺序：

0. **等待 CI**（`verify-ci`）：轮询同一提交的 CI，直到至少一条 success；CI 失败或等待超时即中止发布。
   等待窗口 = 240 次 × 20 秒 ≈ 80 分钟（master 的 CI 墙钟实测 47–50.5 分钟，窗口取其 1.5 倍），
   job 超时 90 分钟。**给一个 master push CI 已经绿了的提交打 tag，首轮轮询即命中**——推荐这样做。
   > 2026-12-27 修：原窗口只有 30 分钟、短于 CI 墙钟，给「CI 还没跑完」的提交打 tag 必然超时。
1. **版本对齐校验**：`set-release-version.py <TAG_VERSION>` + `check-release-version.py --tag <TAG>` + `--check`。
2. **构建 + GPG 签名 + Maven deploy**：`mvn -pl sdk-java -P release deploy`，签名密钥来自仓库 secret（`GPG_KEY_ID` / `GPG_PASSPHRASE`）。
   > 2026-12-29：`MAVEN_REPOSITORY_USERNAME` / `MAVEN_REPOSITORY_PASSWORD` **可选**——缺凭据时这一步自动跳过并打
   > `::warning::`（本次只产出 GitHub Release 附件 + SBOM，PyPI 产物照旧由步骤 3 的风格构建并挂附件）；要发
   > Maven Central 时才需要配齐（Sonatype 账号 + `io.aerofleet` namespace）。`MAVEN_REPOSITORY_URL` 未设时用
   > pom 默认的 OSSRH staging 地址（不再以空串覆盖）。
3. **SBOM（CycloneDX）**：`trivy-action@v0.36.0` **以 `scan-type: rootfs`** 扫 `sdk-java/target`（jar + sources + javadoc）。
   > 2026-12-29 演练修：`fs` 模式按设计跳过 .jar/.war/.ear（只扫 pom.xml / 锁文件），v1.0.8 首次演练产出的
   > 就是 components=[] 的空 SBOM（985 字节）；改 rootfs 后扫到 `io.aerofleet:nexussky-sdk-java:1.0.8`
   > （首次下载 trivy-java-db ~976 MiB 到 trivy 缓存，3 天内复用）。随后的 `Verify SBOM is non-empty`
   > 步骤会断言 components 非空——空 SBOM 直接让发布失败。
4. **GitHub Release**：notes 取 `CHANGELOG.md` 里 `## [X.Y.Z]` 小节（`scripts/extract-release-notes.py`，
   版本号按字面匹配、带自测），没有该小节则回退 `--generate-notes`；上传 jar/sources/javadoc + sdk-python
   （whl/tar.gz）+ sbom。`.asc` 只有 deploy 步骤真跑（配了 Maven 凭据）时才产出。
   > 2026-12-29 起 CHANGELOG 已有 `## [1.0.8]` 版本小节（首次演练）；后续发版同样先补对应
   > `## [X.Y.Z]` 小节，否则回退 `--generate-notes` 自动汇总。

> ✅ **首次端到端演练已完成（2026-12-29，v1.0.8）**：tag `v1.0.8` → `9c6543e9`；`release.yml`
> run 52484364311 success（verify-ci 首轮命中 → 版本对齐 1.0.8 → 构建 → GPG 导入 → 缺 Maven 凭据
> 跳过 deploy（`::warning::`）→ SBOM → GitHub Release v1.0.8，6 个附件 + notes 取 CHANGELOG
> `## [1.0.8]`）。演练暴露并已修：SBOM 曾为空（见上文步骤 3）。**已知限制**：跳过 deploy 时没有
> `.asc` 签名附件（maven-gpg-plugin 在 deploy 步骤内）；SBOM 只列 SDK 自身 jar（rootfs 扫 jar）。
> GPG 三件套已在仓库 secrets（key `7D28266FB71FA767`，无口令；GPG_PASSPHRASE 为占位值）；
> Maven Central 凭据可选（缺则 deploy 自动跳过）。

> SDK 发布细节（旧流程为何废弃、`publish-maven.sh` 与 `-P release` 的关系）见
> [`docs/RELEASE.md`](RELEASE.md)；本文只做流程索引。

---

## 7. 发布后核对

- [ ] `gh release view <TAG>` 存在，assets 齐全：`nexussky-sdk-java-<ver>.jar` / `-sources.jar` /
  `-javadoc.jar`、`aerofleet_sdk-<ver>.whl` / `.tar.gz`、`sbom.cdx.json`（`.asc` 仅在配了 Maven 凭据、
  deploy 真跑时才有）。
- [ ] `sbom.cdx.json` 的 `components` 非空（`Verify SBOM is non-empty` 步骤已强制；人工复核看附件不是 ~1 KB 空壳）。
- [ ] 三镜像的 `sha-<short>` 标签已推（`docker buildx imagetools inspect` 或注册表 UI）。
- [ ] 生产 compose 的 `NEXUSSKY_IMAGE_TAG` 指向本次 `sha-<short>`。
- [ ] `Security Scan` 在该次 master push 上绿（npm audit 无 high+ 未豁免、Trivy 无 CRITICAL/HIGH）。

---

## 8. 回滚

- **镜像**：把 `NEXUSSKY_IMAGE_TAG` 指回上一个 `sha-<short>`，重启 compose。不可变标签保证旧镜像仍可拉。
- **SDK**：GitHub Release 不删，Maven 已推版本不可覆盖（仓库纪律）；有问题的版本在 CHANGELOG 标注。
- **schema 回滚 / 数据回滚**：见 `docs/rollback-runbook.md`（前向修复迁移 + 备份恢复，含分区切换与回滚预案）。
