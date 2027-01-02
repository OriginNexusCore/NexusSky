# NexusSky 独立复核报告（2026-12-20）

> 复核对象：`F:\Nexus\NexusSky`。复核基线：`origin/master` `c7d88f14`；主工作树另有本地提交 `b6150fe2`（docs/db-shape-decision）和 13 个未提交的容量日志。后续分支已 rebase 到 `origin/master` `85ae7dd4`（含 #442/#443），2026-12-21 再 rebase 到 `3735f875`（含 #444 九写端点 DTO、#445 审计修复、#447 六写端点 DTO、#449 卡尔曼预测接线），最终计数 6642/4365。
> 本轮改动在隔离工作树 `F:\nexus\nexussky-review`、分支 `review/quality-20261220`，不覆盖主工作树。
>
> 方法：通读产品/架构/边界文档与关键源码，6 个并行只读审计（后端、通信、前端、AI/编排、测试/CI、产品/存储），定向 Java/Vitest 测试、Python 门禁自测与 Helm 渲染。撰写时未做全量回归；2026-12-21 已补本地全量（Java 6642、Vitest 708，均 0 失败）。未接真机、未做生产渗透测试。
>
> 本文的“已证实”指代码/配置可定位，或本轮命令/测试实际通过；“静态证据”不等于运行时已验证。

## 0. 一句话结论

**NexusSky 不是一架无人机的“飞控”，而是一套面向多机协同与应急组网的地面/云端调度中间件骨架：MAVLink 协议栈 + 确定性模拟器 + 云后端 + Web 地面站 + 链路/监管/硬件替身。**

它的工程底盘、测试纪律与边界意识明显强于一般 PoC；但当前仍是 **T2 模拟闭环为主、T1 真机证据为 0**。离真实试点/商用还差三件硬事：

1. **多租户与设备级授权边界**仍有多个可利用的横向越权面；
2. **发布/部署链路**与部分“已闭环”宣称未闭合，真机、UOM、Mesh、卫星、机巢、ONVIF 都没有现场证据；
3. **功能面铺得远大于当前可验证的交付面**，继续加功能会放大而不是缩小风险。

本轮已修复 6 组明确、可验证的问题（见 §5），但没有、也不能把上面的全部风险在本轮消灭。**下一阶段的正确投入顺序是：先权限与发布安全，再真机试点，最后才谈功能扩展。**

---

## 1. 产品到底是什么（先纠正最容易误读的一点）

### 1.1 定位

`docs/PRODUCT-POSITIONING.md` 已经明确从“无人机飞控系统”转向：

> **兼容多厂商飞控协议的多机协同调度云平台中间件**——把“几架飞机”组织成“一支可指挥、可组网、可应急的机队”。（`docs/PRODUCT-POSITIONING.md:29-40`）

- **对外主打**：多机协同作业 + 应急组网指挥；配 MAVLink 中立、SDK 集成、私有化/合规三个支撑（`docs/PRODUCT-POSITIONING.md:69-79`、`docs/product-capability-map.md:17-27`）。
- **首单付费场景**：电力/能源巡检闭环，而不是“第三个平台卖点”（`docs/product-capability-map.md:37`）。
- **不做的**：飞控/整机/行业 SaaS 本体；不把 AI 当飞控决策者。
- **冻结项**：M1 编队表演、M2 喷洒物流、M3 成像增强、M4 硬件抽象、M8 复杂地形、M11 自主决策、M12 边缘 AI、M13 数字孪生等已实现但不投入、不承诺（`docs/PRODUCT-POSITIONING.md:81-87`）。
- **交互层**：四套角色工作台（飞手/调度/指挥/分析，是任务预设不是 RBAC）；46 个导航键，其中 15 个核心视图进首单（`docs/product-capability-map.md:49-50`、`README.md:31`）。

### 1.2 阶段与成熟度（证据等级）

`docs/product-capability-map.md` 用 T1–T4 定义证据层级：

| 等级 | 含义 | 现状（复核基线） |
|---|---|---|
| T1 | 真机 + 真实链路闭环 | **0 项**（`docs/product-capability-map.md:60`） |
| T2 | 模拟器/SITL/软件链路端到端 | 多机、巡检、机巢、工单、编排等主要是这一层 |
| T3 | 协议/状态机/测试自洽，未接真实对端 | MAVLink 核心、签名、RID 形状、link-sim 一跳等 |
| T4 | 接口/面板/占位，未联调 | ONVIF 厂商私有 SDK、真实卫星/基站、真实机巢固件、外部 CV、串口、K8s 生产验证等 |

**结论**：适合做技术合作/联合试点/仿真验收；不适合按“已完成真机验证/可直接商用”表述。`stage-facts.json` 中 `as_of` 仍写 `2026-11-09`，但正文已含 12 月事实（`docs/stage-facts.json:3,131`），时间戳失真。

### 1.3 文档口径冲突（必须先统一）

| 冲突 | 证据 |
|---|---|
| README 许可写“专有软件，不是开源项目”，ROADMAP 写“开源核心 + 私有化交付” | `README.md:1178-1186` vs `ROADMAP.md:410` |
| 冻结/不对外主打 M11–M13、M1–M4 等，但 README 仍把它们并入三档 License 模块 | `docs/PRODUCT-POSITIONING.md:81-87` vs `README.md:1186-1193` |
| ROADMAP 称 Flyway 21 个迁移；仓库实际有 50 个迁移文件，编号到 V51 | `ROADMAP.md:315`；`cloud-backend/src/main/resources/db/migration` |
| README 复核前同一节写 685 例、又写 684/684 | 已在本次改为 692/692（见 §5）；原基线可见 `git show c7d88f14:README.md` |
| README 号称“无人机智能操控系统”，产品文档已改称“中间件” | `README.md:1` vs `docs/PRODUCT-POSITIONING.md:29-40` |

这些不是文字美观问题：**销售、交付、授权、路线图同时指向不同产品定义**。应先做一份“当前口径”页，并让测试/文档门禁一起守。

---

## 2. 系统真实架构

### 2.1 模块与职责

| 模块 | 技术/规模 | 实际职责 | 真实边界 |
|---|---|---|---|
| `mavlink-core` | 纯 Java 17 | MAVLink v1/v2 帧、CRC、消息编解码、签名、UDP 传输 | 没有串口/TCP 传输；协议与官方向量有单测，不是飞控固件 |
| `orchestration-core` | 纯 Java 17 | 应急任务编排、覆盖规划、优先级/重规划 | 宿主集成端口多为空/默认关；不能称“全流程闭环” |
| `drone-sim` | 纯 Java 17 | 虚拟四轴、任务协议、状态机、遥测、故障/感知/编队/载荷模拟 | 仅软件模拟；真实气动/传感器/相机未验证 |
| `link-sim` | 纯 Java 17 | 延迟/抖动/Gilbert–Elliot 丢包/带宽/分区/损伤画像/一跳静态中继 | 路由模型不是帧级多跳 mesh；卫星画像不是实星 |
| `cloud-backend` | Spring Boot 3.5 / Java 17，656 个主源码 Java 文件 | UDP 网关、注册表、遥测/轨迹、REST、WebSocket、JWT/API Key/RBAC/租户、重组/日志/审计/监管 | 模块化单体；439 个端点、87 个 RestController；租户/授权仍有缺口 |
| `regulator-sim` | 纯 Java + JDK HttpServer | 模拟 CAAC UOM 平台 6 个 HTTP 端点与故障注入 | 并非真实 UOM 联调 |
| `sdk-java` / `sdk-python` | Java 11 / Python 3 | 第三方客户端 SDK | 仅覆盖部分域；不代表完整 gRPC/事件契约 |
| `gcs-web` | React 18 + Vite + MapLibre | 地面站：4 角色、46 视图、内联 2D/3D/图表/面板 | 无路由 SPA；大量面板为演示/模拟；前后端契约门禁通过，但 UX/状态竞态仍有问题 |

源码规模（实测）：1673 个 Java 文件（641 个测试文件），Java 主代码约 16.0 万行、测试约 13.0 万行；`gcs-web/src` 约 3.15 万行。数字不是质量证明，但说明这已不是“几页 demo”。

### 2.2 关键链路

```
drone-sim / 真机(SITL)
   │  MAVLink/UDP
   ▼
UdpGateway ── 解码/验签/限速/路由学习 ──▶ 遥测/命令事件
   │                                         │
   ▼                                         ▼
DeviceRegistry / TrackStore / Event  ◀── 业务服务（mission/dock/scheduling…）
   │                                         │
   ├── PostgreSQL / Flyway / JSONL ◀────────┘
   ├── WebSocket 1Hz 批量帧（按租户扇出）
   └── REST 439 端点（JWT/API Key/RBAC/TenantContext/License）
                         ▲
                         │ REST + WS
                    gcs-web / SDK
```

- 认证：Spring Security + 流令牌 + `TenantContext` + `RoleInterceptor`；但**授权决定分散在 Controller/Service**，这是后面多个越权面的根因。
- 数据：PostgreSQL 为主（50 个 Flyway 文件，含缺号，最新 V51）；全量遥测轨迹与 JSONL 回退；WebSocket 每秒批量推送而非 10–50Hz 原帧。
- 构建：Maven 8-module reactor（前 7 个 Java 模块）+ pnpm/npm 前端，不在同一构建系统；CI 33 个 job 覆盖单测/E2E/集成/PIT/安全扫描/镜像/部署门禁。

### 2.3 通信/延迟到底做了什么

**已做**：

- MAVLink v1/v2（含 CRC、16 字节签名）；UDP 发现；多机 sysid 路由；`link-sim` 的延迟、抖动、GE/随机丢包、令牌桶带宽、周期分区、7 种画像。
- 命令 ACK 固定超时/有限重试；遥测 WS 100ms 合并刷新（前端），后端 1Hz 批量帧；心跳与 watchdog 重连。

