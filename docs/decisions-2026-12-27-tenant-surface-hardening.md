# 立项与裁决（2026-12-27）：租户面收口（第 2/3 类未解决项）

> **背景**：用户在 2026-12-27 指示「做第 2/3 类未解决项；需要立项的就立项；立项之前先考虑好
> 契约、口径、边界、约束；不是鸡肋才做；不要拼装，要一套能用于生产的东西」。
>
> 本文是**立项前的评估与裁决记录**：先给四个词在仓库里的含义，再逐项给代码级现状
> （基线 `origin/master` `8d9fb37e`，2026-12-27 由 5 路只读审计核实），
> 逐项判「收益 / 兼容性 / 是不是鸡肋 / 做不做」，最后列出本批立项（H1–H4）与不立项项及理由。
> 与现行代码/文档冲突时，以代码与现行文档为准。

## 0. 四个词（通俗版 + 本仓库怎么落地）

| 词 | 一句话 | 在本仓库怎么用 |
|---|---|---|
| **契约 Contract** | 对外承诺的「看得见的行为」 | HTTP 方法/路径、请求字段、成功响应、失败状态码与错误体（`{"error": "..."}`）；以及**旧调用方会被怎么对待**（兼容窗口） |
| **口径 Definition** | 同一个词怎么判定（不靠感觉） | 例：**设备可见** = `TenantContext.isGlobalScope()`（无租户域）→ 全可见；否则 `DeviceRegistry.get(sysid) != null`（已登记、归属本租户；`NO_ACCESS` 恒不可见）。**不可见**与**不存在**一律 404，不泄露资源存在性 |
| **边界 Boundary** | 这次改什么、**明确不改什么** | 每项都有「边界」段 + 「不碰清单」，防止顺手扩散成拼装 |
| **约束 Constraint** | 不能违反的硬规则 | 不改 token 格式与签发、不新增依赖、不破坏既有单测/前端与计数门禁、不改既有已达标端点的状态码/文案、必须有回归测试、CHANGELOG 小节数与文档计数同步 |

> **拼装 vs 一套系统**：拼装 = 每发现一个洞就在那个 controller 里补一行 `if`；
> 一套系统 = 把口径写进**一个**组件（`TenantVisibilityGuard`），在**统一的执行点**
> （路径/查询拦截器 + `RequestBodyAdvice`）自动生效，再用测试把口径钉住。
> 本批 H2 就按后者做：**新增端点默认受保护，不靠每个控制器记得调**。

## 1. 核实口径（避免把旧账当新账）

- 结论来自 5 路并行只读审计（写端点 sysid / 资源 ID / 租户过滤与次要项 / GAPS 已解决项与 HA /
  其余带 sysid 端点），读的是 `origin/master` `8d9fb37e` 的源码。
- **2026-12-21 审计清单部分已过期**：6 个写端点的 sysid 补偿检查里
  regulator×3、`POST /edge/results`、`POST /video-fusion/recording/{sourceId}/stop`
  都已被后续 PR 补上（`requireVisible` / 服务层租户判定）。
  `docs/security-design.md` §4.5 的覆盖边界文字也过时（本批一并修正）。
- **GAPS.md 里 3 个「功能缺口」已解决**，不再立项（见 §2）。

## 2. 第 2 类：功能立项（先问「是不是鸡肋」）

