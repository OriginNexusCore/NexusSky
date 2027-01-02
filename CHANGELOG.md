# NexusSky 变更日志

> **结构说明（2026-12-30 归档）**：本文件只保留**当前** `## [Unreleased]` 与**最新版本** `## [X.Y.Z]` 两个顶层小节（≤2，由 `scripts/check-repo-hygiene.py` 第 2 项钉住）。原 395 个 `## [Unreleased]` 历史时间线小节 + `[0.1.0-SNAPSHOT]` + 旧结构说明/版本索引已冻结归档到 [`docs/CHANGELOG-ARCHIVE.md`](docs/CHANGELOG-ARCHIVE.md)。新增变更请**追加到 `## [Unreleased]` 小节内**（用 `### ` 子标题区分批次），不要新建 `## ` 顶层小节；发新版时把上一版本小节移入归档并新增 `## [X.Y.Z]`。发布边界以 git tag 为准（附注 tag；`git tag -n99 vX.Y.Z` 可读该版 release notes）。

**版本索引**（历史完整表见归档）：

| 版本 | 发布日期 | commit 数 | 关键交付 | 代码差异 |
|---|---|---|---|---|
| **v1.0.9** | 2026-12-30 | 6 | 安全复核补修（#490 Mesh 全量邻居过滤 / 基站终端计数 / NO_ACCESS、#492 SatLinkPusher WS pathNodes 按租户域过滤）；#491 SBOM rootfs + 非空断言；#494 CHANGELOG 归档 + 顶层小节 ≤2 门禁；#495 响应字段契约 7→44 视图；0 破坏性变更 | [compare v1.0.8...v1.0.9](https://github.com/OriginNexusCore/NexusSky/compare/v1.0.8...v1.0.9) |
| **v1.0.8** | 2026-12-29 | 336 | 首次 tag 触发端到端发布（release.yml：版本对齐 → 构建 → GPG 签名 → 无 Maven 凭据跳过 deploy → SBOM → GitHub Release；镜像 cosign keyless）；租户面收口 H1–H8 + 遥测派生读面/WS 推送逐租户域 + 决策 1B/2A/4D/5A/6A；GB28181/DJI Cloud API/机巢 MQTT/NTRIP 协议栈 + M9 四集成端口；持久化 9/9 + flight_log 冷热分层 + 计量台账；变异门 PR 路径触发 + 前端覆盖率阈值；0 破坏性变更 | [compare v1.0.7...v1.0.8](https://github.com/OriginNexusCore/NexusSky/compare/v1.0.7...v1.0.8) |
| **v1.0.7** | 2026-10-21 | 22 | e2e 十批全转硬门禅（B2 十脚本观察接入 → 五 job 转硬门禅 → 断言聚合真判红 → roc / mjpeg / phone-camera 相继接入）+ 变异测试入场（PIT 审出 4 处安全行为没人盯：限流 / XFF 信任 / 密钥掩码 / 口令哈希；基线 0.8201→0.8448）+ 挖出三处「以为有人守、其实没人守」（变异门禅自身假绿、185 行 docker-compose e2e 从未在 CI 跑过、CHANGELOG 小节计数漂移）+ 4 个真 bug（Redis 硬依赖 / 状态板冻 8 天 / 哈希链断链 / vite high 公告）；0 破坏性变更；CI 37 success + 1 skipped（run 39598501784，tag run 39608087044） | [compare v1.0.6...v1.0.7](https://github.com/Levango7/NexusSky/compare/v1.0.6...v1.0.7) |
| **v1.0.6** | 2026-10-19 | 115 | 安防取流六连救活（/events 真实事件、能力声明门控、取流面板播放、MJPEG 出口、RTSP 凭据编码、HLS 断流）+ gcs-web 前端诚实性清算（55 处「声明了却没人用」系列）；C5 签名 posture 变代码门禁；0 破坏性变更；CI 30 success + 1 skipped（run 39228507697，tag run 39231095908） | [compare v1.0.5...v1.0.6](https://github.com/Levango7/NexusSky/compare/v1.0.5...v1.0.6) |
| **v1.0.5** | 2026-10-12 | 139 | 安防 B1–B5 全线（PTZ 厂商路由、GB28181 事件订阅、设备四态+多通道、FAILED 态+失败重试、空域预约闭环）；C5 签名改逐帧单调时间戳，修高帧率遥测被误判重放；2 项破坏性变更（license 模块 5→7、AlarmTrigger.alarmId）；CI 18 job 全绿（run 38152795212） | [compare v1.0.4...v1.0.5](https://github.com/Levango7/NexusSky/compare/v1.0.4...v1.0.5) |
| **v1.0.4** | 2026-10-06 | 140 | sdk-java Java 版本兼容修复（对外交付：此前构建出的 SDK 字节码为 Java 17） | [compare v1.0.3...v1.0.4](https://github.com/Levango7/NexusSky/compare/v1.0.3...v1.0.4) |
| **v1.0.3** | 2026-09-26 | 1 | 修 jitpack.yml BOM 字符问题（v1.0.4 进一步修复 Java 兼容根因） | [compare v1.0.2...v1.0.3](https://github.com/Levango7/NexusSky/compare/v1.0.2...v1.0.3) |
| **v1.0.2** | 2026-09-26 | 未计 | 添加 jitpack.yml 指定 Java 17（`v1.0.1` tag 已不存在，无法计算基线，故无 compare 链接） | [tag v1.0.2](https://github.com/Levango7/NexusSky/tree/v1.0.2) |

## [Unreleased]

### feat(comm) — 蜂窝逐机链路质量遥测接入（CELLULAR_LINK_STATUS 30067）+ u32 时间戳新鲜度修复

2027-01-02 收口复核 §18 最后一个仓内可做项「蜂窝逐机遥测帧仍占位」（mesh/卫星已接实测，蜂窝一直走随机占位值，`dataSource` 只能 SIMULATED）：

- **新消息** `CELLULAR_LINK_STATUS`（msgId **30067**，LEN=11，CRC_EXTRA=13，由 `mavlink-crc-extra-gen.py` 按字段重算）：`timestamp` u32 ms / `latencyMs` u16 / `bandwidthKbps` u16 / `rssiDbm` i8 / `packetLossPct` u8 / `simFlag` u8；注册进 `MavlinkMessage` decode switch 与 `MavlinkMessageInfo.EXTENDED_INFOS`；`MavlinkCrcExtraTest.SIGNATURES` 补入 30067 并补回此前漏登的 30066（生成器早已输出、测试表漏登，签名表 58 行 / 120 例通过）；新增 `CellularLinkStatusMsgTest` 5 例。扩展消息口径 54→**55 条**、区间 30000–30066→**30000–30067**。
- **sim 侧**：`SimConfig` 新增 `--cellular-link`（opt-in，默认关，既有默认遥测面不变；加入 BOOLEAN_FLAGS 不吞下一个参数）；新增 `CellularLinkSimulator`（按 `(sysid, nowMs)` 确定性生成、1Hz、`simFlag=1` 明标设备侧仿真来源）；`VirtualDrone` 仅在开关开启时创建并每 tick 驱动发送。新增 `CellularLinkTelemetryTest` 4 例（周期/有界/确定性、开关默认关与解析、真实 UDP 30067 往返、无开关不发 30067）。
- **云端**：`LinkQualityMonitor` 新增 `onCellularLinkStatusEvent`（30067）→ CELLULAR 条目实测 `latencyMs/bandwidthKbps/rssiDbm/packetLossPct` 四字段（四项都是计分项），`measuredFields` 逐项记录、`simulated=false`，30s 过期/`removeDrone` 回退占位；`CommSituationController` 的 `dataSource=MEASURED` 自动成立。
- **顺带修复（u32 时间戳新鲜度）**：三条实测帧的 `timestamp` 都是 u32 毫秒（epoch ms 编码截成低 32 位），旧判定 `now - ts > 30s` 在真实 epoch 时钟下恒为过期（≈1.7e12 ms）⇒ mesh/卫星/蜂窝实测字段实际永不生效（旧单测只用小时间戳所以没暴露）。新增 `LinkQualityMonitor.sampleAgeMs(now, ts)` 做模 2^32 年龄 `(now32-ts32)&0xFFFFFFFF`，`ts==0` 视为无效直接判过期；`LinkQualityMonitorMeasuredTest` +3（蜂窝四字段覆盖与归一化评分 63 / 卫星 epoch 时间戳经 u32 截断后仍新鲜 / 回绕边界与零时间戳）。
- **文档**：README/ROADMAP/CHANGELOG、`docs/{architecture,integration-guide,sitl-integration,api-reference,project-review-2026-12-20,competitive-analysis,customer-onboarding-guide,product-brief,sales-pitch-deck,contributing-guide}.md` 与 `scripts/mavlink-compatibility-check.py` 文案同步；复核报告新增 §19 并更新 §17/§18 状态。
- **计数**：mavlink-core +9（新消息单测 5 例 + CRC 签名表补 30066/30067 的参数化用例 +4）、cloud-backend +3、drone-sim +4（共 +16）；全仓 Java 6926→**6942**、cloud-backend 4627→**4630**、mavlink-core 545→**554**、drone-sim 1388→**1392**，文档计数按实测由 `gen-doc-counts.py` 同步。

### fix(security) — 租户面复核 Low 项收口：离线报警统计域隔离 + WS 逐域空帧/全局版本侧信道

2027-01-02 收口独立复核（v1.0.9 节「仍留待后续（Low）」）遗留的两项租户面信息泄露：

- **离线报警统计按租户域分桶**（`/edge-ai/stats` 与 `/cache-stats`）：
  - `EdgeAiTrigger` 的检测计数 / 最近检测时间由全局聚合改为按事件归属租户分桶：租户域只返回本租户的计数与时间戳；全局域（无租户上下文 / 全局管理员）仍聚合全部（含未归属事件）；`TenantContext.NO_ACCESS` 全零；未归属事件（全局管理员写入）只进入全局域，不污染任何租户。`/edge-ai/stats` 响应字段（`detectionCounts` / `lastDetectionTimestamps` / `totalDetections`）不变。
  - `OfflineAlarmCache` 的累计驱逐数（`evictedCount`）同样按被驱逐事件的租户归属分桶：`/cache-stats` 对租户域只返回本租户被驱逐的条数（全局域仍为进程总账，未归属仅全局可见），`maxCacheSize` 保持静态容量参数；`evictedCount()` 无参重载仍是全局总账（兼容既有调用）。
- **WS 逐域渲染不再发「租户域空帧」、租户域版本号去全局化**：
  - `MeshTopologyPusher` / `CellTowerPusher` / `DisasterCommPusher`：租户域过滤后没有任何可见事件 / 可见簇 / 可见 QoS 队列时渲染器返回 `null`，不再给该租户会话投一帧「空事件/空列表」的旧快照（帧的有无与节奏本身就是他租户活动的侧信道）；全局域照常。
  - 新增包内 `ScopedVersion`：租户域帧里的 `version` 改为域内内容版本号（仅本域可见内容指纹变化才递增，其余租户活动不推进、也不触发本域帧）；`MeshTopologyPusher` / `CellTowerPusher` 租户域不再复用 `topologyService.currentVersion()` 全局计数器，并快照按 sysid 排序保证指纹稳定。
  - `SatLinkPusher`：租户域按可见内容（公共 `satLinks` + `strategy` + 本域 `routeDecisions`）指纹去重——只有其他租户的路由决策变化时，本域渲染返回 `null` 不发帧、不推进域内版本号；全局域仍用 `monitorService.currentVersion()` 并收全量。
- **测试**：`OfflineAlarmTenantIsolationTest` +3（边缘 AI 统计按租户分桶 / 驱逐计数按被驱逐事件归属分桶 / 控制器端点按请求租户返回）；`PusherTenantScopeTest` 更新既有断言并 +1、`TelemetryReadSurfaceVisibilityTest` 回归（SatLink 域内版本与按域去重），合计 +4 例；定向测试 60+ 例全绿（离线报警 4 类 46 例 + 推送 3 类）。
- **文档**：`docs/decisions-2026-12-27-tenant-surface-hardening.md` §7.12 记录收口；`docs/security-design.md` 租户面小节补一行；测试计数按实测同步（Java 6922→6926 / cloud-backend 4623→4627（本批 +4），前端 728 不变）。
- **未改**：`/mesh/topology`、`/celltowers` 等 REST 读面本就是 ADMIN-only 全网视图，`version` 仍为全局计数；其他公共基础设施 pusher（Hardware / Obstacle / Terrain / EmergencyOrch 等）不受影响。

### fix(security) — staging/prod 限飞区命令拦截默认 fail-closed

- 审计 P0（geofence fail-closed 可选/默认 fail-open）：`aerofleet.geofence.restriction.intercept-fail-closed` 基础配置默认 false（dev/test 保留 fail-open 以便无数据源演练）；**staging 与 prod profile 显式设为 true** —— 限飞区数据加载失败/为空时拒绝 ARM/TAKEOFF（DENY `NO_RESTRICTION_DATA`），不再静默放行。默认 `source-type=MOCK` 内置 3 个区域不会触发；接入真实 LOCAL_FILE/HTTP 数据源后数据缺失即拒发命令。
- 测试：`GeofenceInterceptRestrictionTest` +1（读 `application-staging.properties`/`application-prod.properties` 断言该键为 true，删行即红），8/8；连带 `GeofenceInterceptServiceTest` 10/10、`ProfileHealthConsistencyTest` 3/3 通过。全仓 Java 计数 6921→6922、cloud-backend 4622→4623（`gen-doc-counts.py` 订正 10 文件 22 处）。

### fix(security) — ExternalVisionSource 信任边界加固：响应体 1 MiB 上限 + 非 HTTPS 告警

- 审计 P1（external vision 信任边界）：外部推理响应原用 `BodyHandlers.ofString()` 无上限读入内存，异常/被攻陷的推理服务可返回超大响应把后端拖垮 → 改 `BodyHandlers.ofInputStream()`，最多读 `MAX_RESPONSE_BYTES + 1`（1 MiB），超限按推理失败处理（`detectChecked ok=false`，CaptureService 回退投影源并标 `truth(fallback)`）；非 200 不读 body 直接失败。
- endpoint 不是 `https://` 时启动打 WARN（请求帧与检测结果明文传输，仅建议本机/可信内网）；不强制拒绝以兼容现有内网 http 部署。
- 测试：`ExternalVisionSourceTest` +1（响应体 1 MiB+1 → ok=false 且零检出），15/15；全仓 Java 计数同步 6920→6921、cloud-backend 4621→4622（`gen-doc-counts.py` 自动订正 10 文件 22 处）。

### chore(security) — trivy 豁免 11 条到期前复核：OSS 支持线仍无修复版，统一续期至 2027-04-30

2027-01-02 到期前复核（issue #483，`.trivyignore.yaml` 11 条豁免原 `expired_at: 2027-01-31`）：

- **逐条复核结论**：`gh api advisories/<GHSA>` 实测全部 11 条在当前 OSS 支持线仍无修复版
  （对应区间 `first_patched_version=null`），修复版都在大版本线：Spring Framework 7.0.9
  （Maven Central 实测 6.2 线最新仍为 6.2.19）、Spring Boot 4.0.10 / 4.1.3
  （3.5 线最新仍为 3.5.16）、Spring Security 7.0.7+ / 7.1.1+（6.5 线最新仍为 6.5.11）、
  Reactor 3.8.7（3.7 线最新仍为 3.7.19）。本批无可升级修复版，故不删豁免、不改依赖。
- **续期**：11 条 `expired_at` 统一 `2027-01-31T00:00:00Z` → `2027-04-30T00:00:00Z`；
  每条 `statement` 追加 2027-01-02 复核记录（GHSA 号、advisory `updated_at`、修复版、
  当前线最新版），并为 5 条缺 GHSA 号的条目补登：CVE-2026-59281（GHSA-549f-4rpc-3rw9）、
  CVE-2026-47889（GHSA-53cv-4frm-9p27）、CVE-2026-59414（GHSA-qrf8-rpgm-gx6r）、
  CVE-2026-47863（GHSA-5jp2-w3vg-5w3x）、CVE-2026-47857（GHSA-p9xf-3946-vr35）。
- **未改**：`paths` / `owner` / 可达性证据与撤销条件保持原样；无代码与测试改动（Java 6920、
  cloud-backend 4621、前端 728 不变）。
- **文档同步**：`docs/project-review-2026-12-20.md` §18 移除「前端 UX 小项」未闭合行
  （#502 已收口）并同步 §7 的陈旧句子。

### fix(web) — 前端 UX 三小项收口（裸 fetch 收编 / ui-audit 导航失败不再吞 / 首次默认调度工作台）

2026-12-31 收口 12-20 复核 §18 最后一个「仓库内可做」项（`docs/project-review-2026-12-20.md` §5.3/§18）：

- **RocPanel / SensingPanel 裸 fetch → api.js**：新增 `api.js` 的 `roc`（listSeats/getSeat/listIncidents/createSeat/setFleet/sendCommand/reportIncident/dispatchIncident）与 `sensing`（getTracks/getSources）helper，两面板改走 `jsonFetch`（统一带 auth / 超时 / 401 刷新 / 全局错误事件）；`RocPanel` 部分失败保留已取数据语义不变（`Promise.allSettled`），错误文案保持 `席位列表加载失败（HTTP 403）` / `席位详情（HTTP 404）` / `事件列表（HTTP 500）`（前端既有 5 例用例断言）。
- **ui-audit.mjs 不再吞 gotoView 失败**：导航抛错或返回 false 记 `nav-failed: …` 进该视图 issues（非零退出），不再静默按上一视图采集（把同一页测两遍）。
- **useUI 首次默认落到调度工作台**：`readView()` 无持久化时回退 `defaultViewFor('dispatch')`（`fleetops`），与 `docs/workbench-ia.md`「首次默认调度」一致（旧默认 `control` 属飞手，会推出 pilot 角色）。
- 测试：`useUI.test.js` 新增首次默认断言（`dispatch`/`fleetops`）并保留切角色用例（预置 `control` 起步）；前端 `npm run check`：64 文件 / **728** 例全绿（727→728）、`npm run build` / `npm run lint` 通过；README / ROADMAP 前端计数同步 727→728。
- 无 Java 测试改动（Java 6920 / cloud-backend 4621 不变）。

### chore(cleanup) — 删除 7 个零引用孤儿类（约 1,100 行死代码）

2026-12-30 收口 12-27 报告 P2 项 10 的孤儿类部分（调查员静态粗筛「9 个真孤儿候选，6 个集中 drone-sim/sat 与 terrain」）：

- 自查确认（全仓精确词引用 0：Java main/test、resources、脚本、文档均无引用；非 Spring Bean/反射入口）后删除 7 个文件：`drone-sim/.../sat/AdaptiveHysteresis.java`(125)、`sat/SatLinkQualityPredictor.java`(208)、`terrain/DynamicObstacleModel.java`(297)、`terrain/TerrainFollowingMode.java`(194)、`terrain/MachineToMachineRf.java`(84)、`terrain/TerrainAdaptConfig.java`(43)；`cloud-backend/.../surveillance/PtzCommand.java`(152，旧 PTZ 字符串命令 DTO，已由 Gb28181PtzCommand/OnvifPtzCommands 取代)。
- 未动的同名零引用类：Spring `@RestController`/`@Component`/`@Configuration` 类（由容器/HTTP 路由装配，不是孤儿）；`docs/persistence-and-dead-surface-audit.md` 对 `AdaptiveHysteresis#getHysteresisMs` 的「保留」是 2026-10 审计历史记录（类已删，不改写历史文档）。
- 验证：`mvn -B -o -pl drone-sim -am test` **1388 绿**；cloud-backend 编译 + 602 相关测试（Gb28181/Onvif/Surveillance/ApiKey/Auth）绿。无测试改动（Java 6920 / cloud-backend 4621 不变）。
- 关注：删 `PtzCommand` 触及 surveillance 包 → PR 的 mutation-gate 会跑；该类原本无测试覆盖（NO_COVERAGE 变异体），删除后 surveillance 变异分数应不降（total 缩水必须 <5%，由门禁判定）。

### chore(tooling) — gen-doc-counts.py：四道计数门禁的输出统一解析、按行订正文档计数

2026-12-30 收口 12-27 报告 P2 项 9 的「计数生成化」（`gen-doc-counts.py`）：

- 新增 `scripts/gen-doc-counts.py`：跑 `check-test-count-docs.py`（Java + 可选前端 vitest JSON）/ `check-python-test-count.py`（无 pytest 环境自动跳过并说明）/ `check-claimed-endpoint-count.py` / `check-doc-counts.py` 四道门禁，按它们自己输出的「文件:行号 声称 X … 实测 Y」逐行订正（`--check` 只报告不改；改完自动复核，仍不一致返回 1）。
- 取代原来「只有 `sync-test-counts.py` 覆盖 Java+前端测试数、其余数字手改」的口径；判据直接来自门禁输出，不另写数字算法。
- README 脚本数 131→132（新脚本入库自动被 `check-doc-counts` 抓到，正好用新脚本订正）；`docs/release-runbook.md` §2 补一行用法。
- 本地验证：`gen-doc-counts.py --check` 检出 README 131→132 并自动订正 → 复核通过；第二次 `--check` 输出「与实测一致」（幂等）；`check-doc-counts.py` 通过。无测试改动。

### refactor(drone-sim) — VirtualDrone 拆分第一批（3406 → 3203 行；3 个协作类）

2026-12-30 收口 12-27 报告 P2 项 9 的 `VirtualDrone.java`（全仓最大文件 3,406 行）第一刀：

- 新增 `VirtualDroneSupport`（纯静态助手，155 行）：`landedStateFor` / `parseActiveGcsAddr` / `decisionTypeCodeOf` / `reasonCodeOf` / `adjustmentReasonOf` / `hottestFirst` / `synthesizeThermalScene`（含 2 个阈值常量）；`VirtualDrone` 保留同名静态方法作薄委托（`FlightPhaseReportTest` / `ThermalDataEmissionTest` / `ThermalHotspotEmissionTest` 直接调 `VirtualDrone.landedStateFor/hottestFirst/synthesizeThermalScene`，测试不改）。
- 新增 `VirtualDroneCellTowerLink`（M6 移动基站链路侧，123 行）：`onConfig` / `onRegister` / `onHandover` / `tick`（位姿更新 + 覆盖推进 + 1Hz 状态广播，异常隔离保持原样）；`VirtualDrone` 用 `cellTowerLink` 字段替换原 `cellTower` / `celltowerEnabled` / `lastCellTowerStatusMs` 与 4 个私有方法。
- 新增 `VirtualDroneRadioLink`（RADIO_STATUS 上报 + 低链路告警状态机，80 行）：`sendRadioStatus` → `radioLink.sendStatus(...)`、`currentRssiDbm()` 委托；告警节流（-90dBm × 5s / 60s）与日志文案不变。
- 结果：`VirtualDrone.java` **3406 → 3203 行**（-203），新增 3 个协作类共 358 行；行为逐行等价。
- 验证：`mvn -B -o -pl drone-sim -am test` **1388 绿**（含 VirtualDrone 5 个测试类 + Thermal / FlightPhase 断言）；无测试改动（Java / 前端计数不变）。
- 后续（未在本批）：剩余 ~3.2k 行仍是 simulator 核心（命令分发 / 任务 / 遥测发送 / 传感器 / 自主链路），进一步拆分需按状态边界设计（非纯搬移），另立后续批次。

### feat(contract) — 响应字段契约从 7 视图扩到 44 视图（含 5 个写端点响应）

2026-12-30 收口 12-27 报告 P1 项 8 的字段契约部分（「只守 7/440 视图 = 1.6%」）：

- `scripts/check-api-field-contract.py` 的 `VIEWS` 从 7 → **44**（新增 37 个视图）：告警事件/规则、围栏/限制区、RID 快照、通信拓扑/链路质量、基站快照、编队、配送、运营报表、机巢指标、缺陷、巡检模板/报告、测绘任务、感知轨迹、安防设备、离线报警、健康/环境/链路质量/载荷环境台账、审批、License、场景发射、应急指令、空地协同（start/evaluate/report）、热成像/多光谱任务、热成像状态；**写端点响应** 5 个：`POST /auth/login`、`POST /auth/keys`（+ toMaskedDto）、`POST /mapping/tasks`、`POST air-ground start/evaluate`。
- `docs/api-field-contract.json` 重新生成（44 视图，+724 行）；删键/改名 = 破坏性变更（红），加键 = 兼容（info），口径不变。
- 契约门禁自测（extraction / inherits / unknown view / zero-key rejected）保持通过；无测试改动（Java / 前端计数不变）。

### docs(changelog) — CHANGELOG 归档 + 顶层小节 ≤2 门禁（取代 396 节平铺计数）

2026-12-30 归档（12-27 报告 P2 项 9）：

- `CHANGELOG.md` 只保留 `## [Unreleased]`（当前变更入口，新条目追加在 `### ` 子标题下）与最新版本 `## [1.0.8]`；原 395 个 `## [Unreleased]` 历史小节 + `[0.1.0-SNAPSHOT]` + 旧结构说明/版本索引整体移入 `docs/CHANGELOG-ARCHIVE.md`（冻结只读）。
- `scripts/check-repo-hygiene.py` 第 2 项：从「数 `[Unreleased]` 小节 vs 头部/索引两处声称」改为「顶层 `## ` 小节 ≤2 且必含 `## [Unreleased]`，归档文件存在」；self-test 同步（>2 节 / 缺 Unreleased / 缺归档均拦）。
- 连带修复（归档文件新增后被全仓扫描门禁扫到，均为「历史记录同 CHANGELOG 口径排除」）：
  `check-maven-incantations.py` 的 `SKIP_FILES` 加 `docs/CHANGELOG-ARCHIVE.md`（旧验收记录里的 `mvn -pl` 原文不再按当前指令校验，与 `CHANGELOG.md` 同口径）；`check-python-test-count.py` 跳过 `CHANGELOG-ARCHIVE.md`（历史「0 个用例」是当时陈述，不改写不校验）；`check-revert-looking-diff.py` 新增「内容搬到别的文件」豁免（删除行 ≥80% 原样出现在同 diff 新增行 ⇒ 搬迁不是回退）+ 自测第 4 例——否则 CHANGELOG 25k 行归档会被 revert 门禁误判。
- 文档：`docs/agent-constraints.md` 的 CHANGELOG 计数/冲突约束更新为归档后口径；README 文档篇数 65→66。
- 计数：无测试改动（Java / 前端计数不变）；CHANGELOG 不再需要每 PR 同步小节数（固定 1 个 `## [Unreleased]` + 1 个最新版本小节）。

### fix(release) — 首次 tag 发布演练（v1.0.8 成功）+ 修空 SBOM（fs→rootfs + 非空断言）

2026-12-29 首次 tag 触发发布演练：tag `v1.0.8` → `9c6543e9`（master CI run 52475809806 success），
`release.yml` run 52484364311 全流程 success——verify-ci 首轮命中 → 版本对齐 1.0.8 → Java SDK 构建
→ Python SDK 构包 → GPG 导入 → 缺 Maven Central 凭据跳过 deploy（`::warning::`）→ SBOM → GitHub
Release v1.0.8（附件 6 个：jar / sources / javadoc / whl / tar.gz / sbom.cdx.json；release notes
由 `extract-release-notes.py` 取 CHANGELOG `## [1.0.8]` 小节）。演练同时揪出一处静默缺陷并修复：

- **空 SBOM**：`Generate SBOM (CycloneDX)` 用 `scan-type: fs` 扫 `sdk-java/target`——trivy fs 按设计
  跳过 .jar/.war/.ear（只扫 pom.xml / 锁文件），产出的 `sbom.cdx.json` 是 components=[] 的空 SBOM
  （985 字节，JSON 合法所以静默通过；v1.0.8 Release 附件里就是这份）。
- **修复**：`scan-type: rootfs`（trivy 口径：jar 用 rootfs 扫；runner 探针 run 52487304810 实测扫到
  `library io.aerofleet:nexussky-sdk-java:1.0.8`；rootfs 首次会下载 trivy-java-db ~976 MiB 到
  trivy 缓存，3 天内复用）；新增 `Verify SBOM is non-empty` 步骤——出附件前断言 components 非空，
  空 SBOM 直接 exit 1。
- **门禁**：`scripts/check-release-config.py` 第 10 项（必须 `scan-type: rootfs` + 必须有
  「SBOM 非空」断言步骤）+ 自测 2 例；docstring 检查项补 8–10。
- **文档**：`docs/release-runbook.md` §6 首次演练记录（v1.0.8 结果、跳过 deploy 时无 `.asc` 附件、
  SBOM 只列 SDK 自身 jar）、§7 核对项修正。
- 计数：无测试改动（Java / 前端计数不变）；CHANGELOG 小节 395→396。

### ci(ui-audit) — UI 审计去掉 8 视图子集限制，改跑全量可审计视图（36）

2026-12-30 收口 12-27 报告 P1 项 7 的 ui-audit 部分（「UI 审计 8/45 视图」）：

- `ci.yml` 的 `ui-audit` job 去掉 `UI_AUDIT_VIEWS=control,dashboard,dock,sensing,roc,opsreport,defect,fleetops` 子集限制——不设该 env 即全量：`ALL_VIEW_KEYS` 46 − 冻结 10 = **36** 个可审计视图（另移动端 4 视图固定抽样）；注释同步。
- 预估耗时：OFFLINE 模式每视图 ~3.7s（2500ms 等待 + 1100ms 渲染 + 导航）≈ +2 分钟；job timeout 15 min 不变，以 PR CI 的 UI Audit job 实测为准。
- 无测试改动（Java / 前端计数不变）。

### fix(deps) — js-yaml 4.3.2→4.3.3（CVE-2026-162278 / GHSA-2xrw-5p2q-h55j，Security Scan 新公告）

- 2026-12-30T21:02Z 新发布的 high advisory：js-yaml 3.x/4.x 在复杂（序列）mapping key 里对同一 alias 扁平 fan-out 做 key 归一化时 CPU/内存二次方放大（~1 MB 输入可触发 V8 不可捕获 OOM 杀进程，影响 4.0.0–4.3.2）；4.x 首个修复版 **4.3.3**。
- 修复（由他线 PR #501 → `f11c40bd` 先合入，本 PR 保留记录）：`gcs-web/package-lock.json` 的 `node_modules/js-yaml`（eslint / @eslint/eslintrc 传递 dev 依赖）`4.3.2 → 4.3.3`、`resolved` 改 `registry.npmjs.org`、tarball sha512 `…IFwq8…`；`gcs-web/package.json` 增 `overrides: {"js-yaml": "4.3.3"}` 钉死传递版本。
- 排障留档（EINTEGRITY）：手写 lock 的 `integrity` 曾把 `…IFwq8…` 的小写 `w` 抄成大写 `W` → CI `npm install` 报 `EINTEGRITY`（npm 日志里 wanted/got 两串肉眼看似相同，逐字符比对才见第 33 位大小写不同）；结论：**lock 哈希必须由 tarball 计算写入，不要从终端输出手抄**（`openssl dgst -sha512 -binary <tgz> | openssl base64 -A`）。
- 本地验证：`npm audit --package-lock-only --registry=https://registry.npmjs.org --json` → high 0 / critical 0（仅 1 moderate semver），`scripts/check-npm-audit.py` 通过；注意 `npm audit` 走 npmmirror 时 audit 端点 404（需公共 registry）。
- 无 Java / 前端测试改动。

### docs(drift) — 外部审计确认的文档漂移与测绘照片假 URL 清理

- 审计核对确认并修复的文档漂移：`frontend-dev-guide.md` 版本表（MapLibre GL 4.7.0→6.11.2、Vite 5.4.11→6.4.6、Three.js 由「CDN」改为本地 `/vendor/three.r128.min.js`）并同步 §8.1 加载机制/§8.6 `THREE_CDN`→`THREE_SRC`；`contributing-guide.md` 根 POM 模块数 5→7（补 `orchestration-core` / `regulator-sim` 两行）、`sdk-java` 技术栈「纯 Java 17」→「Java 11（`release 11` 字节码）」（与 `sdk-java/pom.xml` / `docs/jdk-compatibility.md` 一致）、扩展消息段 30000–30063→30000–30066；`README.md` 目录树扩展消息段同步 30000–30066；`PRODUCT-POSITIONING.md` §6.5 标题「开源 / 私有化部署」→「私有化 / 可裁剪部署」（与 LICENSE/README「专有软件、不是开源项目」口径一致）；`stage-facts.json` `as_of` 2026-11-09→2027-01-01（当日重跑 `check-positioning-facts.py` 验证）。
- 代码诚实边界/可读性：`PhotoCaptureService` 不再返回假 URL `https://storage.mapping/photos/<id>.jpg`（`url=null`，与 `MappingResultService` 2026-10-12 外部评估整改同口径；当前没有真实影像存储/摄影测量管线）；`GeofenceInterceptService` 日志与 javadoc 的限飞区开关键名修正为真实配置键 `aerofleet.geofence.restriction.intercept-fail-closed` / `intercept-enabled`（原写 `restriction.fail-closed` / `restriction.enabled`，运维照日志改键无效）。
- 未改（审计判断项，留待产品/架构裁决）：geofence `intercept-fail-closed` 默认 false（HTTP 限飞区数据源尚未实现、默认 MOCK；直接翻 true 会在数据不可用时全量拒发命令）；命令接口幂等键（`docs/idempotency-contract-inventory.md` 已登记缺口并钉住现状测试）；`@Scheduled` 多实例锁（`deploy/k8s/cloud-backend.yaml` replicas=1，License 配额单实例口径已在 `docs/commercialization-plan.md` 注明）；WS 单 4096 扇出队列（已有 `ConcurrentWebSocketSessionDecorator` 慢客户端断开防线与 droppedFrames 指标，属容量设计非缺陷）。
- 核验澄清：mavlink-core 单测 545 与 README 一致（surefire 实测 + `check-test-count-docs.py` 门禁通过）；`docs/project-review-2026-12-20.md` 的「CI 44 个 check」是 12-26 当时口径（含 PR 事件检查），当前 master commit check-runs 43、PR 45（含 Trivy/CodeQL 伞形 check-run）、分支保护 required 41。
- 无测试改动（Java / 前端用例数不变）。

### fix(web) — 最后 4 个面板裸 fetch 收编到统一 API 层

- `CvEvalPanel` / `RidPanel` / `OpsReportPanel` / `RouteTemplatePanel` 原先直接 `fetch`（手动拼 Authorization，绕过 `jsonFetch` 的超时、401 刷新与全局错误事件）；#502 已收编 Roc/Sensing 两处，本批收完剩余 4 处：
  - `api.js` 新增 `getCvEvalMetrics` / `resetCvEval` / `getRidStatus` / `getOperationsReport` / `generateRouteTemplate`；`RouteTemplatePanel` 的两阶段下发改用既有 `api.uploadMission` / `api.sendCommand`。
  - 行为保持：CvEval 轮询/重置、RID 403→「需要管理员权限」占位、OpsReport 的 groupBy/days、RouteTemplate 四模板请求体与错误文案（含状态码）均保留；OpsReport 另加响应形状守卫（非对象/缺 `summary` → 「报表响应格式异常」而非渲染期 TypeError）。
  - 测试：`adminOnlyViews403.test.jsx` 的 RID 三条从 `fetch` 桩改为 `api.getRidStatus` mock（403/500/200）；`routeTemplatePanel.test.jsx` 的 api mock 补 `api` 方法转发 fetch（Authorization/Content-Type 断言不变）。
- 无测试计数改动（Java 6920 / cloud-backend 4621 / 前端 728 不变）。

### docs(sitl) — 扩展消息段口径 30000–30063/51 条 → 30000–30066/54 条

- `docs/sitl-integration.md` 11 处（含目录锚点 `#7-nexussky-扩展消息30000-30066`）与 README / contributing-guide / integration-guide / competitive-analysis 的现行口径对齐（2026-12 新增 30064–30066 三条消息后遗留的过期数字）。
- 无测试改动（Java / 前端计数不变）。

## [1.0.9] — 安全复核补修（Mesh / CellTower / SatLink WS）+ 发布 SBOM 修复 + CHANGELOG 归档

2026-12-30。发布基点：`7e186ac0`（2026-12-30 推送 `origin/master`）。判定口径：v1.0.8..v1.0.9 =
6 commits（全 squash，0 merge；含本发布记录提交），0 个 `!` 破坏性变更。发布版本号 1.0.9 由
`scripts/set-release-version.py` 按 tag 在发布 runner 上即时改写（开发期 pom 保持 `0.1.0-SNAPSHOT`、
sdk-python 保持 PEP 440 口径，不提交回仓库）。

### 1. 安全 / 租户隔离复核补修

独立复核已合并的 #482（PR-D 遥测派生读面）与 #486（PR-E WS 推送逐域渲染）后确认并修复的遗留问题：

- **#490**：`MeshTopologyService.getAllSnapshots` 对每个返回快照复用 `filterVisibleNeighbors`，
  `GET /api/v1/mesh/topology` 不再向租户 ADMIN 暴露他租户邻居的 sysid / RSSI / 链路质量；
  `CellTowerTopologyService.visibleTerminalCount` 让 `GET /api/v1/celltowers` 的 `terminalCount`
  只统计接在调用者可见基站上的终端；`DeviceRegistry.isVisibleToScope` 显式拒绝 `NO_ACCESS` 哨兵。
- **#492**：`SatLinkPusher` 改用 `broadcastByTenantScope` 逐租户域渲染，新增
  `SatLinkMonitorService.getRouteDecisionsForScope(scope)` 对 reporter 与 `pathNodes` 中已登记设备
  两端过滤——修复调度线程无租户上下文时只按 reporter 分桶导致的跨租户 `pathNodes` 泄露。
- **回归测试**：在既有用例补齐 Mesh 全量快照/邻居、CellTower 控制器终端计数、NO_ACCESS 与
  SatLink pusher 级租户 7/8/全局断言；不增删测试用例数（Java 6920 / cloud-backend 4621 不变）。
- **仍留待后续（Low，不影响本版修复结论）**：离线报警全局聚合统计（`/edge-ai/stats` 计数/时间、
  缓存 `evictedCount`）与 #486 空域空帧/全局版本侧信道；详见独立复核报告。

### 2. 发布链 / SBOM

- **#491**：`release.yml` 的 CycloneDX SBOM 从 `scan-type: fs` 改为 `rootfs`（`fs` 按设计跳过
  `.jar/.war/.ear`，v1.0.8 首次发布因此产出 985 字节 `components=[]` 空 SBOM）；新增
  `Verify SBOM is non-empty` 步骤，空 SBOM 直接失败；`scripts/check-release-config.py` 第 10 项 +
  自测 2 例。
- **v1.0.9 是 SBOM 修复后的首次发布**：GitHub Release 的 `sbom.cdx.json` 应包含 SDK jar 组件
  （非空由发布步骤强制；验收时人工复核附件大小与 components）。
- **已知限制**：缺 Maven Central 凭据时仍跳过 deploy（不产出 `.asc` 签名附件）；SBOM 仅列 SDK 自身 jar。

### 3. 契约 / 文档 / 变更日志

- **#495**：`scripts/check-api-field-contract.py` 响应字段契约从 7 视图扩到 44 视图（覆盖告警/围栏/RID/
  通信/基站/编队/配送/报表/机巢/缺陷/巡检/测绘/感知/安防/离线报警/台账/审批/License/场景/应急/
  空地协同/热成像/多光谱等；含 5 个写端点响应），同步 `docs/api-field-contract.json`；删键/改名门禁口径不变。
- **#494**：`CHANGELOG.md` 归档——原 395 个历史 `[Unreleased]` 小节 + `[0.1.0-SNAPSHOT]` + 旧版本索引
  整体冻结到 `docs/CHANGELOG-ARCHIVE.md`；`CHANGELOG.md` 只保留当前 `## [Unreleased]` 与最新版本
  `## [X.Y.Z]` 两个顶层小节（`check-repo-hygiene.py` 顶层 `## ` ≤2 门禁）；`## [1.0.8]` 在本版发布时
  移入归档；README 文档篇数 65→66。
- 本发布记录本身即验证归档后的新结构：`## [Unreleased]` + `## [1.0.9]` 两个顶层小节，版本索引新增 v1.0.9 行。

### 4. 升级注意

- 0 个 Conventional Commits `!` 破坏性变更。
- 租户隔离进一步收紧：`/mesh/topology` 邻居列表按调用者可见性过滤、`/celltowers` 顶层终端计数按
  可见基站统计、SatLink WS 路由决策按租户域对 reporter/pathNodes 两端过滤；依赖旧宽口径的运维脚本
  应改用全局管理员或对应租户凭证。
- 离线报警全局统计与 #486 空帧侧信道尚未修改，仍按既有口径运行。