**没做/做不到**：

- 没有 RTT 自适应超时、应用层重传/乱序恢复、抖动缓冲、链路 backup 自动切换的端到端时延 SLA。
- 没有真实多跳帧级 Mesh；卫星链路（Starlink 等）是 link-sim 画像 / 占位适配器，不是实际卫星通信。
- 没有真实串口/TCP；真机接入须外部桥接成 UDP。

**结论**：“通讯延迟的解决”目前是**仿真里的损伤建模 + UI/逐段合并与有限重试**，不是可对外承诺的低时延/高可靠通信产品。真实网络指标必须等真机、现场和运营商/卫星链路测试。

---

## 3. 能力面结论（按用户关心的维度）

| 能力面 | 当前真实状态 | 结论 |
|---|---|---|
| 产品定位/原型 | 定位白皮书、能力地图、路线图、决策记录齐全；但多个口径互相冲突 | 定位方向正确；**对外口径未收敛** |
| UI/前端 | 4 角色、46 视图，首单 15 核心；关系型面板多，测试 708；核心面板可用 | 可用原型；真实飞行前仍有状态竞态、错误态、移动端问题 |
| 架构/后端 | 模块化单体 + 事件/网关/注册表；439 端点 | 架构选择合理（不过度微服务）；租户边界必须系统化 |
| 通信/MAVLink | 协议栈与签名自洽，有 KAT；无串口、无真实硬件 | 可作协议层资产；**不是飞控** |
| Mesh | link-sim 静态中继 + 路由表模型/部分路由协议；有多机 mesh 测试但仅软件 | 不是生产级自组网；帧级路由/转发未闭合 |
| 卫星/基站 | 适配器与画像/占位；SatRelay 仅上报，未接选择器 | T4 框架就绪，不能承诺 |
| 数据链路/延迟 | link-sim 损伤；重连/超时/有限重试；无 RTT/自适应 | 只适合做实验基线；现场验收要专用指标 |
| AI/自主 | 规则/经典 CV/投影真值；M11 建议默认开、执行默认关；M12 被动；M13 不控飞 | 定位克制是对的；避免无证据“全自动驾驶”叙述 |
| 编排/调度 | GA/4D 冲突等算法有单测；M9 默认关闭、四集成端口空；一键应急失败仍走 EXECUTING | **不能称闭环完成** |
| 数据存储 | PG + Flyway + JSONL；18 域有状态账；备份默认关；分区默认关；审计无 tenant_id | 有基础资产；离生产 RPO/RTO/多租户还差 |
| 测试 | Java 6642（本批后）、前端 708（本批后）；33 CI jobs；门禁多，且有自测 | 强项；但“required checks”/部署/真机是缺口 |
| CI/CD/部署 | Compose/Helm/K8s/monitoring/argo 都有；release workflow 有必败 bug（本轮修）；存在 NodePort/TLS、Alertmanager、Argo latest 等风险 | 文档丰富不等同生产就绪 |
| 文档 | 极大量、很诚实、有边界声明；但多处过期/自相矛盾 | 需要小、准、可机器校验的当前口径 |
| 商业/合规 | 定价/授权模块/合规上报/UOM/RID 代码在；真实 UOM 未验；计费 pending | 商业上仍需客户与合规外部输入 |

> 2026-12-28 收尾备注：本表为 2026-12-20 基线。后续变化：M9 四端口已接线（§16）、一键应急失败路径/选机已修（§11/§5.6）、审计已加 `tenant_id`（§5.1/#457）、分区 CronJob 已入 Helm（默认关）、备份恢复已有 21.6 GiB 合成演练（§5.5/#477）、必过检查 41 项（§15）、Mesh 载荷转发已落地（§5.2/#470/#475）；其余以 §18 为准。

---

## 4. 值得保留与放大的优点

1. **边界诚实**：`README.md` “已知边界”长达数百行，明确写“未与真机联调”“模拟值不是物理模型”“未验证”。这种文档文化应保留。
2. **协议与状态机测试密度高**：MAVLink CRC/签名的官方向量、状态机/租户/并发测试、18 个状态域、前端契约与 E2E 门禁。
3. **可无硬件复现**：`drone-sim` + `link-sim` + `regulator-sim` 使大多数链路/监管/编排实验可在一台机器重现，这是很强的研发资产。
4. **确定性核心**：`orchestration-core` 与仿真/云解耦，算法可用单测钉住；这比把逻辑埋在 Controller 里更可维护。
5. **工程自省**：仓库有自己的“坑记录”“门禁自测”“变异测试”“文档计数门禁”，能看见并修正自己的漂移。

---

## 5. 主要风险与证据（按优先级）

> 标记 **[本轮已修]** 的条目在 §6 有改动与验证；其余是**未修复**的存量风险，不是本轮引入。各条后续状态随批次同步（§9–§17）；2026-12-28 最终状态见 §18 收尾总表。

### 5.1 安全与多租户边界（最高优先级）

| 级别 | 发现 | 证据 | 状态 |
|---|---|---|---|
| Critical | 模拟器完全忽略 `target_system/target_component`；UDP 网关未学到路由时向所有已知地址泛发；一帧 ARM/RTL 会被全部模拟机一起执行 | `VirtualDrone.java` 的帧分发（修复前）；`UdpGateway.java:484-500` 的 `sendUnrouted` | **本轮已修模拟器寻址过滤**；网关泛发保留但接收方现在像真实固件一样只接目标帧 |
| High | 租户 ADMIN 可改全局 MAVLink 签名密钥（只校验 ADMIN，不校验全局租户上下文） | `MavlinkSigningKeyController.java` 的 list/rotate/provisioning 端点 | **后续 P0 已修**：非全局上下文读写一律 403（含 list/provisioning）；已加回归用例 |
| High | 监管 verify/activate/cancel/status 按全局 sysid 状态，无租户可见性校验；租户 OPERATOR 可操作别家机 | `RegulatorController.java:77-115,237-262` | **后续 P0 已修**：注入 DeviceRegistry，写/详情先 requireVisible（404），状态列表按租户过滤；已加 2 个用例 |
| High | 审计日志只有 ADMIN 角色门，没有租户过滤；`audit_log` 表无 `tenant_id`；租户 ADMIN 可读全平台账号/IP/操作 | `AuditController.java:62-74`、`AuditService.java:172-180`、V21 schema | **后续 P0 已修（fail-closed）**：非全局上下文 403，租户 ADMIN 不再能读全表/校验链；`audit_log` 仍无 `tenant_id`，行级租户拆分未做。**2026-12-23 已补**（#457）：V52 给 `audit_log` 加 `tenant_id` + `(tenant_id,id)` 索引，租户 ADMIN 按租户作用域读；哈希链不含 tenant（历史行 NULL，新列不受哈希保护） |
| High | API Key 的 `scopes`/`sysid` 字段只入上下文，未在授权决定中强制；设备 Key 可被当同租户 OPERATOR 使用 | `ApiKeyFilter.java:124-133`、`RoleInterceptor.java:131-138` | **后续 P0 已修**：scopes 在 `RoleInterceptor` 强制（role 之上的限制：空/`[]`/`*` 为历史 role-only；`read`、`write`、`drone:*`、`mission:write`、`ingest`；未知 scope 签发 400、已有未知 scope 403 fail-closed）；设备 Key 的 `sysid` 在 `DeviceRegistry.get/all` 可见性强制。历史自由文本 scopes 的 key 需迁移 |
| High | `/edge/tasks`、`/fusion/{id}`、`/twin/state` 直接读全局内存表；`POST /edge/results` 可写任意 sysid | `EdgeCoordinationController.java:21-36`、`TwinController.java:30-44`、`EdgeCoordinationService.java:13,32-38` | **后续 P0 已修**：读写统一按 DeviceRegistry 的租户可见性过滤；外租户读写 404/空；已加 Edge/Twin 用例 |
| High | `resolveTarget(0)` 在租户内无在线机时回落到部署级 defaultTargetSysid；`joystick` 又未做 `require(sysid)` | `DroneCommandService.java` `resolveTarget(0)`；`DroneController.java:130-152` | **本轮已修租户回落路径并补 `joystick require(sysid)`**；租户审计要求对所有 sysid 入口统一访问校验，仍建议后续抽公共 guard |
| Medium | `PUT /users/{id}` 复用创建 DTO 的 `@NotBlank` 全字段，无法只禁用/改角色；直调 Controller 单测漏过 MVC 校验 | `UserRequest.java:16-25`、`UserController.java:177-180` | **已修（2026-12-22）**：新增 `UserUpdateRequest` 局部更新 DTO（四字段全可选、`enabled` 无默认值），PUT 改用它；`UserUpdateRequestMvcTest` 8 例覆盖 HTTP 层校验（前端 payload 无 username 不再 400） |
| Medium | 审批状态落库异常被 WARN 吞，接口仍 200；重启以 DB 旧状态水合，可能丢批准或重复自动命令 | `ApprovalService.java:413-431,710-719` | **已修（2026-12-23）**：写穿失败记 ERROR 并计数；`create` 失败撤掉内存单返回 null（不留幽灵审批）；`approve`/`reject` 失败回滚内存状态并返回 `PERSIST_FAILED` → 控制器 503，不再假装 200 |

**判断**：单靠“RBAC=ADMIN/OPERATOR/OBSERVER”不足以叫多租户安全。需要把“当前租户/当前设备可达性”变成服务层强制的统一 guard，并用 `dev-mode=false` 的链级测试覆盖每个 sysid/写接口。

### 5.2 多机/通信/安全正确性

