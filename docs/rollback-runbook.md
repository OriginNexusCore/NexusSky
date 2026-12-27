# 回滚运行手册（Rollback Runbook）

> **适用对象**：NexusSky 部署（Helm chart `deploy/helm/nexussky`，默认 namespace `nexussky`）。
> **用途**：出事时不用现想——按决策树走，按命令执行，按验证清单收尾。
> **状态**：L1（文档层）已交付。自动回滚（L2）与迁移安全门禁（L3）见 issue #323。
> **维护约定**：本文件里每一条命令都必须是**实际执行过**的；没跑过的写"待演练"，不许写理论值。

---

## 0. 三条硬约束（先读这三条，它们决定了回滚能做到什么）

**① 应用回滚 ≠ schema 回滚。** 把 Pod 退回上一版本，数据库结构**不会**跟着退。
Flyway 迁移在应用启动时**只前进**，`flyway_schema_history` 里已落地的版本不会因为换镜像而消失。

**② Flyway 社区版没有 `undo`。** 本仓用的是 `flyway-core` + `flyway-database-postgresql`
（`cloud-backend/pom.xml:109-120`，版本由 Spring Boot BOM 管理，11.7.2）。
社区版**不提供** `flyway undo`，`clean` 也不是降级手段（它会删掉整个 schema）。
所以"执行 down 脚本"这条路在本仓**不存在**——只有两条真实路径，见 §4。

**③ 回滚目标必须是不可变标识。** 用 `latest` 回滚等于没回滚（今天和昨天的 `latest` 是两个镜像）。
CI 的产出是 `sha-<short>`（`ci.yml` 的 `type=sha,format=short`）与 `latest`（仅 master push 产生）。
**回滚请指定 `sha-<short>`，并在工单里记下 digest。**

> **这个缺口的解决（2026-11-20，实测）**：`ghcr.io/levango7/nexussky/<module>` 存在 `latest`、不存在 `0.1.0`；
> 改 `deploy/helm/nexussky/values.yaml` 默认：`imageRegistry: "" → "ghcr.io/levango7/"`、`imageTag: "0.1.0" → "latest"`
> —— 默认 `helm install`（不带 --set）即可拉到实际存在的镜像。
> 回滚仍用 `sha-<short>`：需要可回滚时部署前 `--set imageTag=sha-<short>`（0.1.0 时期未实测的 RTO 依然说不清，见 §8「已交付，未验证」）。
> 历史记录（原有已知缺口）：`deploy/helm/nexussky/values.yaml:17` 的默认 `imageTag` 曾是 `0.1.0`，
> 而仓库内没有任何工作流产出 `0.1.0` 这个 tag——若发布不依赖手工 `docker push`，默认 values 不可直接部署。
> 详见 issue #324 的「阻塞项」一节。

> **2026-12-25 更新**：镜像命名空间已随仓库转入 `OriginNexusCore/NexusSky` 迁至
> `ghcr.io/originnexuscore/nexussky/<module>`；上文及下文记录里出现的 `levango7` 命名空间是当时的历史记录，现行默认值以 `deploy/helm/nexussky/values.yaml` 为准。

---

## 1. 先分类：三种回滚，三条路

| 类型 | 典型症状 | 手段 | 可逆性 |
|---|---|---|---|
| **应用回滚** | 新版本启动即崩、5xx 飙升、接口行为回归、CPU/内存异常 | 镜像/配置退回上一 revision | ✅ 可逆，分钟级 |
| **schema 回滚** | 迁移执行成功但结构不对、新列导致旧代码报错 | 前向修复迁移 或 备份恢复到新库 | ⚠️ 只能"再往前修"，不能真退 |
| **数据回滚** | 批量写坏、误删、迁移写错数据 | 备份恢复 / 定点修正 SQL | ⚠️ 取决于备份窗口，RTO 未实测 |

**最容易搞错的一点**：症状看起来像"应用问题"，但根因是迁移——此时回滚应用**不会**好，
反而可能因为旧代码不认识新结构而更糟。先按 §2 判断。

---

## 2. 决策树

```
出事了
├─ Q1 最近 30 分钟内是否执行过数据库迁移（新版本发布）？
│   ├─ 是 ─→ Q2 迁移里是否含破坏性语句（DROP/TRUNCATE）？
│   │         ├─ 是 ─→ 【先别回滚应用】按 §4.2 处理（旧代码可能读不到被删的列）
│   │         └─ 否 ─→ 可以回滚应用（§3），schema 保持新版本（向后兼容迁移的前提下）
│   └─ 否 ─→ Q3 是数据写坏了吗（表里内容不对）？
│             ├─ 是 ─→ §5 数据回滚
│             └─ 否 ─→ §3 应用回滚
└─ 任何情况下：回滚完成后必须走 §7 验证清单，否则不算结束
```

判断 Q2 的机械方法（不用读 40 个迁移文件）：

```bash
# 列出含破坏性语句的迁移（当前仓内命中 1 个：V22）
grep -lE 'DROP TABLE|DROP COLUMN|TRUNCATE' cloud-backend/src/main/resources/db/migration/*.sql
```

结果必须与 §6 的不可回滚清单一致——不一致就是门禁该红的时候（见 `scripts/check-destructive-migration.py`）。

---

## 3. 应用回滚

### 3.1 Helm（推荐路径）

