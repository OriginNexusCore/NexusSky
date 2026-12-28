# NexusSky 部署运维手册

> **版本**：v1.0 | **适用对象**：运维人员/DevOps 工程师
>
> 试点首单（签名/UOM/机巢凭据注入、30 天验收）见
> `docs/pilot-deployment-runbook.md`；本文是通用部署运维手册。

---

## 一、Docker Compose 部署（单机）

### 1.1 前置条件
- Docker 24+
- Docker Compose v2+

### 1.2 启动

```bash
cd deploy/docker
docker-compose up -d
```

### 1.3 服务端口

| 服务 | 端口 | 说明 |
|---|---|---|
| cloud-backend | 8080 | REST API + WebSocket |
| drone-sim | 14540 | MAVLink UDP |
| gcs-web | 5173 | 地面站前端 |
| link-sim | 14600 | 链路代理 |
| link-sim 控制面 | 14601 | 运行时伤害控制（`--control-port`，默认关闭） |

### 1.4 停止

```bash
docker-compose down
```

---

## 二、Kubernetes 部署（Helm）

### 2.1 前置条件
- K8s 1.28+
- Helm 3.12+

### 2.2 部署

> **凭据必须先替换，否则装不上。** `values.yaml` 里的 `security.jwtSecret`、
> `security.jwtPrivateKey`、`security.jwtPublicKey`、`security.licenseKey`、
> `security.licensePublicKey`、`security.encryptionKey`、
> `database.password`、`mavlinkSigning.secretKey` 是 `REPLACE_WITH_*` 占位串，仓库里公开可见。
>
> **占位串命名规范（2026-12-02）**：一律取 `REPLACE_WITH_<部署环境变量名>`，
> helm 与 k8s 两侧**逐字相同**——
> `REPLACE_WITH_AEROFLEET_JWT_SECRET` / `REPLACE_WITH_AEROFLEET_JWT_PRIVATE_KEY` /
> `REPLACE_WITH_AEROFLEET_JWT_PUBLIC_KEY` / `REPLACE_WITH_AEROFLEET_LICENSE_KEY` /
> `REPLACE_WITH_AEROFLEET_LICENSE_PUBLIC_KEY` / `REPLACE_WITH_AEROFLEET_ENCRYPTION_KEY` /
> `REPLACE_WITH_MAVLINK_SIGNING_SECRET_KEY` / `REPLACE_WITH_SPRING_DATASOURCE_PASSWORD`。
> 这样"该设哪个环境变量"不用做心算映射——占位串自己就写着；而后端
> `DeploymentSecretsGuard` 的报错会**同时**点名属性名与部署变量名，
> 两边口径一致，零心算定位到该改的那一行。
> 两侧一致性由 `DeployPlaceholderNamingTest`（读两份清单逐字比对）持续钉住。
>
> 它们长度达标，会原样通过后端既有的「JWT secret ≥32 字节」强度校验——所以从本版本起
> chart 在 `helm install/template` 阶段直接 `fail`，后端 `DeploymentSecretsGuard` 启动时
> 也会拒绝，两级都不给「安静地用公开字符串当密钥」留机会。
>
> **本地开发栈凭据同样被拒（2026-12-28）**：根 `docker-compose.yml` 的 `compose-dev-*`、
> 测试 RSA 密钥对与 `aerofleet_dev_password` 也**公开在仓库里**、长度达标、不带
> `REPLACE_WITH_` 前缀 ⇒ `DeploymentSecretsGuard` 现在按「前缀 `compose-dev-` +
> 3 个 SHA-256 指纹」把它们列入黑名单，除显式设 `AEROFLEET_SECURITY_ALLOW_DEV_LITERALS=true`
> 的本地演示栈（仅根 docker-compose.yml 允许出现该开关）外一律拒启。**生产部署不得设该开关**；
> `check-deploy-secrets.sh` 会核 `deploy/` 与 `docker-compose.multi.yml` 不含这些值。
>
> `prod`/`staging` 还必须显式选择监管上报通道：真实部署设
> `cloudBackend.regulatorSinkType=uom`；仅评估/试用/演练可显式设 `sim`。
> 留空时 chart 不注入该键，后端会因无 `RegulatorReportSink` bean 启动失败（fail-closed），
> 不会再用全成功的 Noop 兜底。
>
> **2026-12-02 起 prod/staging 的安全姿态收紧，三项凭据由"可选"变"必填"**：
> ① `mavlink.signing.enabled=true`（第 1 步 permissive）⇒ 必须给 `mavlinkSigning.secretKey`
> （或 `keyStorePath`），否则**后端启动失败**；② JWT 显式 `RS256` ⇒ 必须给
> `security.jwtPrivateKey` / `security.jwtPublicKey`；③ 后端在 prod 下**不再**把
> "RS256 却没密钥"悄悄降级成 HS256（配置与行为必须一致）。
> 密钥对生成（私钥 PKCS#8、公钥 X.509 SPKI）：
> ```bash
> openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:3072 -out jwt-private.pem
> openssl rsa -pubout -in jwt-private.pem -out jwt-public.pem
> ```
>
> **2026-12-23 起 License 是 prod/staging 必填项（D1 裁决）**：非 dev 模式下
> `aerofleet.license.enabled=true` 且 license key 为空 ⇒ `LicenseInterceptor`
> 启动守卫**拒绝启动**（空 key 会落到全模块、永不过期的开发版授权 = 免费完整版）。
> helm 侧给 `security.licenseKey`（= `AEROFLEET_LICENSE_KEY`，`LicenseIssuer`
> 签发的 `payload.signature` 串）与 `security.licensePublicKey`
> （= `AEROFLEET_LICENSE_PUBLIC_KEY`，与签发私钥配对的 X.509 Base64 公钥）；
> 占位串门禁照常生效。本地开发/CI 用 dev profile 或显式
> `aerofleet.license.enabled=false` 保持宽松。