- **Mesh 路由并不转发载荷**：`MeshRouter.sendTo` 只返 SENT，`forwardFrame` 空转，丢弃 dest；RREP/拓扑恒发组播地址（`MeshRouter.java` 相关方法、`UdpTransportAdapter.java`）。现有测试只证明路由表/SENT，不证明双跳载荷到达。**2026-12-26 已修**：云端 `MESH_PAYLOAD`(30066) 逐目的地转发 + `POST /api/v1/mesh/payload`（#470）；无人机侧按路由逐跳转发（#475）。
- **LoRa 重组只按 8-bit frameId，无 sender id**（`LoRaTransport.java`）——广播信道两节点同号会混片。**2026-12-25 已修**：分片头由 3 字节扩为 4 字节（`senderId|frameId|total|fragIndex`），`LoRaTransport.fragment/reassemble` 与 `LoRaMavlinkTransport` 均按 senderId 区分发送方，重组缓冲 key=(senderId<<8)|frameId；两个 `LoRaTransportAdapter` 同步线格式并校验 senderId。新增/更新用例覆盖两发送方首帧同 frameId 不混片。
- **签名 timeStamp 非原子**（`MavlinkSigner.java`）心跳/REST/NTRIP 并发可得到相同/回退时间戳，重放校验可能拒绝合法帧。**已修（2026-12-23）**：`nextTimestamp` 改 `ConcurrentHashMap.compute` 原子取号；新增 8 线程 × 400 次并发用例断言无重复、无回退。
- **NTRIP 重连不关闭旧连接**、**PendingAcks 同一 pending 挂两个 key 导致泄漏**（`NtripRtcmForwarder.java`、`PendingAcks.java`）。**已修（2026-12-23）**：NTRIP 重连/关停都在 finally 关闭旧 client（`close()` 先关连接再 interrupt，避免阻塞读等 30s 超时）；`PendingAcks.offer` 满足后 `removeEverywhere` 摘掉另一个 key 下的影子等待者，`discard` 顺带清理空 key。
- **延迟**：没有 RTT 自适应、乱序/抖动缓冲；`link-sim` 的排队计时是墙钟，存在自引延迟；应用层仅固定重试。**未修**。
- **真机**：没有真实 PX4/ArduPilot 飞控、串口、QGC/SiK、真实 caster、多跳 mesh 或卫星。`README`/`capability-map` 已自认，但销售/路线图文案容易越界。

### 5.3 前端/会话/体验

本轮已修复：

- 登录/刷新响应缺 `role/tenantId` → 登录后管理员变成“观察者”、管理菜单不可见（`AuthController.java` + `LoginPanel.jsx`）。
- 登录 401 被全局当作“会话过期”清会话/广播事件，真实错误被覆盖；现 `login/refresh` 的 401 仅抛错并显示“用户名或密码错误”。
- `refreshToken` 定义了从未调用：一小时到期即被踢；现按 `expiresIn` 保存绝对到期时刻，距过期 <60s 时单飞刷新并更新 role/tenant；网络 5xx/超时不会误踢。
- 未登录时仍挂载 `useDrones/useWebSocket` 导致预登录轮询、401 事件、登录后最长 30s 才恢复；现 `App` 认证门后才有数据 hooks。
- 切机竞态：旧机慢响应覆盖新机遥测（`useDrones.loadTelemetry`）；现在请求序号 + 换机立即清空旧数据。
- 链路质量曲线切换选机时历史不重置，A 机数据混入 B 机（`LinkQualityPanel.jsx`）；现在切换即清空历史。

仍未修：

- 多个核心面板绕过统一 `jsonFetch` 裸用 fetch，缺 401/超时/取消/加载态（OpsReport、CvEval、Roc、Rid、RouteTemplate、Sensing 等）。
- `WeatherLayerPanel` 是自绘 canvas，硬编码深圳坐标+取模，不是地图上的真实地理投影；移动端侧栏按钮仅在 control 分支有效，其他视图死按钮。
- UI E2E/axe 覆盖面窄；UI Audit 脚本会吞掉 `gotoView` 失败并测上一视图（`gcs-web/scripts/ui-audit.mjs:113-116`）。
- 文档与默认值不一致：workbench IA 说首次默认调度，代码 `useUI.js` 默认 control→pilot；README 850+ 行仍有旧口径（已修计数，不等于全部文档已对齐）。

（2026-12-28 复核：裸 `fetch` 只剩 `RocPanel.jsx`、`SensingPanel.jsx`，其余已走 `api.js`；`WeatherLayerPanel` 已改走 `api.getEnvStatus/getEnvAlerts`、无硬编码坐标（仍 canvas 自绘）；`ui-audit.mjs:113-115` 仍 try/catch 吞 `gotoView` 失败；`useUI.js:81-83` 默认仍是 `control`，与 IA「默认调度」不一致；移动端侧栏未复核。）

### 5.4 发布 / 部署 / 可观测性

| 发现 | 证据 | 状态 |
|---|---|---|
| `release.yml` 把 `github.ref_name`（vX.Y.Z）直接传给只接受 `X.Y.Z` 的 `set-release-version.py`；tag 发布第一步必败 | `.github/workflows/release.yml:43-44` 原值；`scripts/set-release-version.py:180` | **本轮已修**：`TAG_VERSION="${TAG#v}"`；`check-release-config.py` 自测钉住 |
| release 构建用 `-DskipTests`，tag 与 CI 并行跑、不等待 CI 结论 | `release.yml:93,149`（改后行号可能偏移） | **后续 P0 已修门控**：新增 `verify-ci` job 轮询同一 SHA 的 CI workflow 成功；`release` `needs: verify-ci`；CI 失败/超时拒绝发布（`-DskipTests` 仍保留，由同 SHA CI 提供测试证据） |
| `existingSecret` 只被 Deployment 使用，备份/分区 CronJob 与内置 PG 引用 chart 自己的 `*-secret`；external secret 模式下该对象不存在 | `_helpers.tpl`、`deployment.yaml`、`backup-cronjob.yaml`、`flight-log-partitions-cronjob.yaml`、`postgres.yaml`（基线） | **本轮已修**：统一 `nexussky.secretName` helper，探针改为断言无残留 |
| 默认 NodePort 30080 直接暴露 gcs-web/nginx，绕开 Ingress TLS；生产默认风险 | `values.yaml:160-161`、`service.yaml:58-69`、`ingress.yaml:14-31` | **后续 P0 已修**：Helm values 与 `deploy/k8s/gcs-web.yaml` 默认改 ClusterIP，走 Ingress TLS；NodePort 需显式 opt-in |
| Alertmanager receiver 无 webhook/email；Prometheus/Grafana/Loki 绑定 0.0.0.0；Grafana 默认 admin/nexussky | `deploy/monitoring/alertmanager.yml:18-20` 等 | **后续 P0 已修（监控）**：默认 receiver 指向同 compose 的 alert-sink（JSONL 落盘）；Prometheus/AM/Grafana/Loki 端口只绑 127.0.0.1；Grafana 默认口令移除，必须显式 `GRAFANA_ADMIN_PASSWORD`。生产仍应接真实值班平台。 |
| Argo Rollouts 用 `:latest + IfNotPresent`，与 Helm 模板的 latest→Always 相反 | `deploy/argo-rollouts/cloud-backend-rollout.yaml:62-65` | **后续 P0 已修**：rollout 固定为 GHCR manifest digest（2026-12-20 查询 latest 的 digest），不再用可变 latest + 缓存；升级须显式改 digest。Helm/K8s 静态清单的 latest 属后续批量发布改造 |
| master required checks（38）漏 `orchestration-core` 与 `e2e-dock-mqtt`；红色仍可合并 | branch protection 只读 API + `ci.yml` | **已修（2026-12-23）**：required status checks 38 → **40**，补 `Java orchestration-core` 与 `E2E dock MQTT (真 broker + 真后端 transport=mqtt + 设备侧对端)`；历史 6 次 CI 运行两 job 6/6 通过（分支保护 API 变更，无代码 diff）。**再修（2026-12-26）**：复核全部 44 个 CI check，真正漏配的只剩 `PR Title Check`，已补入 → **41** 个 context（`Trivy` 是 `Security Scan` job 内的 step、`CodeQL` 是两个 `CodeQL Analysis` job 的伞形名，均已在保护内；`Warm Maven Cache` 故意非必过）；同时新增 `docs/release-runbook.md`（pre-flight/门禁/CI 职责/三镜像标签/镜像固定/SDK 发布/回滚）。 |
| `check-release-config.py` 只验存在性，不验 tag 前缀/先测试后发布 | 本次已补 tag 前缀；其余未补 | **部分修复** |

### 5.5 存储 / 合规 / 运营