```bash
# 1) 看历史，确认要退回的 revision 与它对应的镜像
helm -n nexussky history nexussky

# 2) 回滚（--wait 会等 Pod ready；失败时 helm 自己报错，不会假装成功）
helm -n nexussky rollback nexussky <REVISION> --wait --timeout 10m

# 3) 确认 ReplicaSet 已切回
kubectl -n nexussky rollout status deploy/nexussky-cloud-backend
kubectl -n nexussky get pods -l app.kubernetes.io/component=cloud-backend -o wide
```

`helm history` 只记录 Helm 侧改动。**如果镜像 tag 没变**（例如两次发布都用 `latest`），
`helm rollback` 会"成功"但拉到的还是同一个镜像——这正是 §0③ 要求用 `sha-<short>` 的原因。

### 3.2 裸 kubectl（`deploy/k8s/` 清单，不经 Helm）

```bash
kubectl -n nexussky rollout undo deploy/nexussky-cloud-backend
kubectl -n nexussky rollout status deploy/nexussky-cloud-backend
```

`rollout undo` 依赖 Deployment 保留的历史 ReplicaSet（默认保留 10 个）。
**注意**：`deploy/k8s/` 与 `deploy/helm/` 是两套并行清单，改了一边不改另一边就会漂移。

### 3.3 docker compose（单机/试用环境）

```bash
# 回到上一个镜像 tag（前提：镜像 tag 不可变，且 compose 文件里写的是具体 tag）
git -C <repo> checkout <上一个发布的 commit> -- docker-compose.yml
docker compose pull
docker compose up -d
```

单机环境没有滚动能力，`up -d` 期间**服务会短暂中断**。这不是缺陷，是单副本的物理事实。

### 3.4 当前部署形态的两个真实限制（不要指望它们不存在）

- `cloudBackend.replicaCount` 默认 **1**（`values.yaml:32`）。`maxSurge: 1 / maxUnavailable: 0`
  能保证"新 Pod ready 后才杀旧 Pod"，但**没有并行容量**——新镜像起不来时，整个服务就停在那里等超时。
- `cloudBackend.pdb.enabled` 默认 **false**（`values.yaml:59-61`）。单副本时 PDB 会阻塞节点 drain，
  所以默认关掉——代价是**节点维护期间没有可用性保护**。

---

## 4. schema 回滚（没有 undo，只有两条路）

### 4.1 路径 A：前向修复（首选）

新增一个迁移把结构改回可用状态，**不删历史迁移**（删了会让已部署环境的 checksum 校验失败）：

```bash
# 例：V22 删掉了 devices.device_token，若必须恢复该列
cat > cloud-backend/src/main/resources/db/migration/V42__restore_device_token.sql <<'SQL'
ALTER TABLE devices ADD COLUMN IF NOT EXISTS device_token VARCHAR(255);
SQL
```

**代价必须说清楚**：`ADD COLUMN` 只能恢复**结构**，列里的**数据已经没了**。
若该列曾被用于鉴权，恢复后所有设备都需要重新下发 token。

### 4.2 路径 B：备份恢复到新库后切流量

```bash
# 1) 确认备份可用（备份策略见 §5）
# 2) 恢复到新库（示例，实际以你们的备份工具为准）
createdb -h <host> -U <user> nexussky_restore
pg_restore -h <host> -U <user> -d nexussky_restore <backup_file>

# 3) 校验版本（应等于备份时点，而不是当前最新）
psql -h <host> -U <user> -d nexussky_restore -c \
  "select version, description, success from flyway_schema_history order by installed_rank desc limit 5;"

# 4) 切换连接串（改 Secret 后滚动重启）
kubectl -n nexussky rollout restart deploy/nexussky-cloud-backend
```

切换前必须确认：新库的 `flyway_schema_history` 末条版本 **≤ 即将运行的镜像所包含的最高迁移版本**，
否则应用启动时会自动把新库再往前推一次。

### 4.3 绝对不能做的事

- ❌ 手工 `DELETE FROM flyway_schema_history WHERE version='22'`——下次启动会重跑 V22，
  而 V22 里的 `DROP COLUMN IF EXISTS` 不会报错，**你会以为修好了**。
- ❌ `flyway clean`——社区版可用，但它会删掉**整个 schema**。
- ❌ 直接改已发布迁移文件的内容——checksum 校验会让所有已部署环境启动失败。

---

## 5. 数据回滚

| 手段 | 适用 | 前提 | 实测 RTO |
|---|---|---|---|
| 备份全量恢复 | 大面积写坏、误删表 | 有可用的近期备份 | 合成 2.25 GB：83.3 s + dump 46.2 s；**合成 21.6 GiB：恢复 38.6 min + dump 7.2 min**（详见 `docs/capacity-planning.md` §6）；生产体量待复测 |
| 定点修正 SQL | 已知范围的错误写入 | 能定位到行（时间/ID 区间） | **待演练** |
| 从副本重放 | 有 binlog/WAL 归档 | 具备 PITR 能力 | 本仓**未配置** |

**当前状态（事实）**：本仓没有配置 PITR。Helm 内置 PG 一旦启用，其备份 CronJob
（`database.backup.enabled` 默认 `true`，保留 `retentionDays` 默认 7 天）默认开启；
但 `database.builtin.enabled` 默认 `false`，生产外部 PG 的备份仍由该层平台负责；
Compose 需 cron 调 `scripts/backup/pg-backup.sh`（示例 `RETENTION_DAYS=7`）。
`docs/deployment-guide.md` 的 RPO≈24h / RTO<1h 是**目标口径，不是实测承诺**；
2026-12-27 已在合成库（21.6 GiB / 97,200,000 行，生产完整索引集）走通 backup → restore → 校验闭环：
`pg_dump -Fc -Z6` 7.2 min、`pg_restore` 38.6 min（未调优默认 PG 配置，约 107 s/GiB；2.25 GB 档为 37 s/GiB，**非线性**）。
这只是等体量合成库的机制实测，**不是生产硬件/生产数据的 RTO**——生产体量仍需按真实库复测，
演练完成前任何"RTO 5 分钟"的说法都是编的。