```bash
cd deploy/helm/nexussky

# 用一份不进版本库的私有 values 覆盖占位值
helm install nexussky . -f my-values.yaml
# my-values.yaml 至少包含：
#   security:
#     jwtSecret: "<≥32 字符随机串>"
#     jwtPrivateKey: "<PKCS#8 私钥 PEM>"
#     jwtPublicKey: "<X.509 SPKI 公钥 PEM>"
#     licenseKey: "<LicenseIssuer 签发的 payload.signature 串>"
#     licensePublicKey: "<与签发私钥配对的 X.509 Base64 公钥>"
#     encryptionKey: "<≥32 字符随机串>"
#   database:
#     password: "<真实库口令>"
#   mavlinkSigning:
#     secretKey: "<与 drone-sim --signing-key 完全一致的签名口令>"
#   cloudBackend:
#     regulatorSinkType: "uom"

# 或临时用 --set（会留在 shell history 里，仅适合本地验证）
helm install nexussky . \
  --set security.jwtSecret="$JWT_SECRET" \
  --set security.jwtPrivateKey="$(cat jwt-private.pem)" \
  --set security.jwtPublicKey="$(cat jwt-public.pem)" \
  --set security.licenseKey="$LICENSE_KEY" \
  --set security.licensePublicKey="$LICENSE_PUBLIC_KEY" \
  --set security.encryptionKey="$ENC_KEY" \
  --set database.password="$DB_PASSWORD" \
  --set mavlinkSigning.secretKey="$MAVLINK_SIGN_KEY"
```

自查（本机或 CI 同一条脚本）：

```bash
bash scripts/check-deploy-secrets.sh
```

### 2.3 配置项（values.yaml）

```yaml
cloudBackend:
  replicas: 2
  # 生产固定到不可变的 sha-<short> 标签（见 docs/release-runbook.md §5），
  # latest 只用于本地/冒烟。sha 标签由 CI 每次构建产生。
  image: nexussky/cloud-backend:latest
  resources:
    limits:
      cpu: 2000m
      memory: 2Gi

droneSim:
  replicas: 1
  image: nexussky/drone-sim:latest

gcsWeb:
  replicas: 2
  image: nexussky/gcs-web:latest

ingress:
  enabled: true
  host: nexussky.example.com
```

### 2.4 升级

```bash
helm upgrade nexussky . -f my-values.yaml
```

### 2.5 卸载

```bash
helm uninstall nexussky
```

---

## 三、配置说明

### 3.1 核心配置（application.properties）