- `flight_log` 失败只入队或写 JSONL，DB 恢复后**没有自动回写**；容量文档却写“恢复后按 seq 幂等补写”（`FlightLogService.java:161-168,200-207,463-505`、`docs/capacity-planning.md:129`）。**2026-12-23 已修**（#457）：`FlightLogReplayJob`（默认每 60s）调 `FlightLogService.replayPendingJsonl()`，按 V42 `(tenant_id,sysid,seq)` 唯一索引与 `.replay-state.json` 幂等回补。
- 分区默认关；切分区后漏建月分区会使整批写库失败并降级 JSONL，而写入接口仍可能 200；V51 索引非并发，切换须手工 `CONCURRENTLY`。**2026-12-23 部分已修**（#457）：`FlightLogService.java:244-270` 识别 `no partition of relation` → `reason="no-partition"` 告警；Helm 新增 `flight-log-partitions-cronjob.yaml` 每日 `ensure_flight_log_partitions(lookahead)`（仅 `database.partitioning.enabled=true`，默认仍 false）；分区切换仍需维护窗口，V51 索引仍手工 `CONCURRENTLY`。
- 审计日志 `audit_log` 无 tenant、无分区，保留默认 0（永久）；多租户读面已在 §5.1。**2026-12-23 部分已修**（#457）：V52 增 `tenant_id` 与 `(tenant_id,id)` 索引（哈希链不含 tenant）；分区与保留策略仍未做。
- 备份 `backup.enabled=false` 默认；`docs/deployment-guide.md` 写每日全备/RPO≈24h/RTO<1h/季度演练，而 rollback runbook 写“无备份窗口、无 PITR、待演练”。**后续 P0 部分已修**：Helm 内置 PG 的备份默认改 `true`（仅 `builtin.enabled=true` 渲染；外部 PG 仍归平台），并统一口径为“RPO≈24h / RTO<1h 是目标、不是实测；无 PITR、生产体量待演练”。**生产恢复演练仍未完成**，不得承诺 RTO/RPO。**2026-12-27**：合成 21.6 GiB / 97.2M 行（生产完整索引集）演练通过（dump 7.2 min / restore 38.6 min / 校验一致，#477；见 `docs/capacity-planning.md` §6、`docs/rollback-runbook.md` §6）；仍为合成库机制值，生产体量未测，PITR 未配置。
- `maxApiCallsPerDay` 为进程内计数，重启归零、多副本各算一份；不能当账单/计费凭证（`LicenseQuota.java`）。**未修**。
- 计量/定价有面板与台账，但**计费本体（定价/发票）pending**（`docs/stage-facts.json:126-135`）。
- 备份/恢复、PITR、多实例调度锁（用于 CronJob/冷归档）等生产能力没有实测证据。**2026-12-27 部分已补**：备份/恢复已有 2.25 GB 与 21.6 GiB 两档合成演练（#477）；PITR、多实例调度锁、生产体量 RTO 仍没有。

### 5.6 AI/编排/调度（“别被演示骗了”）

- **M9 应急编排**：引擎默认 `false`（`application.properties:266`）；开启后 `EmergencyOrchEngineService` 的四个集成端口仍为 null，位置审批/载荷日志不闭环；所以“全流程闭环”不能成立。**2026-12-26 已修四端口**（#471，§16：`EmergencyOrchEngineService` 7 参构造器注入 Cloud*Integration；`engine-enabled` 仍默认 false，数据源为仿真遥测快照）；位置审批/载荷日志与真机链路仍不闭环（真机按用户要求不做）。
- **一键应急响应**：`autoDeploy` 不查在线/租户就造 1..N 架次；编排返回 -1 仍进入 EXECUTING 并记“plan -1 started”（`OneClickEmergencyResponse.java:79-90,119-124,148-158`）。**2026-12-22 已修**：编排启动失败现进入 FAILED 终态、不再进入 EXECUTING 或记录“plan -1 started”；`autoDeploy` 改为只取 `DeviceRegistry.all()` 中当前租户可见的在线设备，按 sysid 取前预设数量；无在线可见设备转 FAILED 并记录原因、不启动编排，少于预设时按实际可用数量降级部署并记录降级。**2026-12-25 已修**：选机改为「电量 ≥20%（未知电量不排除）→ 距事发点距离 → 电量降序 → sysid」，位置未知（NaN）排最后；全部低于门限时按电量降序降级使用。新增 4 例。
- **调度重试 bug**：`failTask` 后 `retryTask→assignTask` 命中旧幂等记录直接返回，不入队也不下发，但返回 true；单派/greedy 不筛 online，能力分恒 50（`TaskAssignmentService.java:154-179,517-547,675-725`）。**2026-12-22 部分已修**：`retryTask` 仅接受失败任务，显式移除旧分配后重新分配并重新入队/发布，失败时恢复旧记录且不消耗次数。**2026-12-23 已修剩余**：`assignTask`/`assignTasks`（GA 与贪心）统一跳过 `online=false`，无在线机返回失败“无在线无人机”；`scoreDrone` 能力分改用 `capabilityMatch(d, req)`（按任务类型电量门槛 + 当前负载，离线为 0）。
- **M11 自适应圆弧**：切线 clamp 后仍用原 R 定心采样，短边圆弧可能不闭合（`AdaptivePathStrategy.java:430-435,460-501`）；执行默认关闭，属 advisory/测试 harness，不在主链。**已修（2026-12-23）**：切线被 clamp 时按 `R_eff = t / tan(θ/2)` 反推有效半径定心与采样，起止切点都落在两段直线上；新增 5m 短边 + R=10m 用例。
- **CV 评测/外源**：greedy 按 5m+truth cap、重复贴 A 会多计 TP；外源失败返空仍记 external，与“回退 truth”不符（`CvEvalService.java:112-124,247-263`、`ExternalVisionSource.java:76-95`）。**2026-12-23 部分已修**：`ExternalVisionSource.detectChecked()` 区分调用失败与成功零检出，`CaptureService.detectFromExternal` 在 JPEG 拉取失败 / 非 200 / 响应整体非法时真正回退 `ProjectionVisionSource` 并标 `truth(fallback)`（旧实现内部吞异常返空，catch 永不触发）；推理成功零检出仍记 `external`。**2026-12-25 已修**：`CvEvalService.KindDist` 增可选 `truthId`，`greedy` 按真值 id 占位（同一真值只计 1 TP，其余重复命中记 FP）；`CaptureService.recordEval` 对带 id 的检出直接用 id、无 id 的（pixels/external）按位置取帧内最近真值 id。详见 §14。
- **DroneLock** 仅内存 Map、`isLocked` 无业务调用、不下发禁飞命令，报锁定成功却不禁飞（`DroneLockService.java:30-74`）；**语音对讲**只拼文本记历史、回 SENT 未下发（`VoiceIntercomService.java:128-153`）；**通信质量**里存在随机数造值路径（`LinkQualityMonitor.java:57-98`）。这些“界面有回执 ≠ 动作发生”应列为对外口径一级风险。**2026-12-22 部分已修**：DroneLock 现在按动作真实下发 DISARM/NAV_LAND/RTL，只有飞控 ACCEPTED ACK 后才记锁，离线或失败返回 400 且不记锁；`DroneCommandService` 在锁定期拒绝出站命令，解锁后放行。语音对讲没有真实音频/TTS 下行通道，改为明确 fail-closed：状态 UNSUPPORTED、POST 返回 501、不写历史、不返回 SENT。**2026-12-23 部分已修**：`LinkQuality` 增加 `simulated` 来源标记，`LinkQualityMonitor` 产出一律 `simulated=true`，`/comm-adapt/quality*` 返回 `simulated`/`dataSource` 字段——随机占位值不再冒充实测。**2026-12-27 部分已修**：真实链路指标采集已接设备遥测（mesh 邻居表实测 RSSI、卫星状态实测延迟/带宽，逐字段记 `measuredFields`，30s 新鲜窗口过期回退占位；评分只对实测指标归一化），蜂窝链路仍无逐机遥测帧、继续占位，见 §17。

---

## 6. 本轮已实施的改进（范围 & 验证）

> 所有改动在隔离工作树。没有改主工作树的 13 个未提交日志，也没有改其他人的 DTO 批量分支。

| # | 改动 | 关键文件 | 验证 |
|---|---|---|---|
| 1 | 登录/刷新响应增加 `role`/`tenantId`（DB 与内存分支）；前端登录用服务端 role，保存 `expiresIn`，按状态码翻译 401/403/429 | `cloud-backend/.../security/AuthController.java`、`gcs-web/src/components/LoginPanel.jsx`、`docs/api-reference.md` | 后端 `AuthControllerTest`（扩展既有断言）；前端 `loginSession.test.jsx` 2 例；`appAuthGate` 1 例 |
| 2 | 认证续期：`jsonFetch` 先解析 body 再处理 401；登录/刷新 401 不广播会话过期；距过期 <60s 单飞调用 `/auth/refresh`，更新 token/expiry/role | `gcs-web/src/api.js`、`gcs-web/test/auth401.test.js`、`src/api.test.js` | `auth401.test.js` 4/4（含 2 个新用例，分批跑过） |
| 3 | 认证门：未登录不挂载数据 hooks；换机清旧遥测 + 请求序号，链路质量历史按选机重置 | `gcs-web/src/App.jsx`、`hooks/useDrones.js`、`components/LinkQualityPanel.jsx`、`test/useDronesTelemetryRace.test.jsx` | `useDronesTelemetryRace` 2 例；`appAuthGate`；静态核对 `LinkQualityPanel`（无独立新增用例） |
| 4 | 多租户默认目标：租户上下文且本租户无在线机时，`sysid=0` 不再回落默认 sysid，抛 `CommandException("no online drone in current tenant")` | `cloud-backend/.../DroneCommandService.java`、`DroneCommandServiceTest` | 扩展既有 `manualControl_unknownSysid_throwsCommandException` 断言，含 `TenantContext=7` 分支 |
| 5 | 模拟器目标寻址过滤：`COMMAND_LONG/COMMAND_INT/MANUAL_CONTROL/MISSION_*` 校验 `target_system` 与 `target_component`；0 为广播 | `drone-sim/.../VirtualDrone.java`、`NexusCommandDispatchTest.java` | `NexusCommandDispatchTest` 2/2；新增 1 例“错 sysid 的 ARM 被忽略、正确 sysid 被接受” |
| 6 | 发布脚本：release tag 先去掉 `v` 再调用版本脚本；配置门禁自测阻止回退 | `.github/workflows/release.yml`、`scripts/check-release-config.py` | `check-release-config.py --self-test` 与 check（见验证记录） |
| 7 | Helm `existingSecret`：统一 Secret 名 helper，Deployment/备份 CronJob/分区 CronJob/内置 PG 全部使用外部 Secret；门禁断言无旧引用 | `deploy/helm/nexussky/templates/_helpers.tpl` 等 4 个模板、`scripts/check-deploy-secrets.sh` | Helm 渲染/门禁（见验证记录） |
| 8 | 文档与测试计数：`README`/`ROADMAP`/10 篇当前口径文档同步本轮计数；新增本复核报告（docs 61→62）；更新 API 合同 | `README.md`、`ROADMAP.md`、`docs/*.md`、`docs/project-review-2026-12-20.md` | `check-test-count-docs.py`（在完整测试产物下）、`check-doc-counts.py`、`check-repo-hygiene.py` |