---

## 6. 不可回滚清单（机器校验）

下面这段由 `scripts/check-destructive-migration.py` 解析：
**每个含破坏性语句的迁移文件都必须出现在本节表格里**，否则门禁判红。
表格里的文件若已不存在、或该文件其实没有破坏性语句，同样判红（防止清单腐烂）。

<!-- destructive-migrations:begin -->
| 迁移脚本 | 破坏性语句 | 为什么不可逆 | 出事后的处理 |
|---|---|---|---|
| `V22__api_keys_sysid.sql` | `ALTER TABLE devices DROP COLUMN IF EXISTS device_token` | 列被删除后，**回退到 V22 之前的应用版本会因缺列而查询失败**；且 `IF EXISTS` 让重跑不报错，掩盖问题 | 走 §4.1 前向修复补回列（数据不可恢复），或 §4.2 恢复到备份时点 |
<!-- destructive-migrations:end -->

---

## 7. 回滚后验证（三步，缺一不可）

```bash
# 先取 app Pod 名：kubectl exec 不接受 deploy/... 或 rollout/... 对象；
# CD3/CD4 落地后该工作负载是 Rollout（deploy/argo-rollouts/），不是 Deployment。
POD=$(kubectl -n nexussky get pod -l app.kubernetes.io/component=cloud-backend \
  -o jsonpath='{.items[0].metadata.name}')

# ① 就绪状态：readinessState + db 必须全 UP（路径见 values.yaml:46-47）
kubectl -n nexussky exec "$POD" -- \
  curl -s localhost:8080/actuator/health/readiness

# ② 版本确认：镜像必须是你要回滚到的那个 sha，不是 latest
kubectl -n nexussky get pod "$POD" \
  -o jsonpath='{.spec.containers[0].image}{"\n"}'

# ③ schema 版本确认：末条版本必须与预期一致
kubectl -n nexussky exec "$POD" -- \
  sh -c 'echo "select version, description, success from flyway_schema_history order by installed_rank desc limit 3;" | psql "$SPRING_DATASOURCE_URL"'
```

第 ③ 步的 `psql` 依赖镜像内是否带客户端——若镜像里没有（当前 `readOnlyRootFilesystem: true`，
装不了），改用集群内一次性 Pod 或从外部连库执行同一条 SQL。**不要因为命令跑不通就跳过这一步。**

业务侧还要看两个指标（Prometheus，抓取配置见 `deploy/monitoring/servicemonitor.yaml`）：
错误率是否回到基线、`ws_connections` 是否恢复。

---

## 8. 验证状态与演练记录

**本手册的验证状态（如实标注，不四舍五入；2026-11-21 更新）**：

| 项 | 状态 | 依据 |
|---|---|---|
| `helm lint deploy/helm/nexussky` | ✅ 已执行 | helm 3.14.0，`1 chart(s) linted, 0 chart(s) failed` |
| `helm template` 渲染出的资源名与镜像引用 | ✅ 已执行 | 渲染得 `Deployment nexussky-cloud-backend`，镜像 `nexussky/cloud-backend:sha-abc1234`——§3.1 与 §0③ 的命令与命名不是猜的 |
| `kubectl` 系列命令 | ✅ 已在 kind 执行 | 2026-11-21，context `kind-fs-k4-e2e`：Argo Rollouts controller 2/2 Ready + 5 个 CRD；apply `deploy/argo-rollouts/` 脚手架后 app Pod 1/1 Running，`kubectl wait --for=condition=Ready` 通过 |
| Argo Rollouts L1/L2 演练 | ✅ 已在本地 kind 完成 | 见下方演练记录；**是本地 kind，不是生产环境** |
| §7 ①就绪 / ②镜像版本 | ✅ 已实测 | readiness 返回 `{"status":"UP"}`；镜像 `ghcr.io/levango7/nexussky/cloud-backend:latest` |
| §7 ③ `flyway_schema_history` 查询 | ✅ 已实测（2026-11-22） | app 镜像内无 `psql`，改从 host PG 容器执行同一条 SQL：`docker exec opsmesh-p0a3-pg psql -U aerofleet -d aerofleet_prod -c "select version, description, success from flyway_schema_history order by installed_rank desc limit 3;"` → 返回 `37 / emergency plan / t`、`36 / delivery task phase / t`、`35 / sequence counter / t` |
| Helm revision 回滚 | ✅ 已在 kind 演练 | rev1 → rev2 → rollback 回 rev1，见 §8 |
| 跨 V22 回滚（含前向修复） | ✅ 已在 kind 演练 | 旧镜像缺列失败 → 前向修复后启动成功，见 §8 |
| 备份恢复 RTO | ⚠️ **生产体量未实测** | 小体量两次（71.9K / 3.09s；2.25 GB / 83.3s）与**合成 21.6 GiB**（97.2M 行、生产完整索引集：dump 7.2 min、restore 38.6 min、校验一致；约 107 s/GiB，非线性）均已通过，不能据此承诺生产 RTO |