| 配置项 | 默认值 | 说明 |
|---|---|---|
| `server.port` | 8080 | REST API 端口 |
| `aerofleet.udp-port` | 14550 | MAVLink UDP 端口 |
| `aerofleet.security.dev-mode` | true | 开发模式（true=免认证） |
| `aerofleet.security.jwt-secret` | (dev) | JWT 签名密钥（生产必换） |
| `aerofleet.license.enabled` | false | License 校验开关 |
| `aerofleet.license.key` | (空) | License Key |
| `aerofleet.tenant.rate-limit` | 100 | 每租户每分钟 API 上限 |

### 3.2 生产环境配置

```properties
# 关闭开发模式
aerofleet.security.dev-mode=false
# 设置强密钥
aerofleet.security.jwt-secret=<至少32字符的随机字符串>
# 启用 License
aerofleet.license.enabled=true
aerofleet.license.key=<Base64编码的License Key>
```

### 3.3 部署相关键（换环境就要改的那一组）

下面 11 个键**不是内部调参**，而是"这套部署连的是谁 / 在哪"。出厂值是单机/仿真的姿势，
生产用 profile 或环境变量覆盖即可（键名不变，Spring 照常读取）。改完用**启动日志自证**，
每一行都写明去哪看——别靠猜。

| 配置项 | 出厂值 | 含义 | 改完在哪里看见 |
|---|---|---|---|
| `aerofleet.drone-host` | `127.0.0.1` | UDP 网关主动发现的目标主机（真机/仿真的地址） | 启动日志 `MAVLink UDP gateway listening …, discovery -> <地址>` |
| `aerofleet.drone-sysid` | `1` | 请求未显式带 sysid 时的默认目标机 | 启动日志 `指令下行默认目标 sysid=…` |
| `aerofleet.gb28181.sip-host` | `127.0.0.1:5060` | GB28181 SIP 信令对端 | 启动日志 `GB28181 接入配置: sip-domain=…, sip-host=…` |
| `aerofleet.gb28181.sip-domain` | `00000000000000000001` | SIP 域（GB28181 标准为 20 位域编码） | 同上 |
| `aerofleet.sensing.base-lat` | `22.5907` | 反制雷达站址纬度（模拟源的航迹基点） | 启动日志 `CounterDroneRadarSource (模拟) 就绪: base=(lat, lon)` |
| `aerofleet.sensing.base-lon` | `113.9345` | 同上，经度 | 同上 |
| `aerofleet.instance-id` | `unknown` | 指标公共标签 `instance`（多实例部署必改，否则 Prometheus 里聚成一个） | `/actuator/prometheus` 里的 `instance="…"` 标签 |
| `aerofleet.dock.transport` | `sim` | 机巢命令通道：`sim`=HTTP 回环到 drone-sim；`mqtt`=DJI Cloud API over EMQX（二者条件装配、互斥） | `mqtt` 模式启动日志 `dock mqtt gateway: broker=…, clientId=…` |
| `aerofleet.dock.mqtt-broker-url` | （空） | MQTT Broker 地址（如 `tcp://host:1883`）；`transport=mqtt` 且为空 ⇒ **启动失败** | 启动失败文本 `aerofleet.dock.mqtt-broker-url is required when aerofleet.dock.transport=mqtt`；成功见上行 `broker=…` |
| `aerofleet.dock.mqtt-username` | （空） | Broker 用户名；空=匿名连接 | Broker 侧会话/ACL（进程日志不打印用户名） |
| `aerofleet.dock.mqtt-password` | （空） | Broker 密码；仅当用户名非空时随 CONNECT 下发 | 同上（口令不落日志） |

> ⚠️ 前 7 个键**此前只写在代码默认值里**，配置文件里搜不到（审计 §12 / §12.5）。
> 声明进 `application.properties` 不会改变行为（值等于代码默认），只是让运维能在配置里看见。
> 后 4 个机巢 MQTT 键已声明在 `application.properties`：`transport=mqtt` 时才装配，
> `mqtt-broker-url` 为空会让进程**启动失败**（fail-fast），不是"配了不响"。
> 其中 `gb28181.sip-domain` 必须 20 位数字串；写错不会启动失败，只会连不上对端——
> 所以以启动日志那一行为准。

---

## 四、监控

### 4.1 健康检查

```bash
curl http://localhost:8080/actuator/health
# {"status":"UP","components":{"db":{"status":"UP"},...}}
```

### 4.2 Prometheus 指标