| 项 | 代码级现状 | 收益 | 兼容性风险 | 判定 |
|---|---|---|---|---|
| 空域预约冲突 `ConflictType.AIRSPACE` | **已解决**：`ConflictScanService.publishAirspaceConflict`，另有 2 个调用点；测试在 `ConflictAvoidanceServiceTest` / `SchedulingControllerTest` | — | — | **不立项**（已解决） |
| 监控设备四态 | **已解决**：`SurveillanceDevice.Status` 四态 + `POST /devices/{id}/status` | — | — | **不立项**（已解决） |
| 调度 `TaskStatus.FAILED` + 重试 | **已解决**：`TaskStatusEnum.FAILED` + `retryTask` + `POST /tasks/{id}/retry` | — | — | **不立项**（已解决） |
| 监控多通道计数持久化 | 计数级多通道已支持（`totalCameras`/`onlineCameras`），但 `SurveillanceDeviceEntity` 无列，重启回落 1 | 低（仅重启后多通道展示失真） | 低（加列 = 迁移） | **不立项**（鸡肋：收益低；留作下次 monitoring schema 变更顺带） |
| 多副本 HA（ShedLock/leader election + 13 服务状态外移） | **仍开放**：无分布式锁依赖；7+ 个 `@Scheduled` 任务持有进程内状态（HealthMonitor、SensingTrack、GeofenceMonitor、SigningPosture、TriggerManager、MeshTopologyPusher、EmergencyOrchEngine 等） | 中（仅当要跑多副本） | **高**（半做 = 多副本重复执行调度/重复下发命令，比单副本更危险） | **不立项**（现阶段鸡肋：单副本可接受、成本大、风险高）；维持 D3 闸门，客户要 HA 再立项 |
| 真实 UNIVIEW SDK / 卫星链路 / AI 执行级默认开启 | 外部前置（授权/硬件/场地）或产品决策 | — | — | **不立项**（等外部输入） |

## 3. 第 3 类：安全整改（逐项核实 + 鸡肋判定）

| # | 项 | 代码级现状（核实） | 收益 | 兼容性 | 判定 |
|---|---|---|---|---|---|
| **S1** | `TenantFilter` 非整数 `tenant_id` **fail-open** | **仍存在**：`catch (NumberFormatException)` 只记日志不设上下文 → 线程上下文 null = 全局域（非 ADMIN 令牌也能看全租户） | 高（防御纵深） | 极低（合法 token 的 tenant_id 必为整数） | **立项 H1** |
| **S2** | sysid 在 body/query 里无租户可见性校验 | **仍存在 7 处**：`POST /scheduling/reservations`、`POST /thermal/tasks`（+`GET /tasks/{id}` 无过滤）、`POST /multispectral/tasks`（+`GET /tasks/{id}` 无过滤）、`POST /mesh/payload`（`targetSysids` 逐帧发）、`PUT /roc/seats/{id}/fleet`（`sysids`）、`GET /geofence/intercept/logs`（无参返回全部）、`GET/POST/PUT /maintenance/records`。**已覆盖**：regulator×3、edge、video-fusion、obstacle、radar、flightlog、geofence breaches（按围栏租户） | 高（跨租户读/写） | 中低（租户域下新增 404/过滤；全局管理员/现有测试不受影响） | **立项 H2**（统一守卫，不逐 controller 补） |
| **S3** | 资源 ID 间接控制 | **仍存在**：① `emergency-command/{id}/*`（无 tenantId、ID=`EC-时间戳-序号` 可预测、列表 ADMIN 全量）② `autodispatch/{dispatchId}/abort`（`/history`、`/active` 全租户可见 → ID 泄漏，abort 无归属校验）③ `vision/jobs/{jobId}`（只读，UUID 不可猜）④ `roc/seats/*`（全局共享无租户）。**已覆盖/既定**：`emergency/orch` 主路径有租户校验（null-tenant 计划放行属既定语义，见 §5）；alarm `ack-batch` 已按租户可见 | 高（①②）中（③④） | 中（需加 tenantId 字段/1 个迁移/过滤） | **立项 H3** |
| **S4** | 任意 HEARTBEAT 即注册设备（无上限） | **仍存在**：`registerIfAbsent` 无上限/无归属校验；但 prod/staging 已有设备白名单（`deviceWhitelistEnabled=true`）挡在 UDP 入口，dev 默认关 | 低中（生产已被白名单兜底） | **高**（改它会动「自动发现」既有功能，需先定产品口径） | **不立项**（记录；另立需产品口径） |
| **S5** | `DeviceProvisioning`：`GET /devices/unassigned` 未按租户过滤；`PUT /devices/{sysid}/tenant` 跨租户 403 而 POST/DELETE 用 404 掩蔽 | **仍存在**（小） | 低（信息量小） | 中（改状态码 = 契约变更） | **不立项**（记录；随下次 DeviceProvisioning 改动顺带） |
| **S6** | `DecisionMonitor` 空结果 200 `[]/{}` | 现状即设计（无 404） | — | 改 404 会破前端空态 | **不做**（契约保持） |
| **S7** | `POST /alarms/events` 客户端自带 id 可 upsert 覆盖他租户事件 | **仍存在**（代码核实：`toEvent` 采纳 `req.id()` → `AlarmEventStore.store` 直接 `repository.save()` 按 id merge；仅在 `tenantId==null` 时写当前租户） | 高（跨租户覆写） | 低（同租户 upsert 保留；跨租户改 409） | **立项 H4** |