**因此本文件当前状态是「Rollout 灰度/自动回滚、Helm revision 回滚、跨 V22 与备份恢复机制
已在本地 kind / host PG / 21.6 GiB 合成库实测；生产体量 RTO、真机链路仍未验证」**，不是「所有回滚能力已就绪」。
不要对外扩大口径。

| 日期 | 场景 | 执行人 | 结果 | 实测耗时 | 备注 |
|---|---|---|---|---|---|
| 2026-11-21 | Argo Rollout spec 滚动（cpu 250m→350m） | AI agent @ `kind-fs-k4-e2e` | ✅ 通过 | 未精确计时 | 控制器建新 RS `nexussky-cloud-backend-695b89bfbc`（revision 2）+ 新 Pod——spec 变化确实触发滚动 |
| 2026-11-21 | L1 回滚（spec revert 回 250m） | 同上 | ✅ 通过 | 未精确计时 | apply 回前序 revision 后 `kubectl wait` 通过，app Pod 1/1 Running，stable RS 恢复 `79fc98cf6d` |
| 2026-11-21 | L2 自动回滚（Analysis Error → abort → stable） | 同上 | ✅ 通过 | 未精确计时 | AnalysisRun `cloud-backend-5xx-error-rate-rehearsal` = Error（`consecutiveErrors (5) > consecutiveErrorLimit (4)`）；控制器 abort，canary RS 回 0、stable 回 1，app 1/1 Running |
| 2026-11-21 | L2 happy path（Analysis 成功 → canary 推进到 100%） | 同上 | ✅ 通过 | 未精确计时 | 集群内无 Prometheus，用临时 web-provider 模板探 app readiness（返回 `{"status":"UP"}`）；背景 AnalysisRun `nexussky-cloud-backend-7f576d67c4-4` = Successful，Rollout `phase=Healthy`、`currentStepIndex=3`、`stableRS=7f576d67c4`、`Completed=True`。演练对象已清理，Rollout 已按脚手架重建 |
| 2026-11-22 | L2 happy path（**真实 Prometheus** 5xx 查询） | 同上 | ✅ 通过 | 未精确计时 | quay 镜像 `prometheus:v2.55.0` + Bearer JWT 抓 `/actuator/prometheus`，target `up`；原查询因「无 5xx → 空向量」AnalysisRun Error（`no data returned from the metric provider`），改为 `or vector(0)` + `clamp_min` 后 **AnalysisRun Successful（count=4）**。同时发现 K8s 下 `prometheusAddress` 必须 FQDN（短名 DNS 失败），已写回脚手架。另修正 `args` 位置：CRD 要求 `analysis.args` 与 `templates` 同级，放在 template ref 内会被 strict decoding 拒绝——该错误由重建集群后 apply 脚手架实测暴露 |
| 2026-11-22 | L2 自动回滚（**真实 Prometheus** 查询失败 → abort） | 同上 | ✅ 通过 | 未精确计时 | 集群重建后用同样查询但临时把 successCondition 设为不可能值（`result[0] <= -1`，failureLimit=1）触发 canary：Rollout `phase=Degraded`，message = `RolloutAborted: Rollout aborted update to revision 2: Background analysis phase error/failed: Metric "http-5xx-error-rate" assessed Failed due to failed (2) > failureLimit (1)`；stable RS 保持 `79fc98cf6d`、app 1/1 Running。还原脚手架后 Rollout 回 `Healthy`。演练模板/AnalysisRun 已清理。 |
| 2026-11-23 | L2 5xx 指标（**真实 5xx 流量**） | AI agent @ `kind-fs-k4-e2e` | ✅ 通过 | 未精确计时 | 新增默认关闭的受控故障端点 `/api/v1/test/fault/500`（`@ConditionalOnProperty`，prod 默认 404；须在 `LicenseModuleMap` 登记前缀并加 `@RequireRole`），用带该端点的镜像起独立 Deployment 并让 Prometheus 抓它：60 次请求全 500，真实 5xx 错误率 `0.83`（阈值 5%）；用**生产 AnalysisTemplate** 跑 AnalysisRun → `Failed`：`Metric "http-5xx-error-rate" assessed Failed due to failed (4) > failureLimit (3)`。**此前用不可能阈值的演练是替代验证，本条是真流量证据**。演练后删 Deployment/Service/AnalysisRun、Prometheus 恢复抓稳定 app。另发现 token 1h 过期会让 target 401（指标停更），生产需 token 轮换 |
| 2026-11-22 | Helm 回滚到上一 revision | AI agent @ `kind-fs-k4-e2e` | ✅ 通过 | 未精确计时 | release `drill`（ns `nexussky-helm`，资源落在 values 指定的 `nexussky`）：rev1 install（cpu `250m`）→ rev2 upgrade（`--set cloudBackend.resources.requests.cpu=350m`，实测 `350m`）→ `helm rollback drill 1` → rev4 `deployed`，cpu 回 `250m`、镜像 `ghcr.io/levango7/nexussky/cloud-backend:latest`、cloud-backend Pod 1/1 Running。备注：① chart 修了 3 个真实缺陷才装得上（前导 `---` 产生空文档、`secret.yaml` 模板裁剪把注释与 `apiVersion` 粘连、hpa/pdb 条件块后的 `---` 产生空文档）；② 当时 gcs-web 因 chart 只读根文件系统 CrashLoop（entrypoint 的 envsubst 写不了 `/etc/nginx/conf.d/default.conf`），`--wait` 会误把成功 rollback 标 failed，演练用不带 `--wait` 的 rollback 拿到干净 rev4；该缺口随后已修（chart 与 `deploy/k8s/gcs-web.yaml` 均补 `nginx-conf` emptyDir），docker `--read-only` A/B 实测：修复前 `can't create /etc/nginx/conf.d/default.conf`，修复后 envsubst 成功生成配置；重建集群后用 chart 安装 release `verify`，两个 gcs-web Pod 均 **1/1 Running** |
| 2026-11-22 | 回滚跨 V22（缺列） | AI agent @ `kind-fs-k4-e2e` | ✅ 通过 | 未精确计时 | 从 V22 引入提交 `21b28bc7^` 构建旧版 app 镜像（`nexussky/cloud-backend:pre-v22`，用当前镜像作底座替换旧 jar），部署到已过 V22 的 DB（Flyway 版本 37）：旧镜像 **CrashLoopBackOff**，日志 `SchemaManagementException: Schema-validation: missing column [device_token] in table [devices]`——验证了「跨 V22 应用回滚直接失败」不是纸面推断。再按 §4.1 路径 A 前向修复（`alter table devices add column device_token varchar(255)`）后重建 Pod，旧镜像 **1/1 Running**（`Started CloudBackendApplication`）。演练后已 drop 该列、删 Deployment，当前 app 仍 1/1 |
| 2026-11-22 | 备份恢复切库 | AI agent @ host PG | ✅ 通过（小体量） | 3.09 s（pg_restore 实测） | `pg_dump -Fc` 71.9K → 新库 `aerofleet_restore_drill` → `pg_restore` → 校验 `flyway_schema_history` 末三条 `37/36/35 success=t` 与原库一致、`app_user` 行数 1 一致。**只是机制演练，不是接近生产体量的 RTO 实测**，不能据此承诺生产 RTO |
| 2026-12-27 | 备份恢复等体量演练（合成 21.6 GiB） | AI agent @ 专用 PG 15.20 容器 | ✅ 通过 | dump 429.2 s / restore 2315.5 s | 97,200,000 行、9 场 × 1080 万行追加、生产完整索引集（V18+V42+V51）；`pg_dump -Fc -Z6` → 1.57 GiB → `pg_restore` 到新库（22 GiB）→ 两库 `count/min/max/sum(id)` 一致。restore 每 GiB 107 s vs 2.25 GB 档 37 s（非线性，未调优默认配置）。容器/镜像已清理。**合成库机制值，非生产硬件 RTO**；详见 `docs/capacity-planning.md` §6 |