**测试增量**：复核基线 Java 6585 → #443 后 6595 → 本分支 +17 → 6612 → 2026-12-21 再 rebase #444（+11）、#445（+6）、#447（+8）与 #449（+5）→ 合并后 **6642**（cloud-backend 最终 4365）；前端 685→**708**（+23，#445 新增 16 例 + 本分支 7 例，测试文件 55→62）。未改任何 e2e 断言。

### 验证记录（本轮）

- `NexusCommandDispatchTest`：**2 tests, 0 failures**（Windows-native Maven，`target/` 真产物）。
- cloud-backend 定向：`DroneCommandServiceTest` 5/5 + `AuthControllerTest` 20/20 = **25/25，0 failures**（Maven reactor `BUILD SUCCESS`）。
- drone-sim 全模块（连带 mavlink/orchestration/link-sim）：**1375 tests，首次 1374 通过 / 1 失败**。失败是旧夹具 `GripperActuatorWiringTest` 把命令的 `targetComponent` 填成 `GCS_COMP=190`（真实固件只接受自动驾驶仪组件 1），不是生产回退；把 3 个旧任务上传夹具与它改为协议正确的 target 后，相关 4 个类 **12/12 通过**（`GripperActuatorWiringTest` 6、`MissionUploadAckTargetTest` 2、`MissionUploadSessionTest` 2、`NexusCommandDispatchTest` 2）。其余 1374 个用例在首次全模块运行中已通过。
- Vitest 定向：`auth401.test.js` 4/4；`loginSession` 2/2；`appAuthGate` 1/1；`useDronesTelemetryRace` 2/2（合计 9/9，分两批执行）。
- ESLint（只跑本轮改动的 10 个 JS/JSX/test 文件）：通过，无输出。
- Python 门禁：`check-release-config.py --self-test`（self-check OK）、`check-release-config.py`（通过）、`check-doc-counts.py`（通过，docs 62 与 README 一致）、`check-repo-hygiene.py`（通过，CHANGELOG 360 节）、`check-positioning-facts.py`（通过）。
- Helm：`bash scripts/check-deploy-secrets.sh`（Git for Windows + helm v3.14.0）**全项通过**，包括新增的 I existingSecret 断言“所有消费方都引用外部名称”；helm lint 通过。
- **后续已补全量（2026-12-21）**：Windows JDK 17 的 Maven 全 reactor 复跑：**6642 tests，0 failures，0 errors，0 skipped（829 个测试类）**；`gcs-web` 全量 Vitest：**708 tests，0 failures（62 个文件）**。`check-test-count-docs.py` 用本地 surefire 报告与 Vitest JSON 核对通过。首跑暴露并修复 3 个 regulator 上下文 bean 测试和 1 个 abort 单测（见 §9 末）。**仍未完成**：Playwright 全量、真机、生产渗透；本轮 change 尚未 push 触发 CI（GitHub Actions 基线 master run 改前是绿色）。

---

## 7. 下一步建议（按“减风险”排序，不按功能愿望）

### P0 — 进入任何真实试点前（1–2 周，必须）

1. **统一租户/设备访问守卫**：对 `sysid` 入口做同一套 `requireVisibleDevice()`；把 MavlinkSigningKey、Regulator、Audit、Edge/Twin、API Key scope/sysid 纳入；每个写接口加 `dev-mode=false` 的跨租户链式测试（不能只直调 Controller）。
2. **审计/计费/密钥全局操作最小权限**：在 audit_log 加 `tenant_id`（迁移+回填+查询下推）前，先 fail-closed 为仅全局管理员；签名密钥轮换只允许全局管理员；禁止租户 Admin 读全表。
3. **发布/部署前检**：给 release.yml 增加“CI 成功后才发布/或同工作流内先跑测试”；Argo 改 digest/固定 tag；NodePort 默认关闭或仅 ClusterIP+Ingress TLS；接 Alertmanager 真 receiver；备份默认打开并把 RPO/RTO 实测写回 runbook。
4. **口径收敛**：把“两卖点+三支撑”“首单=能源巡检”“冻结清单”“T1=0”“M9 不全流程闭环”“prod 签名 permissive”写入唯一状态页；清理 ROADMAP/README/License 档位冲突。

### P1 — 真机试点同期

5. 先跑一次“真实 PX4/ArduPilot（SITL→真机）+ 双机 + 遮挡/断链→自愈”T1 演练；没有 T1 不把 Mesh/应急/多机写成已交付。
6. 修 Mesh 真正转发/单播 RREP、LoRa sender id、签名 timestamp 原子性、NTRIP/重连和 PendingAcks 清理；给双跳端到端载荷测试。
7. 修 M9 失败路径、OneClick 假成功、调度 retry/离线过滤、M11 圆弧；把“一键应急”状态机加可验收的事后对账。
8. 存储：flight_log 回写/补写对账；分区开关与缺分区告警；审计保留；备份恢复演练；多实例 leader lock。

> 2026-12-28 收尾：以上 P0/P1 中可在仓库内落地的项已全部处理或标注（见 §9–§18）；仍未闭合只剩生产体量 RTO/PITR/多实例锁、真实值班平台、蜂窝逐机遥测帧与真机 T1（前端 UX 小项已于 2027-01-01 #502 收口）。

### P2 — 试点后按客户价值

9. 前端真实 UX：统一 API 错误/取消/加载；修天气地理投影与移动端侧栏；扩大 axe/Playwright 覆盖。
10. 体验与交付：只要客户愿意付费，再投入机巢/ONVIF/SDK/私有化；冻结项不与首单争资源。

### 明确不要做

- 不要在未修 P0 权限/发布问题前新增面板/新 AI 算法/新行业包；
- 不要把 `drone-sim` 的测试通过说成“飞控已完成”；
- 不要用旧计数/旧口径的文档去支撑对客承诺。

---

## 8. 结论

**值得保留和继续投入的资产**：MAVLink 协议栈、确定性仿真、解耦的编排内核、细粒度测试与 CI 门禁、清晰的边界文档。

**当前不能对外承诺的**：真机交付、生产级 Mesh/卫星、全流程应急闭环、计费/发票、真实 UOM/ONVIF/机巢联调、生产级多租户隔离、K8s 生产 RTO/RPO。

**建议决策**：把它当作“可验证的中间件 PoC + 一个强工程基座”，而不是可销售成品；下一笔预算应优先买 **租户安全 + 真机试点 + 发布/备份闭环**，而不是继续堆功能。本轮已经为安全/会话/发布/Helm 的六个具体缺口补上测试和修复，这是最小但必要的一步。

---

## 9. 后续 P0 批次（2026-12-20 同日追加）

分支已 rebase 到 `origin/master` `85ae7dd4` 后继续做了第二批；2026-12-21 再 rebase 到 `3735f875`（#444/#445/#447/#449）并复跑全量（上述 §5 的状态列已同步更新）。本批为“权限与发布门控”的增量上下文：

- **签名密钥全局面**：`MavlinkSigningKeyController` 的 list/rotate/provisioning 非全局上下文 403；测试 `tenantScopedAdminCannotAccessGlobalSigningSurface`。
- **监管**：`RegulatorController` 写与详情以设备可见性校验，租户外 404；状态列表按可见设备过滤；不对外租户 sysid 初始化状态/调上报；新增租户写拦截与列表过滤 2 例。
- **审计**：`AuditController` `/logs`、`/verify` 非全局 403（新增 `ApiExceptionHandler.ForbiddenException`）；租户 ADMIN 不再能读全平台审计。**尚未**给 `audit_log` 加 `tenant_id`/行级隔离。
- **Edge/Twin**：`EdgeCoordinationController` 的 submit/all/fusion、`TwinController` 的 state/predict/compare 按 `DeviceRegistry` 租户可见性过滤；新增 3 例。
- **设备 Key sysid + API Key scopes**：`DeviceRegistry.isVisibleTo` 增加 `ApiKeyContext.getSysid()` 约束，设备 Key 在设备可见性上只看得到绑定的一台机（同租户其他机也不可见，新增 1 例）。`RoleInterceptor` 在 role 之后强制 scope：空/`[]`/`*` 保留 role-only 历史语义，`read`/`write`、`drone:*`、`mission:write`、`ingest` 按方法+路径限制，未知 scope 一律 fail-closed；`ApiKeyController` 在签发时拒绝未知 scope（已存在未知 scope 的 key 会 403，需要重建）。新增 `ApiKeyScopePolicyTest` 4、`RoleInterceptorTest` 1、`ApiKeyControllerDeviceKeyTest` 1 例。
- **joystick**：补 `require(sysid)`，与同控制器其它命令端点同口径。
- **发布**：`release.yml` 新增 `verify-ci` job 轮询同 commit 的 `ci.yml` 运行，`release` `needs: verify-ci`；无成功结论/失败/超时拒绝发布。发布构建仍 `-DskipTests`。
- **NodePort**：Helm values 与 `deploy/k8s/gcs-web.yaml` 的 gcs-web Service 默认改 `ClusterIP`（经 Ingress TLS）；NodePort 成为显式 opt-in。
- **监控默认收敛**：`deploy/monitoring` 的 Alertmanager 默认 webhook 指向 compose 内 `alert-sink`（`alert-sink.py`，落盘 JSONL，不再只停留在 AM UI）；Prometheus/Alertmanager/Grafana/Loki 的发布端口全部绑 `127.0.0.1`；Grafana 默认口令移除（`GRAFANA_ADMIN_PASSWORD` 必填）。告警通知接入真实值班平台仍是生产前置项。
- **Argo rollout 镜像**：`deploy/argo-rollouts/cloud-backend-rollout.yaml` 的 `:latest` 改为 2026-12-20 GHCR 当前 manifest digest（`sha256:d4d165…`），消除可变标签 + `IfNotPresent` 缓存旧镜像的不可复现发布；升级时必须显式改 digest。

