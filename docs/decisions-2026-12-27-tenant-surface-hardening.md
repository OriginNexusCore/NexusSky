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
- 测试计数：全量实测 Java **6806** / cloud-backend **4510**（+32：新增 5 个测试类 28 例 +
  `TenantFilterTest`/`AlarmEventStoreTest` 各 +2）；前端 727 不变——README/ROADMAP/docs 十处口径同步。
- 门禁：`check-repo-hygiene` / `check-doc-counts` / `check-test-count-docs` / `check-positioning-facts` /
  `check-empty-catch` / `check-destructive-migration` / `check-release-config` / `check-claimed-endpoint-count` /
  `check-doc-endpoints` / `check-doc-config-keys` / `check-frontend-endpoints` / `check-api-field-contract` 等全过。

## 7. 二轮（2026-12-27，外部评审交叉核实后的全量清点与立项 H5–H8）

### 7.1 为什么要二轮

一轮的 5 路审计与本文 §1–§4 由同一个模型完成，存在**同源盲区**：WorkBuddy 12-26/12-27 两版报告
（`F:\Agent\workbuddy-ai\…\deliverables\gstack\project-health-nexussky-2026-12-26.md` / `…-12-27.md`）
独立点出 `InspectionController`，顺着它对 87 个控制器做机械化清点（每个端点过同一张四问清单：
按 id 寻址的资源 / 请求体里的设备引用 / 机队级列表 / 后台线程下发），发现一轮的缺口是三类结构性问题，
不是「7 处」的量级。两版报告的其余事实类声明逐条核实属实，非安全项另见 PR #474。

### 7.2 新增口径（在一轮「设备可见」口径之上）

| 编号 | 口径 | 一句话 |
|---|---|---|
| 口径-3 | **未归属资源** | 资源 `tenantId == null`（全局管理员创建 / 历史数据）仅全局域可见可操作——与「未归属设备仅全局可见」同口径。唯一入口 `TenantContext.canAccess(resourceTenantId)` |
| 口径-4 | **创建/绑定时的设备归属** | 请求体里引用的无人机必须对调用者可见，否则 404 且不落任何状态。设备引用字段**以 `Sysid`/`Sysids` 结尾**，由 `SysidVisibilityBodyAdvice` 自动校验；不符合命名的设备列表（如 `FormationCreateRequest.members`）在服务创建入口显式校验 |
| 口径-5 | **设备锚定资源** | 未单独记租户、但绑定了具体无人机的资源（巡检 / 喷洒 / 表演任务）：对其**全部**无人机可见才可见 |
| 口径-6 | **机队级列表** | 租户域响应里不得出现其不可见设备的 sysid。由链级不变量测试**机械清点**全部无路径参数的 GET 端点；对象是外来/未知无人机的「态势感知类」端点登记豁免并写明理由 |
| 口径-7 | **事件与后台副作用** | 一个租户的计划 / 触发器引发的暂停 / 恢复 / 紧急响应只作用于同租户域的计划与事件；`owner == null`（全局管理员启动 / 隐式创建 / 历史行）对全体生效——事件对象上「没写租户」不等于默认放行，发布方必须显式传 |

**契约**：不可见与他租户资源一律 404（与不存在同响应）；新增的拒绝/过滤只影响「租户域调用者引用了
不可见设备或资源」的请求——全局管理员、单租户私有化部署、现有测试均不变。

### 7.3 本批立项

| # | 项 | 落点 |
|---|---|---|
| **H5** | 创建/绑定时的设备归属（口径-4） | advice 键集扩 `targetSysid` / `leaderSysid` / `assignedSysid` / `droneSysids`；`FormationService.create` 显式校验 `members` 与 `leaderSysid`；新增反射门禁 `SysidBodyFieldCoverageTest`：请求体里以 Sysid 结尾的字段必须在键集内或端点显式豁免；请求体里**不**以 Sysid 结尾的整数列表字段必须登记（新增即红） |
| **H6** | 按 id 的资源控制（口径-3/5） | 巡检任务（`InspectionTaskService.getTask` 单一卡点，覆盖读/启动/中止/进度/报告）；喷洒任务 `task`/`control`；表演任务（落 `tenant_id`、列表过滤、按 id 校验）；调度任务改为口径-3（未归属仅全局）并给 start/complete/fail/retry 补归属校验；监控设备注销 `unregister` 走租户过滤；告警联动规则落租户（管理面按租户过滤，执行面不变） |
| **H7** | 机队级读泄露（口径-6） | 新增链级不变量测试 `TenantReadLeakInventoryTest`：以租户身份调用全部无路径参数 GET，扫描响应里的他租户 sysid；泄露端点逐个显式过滤；豁免清单写理由并钉住 |
| **H8** | 编排 / 报警链作用域（口径-7，实施 H5–H7 时顺藤发现） | 紧急事件显式带租户；`TriggerManager` 的暂停 / 恢复 / 紧急响应按同租户域作用；`emergency/orch` 访问检查收紧为口径-3；新建计划的触发器目标计划可见性校验 + 落租户戳；显式 `droneIds` 过检；报警联动规则执行面 / 日志按租户过滤、跨租户 id 改 404 |