演练完成的判据：上表填了真实数字，且 §7 三步的**实际输出**贴进了 PR 或工单。
§7 ③ 尚未执行，因此**不能对外说成"全部回滚能力已就绪"**。

---

## 9. 相关文档与议题

- `docs/signing-prod-rollout.md` §4——MAVLink 签名功能的专用回滚（permissive→strict 两步走），与本手册正交。
- `docs/devops-enhancement-plan.md:161`——CD4 原始缺口描述（🔴 无自动回滚）。
- issue #323——本手册所属议题（L2 自动回滚 / L3 迁移门禁）。
- issue #324——Canary 灰度发布；灰度期间新旧版本共享同一 schema，**任何破坏性迁移都会让本手册失效**。

---

## 10. flight_log 分区切换（维护窗口）与回滚预案

**状态：演练通过，生产未执行。** 本节只描述 procedure；生产执行需要真实库规模与停机窗口。

### 10.1 前置条件（缺一不可）

1. `pg_dump -Fc` 全量备份，且 `pg_restore --list` 能列出内容；备份文件单独留存。
2. 停写入或把应用切只读；记录切换前 `max(id)`、`count(*)`、`min/max(timestamp)`。
3. **在演练库先完整跑一遍**（含切换 + 回滚）。蓝图见 `deploy/postgres/flight_log_partitioning.sql`。
4. PG15 实测限制：分区索引必须建在**分区自己身上**（父表索引的子索引既不能
   `ALTER INDEX ... DETACH PARTITION`，也不能单 `DROP INDEX`，报
   `cannot drop index ... because index <父索引> requires it`）。蓝图里的
   `ensure_flight_log_partition()` 已改成逐分区建 4 个索引（去重 / 租户时间窗 / 按机 /
   `(timestamp)` 归档裁剪，全检 #18）；若库里已有父表索引，
   先 `DROP INDEX` 父索引再逐分区 `promote`。
5. 切换时**不要重命名 IDENTITY 序列**：新表序列仍叫 `flight_log_p_id_seq`，与旧表并存；
   改名会和旧表的 `flight_log_id_seq` 撞名（演练实测报错 `relation already exists`）。

### 10.2 步骤（按顺序，逐条核对）