```bash
curl http://localhost:8080/actuator/prometheus
```

关键指标：
- `aerofleet_drones_online` — 在线无人机数
- `aerofleet_messages_received_total` — 接入帧总数（按 `msgId` 标签；位于验签/白名单/限速之前，可与注入量对账）
- `aerofleet_messages_decoded_total` — 成功解码帧数
- `aerofleet_messages_errors_total` — 解析失败帧数（CRC 校验失败等）
- `aerofleet_api_requests_total` — API 请求总数
- `aerofleet_ws_sessions` — 当前遥测 WebSocket 会话数
- `aerofleet_ws_fanout_queue_depth` — 遥测扇出待发队列积压（持续贴近 4096 即意味着有客户端消费不过来）
- `aerofleet_ws_fanout_dropped_total` — 因扇出队列饱和被丢弃的帧数
- `aerofleet_udp_ingest_datagrams_total` — 收到的 UDP 数据报数
- `aerofleet_udp_ingest_noise_bytes_total` — 解析时跳过的非 STX 噪声**字节数**（不是帧数）
- `aerofleet_udp_ingest_dropped_total{reason=...}` — 摄入侧丢弃，按原因分片

> 名字按 Micrometer → Prometheus 的转换规则写：点号变下划线，Counter 追加 `_total`。
> 上面列出的都在代码里有对应的注册点（`DroneMetrics` / `ApiMetricsFilter` / `WsFanoutMetrics`）。
> 此前本节写的 `aerofleet_mavlink_frames_received_total` 与
> `aerofleet_ws_connections` **在代码里从未存在过**（前者实际叫 `aerofleet_messages_received_total`，
> 后者直到 2026-11-07 才以 `aerofleet_ws_sessions` 落地），照抄会得到永远查不到数据的告警规则。

> **2026-11-08 更正：「有注册点」不等于「有数据」**。`aerofleet_messages_received_total`
> 对应的 `DroneMetrics.recordMessageReceived/Decoded` 此前**全仓零调用**，指标虽已注册却恒为 0，
> 容量基线因此无法区分「注入器少发」与「UDP 摄入丢包」。现已在 `UdpGateway.onFrame` 入口接入
> `received`（按 `msgId` 标签）与 `decoded`，位置在验签 / 白名单 / 限速等丢弃分支之前，
> 故可与注入量直接对账；被策略丢弃的帧仍计入接入侧。
>
> **2026-11-10 已完成 `messages.errors` 桥接**：该指标不再恒为 0。`mavlink-core` 新增
> `UdpIngestObserver` 接口（依赖倒置——core 不依赖 Micrometer / Spring / cloud-backend），
> `UdpMavlinkTransport` 在每个 UDP 包解析结束后回调一次，`UdpGateway` 注入实现写入 Micrometer。
> 计数取解析前后 `MavlinkParser.crcErrors` 的差值，**按包聚合而非逐帧回调**：
> 回调在收包线程内同步执行，实现必须 O(1)、不阻塞、不做 IO、不抛异常。

#### 摄入侧丢包怎么定位

四类口径互不重叠，**不要相加**：

| 现象 | 指标 | 单位 |
|---|---|---|
| 内核 UDP 队列溢出 | 无直接指标（见下） | — |
| 数据报被截断 | `udp.ingest.dropped{reason="datagram-truncated"}` | 数据报 |
| 帧解析失败（CRC 等） | `udp.ingest.dropped{reason="frame-crc-error"}` | 帧 |
| 非 STX 噪声 | `udp.ingest.noise.bytes` | 字节 |
| 策略丢弃 | `{reason="frame-signature-rejected" / "frame-whitelist-rejected" / "frame-rate-limited"}` | 帧 |
| 监听器抛异常 | `{reason="frame-listener-error"}` | 帧 |
| 收包 IO 异常 | `{reason="datagram-receive-error"}` | 次 |

**内核溢出只能间接对账**：Java `DatagramSocket` 没有跨平台的「内核丢包」计数，
只能用「注入端送出包数 − `udp.ingest.datagrams`」估算。这个差值是**量级参考，不是精确值**：
注入器日志每 10 秒打印一次累计值，与 Prometheus 采集时刻最多差 10 秒，
误差量级 = 10s × 注入速率。