**本批验证**：

- 第一批定向 8 个测试类（含 Spring 上下文测试）：**100 tests, 0 failures**（`DroneControllerTest` 35、`AuditControllerTest` 6、`EdgeCoordinationControllerTest` 4、`EdgeCoordinationControllerTenantTest` 2、`MavlinkSigningKeyControllerTest` 21、`RegulatorControllerTest` 27、`TwinControllerTenantTest` 1、`TwinControllerTest` 4）。
- 后续补的 `DeviceRegistryTenantIsolationTest`：**8 tests, 0 failures**（含新 sysid 绑定例）；编译含全部本批 main/test 改动。
- API Key scopes 定向 8 个测试类：**106 tests, 0 failures**（`ApiKeyAuthContractTest` 4、`ApiKeyControllerDeviceKeyTest` 23、`ApiKeyFilterCachedTest` 9、`ApiKeyScopePolicyTest` 4、`AuthControllerTest` 20、`RoleInterceptorTest` 26、`StreamTokenFilterTest` 13、`TenantScopeResolutionTest` 7）；覆盖 `ingest` 只放四条摄取腿、read/write 分流、drone:/mission: 路径、未知 scope fail-closed 及签发 400。
- `HttpAuthChainTest`（dev-mode=false + rbac-enabled=true 完整链）：**20 tests, 0 failures**，新增 2 例：①租户 ADMIN 读审计 403、全局 ADMIN 读审计 200、租户 ADMIN 轮换签名密钥 403；②regulator verify/status 与 edge/twin 读按设备租户隔离，外租户 404/空，并有本租户正向对照。
- **本地全量回归（2026-12-21）**：Maven 全 reactor **6642/6642**（cloud-backend 4365，829 个测试类）；Vitest **708/708**（62 个文件）。首跑发现并修复：`RegulatorController` 的 `DeviceRegistry` 改 `@Autowired(required=false)` 字段注入（无 registry 的 regulator 切片上下文 `NoopReportSinkProfileTest` 3 例此前启动失败）；`apiErrorSignal.test.js` 的已取消 mock 按浏览器语义在 signal 已 aborted 时立即拒绝（`await ensureFreshToken` 让出微任务后，取消可能发生在 fetch 开始前）。测试计数未变。
- 测试数量：rebase 到 #444/#445/#447/#449 后 cloud-backend 4365，Java 总 **6642**；前端 **708**。
- 本批 `check-release-config.py`、`check-doc-counts.py`、`check-repo-hygiene.py`、`check-positioning-facts.py`、Helm 门禁、YAML 解析与 `check-test-count-docs.py --frontend-json` 均通过；仍**未跑 Playwright 全量**。分支已 rebase 到 `950e824e` 并 push，PR 已开（#448），CI 首轮反馈两处：`Integration Tests`（Pass C 引导 ADMIN 从租户 1 改为全局管理员，否则审计链校验按预期 403）与 `Mutation baseline gate`（security 包新增代码带来存活变异体，补 `RoleInterceptor.preHandle` 返回值直调与 `ApiKeyScopes` 尾部斜杠归一化断言）。

**仍未闭合（不要被“已修”状态误读）**：生产体量备份恢复演练/实测 RTO、真实值班平台的通知对接、Helm/K8s 静态清单的 latest 镜像批量改造、Mesh/LoRa/签名 timestamp/NTRIP/PendingAcks 等通信项，以及 OneClick 失败路径、调度 retry 等。（master required checks 漏项已于 2026-12-26 经 #466 补齐 `PR Title Check` 并入分支保护，并新增 `docs/release-runbook.md`；M9 集成端口已于 2026-12-26 经 #471 接线，见 §16。）下一批仍应按 §7 的 P0/P1 顺序推进，而不是扩功能。

## 10. 后续 P1 正确性批次（2026-12-22）

基线 `origin/master` `4281c433`（含 #450/#451）。本批只修“失败路径假成功”中可明确验收的两处，不把未做项算作已交付：

- **调度失败重试真正重派**：`TaskAssignmentService` 新增 `failedTasks` 失败态标记；`retryTask` 只接受失败任务，先移除为查询保留的旧 `AssignmentResult` 再调用分配，因此会重新入队、重新发布分配帧并可选到新机；无可分配机时恢复旧记录、不消耗重试次数。取消/完成后清除失败标记。新增 `TaskAssignmentServiceTest` 2 例。
- **一键应急编排失败不再假成功**：`EmergencyCommandPhase` 新增 `FAILED` 终态（仅 DEPLOYED/EXECUTING 可转入，CLOSED/FAILED 都无后继）；`OneClickEmergencyResponse.execute` 先启动编排、成功后才进 `EXECUTING`，失败时转 FAILED 并记录失败；编排成功但执行阶段推进竞态失败会 `abort(planId)` 再转 FAILED；`AlarmController` 对此返回 `status=FAILED` 与失败消息。新增/调整 `EmergencyCommandPhaseTest`、`OneClickEmergencyResponseTest`、`AlarmControllerTest` 共 3 个用例（并修正既有合法后继集合断言）。
- **验证**：定向 7 个测试类通过；cloud-backend 全量 **4389/4389**，Java 全仓 **6666/6666**（832 个测试类），`BUILD SUCCESS`。Vitest 无前端改动，仍 **718/718**（63 个文件，#451 后口径）。文档计数 6666/4389 已同步。
- **仍未闭合**：`autoDeploy` 不查在线/租户（按 1..N 分配）；DroneLock/语音对讲未实际下发；Mesh/LoRA/签名 timestamp/NTRIP/PendingAcks；存储回补、审计租户列、备份恢复演练与真机 T1；master required checks（已于 2026-12-26 经 #466 补齐 `PR Title Check` 并入分支保护并新增 `docs/release-runbook.md`；`autoDeploy` 亦在 #456 已改为从可见在线设备选取）。（其中 `autoDeploy`/DroneLock/语音对讲已在 §11 处理；语音对讲为 fail-closed；M9 端口已于 2026-12-26 经 #471 接线，见 §16）

## 11. 一键分配与远程动作真实性批次（2026-12-22）

基线 `origin/master` `83174940`（#452 已合并）。本批收口“未实际发生却回执成功”的三处：

- **autoDeploy 使用真实在线可见设备**：`OneClickEmergencyResponse` 构造注入 `DeviceRegistry`；`autoDeploy` 从 `DeviceRegistry.all()`（已有租户/设备 Key 可见性过滤）过滤 `online`，按 sysid 取前预设数量；无在线可见设备时 `ASSESSED → FAILED` 并在 executionLog 记录原因，`execute` 直接返回 FAILED 且不调用编排；少于预设时按实际可用数量降级部署并记录 `degraded deployment`（真实单机/小机队可用）。**仍未修**：选机仍不按能力/电量/距离排序。
- **DroneLock 真实下发与守卫**：`DroneLockService` 注入 `DroneCommandService`；`DISARM`→`disarm`、`FORCE_LAND`→新增 `land`（NAV_LAND）、`RETURN_TO_LAUNCH`→`rtl`，仅 ACCEPTED ACK 后记锁；离线/被拒/超时由控制器返回 400 且保持未锁。`DroneCommandService` 通过延迟注入的 `DroneLockService` 在锁定期拒绝普通出站命令/手动控制/任务发送，解锁后放行。**未修**：锁状态仍只存内存，重启不保留；解锁不代替重新 arm。
- **语音对讲 fail-closed**：没有真实音频/TTS 下行通道；`VoiceIntercomService` 状态固定 `UNSUPPORTED`、不写广播历史，`broadcast` 不返回 SENT；控制器 start/stop/broadcast 返回 501，GET status 返回 200 + UNSUPPORTED，空/超长文本仍 400。原“看似发送成功”测试改为 fail-closed 契约测试。**未修**：真实音频对讲/喊话能力本身。
- **验证**：定向 11 个测试类全部通过；cloud-backend 全量 **4404/4404**，Java 全仓 **6681/6681**（834 个测试类），`BUILD SUCCESS`；Vitest 无前端改动仍 718。门禁与文档计数 4404/6681 同步。
- **仍未闭合**：Mesh/LoRA/签名 timestamp/NTRIP/PendingAcks；通信质量随机数造值；存储回补、审计租户列、备份恢复演练与真机 T1。（M9 端口已于 2026-12-26 经 #471 接线，见 §16。）


## 12. 通信与审批真实性批次（2026-12-23）

基线 `origin/master` `b38034b4`（含 #452/#453/#454）。本批收口"声称完成但实际未发生/未持久化"的五处可独立验收的缺口：