```sql
-- 1) 建父表 + 历史月份分区 + 查询索引（执行 deploy/postgres/flight_log_partitioning.sql）
-- 2) 回填（显式列顺序，与 FlightLogEntity 一致）
INSERT INTO flight_log_p (timestamp,type,sysid,lat,lon,relative_alt,groundspeed,
    battery,voltage,mode,armed,online,severity,text,tenant_id,task_id,formation_id,seq)
SELECT timestamp,type,sysid,lat,lon,relative_alt,groundspeed,
    battery,voltage,mode,armed,online,severity,text,tenant_id,task_id,formation_id,seq
FROM flight_log;

-- 3) 校验：两表的 count / min / max / sum(id) 必须完全一致
SELECT count(*), min(timestamp), max(timestamp), sum(id) FROM flight_log;
SELECT count(*), min(timestamp), max(timestamp), sum(id) FROM flight_log_p;
-- 分区裁剪确认（EXPLAIN 只出现一个月份子表）
EXPLAIN (COSTS OFF) SELECT count(*) FROM flight_log_p
  WHERE timestamp >= '2026-11-01' AND timestamp < '2026-12-01';

-- 4) 切换（事务内，秒级）
BEGIN;
  ALTER TABLE flight_log RENAME TO flight_log_legacy;
  ALTER TABLE flight_log_p RENAME TO flight_log;
COMMIT;

-- 5) 切换后写入验证（IDENTITY 仍能生成 id）
INSERT INTO flight_log (timestamp,type,sysid,tenant_id,task_id,seq)
VALUES (now(),'telemetry',1,1,'post-cutover',99999999) RETURNING id;
```

**切换后必做（QA M2）：打开分区自动维护。** Helm 默认
`database.partitioning.enabled: false`（切换前对非分区表跑 `ensure` 会去建 `flight_log_p`，
所以默认关着）。切换完成后立刻改为 `true` 并 `helm upgrade`：CronJob 每天幂等执行
`ensure_flight_log_partitions(lookaheadMonths)` 补建未来 3 个月分区（`advisory lock` 串行化，
多副本安全）。**不打开不会立刻报错**，但下个月没有分区时当月写入会直接失败
（`no partition of relation "flight_log" found for row`），应用侧整批降级写 JSONL 且接口仍 200，
唯一信号是 `aerofleet_flightlog_write_errors_total{reason="no-partition"}` 与
`FlightLogWriteFailing` 告警；手工兜底：`SELECT ensure_flight_log_partitions(3);`。

### 10.3 回滚（观察期内发现问题）

```sql
BEGIN;
  ALTER TABLE flight_log RENAME TO flight_log_p;
  ALTER TABLE flight_log_legacy RENAME TO flight_log;
COMMIT;
```

回滚后核对 `count(*)` 与 `max(id)` 与切换前一致；确认放弃切换后再单独
`DROP TABLE flight_log_legacy`（属破坏性操作，需在本手册登记并走审批）。
**观察期内不要删 legacy 表**——它是唯一一条瞬时回滚路径。

> **可重复演练**：`scripts/flight-log-cutover-drill.sh` 把本节 procedure 变成一条命令
> （建演练库 → 造数 → 建分区表 → 回填 → 硬断言一致 → 切换 → 应用式写入 → 回滚 → 清理）。
> `--dry-run` 无需 PG 即可打印 SQL；`DOCKER_PG=<容器> bash …` 走 docker exec。
> 2026-12-05 在 PG 15.19 真跑通过（见 §10.4 与 CHANGELOG）。维护窗口前先跑一遍它。

### 10.4 演练实测（2026-11-24，专用 PG 15.19 容器，1M 行跨 4 个月）

| 步骤 | 实测 |
|---|---|
| 构造源表 + 1M 行 | 5.86 s，1,000,000 行 |
| 建分区父表 + 4 个月分区 + 索引 | 0.28 s |
| 回填 `INSERT ... SELECT` | 9.20 s，1,000,000 行 |
| 校验 | 两表 `count=1,000,000`、`min=2026-10-01 00:00:10+00`、`max=2027-01-24 17:46:40+00`、`sum(id)=500000500000` 一致 |
| 分区裁剪 | EXPLAIN 只扫 `flight_log_p_2026_11` |
| 切换 | 0.20 s；应用式 INSERT 返回 `id=1000001`，IDENTITY 正常 |
| 回滚 | 0.17 s；原表行数/时间范围不变 |
| 体积 | 源表 244 MB；分区子表合计 323 MB（父表本身 0 字节，尺寸要按子表求和） |

第二次演练（`scripts/flight-log-cutover-drill.sh` 自动跑，2026-12-05，PG 15.19 容器
`opsmesh-a33-pg`，20 万行跨 4 月）：回填后两表 `count=200000 / sum(id)=20000100000`
一致；切换后应用式 INSERT 返回 `id=200001`（IDENTITY 正常）；回滚后源表 200000 行无损、
`flight_log_p` 保留切换期写入（200001）。本脚本把上表 procedure 变成可重复、带硬断言的命令。

踩坑并修正：① 父表 UNIQUE 不含分区键 → PG 报错 `unique constraint on partitioned table must include all partitioning columns`；
② 切换时改序列名撞旧序列。两处都已修进蓝图 SQL 与本节。**生产体量未执行**，数字只是机制演练。

### 10.5 切换后分区维护（2026-12-15 三处缺陷实测）

切换后父表名从 `flight_log_p` 变成 `flight_log`，而蓝图里原来的维护函数写死了旧名字。
在 PG 15.19 容器里按「整文件执行蓝图 → `ALTER TABLE flight_log_p RENAME TO flight_log`」实测：

| 场景 | 修复前 | 修复后 |
|---|---|---|
| 写无分区月份 | `ERROR: no partition of relation "flight_log" found for row` | 同左（这是 PG 行为）；由 CronJob/ensure 提前补建规避 |
| `flight_log_partitions()` | 0 行（`WHERE relname='flight_log_p'` 恒不匹配） | 6 行（自动识别当前父表） |
| `ensure_flight_log_partition()` | `ERROR: relation "flight_log_p" does not exist` | 返回 `flight_log_2027_07`，重试写入成功 |
| `ensure_flight_log_partitions(3)` | 不可用 | 返回未来 3 个月分区，幂等、advisory lock 串行化 |
| 会话时区 `Asia/Shanghai` 下建分区 | 边界可能整体平移 | `FOR VALUES FROM ('2027-08-01 00:00:00+00')`（显式 UTC） |