### 7.4 核实后判定「不用改」的疑似缺口（避免重复立项）

- **机巢绑定无人机**：`DockService.validateDroneBinding` 已校验飞机归属（PR3b-1），注册与 OSD 更新绑定都走它。
- **用户/租户/API Key 管理**：守卫的 null 检查在调用者一侧，目标是未归属（全局）账号时 `equals(null)` 为 false 照样 404，是严的。
- **mapping / delivery / formation / geofence / webhook / 监控设备读**：已是口径-3 的严写法。
- **`GET /regulator/status`、ai 决策、twin 状态、edge 任务、丢失告警**：已按设备可见性过滤。
- **`NO_ACCESS` 令牌**：`getEffectiveTenantId()` 返回哨兵值而非 null，各处 `tenantId == null → 全部` 分支不会被它触发（一轮 H1 不会因此被绕过）。

### 7.5 登记为边界（本批不做，写进 `security-design.md` §4.5）

- **city-twin 标注 / 态势历史**（2026-12-29 决策 6A）：**标绘 = 指挥中心共享图层**（产品口径）——`SituationMarker` 无租户字段，全体指挥中心共享同一态势标绘图（读 OBSERVER / 写 OPERATOR），不做租户归属；租户私有标注若日后要做，属新资源类型，另立项（见 §7.10）。
- **离线报警缓存（`/offline-alarm/*`）**：已由 PR-D / 决策 7B 落地租户归属（`OfflineAlarmEvent.tenantId`，读 / 刷按租户域，flush 带事件租户入库；见 §7.8）。
- **scenario 模板的增删改**（2026-12-29 复核订正，决策 5A）：原记录「当前 OBSERVER 即可改」**不成立**——`ScenarioTemplateController` 类级 `@RequireRole(OBSERVER)` 只管读；`create` / `update` / `delete` 均有方法级 `@RequireRole(ADMIN)`，`RoleInterceptor` 按「方法级覆盖类级」解析 ⇒ 写面本就 ADMIN-only。**无需改动**，本条从边界清单移除（见 §7.10）。
- **仅元数据意义的 sysid 字段**：`CellTower` 切换的 `toSysid`（消息参数）、LoRa 回传的 `relayDroneSysid`（中继机）、空地协同 `ptz-track` 的 `sourceSysid`（来源机）——不指向被控设备，不纳入 advice 键集。
- **后台线程**：调度线程没有租户上下文（= 全局域），`DroneCommandService` 的检查在那些线程上不生效；本批通过「资源创建时只能引用本租户设备」从源头保证，不在调度线程里补上下文。

### 7.6 H8：编排 / 报警链的作用域（口径-7）

实施 H5–H7 时顺藤发现的缺口：事件对象与监听器之间**没有租户概念**——任何租户的紧急事件会暂停全体计划，
任何租户的规则可以覆盖同 id 的他租户规则。按口径-7 收口：