- **签名时间戳原子化**：`MavlinkSigner.nextTimestamp` 由 `get→算→put` 改为 `compute`，同一流并发取号不再撞号（对端按严格递增判重放）。新增并发用例（8 线程 × 400 次，无重复且 `lastTimestamp` 等于最大值）。
- **PendingAcks 影子等待者**：`expectMissionRequest` 把同一 `Pending` 挂在 MISSION_REQUEST / MISSION_REQUEST_INT 两个 key 下；旧 `offer` 只从命中的 key 移除，另一个 key 永久残留已完成等待者（泄漏 + 每次响应白遍历）。现在满足后 `removeEverywhere`，`discard` 清理空 key。新增 2 例。
- **NTRIP 重连关旧连接**：旧实现重连直接 `new NtripClient` 丢弃引用，旧 socket 泄漏；`close()` 只 interrupt 不关 socket（read 阻塞要等 30s 超时才退出）。现在重连/关停都在 finally 关闭 client，`close()` 先关连接再 interrupt。新增 1 例（假 client 断言 close 次数）。
- **审批写穿失败 fail-closed**：`persistTicket` 由吞 WARN 改为记 ERROR + 计数并返回布尔；`create` 失败撤单返回 null，`approve`/`reject` 失败回滚内存状态并返回新增 `Code.PERSIST_FAILED` → 控制器 503。后台路径（claim/recordAttempt/expire）记 ERROR 并计数，不阻断调度。新增 4 例（submit/approve/reject 失败 + 控制器 503）。
- **链路质量标注模拟来源**：`LinkQuality` 增加 `simulated`；`LinkQualityMonitor` 产出一律 `simulated=true`；`/api/v1/comm-adapt/quality*` 返回 `simulated` 与 `dataSource: SIMULATED|MEASURED`。新增 1 例。**2026-12-27 已修（部分）**：真实链路指标采集接设备遥测，见 §17（蜂窝仍占位）；**2027-01-02**：蜂窝也已接入 30067 遥测，见 §19。
- **仍未闭合（本批明确不做）**：Mesh 载荷转发（已于 2026-12-26 经 #470 落地：MESH_PAYLOAD 30066 + 逐目的地转发）；以及 §5/§7 其余项（备份恢复演练与真机 T1；M9 端口已于 2026-12-26 经 #471 接线，见 §16）。（调度在线过滤/能力分、M11、CV 真值 id、存储回补、审计租户列、master required checks 已于后续批次修掉，见 §11–§14。）

## 13. 调度真实性 / M11 / CV 外源 / 必过检查批次（2026-12-23）

基线 `origin/master` `6d2db2c1`（含 #455）。本批收口 §5.4/§5.6 中可独立验收的三处修正，并补齐分支保护：

- **调度只派在线无人机 + 能力分不再恒定**：`TaskAssignmentService.assignTask` / `assignTasks`（GA 与贪心）全部跳过 `online=false`；无在线机时返回失败“无在线无人机”且不建分配记录；`scoreDrone` 能力分由常量 50 改为 `capabilityMatch(d, req)`（按任务类型电量门槛 + 当前负载计算，离线为 0）。新增 4 例，2 个旧测试类的夹具同步为在线机。
- **M11 短边圆弧闭合**：`AdaptivePathStrategy.dubinsArc` 在切线长度被相邻段 clamp 后按 `R_eff = t / tan(θ/2)` 反推有效半径定心与采样（旧实现仍用原 R，短边处圆弧终点偏离出射段）。新增 1 例（5m 短边 + R=10m）。
- **CV 外源失败真正回退**：`ExternalVisionSource.detectChecked()` 区分调用失败与成功零检出；`CaptureService.detectFromExternal` 在 JPEG 拉取失败 / 非 200 / 响应整体非法时回退 `ProjectionVisionSource` 并标 `truth(fallback)`（旧实现内部吞异常返空，catch 永不触发）；推理成功零检出仍记 `external`。新增 5 例 + `ExternalVisionSourceTest` 5 例。**2026-12-25 已修**：`CvEvalService.greedy` 增加真值 id 一对一占位，`CaptureService.recordEval` 传真值 id，见 §14。
- **master 必过检查补齐**：分支保护 required status checks 38 → **40**，补 `Java orchestration-core` 与 `E2E dock MQTT (真 broker + 真后端 transport=mqtt + 设备侧对端)`（历史 6 次 CI 运行两 job 6/6 通过）。走 GitHub API，无代码 diff。
- **验证**：cloud-backend **4425/4425**（+14）、drone-sim **1376/1376**（+1）、Java 全仓 **6704/6704**（+15）；前端未改仍 718。口径文档计数已同步（6689→6704、cloud 4411→4425、drone-sim 1375→1376）。
- **仍未闭合**：备份恢复演练与真机 T1。（Mesh 载荷转发已于 #470 落地；发布运维项已于 #466/#467 落地；M9 四端口已于 2026-12-26 经 #471 接线，见 §16；链路质量真实遥测已于 2026-12-27 接入 mesh/卫星，见 §17。）

## 14. CV 评测真值 id 一对一（2026-12-25）

基线 `origin/master` `95c17f1a`（#460 已合并，含 #456 的 P1 三项与 #459 的 403 收口）。本条收口 §9/§13 遗留的「CV greedy 重复 TP」：

- **问题**：`CvEvalService.greedy` 只按 kind + 距离升序 + `tp < cap` 匹配，不知道每条检出的真值 id。两个检出都落在同一真值 5m 内时，只要该 kind 真值数 ≥2，会记 2 TP（实际只命中 1 个目标）。
- **修法**：
  - `CvEvalService.KindDist` 增可选 `truthId`（保 2 参构造器 `truthId=-1` 兼容旧调用）。
  - `greedy` 对 `truthId >= 0` 的检出按真值 id 占位（`Set<Integer> claimedTruthIds`）：同一 id 第二个命中记 FP；距离升序保持「最近者先占」。
  - `CaptureService.recordEval`：带 `id >= 0` 的检出（truth / vision-source / 回退）直接传真值 id；`id < 0` 的（pixels / external）按 `lat/lon` 从帧内可见 `/targets` 里找最近真值并带其 id（惰性拉取 `/targets`，全部带 id 时零额外 HTTP）。
- **新增测试**：`CvEvalServiceTest` +3（重复真值 id 只算 1 TP + 1 FP、不同 id 各 1 TP、同 id 距离近者胜）；新增 `CaptureServiceEvalIdentityTest` 1 例（external 两个检出都贴真值 1 → metrics 1 TP + 1 FP，旧口径 2 TP）。
- **验证**：vision 相关 39 例通过；cloud-backend 全量 **4443/4443**（+4）、Java 全仓 **6722/6722**（838 个测试类），`BUILD SUCCESS`；前端未改仍 727。文档计数已同步 6718→6722、4439→4443。

## 15. 发布 Runbook + 分支保护补 `PR Title Check`（2026-12-26）

基线 `origin/master` `eca4a6df`（#465 已合并）。本条收口 §12 的「发布运维项」与 §8/§13 的「master required checks 漏项」。

- **required checks 盘点**：CI 44 个 check vs 分支保护 40 个 context，真正漏配的只有 `PR Title Check`（`ci.yml:64`，`amannn/action-semantic-pull-request@v5`，仅 `pull_request` 事件，5 分钟）；`Trivy` 是 `Security Scan` job 内的 step 名、`CodeQL` 是两个 `CodeQL Analysis` job 的伞形名（均已在保护内）；`Warm Maven Cache` 故意保持非必过（缓存预热失败不该拦合并）。已用 GET 取完整 protection、追加 context 后 PUT → **41** 个必过项，`enforce_admins`/`required_linear_history`/`required_conversation_resolution` 仍为 true，`allow_force_pushes`/`allow_deletions`/`block_creations` 仍为 false，其余字段原样保留。
- **新增 `docs/release-runbook.md`**：§1 pre-flight（`set-release-version.py`/`check-release-version.py`，覆盖各模块 pom 父版本 + `sdk-python/setup.py` + `aerofleet_sdk/__init__.py::__version__`）、§2 本地门禁（与 CI `Repository gates` 对应，注明刚 rebase 未跑 `mvn test` 时 `check-test-count-docs.py` 会因 surefire 过期误报）、§3 CI job 职责、§4 三镜像标签（`latest` 仅 master push + 每次 `sha-<short>`，附本地 `docker buildx build` 复现命令）、§5 生产用 `sha` 固定、§6 SDK 发布（`release.yml`：GPG 签名 + Maven deploy + CycloneDX SBOM + GitHub Release）、§7 发布后核对、§8 回滚。`docs/deployment-guide.md` Helm values 镜像段补固定注释。
- **实测**：gcs-web `docker buildx build --load` 成功（`sha256:9e3b7dd8…`）；`npm audit` 本机因 registry 为 npmmirror 未实现 `/npm/v1/security` 端点而 404（环境限制，CI 用支持 audit 的源）。
- **验证**：纯文档/运维口径改动，零生产代码、零测试增删；计数随 master（Java 6733 / cloud-backend 4448 / 前端 727），门禁与 CI 44/44 通过。

## 16. M9 编排引擎四集成端口接线（2026-12-26）

基线 \origin/master\ \a60c3b5\（#470 已合并）。本条收口 §5/§7/§13 遗留的「M9 四端口」：

