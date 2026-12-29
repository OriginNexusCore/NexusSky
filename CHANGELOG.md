# NexusSky 变更日志

> **结构说明（2026-12-30 归档）**：本文件只保留**当前** `## [Unreleased]` 与**最新版本** `## [X.Y.Z]` 两个顶层小节（≤2，由 `scripts/check-repo-hygiene.py` 第 2 项钉住）。原 395 个 `## [Unreleased]` 历史时间线小节 + `[0.1.0-SNAPSHOT]` + 旧结构说明/版本索引已冻结归档到 [`docs/CHANGELOG-ARCHIVE.md`](docs/CHANGELOG-ARCHIVE.md)。新增变更请**追加到 `## [Unreleased]` 小节内**（用 `### ` 子标题区分批次），不要新建 `## ` 顶层小节；发新版时把上一版本小节移入归档并新增 `## [X.Y.Z]`。发布边界以 git tag 为准（附注 tag；`git tag -n99 vX.Y.Z` 可读该版 release notes）。

**版本索引**（历史完整表见归档）：

| 版本 | 发布日期 | commit 数 | 关键交付 | 代码差异 |
|---|---|---|---|---|
| **v1.0.8** | 2026-12-29 | 336 | 首次 tag 触发端到端发布（release.yml：版本对齐 → 构建 → GPG 签名 → 无 Maven 凭据跳过 deploy → SBOM → GitHub Release；镜像 cosign keyless）；租户面收口 H1–H8 + 遥测派生读面/WS 推送逐租户域 + 决策 1B/2A/4D/5A/6A；GB28181/DJI Cloud API/机巢 MQTT/NTRIP 协议栈 + M9 四集成端口；持久化 9/9 + flight_log 冷热分层 + 计量台账；变异门 PR 路径触发 + 前端覆盖率阈值；0 破坏性变更 | [compare v1.0.7...v1.0.8](https://github.com/OriginNexusCore/NexusSky/compare/v1.0.7...v1.0.8) |
| **v1.0.7** | 2026-10-21 | 22 | e2e 十批全转硬门禅（B2 十脚本观察接入 → 五 job 转硬门禅 → 断言聚合真判红 → roc / mjpeg / phone-camera 相继接入）+ 变异测试入场（PIT 审出 4 处安全行为没人盯：限流 / XFF 信任 / 密钥掩码 / 口令哈希；基线 0.8201→0.8448）+ 挖出三处「以为有人守、其实没人守」（变异门禅自身假绿、185 行 docker-compose e2e 从未在 CI 跑过、CHANGELOG 小节计数漂移）+ 4 个真 bug（Redis 硬依赖 / 状态板冻 8 天 / 哈希链断链 / vite high 公告）；0 破坏性变更；CI 37 success + 1 skipped（run 39598501784，tag run 39608087044） | [compare v1.0.6...v1.0.7](https://github.com/Levango7/NexusSky/compare/v1.0.6...v1.0.7) |
| **v1.0.6** | 2026-10-19 | 115 | 安防取流六连救活（/events 真实事件、能力声明门控、取流面板播放、MJPEG 出口、RTSP 凭据编码、HLS 断流）+ gcs-web 前端诚实性清算（55 处「声明了却没人用」系列）；C5 签名 posture 变代码门禁；0 破坏性变更；CI 30 success + 1 skipped（run 39228507697，tag run 39231095908） | [compare v1.0.5...v1.0.6](https://github.com/Levango7/NexusSky/compare/v1.0.5...v1.0.6) |
| **v1.0.5** | 2026-10-12 | 139 | 安防 B1–B5 全线（PTZ 厂商路由、GB28181 事件订阅、设备四态+多通道、FAILED 态+失败重试、空域预约闭环）；C5 签名改逐帧单调时间戳，修高帧率遥测被误判重放；2 项破坏性变更（license 模块 5→7、AlarmTrigger.alarmId）；CI 18 job 全绿（run 38152795212） | [compare v1.0.4...v1.0.5](https://github.com/Levango7/NexusSky/compare/v1.0.4...v1.0.5) |
| **v1.0.4** | 2026-10-06 | 140 | sdk-java Java 版本兼容修复（对外交付：此前构建出的 SDK 字节码为 Java 17） | [compare v1.0.3...v1.0.4](https://github.com/Levango7/NexusSky/compare/v1.0.3...v1.0.4) |
| **v1.0.3** | 2026-09-26 | 1 | 修 jitpack.yml BOM 字符问题（v1.0.4 进一步修复 Java 兼容根因） | [compare v1.0.2...v1.0.3](https://github.com/Levango7/NexusSky/compare/v1.0.2...v1.0.3) |
| **v1.0.2** | 2026-09-26 | 未计 | 添加 jitpack.yml 指定 Java 17（`v1.0.1` tag 已不存在，无法计算基线，故无 compare 链接） | [tag v1.0.2](https://github.com/Levango7/NexusSky/tree/v1.0.2) |

## [Unreleased]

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

## [1.0.8] — 首次 tag 触发的端到端发布（release.yml）：v1.0.7 之后 336 commits（租户面收口 / 协议栈 / 持久化 / 门禁）

2026-12-29。发布基点：`87f0b2cd`（2026-12-29 推送 origin/master）。判定口径：v1.0.7..v1.0.8 =
336 commits（全 squash，0 merge；含本发布记录提交），0 个 `!` 破坏性变更。这是 `release.yml` 建立（2026-12-02）以来
首次由 tag 触发的发布演练：版本对齐 → Java SDK 构建 → Python SDK 构包 → GPG 签名 →（无 Maven Central
凭据时跳过 deploy）→ CycloneDX SBOM → GitHub Release；master 推送的镜像带 cosign keyless 签名。
发布版本号 1.0.8 由 `scripts/set-release-version.py` 按 tag 在发布 runner 上即时改写（开发期 pom 保持
`0.1.0-SNAPSHOT`、sdk-python 保持 PEP 440 口径，不提交回仓库）。

### 1. 安全 / 租户隔离（本版最大主题）

- 租户面收口 H1–H4（#473）+ H5–H8（#476）+ 复核两处（#481）：TenantFilter fail-closed、sysid body/query
  统一守卫、资源 ID 归属、报警跨租户 upsert 409、设备引用登记门禁、按 id 资源归属、机队级读泄露清单、
  编排/报警链作用域。
- PR-D（#482）：遥测派生读面（Mesh / CellTower / DisasterComm / 通信质量 / 卫星链路 / 空地协同 /
  离线报警）逐端点租户过滤 + 离线报警租户归属；PR-E（#486）：拓扑/灾害 WS 推送帧按租户域逐份渲染
  （`broadcastByTenantScope` + `DeviceRegistry.isVisibleToScope`）。
- 决策项收口：应急暂停原因按事件落库 + 重叠应急不误恢复（1B，#484）；调度 200+false 宽容语义文档化、
  变异门 PR 路径触发、场景模板 OBSERVER 复核、citytwin 归属口径（2A/4D/5A/6A，#485）。
- 其它：全局基础设施视图收紧仅 ADMIN（#459）、prod 空 license key 拒绝启动（#458）、WS 连接限流
  XFF 取信门（#316）、网关 UDP 摄入准入加固（#322）、限流在 Redis 故障时显式分流（#244/#245）、
  API Key scopes 与发布/部署加固（#448）。

### 2. 协议栈与设备接入

- GB28181：signaling（真 SIP over UDP，#258）→ media（RTP/PS，#263）→ adapter 接线（#272）→
  REGISTER 摘要鉴权（#325）→ 事件面 501 收口（#183）；外加两个厂商开放平台契约层：Dahua ICC
  OpenAPI（#264）/ Hikvision iSecure Center（#266）。
- 机巢：DJI Cloud API 第二栈（SPI 命令 → flight_task，#296）、DJI 物模型帧形状对齐（#256）、
  机巢 MQTT transport 真链路（#254/#257）。
- 其它：ONVIF live 客户端 + PullPoint 事件订阅（#178/#183）、Insta360 OSC 契约层（#269）、
  NTRIP 服务层（#173）、MAVLink PARAM 服务族（#305）、EXTENDED_SYS_STATE / AUTOPILOT_VERSION
  （#155/#158）、PX4/ArduPilot SITL 兼容修复（#169/#192/#197/#212/#214）、通信质量真实遥测接入
  （#472）、MESH_PAYLOAD 逐目的地转发 + 逐跳转发（#470/#475）、M9 四集成端口（#471）。

### 3. 持久化 / 容量 / 计费

- 持久化 9/9 收官（V32–V37，#181/#182/#186）、审计日志租户维度 + JSONL 故障日志回补（#457）、
  巡检任务/报告落库（#304）、场景表 CRUD（#347/#348）、审批申请单持久化（#384）。
- flight_log：任务归因 + 分区切换演练 + 冷热分层 + 租户索引 V51 + 保留期冷归档 + 分区缺失可观测
  （#344/#346/#416/#417/#418/#419）；备份恢复等体量演练 21.6 GiB / 97.2M 行（#477）。
- 计量：持久化计量台账（#402）、按租户精确归属报表（#399/#400）、环境/通信/状态等历史采样落库
  （#404/#405/#410/#412）。

### 4. 交付与发布链

- `release.yml` 打通 tag 触发发布（#398）；三处机械断点修复（#474：verify-ci 等待窗口 / compose
  镜像仓库前缀 / release notes 提取）；缺 Maven Central 凭据跳过 deploy + 修 MAVEN_REPOSITORY_URL
  空串覆盖（#488）。
- 镜像 cosign keyless 签名 + 前端覆盖率阈值抬到 policy 地板（#487）；仓库转入 OriginNexusCore +
  GHCR 命名空间修正（#461/#463）。
- sdk-java 暴露 M10 集群调度与 M9 应急编排 API（#374）；OpenAPI 导出含全仓 439 端点（#429）。

### 5. 质量门禁与测试强度

- 变异测试：security/surveillance 基线（0.9514，#421）、变异门 PR 路径触发（#485）。
- 前端：覆盖率阈值门禁（#359）、jsx-a11y 门禁（#426）、统一二次确认/输入弹窗（#423）、
  全局错误提示（#204）。
- 文档与契约门禁：端点数 / 配置键 / HTTP 状态码 / 响应字段契约 / 文档配置键
  （#150/#163/#202/#203/#332），空 catch 棘轮（#217）、getter 死码判档（#229/#231）、
  连续重复行卫生检查（#277）。
- 其它：质量审计 P0/P1（#420）、复核收口（#478/#479）。

### 6. 升级注意

- 0 个 Conventional Commits `!` 破坏性变更。
- 行为收紧（部署需知晓）：prod 缺 license key 拒绝启动（#458）；全局基础设施视图仅 ADMIN（#459）；
  租户可见性 fail-closed（未归属设备/围栏/编队只对全局管理员可见，#235/#238/#251/#473/#476）；
  调度删除/状态流转对他租户与不存在统一 200+false（2A）。