**为什么必须自动化**：漏建分区不是性能退化，而是当月**写入 100% 失败**；应用侧整批降级写
JSONL 兜底、接口仍返回 200，唯一可观测信号是 `aerofleet_flightlog_write_errors_total{reason="no-partition"}`
与 `FlightLogWriteFailing` 告警（本文件 §10.2 第 0 步）。Helm 值：`database.partitioning.enabled=true`、
`host`（外部 PG 必填）、`lookaheadMonths: 3`、每天 01:15 执行。

### 10.6 真实 schema 演练（2026-12-15，Flyway V1–V51 建出的库，1M 行跨 11 个月）

§10.4 的源表是按 V18+V42「同构手搓」的，索引集与迁移链**不完全一致**。这次直接用
`FlywayMigrate` 把 `cloud-backend/src/main/resources/db/migration` 全量应用到空库
（50 个迁移，HEAD = `V51__flight_log_tenant_time_index.sql`，1.77s），再在**真实表结构**上重跑整条链路。

真实 `flight_log` 的索引（`\d flight_log` 实测，切换前）：

| 索引 | 列 | 来源 |
|---|---|---|
| `flight_log_pkey` | `(id)` | V1/V18 |
| `idx_flight_log_tenant_id` | `(tenant_id)` | V18 |
| `idx_flight_log_tenant_time` | `(tenant_id, timestamp)` | V51 |
| `idx_flight_log_timestamp` | `(timestamp)` | V18 |
| `idx_flight_log_type_sysid` | `(type, sysid)` | V18 |
| `uq_flight_log_tenant_sysid_seq` | `(tenant_id, sysid, seq)` UNIQUE | V42 |

**蓝图不同步（本次修掉）**：蓝图原先在每个子分区建 `(sysid, timestamp)`——迁移链里从来没有这个索引；
同时漏了 `(type, sysid)` 和 `(tenant_id)`。已改为与上表逐一对齐（`(sysid, timestamp)` 明确注释「不要建」）。

| 步骤 | 实测 |
|---|---|
| 灌 1M 行（2026-02-01 起每行 +26s） | — |
| 建父表 + 11 个月分区（2026-02…2026-12） | 父表 0.23 s；每月分区 0.22–0.28 s |
| 父表 4 个索引 | 0.59 s |
| 11 个子分区 UNIQUE 去重索引 | 0.33 s |
| 回填 `INSERT ... SELECT` 1M 行 | **12.44 s** |
| 校验 | 两表 `count=1,000,000`、`min=2026-02-01 00:00:26+00`、`max=2026-11-28 22:13:20+00`、`sum(id)=500000500000`、全行 md5 `a9069bb6c396a3d8de91078a83a44358` **完全一致** |
| 切换 | **0.28 s**；应用式 INSERT 返回 `id=1000001` |
| 回滚 | **0.26 s**；行数/时间范围/sum 与切换前一致 |
| 体积 | 源表 270 MB；分区子表合计 378 MB |

切换后的查询路径（`EXPLAIN (COSTS OFF)`）：

| 查询 | 计划 |
|---|---|
| `tenant_id=1 ORDER BY timestamp DESC LIMIT 500` | 各分区 `(tenant_id,timestamp)` 索引，LIMIT 下推 |
| `tenant_id=1 AND timestamp` 落在一个月 | **只扫该月分区**（分区裁剪） |
| `type='telemetry' AND sysid=42` | 各分区 `(type,sysid)` 索引 |
| `sysid=42`（单列） | 顺序扫描——**与切换前的非分区表相同**，不是回归（迁移链从未建 sysid 单列索引） |
| `timestamp` 落在一个月 | 裁剪到该分区 + `(timestamp)` 索引 |

修正后的蓝图在另一个同样迁移到 V51 的干净库上整文件执行：**无 ERROR**，`flight_log_p` 建立、
`pg_inherits`=12，`ensure_flight_log_partition('2026-10-01')` 返回 `flight_log_2026_10`。

**口径**：这是 1M 行机制演练，不是生产 RTO。生产体量与停机窗口仍需按 §10.1 前置条件执行。


---

## 11. flight_log 冷热分层（降级/回补）与回滚

**状态：演练通过，生产未执行。** 目标是把「已停止写入的历史分区」上的索引降到必要集合，
在不改表结构、不重启、不锁表的前提下省掉 20%（默认）或 27%（归档档）的体积。

### 11.1 为什么可以删冷分区的索引

| 索引 | 冷分区还有用吗 | 处置 |
|---|---|---|
| `(tenant_id, sysid, seq)` UNIQUE | 去重只防"正在写入"的重复；冷分区不再写入，不会产生重复 | 删 |
| `(sysid, timestamp)` | 冷数据按机点查很少见；实测 0.9 ms → 120 ms | 删 |
| `(tenant_id, timestamp)` | 租户时间窗「最新 N 条」回放/审计要它；实测保留时 0.4–0.8 ms，删掉 132–185 ms | **默认保留** |
| 主键 `(id, timestamp)` | 行定位 | 保留 |