| 触点 | 改动 |
|---|---|
| 事件对象 | `EmergencyStartEvent` / `EmergencyEndEvent` 显式带 `tenantId`，发布方传入（构造器不再隐式读线程本地）；MAVLink 完成回调线程上带的是**计划的**租户，不是调用者的 |
| `TriggerManager` | `onEmergencyStart` / `onEmergencyEnd` 跳过越域计划；`executeAction` 对 PAUSE / RESUME 的目标计划做 `canActOn`（越域 → warn + 不执行）；legacy 触发器（自身无 `tenantId`）回退取其 owner 计划的租户 |
| `EmergencyOrchService` | `checkTenantAccess` 从「查不到租户记录就放行」收紧为 `TenantContext.canAccess(planTenant(planId))`（口径-3：未归属计划仅全局域）；`planTenant()` 带快照缓存 |
| `OrchestrationPlanService.createPlan` | 触发器指向他租户计划（RESUME / PAUSE 的 `targetPlanId`）→ 404「计划不存在」，与不存在同响应；保存时给触发器落 `tenantId` 戳，新触发器自此不再依赖回退 |
| `EmergencyOrchController` | `start` / `startScenario` 请求体里**显式给出**的 `droneIds` 逐架过可见性（404 文案与拦截器一致）。校验放 Web 入口而非服务层——`start()` 另有报警桥 / `EmergencyAdapter` / replan 三个内部调用方；预设默认 `1..N` 是系统占位号不在此校验（该边界有测试钉住），越域影响面由口径-7 兜住 |
| `AlarmLinkageEngine` | 规则执行按 `ruleAppliesTo(rule, eventTenant)` 过滤（owner=null 全局规则对全体生效，否则须同租户）；`LinkageLog` 记执行规则的租户、`getLinkageLogs` 按租户过滤；跨租户 id 的 `addRule` 从「静默覆盖他租户规则」改为 404；`testRule` 回放用规则自己的租户而不是调用者的 |

**遗留（本批不做，待产品拍板）**：intra-tenant 紧急语义（紧急结束的自动恢复与文档表述的差异、重叠紧急事件、
被触发器暂停的计划标的 EMERGENCY 标签）；调度任务跨租户返回 200+false（vs 改 404）的契约。
（前项已按**决策 1B** 落地，见 §7.9；后项已按**决策 2A** 保留 200+false 并在 api-reference 写清契约，见 §7.10。）

### 7.7 H7：机队级读泄露的收口与遗留（口径-6）

**修掉的泄露**（清单测试先实测证有、再修，三处同一 `TenantVisibilityGuard.isVisible` 过滤；无注册表时租户域
fail-closed、全局域不变）：

| 端点 / 存取面 | 落点 |
|---|---|
| 健康评分与告警 | `HealthMonitorService.getFleetScores` / `getWarnings`（告警从过滤后的机队分里挑） |
| RID 状态 | `RidStateManager.getAll`——`GET /rid/status` 与 `/uspace/net-rid` 同经此取数。2026-12-23 D4 的「仅 ADMIN」是**角色**不是租户域：租户自己的 ADMIN 照样读到全量，角色收紧 ≠ 租户隔离 |
| 锁定列表 | `DroneLockService.getLockedDrones` / `getAllLockStates` |

**机械门禁 `TenantReadLeakInventoryTest`**：向运行中的 `RequestMappingHandlerMapping` 枚举本上下文实际
映射的全部无路径变量 GET，以租户 A 身份逐个调用，扫响应里指向 B 租户飞机的痕迹（整数 / 字符串两种形态）；
OPERATOR 与 ADMIN 两遍、每 40 个请求轮换私有租户避开 `TenantInterceptor` 的 100 次/分钟限流；429 单独计为
问题（限流不是没泄露的理由）；每角色最少实际命中 60 个端点，防映射空转的假绿。新端点默认进清单，豁免只能
登记写理由。

**已知盲区（清单「通过」≠ 这些端点没泄露）**：条件装配关闭的控制器不在映射里；测试上下文没有 MAVLink
上报，遥测派生的每机状态存储是空的——种子只种进健康与 RID；锁定因 `lock()` 会真发指令等 ACK 无法当
种子，由服务级单测钉住。

**另立项（PR-D）**：上述遥测派生存储按端点逐个核验、可播种处播种实测（需要 MAVLink 写面驱动），同一
`visible()` 模式过滤。清单：Mesh 拓扑、卫星链路（链路状态 / 过顶计划 / 路由决策）、应急通信、通信质量 /
切换建议 / 失联名单、离线报警缓存、空地协同态势、台账（drone-status / link-quality / env*）、维护预测与
计划、video-fusion feeds、celltower 切换。§7.4 已核过过滤的端点不重复立项。

### 7.8 PR-D：遥测派生读面逐面核验与收口（2026-12-29 完成）

§7.7 立项的 PR-D 已逐面核验。七处读面无租户过滤，本批统一按 `TenantVisibilityGuard.isVisible`（口径-6）
过滤——租户域只见自己可见设备；链路 / 切换 / 路径两端任一不可见即整条隐藏；无注册表时租户域 fail-closed、
全局域不变。三处核验已过滤无需改（台账 / 维护 / video-fusion）。