⚠️ 不要用 `messages.errors` 单独判断丢包：它只覆盖 CRC / 解析失败，
内核溢出和策略丢弃都不会进入该计数。

**建议告警规则**（扇出背压）：`rate(aerofleet_ws_fanout_dropped_total[5m]) > 0`
——非零即表示已有客户端跟不上，遥测开始丢最旧帧。处置顺序：先看
`aerofleet_ws_sessions` 是否突增，再查是否有客户端连上不读。

**建议告警规则**（摄入侧丢弃）：`rate(aerofleet_udp_ingest_dropped_total[5m]) > 0`，
按 `reason` 分流处置——`frame-rate-limited` 是产品限速（先确认
`aerofleet.udp.max-frame-rate-per-sysid` 是否被调得过小，属预期行为）；
`frame-crc-error` 指向链路质量或对端实现不一致；`datagram-truncated` 说明帧长超过接收缓冲区。

### 4.3 日志

日志输出到 stdout（容器化）+ 文件（logback-spring.xml）：
- INFO 级别：正常操作
- WARN 级别：License/限流/链路异常
- ERROR 级别：服务错误

---

## 五、故障排查

| 现象 | 可能原因 | 解决方案 |
|---|---|---|
| 无人机不在线 | UDP 端口不通 | 检查防火墙 14550 端口 |
| API 403 | License 无效 | 检查 aerofleet.license.key 配置 |
| API 429 | 限流触发 | 调高 aerofleet.tenant.rate-limit |
| WebSocket 断开 | 网络问题 | 检查 /ws/** 路径代理配置 |
| 启动失败 | JWT 密钥太短 | 确保 jwt-secret 至少 32 字符 |
| 设备不注册 | MAVLink 版本不匹配 | 确认无人机使用 MAVLink 2.0 |

---

## 六、备份与恢复

### 6.1 飞行日志

日志存储在 `./flight-logs/` 目录，按 UTC 日期分文件：
```
flight-logs/2026-09-17.jsonl
```

### 6.2 数据库

**形态选型（自建 PG，不用 Neon serverless）**：生产数据库采用与后端同机/同 VPC 的
自建 PostgreSQL（试用机 `deploy/tencent-trial` 已是此形态：应用与 PG 容器同源），
**不采用 Neon serverless**。理由：① 跨公网到 Neon 的网络往返会显著放大 Hibernate
多轮请求与遥测批量写入的延迟，同机/同 VPC <1ms；② 全链路备份恢复 runbook、分区切换
演练、容量实测都是针对 vanilla PG 直接执行的，自建即拿即用（Neon serverless 需改用其
branch/PITR 方案，且自动休眠可能在维护窗口中途挂起）；③ Neon pooled proxy 解决的是
连接churn，对长驻 Spring Boot + 固定 Hikari 池无收益，反而引入 transaction-mode 下
prepared statement 的兼容风险；④ 低空经济数据未来大概率需境内留存，Neon 无国内 region。
代价：备份/PITR、补丁、监控自管（起步 `pg_dump` + 云盘快照即可，见下）。

**备份对象**：PostgreSQL 全量逻辑备份（`pg_dump -Fc -Z6`，自定义格式 + zlib 压缩），
一个 dump 即可还原完整 schema 与数据。镜像/配置/密钥不在此范围内（它们进版本库或密钥管理器）。

**频率与保留**：每日 02:30 一次全量；保留 7 天（`RETENTION_DAYS` / `database.backup.retentionDays`）；
月度归档需另存一份——在 7 天窗口内把每月首个成功备份 `pg-<YYYYmmdd>-*.dump` 拷到对象存储或异地机器，
工具链不自动做（避免把归档生命周期和日常轮转混在一起）。

**存放位置**：
- Compose 形态：`BACKUP_DIR`（默认 `./backups`，建议独立数据盘 + 异地同步）；
- Helm 形态：PVC `<release>-pg-backup`（容量由 `database.backup.size` 控制，默认 5Gi）。

**Compose 形态（手动或 cron 调用 `scripts/backup/pg-backup.sh`）**：

```bash
export PGPASSWORD='<库口令>'        # 必填：缺失即报错退出 1
export PGHOST=localhost PGPORT=5432 PGUSER=aerofleet PGDATABASE=aerofleet_prod
export BACKUP_DIR=/var/backups/nexussky RETENTION_DAYS=7
bash scripts/backup/pg-backup.sh
# crontab（每日 02:30）：
# 30 2 * * * cd /opt/nexussky && PGPASSWORD='<口令>' BACKUP_DIR=/var/backups/nexussky bash scripts/backup/pg-backup.sh >>/var/log/nexussky-pg-backup.log 2>&1
```

**Helm 形态（内置 PG 的 CronJob）**：

```bash
helm upgrade nexussky deploy/helm/nexussky -f my-values.yaml \
  --set database.builtin.enabled=true
kubectl -n nexussky get cronjob <release>-pg-backup
# 需要立即补一份时手动触发（会自动带上 CronJob 的凭据与卷）：
kubectl -n nexussky create job --from=cronjob/<release>-pg-backup pg-backup-manual-$(date +%s)
```

`database.backup` 出厂 `enabled=true`，但仅当 `database.builtin.enabled=true` 才渲染；用外部 PG / 云数据库 / Operator 时 `builtin.enabled=false`，备份交给那层平台。内置 PG 若要关闭备份必须显式 `--set database.backup.enabled=false`。

**flight_log 月度分区自动创建（`database.partitioning`）**：切到分区表之后必须开启，
否则漏建月份会让当月写入**全部失败**（`ERROR: no partition of relation "flight_log" found for row`），
应用整批降级写 JSONL、接口仍 200，只能靠 `aerofleet_flightlog_write_errors_total{reason}`
与 `FlightLogWriteFailing` 告警发现。

```bash
helm upgrade nexussky deploy/helm/nexussky -f my-values.yaml \
  --set database.partitioning.enabled=true \
  --set database.partitioning.host=pg-primary.db.svc \
  --set database.partitioning.database=aerofleet_prod
# 每天 01:15 跑 ensure_flight_log_partitions(3)（幂等 + advisory lock）：
kubectl -n nexussky get cronjob nexussky-flight-log-partitions
kubectl -n nexussky create job --from=cronjob/nexussky-flight-log-partitions manual-run-$(date +%s)
```

外部 PG 必须给 `host`（缺省时 chart 直接 fail，避免静默跳过建分区）；`builtin.enabled=true`
时留空即用内置 PG 服务名。凭据复用 Secret 里的 `SPRING_DATASOURCE_USERNAME/PASSWORD`。
procedure 与实测见 `docs/rollback-runbook.md` §10 与 `deploy/postgres/flight_log_partitioning.sql`。
两种形态用的都是与库同大版本的 `pg_dump`（当前 PG 15）。

**恢复步骤**（恢复到**新库**再核对，不要直接覆盖生产库）：

```bash
export PGPASSWORD='<库口令>'
createdb -h <host> -U aerofleet aerofleet_restore
# --clean --if-exists 让 dump 内的 DROP 语句幂等（空库上等价于普通恢复；
# 对已有库执行会先删对象——所以务必恢复到新库）
pg_restore -h <host> -U aerofleet -d aerofleet_restore --clean --if-exists -Fc pg-YYYYmmdd-HHMMSS.dump

# 1) 对象与行数核对（与备份源/生产库对齐关键表：drone / flight_log / users / alarm 等）
psql -h <host> -U aerofleet -d aerofleet_restore -c '\dt'
psql -h <host> -U aerofleet -d aerofleet_restore -Atc \
  "select relname, n_live_tup from pg_stat_user_tables order by relname;"

# 2) 迁移一致性核对：schema 必须与当前代码的迁移集完全一致，
#    pending/校验失败即说明备份与代码版本不匹配，停止切流
#    （仓库没有 flyway-maven-plugin；用与部署同版本的 Flyway CLI，
#     或把恢复库接给后端启动——Flyway 启动时即校验）
flyway -url="jdbc:postgresql://<host>:5432/aerofleet_restore" \
       -user=aerofleet -password="$PGPASSWORD" validate
```

**演练要求**：每季度至少一次真实恢复演练——取生产备份恢复到新库，跑完上面三项核对，
并记录 **RTO**（目标 < 1h，**不是已实测承诺**）与 **RPO**（每日备份口径 ⇒ ≈24h；只适用于
确实开启备份的内置 PG 或由外部平台保证的备份）。记录归档到运维台账；连续两个季度
未演练视为备份不可信（未验证的备份等于没有备份）。
