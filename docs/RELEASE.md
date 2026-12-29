# NexusSky SDK 发布说明

> **2026-12-02 改写**：本手册此前描述的发布流程与仓库实际状态**对不上**——
> 它让人"取消 `pom.xml` 中 `maven-gpg-plugin` / `distributionManagement` 的注释"，
> 而**那些注释根本不存在**（`sdk-java/pom.xml` 里没有 gpg 插件、没有
> `distributionManagement`、也没有 `release` profile）；`scripts/publish-maven.sh`
> 调的是 `mvn deploy -P release`，那个 profile 不存在 ⇒ **那条命令必然失败**。
> 且当时 `ci.yml` 里没有任何发布 job，发布 100% 靠人敲命令、无审计、无凭据托管。
>
> 现在发布有**唯一入口**：`.github/workflows/release.yml`（tag 触发）。
> 本手册描述的是那条路径，以及本地等价操作。
>
> **端到端发布（门禁、镜像、镜像固定、回滚）见 [`docs/release-runbook.md`](release-runbook.md)；本文只覆盖 SDK 发布细节。**

## 版本 1.0.0

**发布日期**：2026-09-25

---

## 一、发布通路（tag 触发，唯一入口）

```
push tag vX.Y.Z
   → ① 版本校验：各 pom / Python SDK 的版本必须逐字等于 X.Y.Z（scripts/check-release-version.py）
   → ② 构建：Java SDK（mvn -pl sdk-java -am package）+ Python SDK（python -m build）
   → ③ 导入 GPG 私钥（secrets.GPG_PRIVATE_KEY，base64 的 armored 私钥）
   → ④ 签名 + 部署：mvn -pl sdk-java -P release deploy
   → ⑤ SBOM：trivy-action v0.36.0（与 ci.yml 同款，已钉版本）产出 CycloneDX
   → ⑥ GitHub Release：附 jar / sources / javadoc / .asc / wheel / sdist / sbom
```

### 需要的 Secrets 与 Vars

| 名称 | 类型 | 用途 |
|---|---|---|
| `GPG_PRIVATE_KEY` | secret | base64 的 armored GPG 私钥（`base64 -w0 key.asc`） |
| `GPG_KEY_ID` | secret | 密钥 ID（`gpg --list-secret-keys --keyid-format=long` 的长 ID） |
| `GPG_PASSPHRASE` | secret | 私钥口令 |
| `MAVEN_REPOSITORY_USERNAME` | secret（可选） | 发布仓库账号——**缺则跳过 deploy**（只产出 GitHub Release 附件 + SBOM） |
| `MAVEN_REPOSITORY_PASSWORD` | secret（可选） | 发布仓库口令——同上 |
| `MAVEN_REPOSITORY_ID` | var（可省） | 仓库 id，默认 `ossrh`；**必须与 pom 里 `distributionManagement` 的 `<id>` 一致** |
| `MAVEN_REPOSITORY_URL` | var | 仓库地址（不给则用 pom 里的默认 staging 地址） |

> fork 里的 tag 不会触发发布（job 有 `if: github.repository == 'OriginNexusCore/NexusSky'`）——
> fork 没有这些 secrets，也发不到本仓的包仓库。

### 发布前的版本准备

**tag 的版本必须与代码里的版本逐字一致**（不含 `-SNAPSHOT`）。不一致时工作流在
**构建之前**就失败，并逐条列出该改的文件：

```bash
python scripts/check-release-version.py --tag v1.2.3   # 与 tag 的一致性
python scripts/check-release-version.py --check        # 各处版本是否彼此一致
```

当前仓库存在**两条版本线**（各 pom `0.1.0-SNAPSHOT` / Python SDK `1.0.0`），
发布前需要先统一——否则上面的校验必然不通过。

---

## 二、本地等价操作（需要凭据，仅用于排障与自测）

### 前置条件

- JDK 17（SDK 产物兼容 JDK 11）
- Maven 3.8+
- GPG 密钥（签名用）
- 发布仓库账号（写在 `~/.m2/settings.xml`）

### 步骤

1. **写 `~/.m2/settings.xml`**（凭据进命令行会留在进程列表与 shell history 里）：

   ```xml
   <settings>
     <servers>
       <server>
         <id>ossrh</id>            <!-- 与 pom 的 distributionManagement <id> 一致 -->
         <username>你的仓库账号</username>
         <password>你的仓库口令</password>
       </server>
     </servers>
   </settings>
   ```

2. **构建**（含 sources / javadoc jar，二者由 sdk-java/pom.xml 的插件在 package 阶段产出）：

   ```bash
   mvn -B -pl sdk-java -am package -DskipTests
   ```

3. **签名 + 部署**（`release` profile 带 `maven-gpg-plugin` 与 `distributionManagement`）：

   ```bash
   mvn -B -pl sdk-java -P release deploy -DskipTests \
     -Dgpg.keyname=<密钥ID> -Dgpg.passphrase=<口令> \
     -Drelease.repository.url=<仓库地址>
   ```

   或用封装脚本（凭据同样走 settings.xml）：

   ```bash
   ./scripts/publish-maven.sh --gpg-key-id <密钥ID>        # 加 --dry-run 可只验证构建
   ```

4. **发布后**：若目标是 staging 形态的仓库，需在仓库后台确认并 release。

---

## 三、Python SDK（PyPI）

**推 PyPI 仍是人工步骤**（自动推需要 PyPI trusted publishing 配置，不在本工作流内）。
产物已随 GitHub Release 一起挂出（wheel + sdist）。

```bash
cd sdk-python
python3 -m build
twine check dist/*
twine upload dist/*        # 需 ~/.pypirc 或 TWINE_USERNAME / TWINE_PASSWORD
```

---

## 四、版本号管理规则

采用 **语义化版本**（Semantic Versioning）：

- **MAJOR**：不兼容的 API 变更（删除/重命名公开接口）
- **MINOR**：向下兼容的功能新增（新端点、新增可选参数）
- **PATCH**：向下兼容的缺陷修复

### 版本同步位置

以下位置的版本号必须保持一致（`scripts/check-release-version.py` 逐处核对）：

| 位置 | 字段 |
|---|---|
| `pom.xml`（根）与各模块 `pom.xml` | `<parent><version>` / 根的 `<version>` |
| `sdk-python/setup.py` | `version` |
| `sdk-python/aerofleet_sdk/__init__.py` | `__version__` |
| `docs/RELEASE.md` | 版本号标题 |