（2026-12-15 复测：320 万行单表，全索引 716 MB → 571 MB → 523 MB，即 −20% / −27%；
V51 起租户索引是 `(tenant_id, timestamp)`，不再有 `(tenant_id, task_id, timestamp)`。）

### 11.2 操作（可重复执行，幂等）

```sql
-- 列出分区
SELECT * FROM flight_log_partitions();

-- 默认档：早于 3 个月的分区，删去重+sysid，保留租户时间窗索引
SELECT demote_cold_flight_log_partitions(3);

-- 归档档：只留主键（用于确定不再查询的月份）
SELECT demote_flight_log_partition('flight_log_2026_05', false);

-- 回补：那个月又要查了，把索引建回来
SELECT promote_flight_log_partition('flight_log_2026_05');
```

建议用 pg_cron 每月执行一次，与建下月分区放在同一个维护任务里（蓝图文件 §10）。

### 11.3 回滚

这是纯索引变更，回滚 = `promote_flight_log_partition(<分区>)`。
`CREATE INDEX` 期间该分区可读可写（普通建索引只持 SHARE 锁），不会阻塞写入；
分区大小 1 GB 量级时是秒级。**没有数据回滚需求**——`DROP INDEX` 不动行数据。

### 11.4 演练实测（2026-12-15 复测，专用 PG 15.19，320 万行单表；查询为会话内 `\timing` 中位数）

| 形态 | heap | 索引 | 总计 | B/行 | 500 GB 可存 |
|---|---|---|---|---|---|
| 全索引 | 455 MB | 261 MB | 716 MB | 235 | 22.8 亿行 |
| 默认降级（留 tenant） | 454 MB | 117 MB | 571 MB | **187（-20%）** | 28.7 亿行 |
| 只留主键 | 454 MB | 69 MB | 523 MB | **171（-27%）** | 31.4 亿行 |

| 查询 | 全索引 | 默认降级 | 只留主键 |
|---|---|---|---|
| 租户 1h「最新 500」 | 1.2 ms | 0.6 ms | 185 ms（Seq Scan + Sort） |
| 租户 7d「最新 500」 | 0.5 ms | 0.8 ms | 147 ms |
| 按 sysid 点查一天 | 0.9 ms | 120 ms | 128 ms |
| 整月 count 汇总（本来就走 Seq Scan） | 111 ms | 119 ms | 116 ms |
| 假想任务回放（无代码路径） | 248 ms | 282 ms | 156 ms |

函数级验证（`bp_check` 库，6 个月度分区 + 2 万行）：`ensure_flight_log_partition()` 建出
`_uq_seq` / `_tenant_time` / `_sysid_time` 三个子索引；默认档 `demote` 删 2 留 `_tenant_time`，
重复执行返回 `dropped 0`（幂等）；`keep_tenant_time=false` 删到只剩主键；
`promote` 三个索引全部回补；降级前后 `count=20000` 不变。V51 在带 V42 索引的表上执行后，
只剩 `flight_log_pkey` / `idx_flight_log_tenant_time` / `uq_flight_log_tenant_sysid_seq`。


---

## 12. V51 租户索引迁移窗口（大表必读，2026-12-15 上线前全检 P0-2）

**问题**：`V51__flight_log_tenant_time_index.sql` 在 `flight_log` 上执行**非并发**
`CREATE INDEX` 与 `DROP INDEX`。PG 普通 `CREATE INDEX` 持 SHARE 锁——阻塞 INSERT/UPDATE/DELETE；
500 GB / 22.8 亿行目标下可能数十分钟，超过 Pod 启动探针预算（Helm 已由 120s 抬到 360s，
见 `values.yaml` `cloudBackend.startupFailureThreshold`）。超时被 kubelet 杀 → Flyway 事务回滚
→ 下次启动重来 → `CrashLoopBackOff`；期间旧 Pod 的 flight_log 写入会整批降级 JSONL。

**为什么不能直接把 V51 改成 CONCURRENTLY**：`CONCURRENTLY` 不能在事务块内执行，且
`MissionPlanPersistenceTest` 在 H2 上跑全量迁移（H2 不支持该语法）。所以 SQL 本体保持不变。

**处置（表规模 > ~1000 万行时，发布前在维护窗口执行；幂等，可重复跑）**：

```sql
-- 1) 并发建新索引（不阻塞写入；失败会留下 INVALID 索引，需 DROP 后重试）
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_flight_log_tenant_time
    ON flight_log (tenant_id, timestamp);

-- 2) 确认新索引 valid 后再并发删旧索引
SELECT c.relname, i.indisvalid
FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid
WHERE i.indrelid = 'flight_log'::regclass;

DROP INDEX CONCURRENTLY IF EXISTS idx_flight_log_tenant_task_time;
```

之后部署新版本：Flyway 执行 V51 时两条语句都是 `IF [NOT] EXISTS`，自然 no-op。

**若已切分区表（见 §10）**：V51 建的 `(tenant_id, timestamp)` 会成为父表索引，子索引不能单独
`DROP`（`demote_flight_log_partition` 会报 `cannot drop index ... requires it`）。
切换步骤必须**先 `DROP INDEX` 父索引**（`DROP INDEX CONCURRENTLY IF EXISTS idx_flight_log_tenant_time;`），
再逐分区 `promote_flight_log_partition(<分区>)` 建回 `_tenant_time` 子索引。

**回滚**：纯索引变更，回滚 = 重建旧索引 `CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_flight_log_tenant_task_time ON flight_log (tenant_id, task_id, timestamp);` 再删新索引。不动行数据。