## 4. 本批立项详情（H1–H4）

### H1 · TenantFilter 非整数 `tenant_id` → 按「无租户归属」同口径解析（fail-closed）

- **契约**：合法签名 JWT 若 `tenant_id` 不能解析为整数，**视同**「缺 tenant_id」，
  走 `TenantContext.resolveTenantScope(null, role)`：`role=ADMIN`（忽略大小写/空白）→ 全局域（null，
  与无 tenant_id 的 ADMIN 相同）；其余角色 → `NO_ACCESS`（什么都看不到）。HTTP 状态码/错误体不变。
  不改 token 格式、不改签发。
- **口径**：与「缺 tenant_id」**同一个**口径（不新增第三种状态）；异常不再导致
  「上下文未设置 = 全局域」的隐式提权。
- **边界**：只改 `TenantFilter.applyJwtScope` 的 NFE 分支（把解析异常收敛为 null 后照常
  `resolveTenantScope`）；不动 `JwtException` 分支（认证链 401 兜底）；不动 `ApiKeyFilter`/WS 握手。
- **约束**：既有 `TenantFilterTest`（含 `Double 7.0 → 7`）保持绿；新增
  「非数字字符串 + OPERATOR → `NO_ACCESS`」「非数字字符串 + ADMIN → 全局（null）」两例。

### H2 · 设备寻址租户可见性统一收口（一个口径组件 + 自动执行点 + 补 7 处缺口）

- **一个口径组件** `TenantVisibilityGuard`（`cloud-backend/.../security/TenantVisibilityGuard.java`）：
  - `isVisible(int sysid)`：设备 Key 绑定（`ApiKeyContext.getSysid()` 非空且不等于 sysid）→ false；
    `TenantContext.isGlobalScope()` → true；否则 `registry.get(sysid) != null`（严格：未登记/不可见均 false）。
  - `requireVisible(int sysid)`：不可见则抛 `NotFoundException`（404，文案 `sysid N unknown or not visible`）。
  - 既有 regulator / edge / twin / obstacle / hardware 的私有重复实现**语义不变**（行为已达标，不在本批重写）；
    新代码一律走该组件，作为后续收敛方向。
- **自动执行点 1（路径 + 查询）**：`SysidVisibilityInterceptor` 增补**查询参数 `sysid`**：
  能解析成 int 时按路径同口径（设备 Key 绑定不符 → 404；已登记但不可见 → 404；未登记/基础设施 → 放行）；
  解析不出 int 留给控制器（400）。路径变量既有语义不变。
- **自动执行点 2（JSON 请求体）**：新增 `SysidVisibilityBodyAdvice`（`RequestBodyAdviceAdapter`）：
  请求体里出现顶层 `sysid`（数字）/`sysids`（数字数组）/`targetSysids`（数字数组）→ 逐项 `requireVisible`
  （严格口径）。**全局域直接跳过**（含 dev/test 与后台线程）；`sysid <= 0`（如部分更新 DTO 的默认 0）跳过；
  带 `@SysidCheckExempt(reason = "…")` 的端点跳过且覆盖测试里必须列出理由。
  已知豁免 1 处：`POST /api/v1/auth/api-key`（自有 403/404/400 契约：跨租户 403、未登记 404、
  非法 400，见 `ApiKeyController` 设备 Key 分支）。