| 读面 | 端点 / 方法 | 落点与结论 |
|---|---|---|
| Mesh 拓扑 | `GET /mesh/topology`、`/topology/{sysid}`、`/neighbors/{sysid}`、`/routes/{sysid}`、`/links` | `MeshTopologyService` 注入 `DeviceRegistry`：`getAllSnapshots` / `getSnapshot`（邻居列表）/ `getAllLinks`（两端）/ `deriveRoutes` 图（节点与邻接边）过滤。**已修** |
| 基站拓扑 | `GET /celltowers`、`/handovers`（`/celltowers/{sysid}`、`/{sysid}/terminals` 由路径 sysid 拦截器守卫） | `CellTowerTopologyService` 注入注册表：`getAllSnapshots` / `getHandoverHistory`（from/to 两端）过滤。**已修** |
| 灾害通信 | `GET /disaster/clusters`、`/qos`、`/links` | `DisasterCommService` 注入注册表：簇头不可见整簇隐藏 + 成员过滤（count 同步）/ QoS 与桥接两端都可见才保留。**已修** |
| 通信质量 / 建议 / 失联 | `GET /comm-adapt/quality/fleet`、`/recommendations`、`/topology`（`failedDrones`）；per-sysid 端点已由拦截器 + `registry.get` 守卫 | `CommSituationController` 逐条 `TenantVisibilityGuard.isVisible`。**已修** |
| 卫星链路 | `GET /sat-link/routes`（`/status`、`/passes` 以 satId 为键、无设备归属 → 公共基础设施态势，不过滤） | `SatLinkMonitorService` 注入注册表：路由决策记录 `reporterSysid`，按上报节点与 `pathNodes` 中**已登记设备**的可见性过滤（HAPS / 卫星等非设备编号不参与）；无注册表租户域 fail-closed。`SatLinkPusher` 路由决策改按上报节点归属定向投递（帧内 `routeDecisions[].sysid`）。**已修** |
| 空地协同 | `GET /air-ground/situation`（协同任务列表）、`/evaluate/{id}`、`/report/{id}`（`fuseAirGroundSituation` 的设备 / 报警事件源已是租户过滤） | `AirGroundCoordinationService`：`listCoordinationRecords` / `getCoordinationRecord` / `evaluateCoordination` / `summarizeCoordination` / `getCoordinationReport` 按关联报警事件 `tenantId` 过滤（未归属历史记录仅全局域可见）。**已修** |
| 离线报警缓存 | `POST /offline-alarm/batch-upload`、`GET /pending`、`/cache-stats`、`POST /flush`、`POST /edge-ai/trigger` | 决策 7B 同批落地：`OfflineAlarmEvent` 增 `tenantId`（batch-upload / 边缘 AI 触发按 `TenantContext.getWritableTenantId()` 归属）；`getPendingAlarms` / `pendingCount` / `getCacheStats` / `flushToStore` 按租户域过滤，flush 只刷本租户事件并把事件租户带进 `AlarmEvent`。**已修** |
| 台账（drone-status / link-quality / env-weather / env-payload） | `GET /ledger/*` | 已按 `TenantContext.getEffectiveTenantId()` 过滤（`historyOf(tenant)`；NO_ACCESS 哨兵查不到任何行）。**核验通过，无需改** |
| 维护预测与计划 | `/api/v1/maintenance/records`（GET/POST/PUT）、`/predictions`、`/predictions/{sysid}`、`/schedule` | 列表按 `visibilityGuard.isVisible` 过滤；path sysid 由拦截器守卫。**核验通过，无需改** |
| video-fusion | `/surveillance/streams`、`/drone/feeds`、`/recording*` | `listDevices()` / `deviceRegistry.all()` 已租户过滤；录制登记簿 `Recording.tenantId` 可见性已过滤。**核验通过，无需改** |

**遗留（本批未修，已由 2026-12-29 PR-E 修复，见 §7.11）**：`MeshTopologyPusher` / `CellTowerPusher` 的帧结构（嵌套
`snapshot.nodes/towers` + 事件用 `from`/`to`）使 `tryBroadcastByDeviceOwner` 的分区器（只认顶层 list 的
`sysid` 字段）恒返回 false → 实际退回 `broadcastPublicInfra` 全员广播含全租户 sysid 的帧——与"已按归属
定向投递"的声明不符（REST 读面已由本批修好）。`DisasterCommPusher` 的分簇 / QoS 帧同样整帧走公共通道
（含 sysid），且 `linkBridges` 无写入方（恒空）。WS 推送租户化需要按键 / 按端归属分区（事件两端跨租户时
对两端都隐藏），另立 PR-E。