- **问题**：OrchestrationEngine 的 mesh/cell/sat/terrain 四个集成端口在云端宿主（EmergencyOrchEngineService）里传 null——引擎计划里的 MESH_SELF_HEAL / CELL_FALLBACK / SAT_RELAY / 地形检查只记日志，没有云端数据源。
- **接线**：新增 4 个 @Component 实现（\cloud-backend/src/main/java/io/aerofleet/cloud/api/service/\）：
  - \CloudTerrainIntegration\（TerrainMapService 快照）：\getTerrainType\ 按行主序网格查图（经度换算带 cos 修正，图外返回 0）；\isFlightAllowed\ 按 FlightRestrictionSnapshot：NO_FLY 射线法拦截、ALTITUDE_LIMIT 按 limitValue、WIND_SHEAR_WARN 仅告警；\getRfAttenuation\ 取路径中点地形剖面（森林 0.1 dB/m、建筑穿透 20/25 dB、混合 0.05 dB/m）× haversine 距离。
  - \CloudMeshIntegration\（MeshTopologyService）：部署台账 + 遥测邻居边 + 几何边（单跳 2000 m）合并图 BFS；\deploy/removeNode\ 维护台账，\isReachable/getHopCount\ 走合并图。
  - \CloudCellTowerIntegration\（DeviceRegistry + CellTowerTopologyService + UdpGateway）：\createCellTower\ 对在线机下发 CELL_TOWER_CONFIG（30036，cellType∈[0,2]、txPower∈[-10,30] 校验，下发异常不入台账不抛出）；\getCoverageArea\ 取 CELL_TOWER_STATUS（30033）快照半径；移除只清台账。
  - \CloudSatRelayIntegration\（SatLinkMonitorService）：\isSatLinkAvailable\ = 任一 SAT_LINK_STATUS（30039）visible==1 且过境窗口未结束；\ssignRelayRole/enableHapsRelay\ 仅入台账（mesh 组网/卫星中继无云端指令消息，机载自主）。
- **宿主**：\EmergencyOrchEngineService\ 新增 @Autowired 7 参构造器把四端口注入 OrchestrationEngine；原 3 参构造器委托 null 端口（既有测试沿用）；\engine-enabled=false\（默认）行为零变化。
- **新增测试**：4 个测试类 13 例（网格查图/限飞/RF 衰减、几何连通/移除/遥测边、在线校验/越界/sink 异常/覆盖面积、卫星可用性/台账）。
- **验证**：cloud-backend 全量 **4471/4471**（+13）、Java 全仓 **6764/6764**（844 个测试类）\BUILD SUCCESS\；前端未改仍 727。文档计数已同步 6751→6764、4458→4471（22 处）。
- **仍未闭合**：M9 剩余为真机链路验证（引擎计划真正下发飞控命令需真机/真 EMQX，按用户要求本批不做）；端口数据源目前均为仿真遥测快照。

## 17. 通信质量真实遥测接入（2026-12-27）

基线 origin/master 53576934（#471 已合并）。本条收口 §3/§12 遗留的「通信质量真实遥测源」：

- **问题**：LinkQualityMonitor 三条链路全部随机数造值（collectQuality 纯占位），dataSource=MEASURED 路径永远不会触发。
- **接线**（cloud-backend/src/main/java/io/aerofleet/cloud/commadapt/）：
  - LinkQualityMonitor 监听设备遥测帧：MESH 邻居表（30034，取最强邻居 rssiDbm）与 SATELLITE 状态（30039，visible=1 时取 delayMs/bandwidthMbps×1000）；帧内时间戳，30s 新鲜窗口（MEASURED_STALENESS_MS）过期回退占位；removeDrone 同步清实测样本。
  - LinkQuality 新增 measuredFields（逐字段记录哪些指标来自真实遥测；未列出的仍是占位值）；simulated 语义改为「无任何实测字段」。
  - calculateLinkScore 对带实测字段的条目只对实测指标计分并按权重归一化（占位随机数不扭曲实测结论）；AdaptiveRouter/FailoverManager 复用同一静态方法自动受益。
  - CommSituationController：dataSource=MEASURED 条件改为「任一链路含实测字段」；details 每条新增 measuredFields。
  - 蜂窝（CELLULAR）：**2027-01-02 已补**（见 §19）——CELLULAR_LINK_STATUS(30067)，sim `--cellular-link` opt-in 1Hz 上报（simFlag=1），LinkQualityMonitor 实测延迟/带宽/RSSI/丢包四字段；`CellTowerStatusMsg` 仍是基站侧容量数据、不混用。
- **新增测试**：LinkQualityMonitorMeasuredTest 7 例（RSSI 覆盖/延迟带宽换算/不可见不采样/过期回退/移除清理/两种归一化计分）。
- **仍未闭合**：真机链路验证（按用户要求不做）；蜂窝改为真实机载模组上报（非 sim）同属真机边界。

## 18. 收尾状态总表（2026-12-28）

截至本日，§5–§13 中可在仓库内验证的项已全部关闭或标注「部分」；不再以「未修」指代已合并的修复。仍真实未闭合的边界：

| 项 | 现状 | 证据 |
|---|---|---|
| 生产体量 RTO / PITR | 只有合成演练（2.25 GB、21.6 GiB），PITR 未配置 | `docs/capacity-planning.md` §6、`docs/rollback-runbook.md` §6 |
| 多实例调度锁 | 未做 | §5.5 |
| 分区表生产切换 | 蓝图 + 维护窗口 runbook（1M 行演练：切换 0.20 s / 回滚 0.17 s）；默认关，需停写窗口 | `deploy/postgres/flight_log_partitioning.sql`、`docs/rollback-runbook.md` §10 |
| 真实值班平台 / UOM / ONVIF / 机巢 | 未联调 | §0 |
| 蜂窝逐机遥测帧 | 已闭合（2027-01-02）：CELLULAR_LINK_STATUS(30067) + sim `--cellular-link` + LinkQualityMonitor 四字段实测；另修三类实测帧 u32 时间戳新鲜度（此前真实时钟下恒过期） | §19 |
| 真机 T1 | 0 项（按用户要求不做） | §1.2 |
| 计费 / 发票 | pending | `docs/stage-facts.json` |
| `check-release-config.py` | 仍只部分校验 | §5.4 |

已完成并合并的收口批次：§9（权限/发布 P0）、§10–§13（失败路径/通信/调度/M11/CV）、§14（CV 真值 id）、§15（发布 runbook + 41 必过检查）、§16（M9 四端口）、§17（通信质量实测）；另 #457（JSONL 自动回补 + 审计 `tenant_id`）、#462、#464（LoRa sender id + 一键应急选机）、#465（NTRIP 关停竞态）、#470/#475（Mesh 载荷逐跳转发）、#474（发布链三处断点）、#477（21.6 GiB 备份演练）；#502（前端 UX 三小项，2027-01-01：`RocPanel`/`SensingPanel` 收编 `api.js`、`ui-audit` 导航失败非零退出、`useUI` 首次默认调度工作台；原表「前端 UX 小项」行因此移除）、#503（外部审计确认的文档漂移对齐 + 测绘照片假 URL 清理）；2027-01-02 蜂窝逐机链路质量遥测接入与 u32 时间戳新鲜度修复（见 §19）。

## 19. 蜂窝逐机链路质量遥测接入（2027-01-02）

收口 §17/§18 遗留的最后一条仓内「仍占位」项，并修复既有实测路径的时间戳新鲜度缺陷：

- **新消息**：`CELLULAR_LINK_STATUS`（30067，LEN=11，CRC_EXTRA=13，`mavlink-crc-extra-gen.py` 重算）：
  timestamp u32 / latencyMs u16 / bandwidthKbps u16 / rssiDbm i8 / packetLossPct u8 / simFlag u8；
  `MavlinkMessageInfo.EXTENDED_INFOS` 与 `MavlinkMessage` decode 注册；`MavlinkCrcExtraTest.SIGNATURES`
  补入 30067 并补回此前漏登的 30066（生成器早已输出、测试表未跟上），签名表 58 行 / 120 例通过；
  新增 `CellularLinkStatusMsgTest` 5 例。扩展消息口径 54→55 条、区间 30000–30066→30000–30067。
- **sim 侧**：`SimConfig --cellular-link`（opt-in，默认关；既有默认遥测面不变）+ `CellularLinkSimulator`
  （确定性、1Hz、simFlag=1 明标仿真来源）；`VirtualDrone` 仅在开关开启时创建并每 tick 驱动发送。
  `CellularLinkTelemetryTest` 4 例：周期/有界/确定性、开关默认关与解析、真实 UDP 收到 30067、无开关不发 30067。
- **云端**：`LinkQualityMonitor.onCellularLinkStatusEvent` → CELLULAR 实测四字段
  （延迟/带宽/RSSI/丢包，均为计分项），`measuredFields` 逐项记录、`simulated=false`；
  30s 过期 / `removeDrone` 回退占位；`CommSituationController` 的 `dataSource=MEASURED` 自动生效。
- **u32 时间戳新鲜度修复**：三类遥测帧（mesh 邻居表 / 卫星状态 / 蜂窝状态）的 timestamp 均为 u32
  （epoch ms 低 32 位），旧判定 `now - ts > 30s` 在真实时钟下恒过期（≈1.7e12 ms）⇒ mesh/卫星实测字段
  实际永不生效（旧单测只用小时间戳掩盖）。改为 `sampleAgeMs(now, ts) = ((now & 0xFFFFFFFF) - (ts & 0xFFFFFFFF)) & 0xFFFFFFFF`；
  `ts == 0` 视为缺失/无效直接判过期。`LinkQualityMonitorMeasuredTest` +3（蜂窝四字段覆盖与归一化评分 /
  卫星 epoch 时间戳经线上 u32 截断后仍新鲜 / 回绕边界与零时间戳）。
- **口径**：扩展消息 54→55 条、msgId 区间 30000–30066→30000–30067（README / architecture / integration-guide /
  sitl-integration / competitive-analysis / customer-onboarding-guide / product-brief / sales-pitch-deck /
  contributing-guide / ROADMAP 与 `mavlink-compatibility-check.py` 文案同步）；sim 默认不开启
  `--cellular-link` 时蜂窝仍为占位值，`simFlag=1` 明标设备侧仿真。
- **仍未闭合（不变）**：真实机载蜂窝模组遥测接入（需真机/真模组，按用户要求不做真机验证）；其它外部边界见 §18。