- **边界（不碰清单）**：
  - 不改既有已达标端点的错误文案与状态码（regulator/edge/obstacle/radar/video-fusion/flightlog/geofence）；
  - 不动 `DeviceRegistry` / `UdpGateway` 白名单 / 设备注册语义；
  - 不做 DB 迁移；不改前端；不新增依赖。
- **补缺口（7 处，均落在同一口径上）**：
  1. `POST /scheduling/reservations`：body `sysid` 经 advice 校验；`GET /scheduling/reservations`
     租户域下按可见性过滤条目（全局管理员全量不变）。
  2. `POST /thermal/tasks`：body Map 的 `sysid` 经 advice 校验；`GET /thermal/tasks/{taskId}`
     任务 sysid 不可见 → 404（不泄露存在性）。
  3. `POST /multispectral/tasks`、`GET /multispectral/tasks/{taskId}`：同 2。
  4. `POST /mesh/payload`：body `targetSysids` 经 advice 校验（strict；未登记/不可见 404，不下发任何一帧）。
  5. `PUT /roc/seats/{id}/fleet`：body `sysids` 经 advice 校验；`RocSeatService.bindFleet` 的
     「已知设备」判定从全局 `isKnownDevice` 收紧为租户可见的 `registry.get(sysid) != null`（全局域结果不变）。
  6. `GET /geofence/intercept/logs`：无 `sysid` 参数的全量读取在租户域下按 `guard.isVisible(entry.sysid)` 过滤；
     带 `?sysid=` 由查询拦截器覆盖。
  7. `GET /maintenance/records`（无参/带 sysid）与 `GET /maintenance/schedule`、`GET /maintenance/predictions`：
     租户域下按 `guard.isVisible(记录的 sysid)` 过滤；`POST /records` body `sysid` 经 advice 校验；
     `PUT /records/{id}` 另校验**既有记录**的 sysid 可见（防改他租户记录）。
- **验收**：`TenantVisibilityGuardTest`、`SysidVisibilityBodyAdviceTest`（DTO record / Map / sysids 数组 /
  全局域直通 / 豁免 / sysid≤0 跳过）、`TenantSurfaceChainTest`（MockMvc + 租户上下文：跨租户 404 /
  本租户 200 / 全局 200 / 列表过滤）；12 道 `check-*` 门禁 + 全量 cloud-backend 测试。

### H3 · 资源 ID 归属（四类资源 + 与设备同源的可见性口径）

- **口径**：资源创建时记 `tenantId = TenantContext.getWritableTenantId()`（全局域/`NO_ACCESS` → null）；
  可见性 = 调用者 `getEffectiveTenantId()==null`（全局）→ 全见；否则资源 `tenantId != null` 且相等才可见
  （与「未归属设备仅全局可见」同口径）。不可见 → 与「不存在」同一响应（不泄露存在性）。
- **契约（逐资源）**：
  - `emergency-command`：`GET /{id}`、`GET /{id}/history` 不可见 → 沿用 404；动作端点
    （assess/deploy/execute/evaluate/close/one-click）不可见 → 沿用现有 400
    「not found or invalid phase」（保持该端点既有契约）；`GET /emergency-command`（ADMIN）租户域下只返回本租户；
    全局管理员全量。
  - `autodispatch`：`GET /history`、`GET /active` 租户域下只返回本租户；`POST /{dispatchId}/abort`
    不可见 → 404（与不存在一致，且**不得**先 remove 再判）；`DispatchRecord.tenantId` 新增字段 +
    持久化 `dispatch_history.tenant_id`（**V53** 迁移，`ADD COLUMN IF NOT EXISTS`；历史行 NULL = 仅全局可见）。
  - `vision/jobs/{jobId}`：`GET` 按 `job.sysid` 的 `guard.isVisible` 判定，不可见 → 404。
  - `roc/seats/*`：`Seat` 加 `tenantId`（`create` 时取有效租户）；`GET /seats` 租户域过滤；
    `view` / `bindFleet` / `targetsOf` / incidents / dispatch 对不可见席位按「席位不存在」同一异常处理
    （保持各端点既有状态码形状）。