**测试**：`TelemetryReadSurfaceVisibilityTest`（7：Mesh / CellTower / DisasterComm / SatLink 各自租户过滤
+ 无注册表 fail-closed）、`CommSituationTenantVisibilityTest`（4）、`AirGroundCoordinationTenantVisibilityTest`（2）、
`OfflineAlarmTenantIsolationTest`（5）。
### 7.9 决策 1B：应急租户内语义（暂停原因分离 + 重叠应急）

§7.6 遗留的 intra-tenant 紧急语义按「决策 1B」落地（2026-12-29）：

- **暂停原因按事件落库**：`PausePlanEvent` 增必填 `pauseReason`；`TriggerManager.onEmergencyStart` 发
  `EMERGENCY`、`executeAction` 的 `PAUSE_PLAN`（条件触发器）发 `CONDITION`；`OrchestrationPlanService.onPausePlan`
  按 `event.getPauseReason()` 落库——此前一律写死 `EMERGENCY`，被条件触发器暂停的计划会被应急结束误恢复。
- **重叠应急不误恢复**：`TriggerManager` 在内存里登记在途应急（`planId → tenantId`，null=全局应急）；`onEmergencyEnd`
  先注销本场，再只恢复「其归属租户域仍无在途应急覆盖」的 `EMERGENCY` 暂停计划——同租户另一场在途应急或全局应急
  仍在途时跳过（等最后一场同域应急结束再恢复）；他租户的在途应急不阻塞本租户恢复；未归属计划只被全局应急覆盖。
  边界：在途登记是进程内状态（单副本部署），重启后清空、退化为旧行为（有结束事件即尝试恢复）。
- **注释订正**：`onEmergencyEnd` 原注释写「不自动恢复、由操作员手动恢复」，与实现（发布 `ResumePlanEvent`
  推进步骤）不符——按实现改正。
- **测试**：`TriggerManagerTest` +4（CONDITION 不被应急结束恢复、重叠应急逐场判定、他租户应急不阻塞、全局应急在途
  阻塞租户恢复）并给 EMERGENCY 事件断言补 `pauseReason`；`OrchestrationPlanServiceTest` +1（CONDITION 落库）
  并补 EMERGENCY 断言。

### 7.10 决策项收口：2A / 4D / 5A / 6A（2026-12-29）

- **2A 调度 200+false（保留宽容语义，文档化）**：`DELETE /scheduling/tasks/{id}` 与
  `POST /scheduling/tasks/{id}/start|complete|fail|retry` 对「任务不存在」与「他租户任务」统一 **200 + 布尔
  false**（不区分、不泄露存在性），不改 404。契约写进 `docs/api-reference.md` 调度节（跨租户 / 不存在的
  宽容语义）。
- **4D 变异门 PR 路径触发**：`ci.yml` 新增 `mutation-scope` 前置 job——PR 只在差异触及
  `cloud-backend/src/main/java/io/aerofleet/cloud/{security,surveillance}/`、同两包测试
  （`cloud-backend/src/test/java/io/aerofleet/cloud/{security,surveillance}/`——PIT `targetTests` 只跑这两包）、
  `pom.xml` / `cloud-backend/pom.xml`、基线 JSON、`scripts/check-mutation-baseline.py`、`scripts/ci-mvn-retry.sh`、
  `ci.yml` 时跑 `mutation-gate`；push / tag（master）一律全量跑。跳过时报告 skipped（对必需检查视同通过），
  不卡合并。说明写进 `docs/mutation-testing.md`。
- **5A 场景模板 OBSERVER 复核订正**：原 §7.5 记录「scenario 模板当前 OBSERVER 即可改」不成立——写面
  （`create` / `update` / `delete`）均有方法级 `@RequireRole(ADMIN)`，`RoleInterceptor` 按「方法级覆盖类级」
  解析 ⇒ 写面本就 ADMIN-only；无需改动（§7.5 条目已订正移除）。
- **6A city-twin 标绘 = 指挥中心共享图层**：`SituationMarker` 无租户字段，全体指挥中心共享同一张态势
  标绘图（读 OBSERVER / 写 OPERATOR），不做租户归属；写进 `docs/api-reference.md` 标绘节与 §7.5。
### 7.11 PR-E：WS 推送帧按租户域逐份渲染（2026-12-29）