- **边界**：不改 `DroneCommandService`（已有 fail-closed 第二道防线）；不改 `emergency/orch` 的
  null-tenant 语义（列入 §5 遗留）；不改全局管理员视角；不加新依赖；仅 1 个新迁移（V53，非破坏性）。
- **约束**：复用 H2 的 `TenantVisibilityGuard`；新增测试覆盖跨租户（读/写 404 或过滤）与全局管理员不受影响；
  计数同步。

### H4 · 报警事件 upsert：拒绝跨租户覆盖（409）

- **现状**：`POST /api/v1/alarms/events` 接受客户端自带 `id`；`AlarmEventStore.store` 直接
  `repository.save`（按 id merge），`tenantId==null` 时才写当前租户 → 租户 B 可用租户 A 的事件 id
  覆盖该行（内容 + 租户归属）。
- **口径**：带 `id` 的事件若库中已存在且**当前调用者带租户域**（`getEffectiveTenantId() != null`）
  而既有行的 `tenantId` 不等于调用者租户（含 NULL 历史行）→ 视为冲突拒绝；同租户 upsert 保留
  （兼容幂等重试）；全局管理员不受限；不带 id 仍服务端生成 UUID。
- **契约**：新增 `409` 响应 `{"error":"alarm event id already exists"}`（
  `ApiExceptionHandler` 新增 `ConflictException` + handler；不改既有 400/404/403 行为）。
- **边界**：只改 `AlarmEventStore.store` + 异常映射；不动 `AlarmLinkageEngine` 规则/联动；不动告警查询。
- **约束**：`store` 已 `synchronized`；新增测试：跨租户同 id → 409 且原行不变；同租户同 id → 200；
  无 id → 正常。

## 5. 遗留（明确本批不做，避免反复）

- **多副本 HA**：不立项（见 §2）；维持 D3 闸门。
- **监控多通道计数持久化**：不立项（见 §2）。
- **`TelemetrySnapshotListener` 自动登记**：不立项（prod 有白名单兜底；改它需先定「自动发现 vs 仅白名单」产品口径）。
- **`DeviceProvisioning` 的 unassigned 列表未过滤 / PUT 跨租户 403 vs 404**：不立项（收益低、改状态码是契约变更）。
- **`emergency/orch` 的 null-tenant 计划（全局管理员启动 / MAVLink 隐式创建 / 历史数据）对租户域放行**：
  维持既定语义（代码注释已明示「保持旧语义」）。若要收紧，需先定：全局管理员启动的计划与 MAVLink 上报
  隐式创建的计划归谁——例如「按上报无人机 sysid 的租户回填」——属产品口径，另批。
- **geofence breaches 的边角**：当前按「围栏所属租户」过滤；调度线程对全体无人机生成事件，
  租户自己围栏的越界历史里可能带他租户无人机 sysid/坐标（需 `GeofenceBreachEventEntity.tenant_id`
  写入侧回填），另批。
- **告警 `POST /alarms/events` 其余相邻风险**（如同租户覆盖顺序、`rules/{id}/test` 等）：本批仅封跨租户 upsert。

## 6. 验收与文档

- `docs/security-design.md` §4.5 覆盖边界更新（新的统一守卫、body advice、资源归属、剩余已知边界）。
- `CHANGELOG.md` 新节（小节数 382 → 383，头部说明与索引表同步）。
- `README.md` 文档篇数 64 → 65（新增本文）。
- 测试计数：全量实测 Java **6803** / cloud-backend **4510**（+32：新增 5 个测试类 28 例 +
  `TenantFilterTest`/`AlarmEventStoreTest` 各 +2）；前端 727 不变——README/ROADMAP/docs 十处口径同步。
- 门禁：`check-repo-hygiene` / `check-doc-counts` / `check-test-count-docs` / `check-positioning-facts` /
  `check-empty-catch` / `check-destructive-migration` / `check-release-config` / `check-claimed-endpoint-count` /
  `check-doc-endpoints` / `check-doc-config-keys` / `check-frontend-endpoints` / `check-api-field-contract` 等全过。