§7.8 遗留的 WS 跨租户泄露收口。根因：`tryBroadcastByDeviceOwner` 只按**顶层 list 的 `sysid` 字段**分区，
而 `MeshTopologyPusher` / `CellTowerPusher` 的帧是嵌套 `snapshot` + `from`/`to` 事件、`DisasterCommPusher`
的分簇 / QoS 帧是嵌套 map——分区器恒返回 false，退回 `broadcastPublicInfra` 全员广播含全租户 sysid 的帧。

- **`TelemetryWebSocketHandler.broadcastByTenantScope(Function<Integer,String>)`**：按「该域可见性」逐租户域
  渲染并投递——枚举在线会话覆盖的域：每个租户域渲一份只投给该租户会话（新增 `exactTenantOnly` 投递模式，
  不注入全局会话）；有全局会话时再渲一份全局域帧只投给全局会话（`broadcastToTenant(null, …)`）。
- **`DeviceRegistry.isVisibleToScope(scope, sysid)`**：显式租户域可见性（null 全局域全可见；否则仅归属该租户
  的设备；未归属 / 未知 / `NO_ACCESS` 均不可见）——WS 线程无 ThreadLocal 上下文时的统一谓词。
- **三个 pusher 改逐域渲染**：
  - `MeshTopologyPusher`：节点只含本域可见设备；事件两端都可见才出现；`neighborCount` 只数可见邻居；
    `to=0` 的单端事件（NODE_JOINED / NODE_LEFT）哨兵不算设备。
  - `CellTowerPusher`：基站按域过滤；事件两端都可见；`terminalCount` 只数接在可见基站上的终端。
  - `DisasterCommPusher`：分簇（簇头不可见整簇隐藏 + 成员过滤 + count 同步）与 QoS（两端都可见才保留；
    `targetSysid=0` 广播哨兵不算设备）走逐域渲染；灾害状态帧（无 sysid 标量）仍走公共基础设施通道。
  - 无注册表（单测兼容构造）⇒ 租户域 fail-closed、全局域照常。
- **测试**：`PusherTenantScopeTest`（6：Mesh / CellTower / DisasterComm 各域过滤 + 无注册表 fail-closed +
  状态帧公共通道）、`TelemetryWsTenantIsolationTest` +2（`broadcastByTenantScope` 逐域渲染与 null 渲染跳过）。

### 7.12 复核 Low 项收口（2027-01-02）

承接 §7.11 与 v1.0.9 节「仍留待后续（Low）」的两项：

- **离线报警统计域隔离**：`EdgeAiTrigger` 检测计数 / 最近检测时间改为按事件归属租户分桶，
  `getDetectionStats()` 跟随 `TenantContext.getEffectiveTenantId()`、新增 `getDetectionStats(Integer tenantScope)`
  显式域（全局域聚合全部含未归属 / `NO_ACCESS` 全零 / 租户域仅本租户）；`OfflineAlarmCache` 驱逐计数新增
  按被驱逐事件归属分桶，`evictedCount(Integer)` 与 `getCacheStats(scope)` 按域返回（全局域仍是进程总账）。
  `/edge-ai/stats`、`/cache-stats` 响应字段不变。
- **WS 逐域渲染侧信道**：Mesh / CellTower（租户域无可见事件）与 DisasterComm（租户域无可见簇 / QoS 队列）
  渲染器返回 `null` 不发帧；新增包内 `ScopedVersion`（`api/pusher/ScopedVersion.java`）为每个租户域维护
  「可见内容指纹 → 域内版本号」，Mesh / CellTower / SatLink 的租户域帧不再带全局 `version`
  （全局域仍用服务全局版本）；SatLink 另按域指纹去重，公共链路 / 策略不变而仅他租户路由决策变化时
  不向本域发帧。`MeshTopologyPusher` / `CellTowerPusher` 快照按 sysid 排序保证指纹稳定。
- **测试**：`OfflineAlarmTenantIsolationTest` +3（边缘 AI 统计分桶 / 驱逐计数分桶 / 控制器端点按请求租户返回）、
  `PusherTenantScopeTest` +1（SatLink 域内版本与按域去重）并更新既有断言（租户域无可见内容 → `null`）。
- **未改**：`/mesh/topology`、`/celltowers` 等 REST 读面本就是 ADMIN-only 全网视图，`version` 仍为全局计数；
  其他公共基础设施 pusher（Hardware / Obstacle / Terrain / EmergencyOrch 等）不受影响。
