# NexusSky（天枢）演进路线图

> 面向「单终端 / 多终端」两类场景，逐步补齐 6 类需求 × 10 项能力 × 3 类硬件交互。
> 核心哲学延续项目基线：**软件协议层先行、数据源可替换**——真硬件接入时替换的是
> 数据源而非架构。每个里程碑走完整 SDD（Spec → Design → Tasks → Develop → Test → Review → Verify）。

## 一、现状基线（已具备，无需重做）

- **协议栈**：MAVLink v1/v2 编解码 + UDP 传输，CRC 与官方逐字节一致（30+ 消息）
- **单机闭环**：任务上传 → ARM → 航点飞行 → 拍照/目标跟踪/地理定位 → RTL → failsafe → 日志
- **多机路由**：sysid→源地址路由表，命令不串线（P0）
- **物理引擎 v2**：加速度/协调转弯/bank/姿态，传感器故障注入（P1）
- **链路损伤**：延迟/丢包(Gilbert-Elliot)/带宽/分区 + 7 画像（link-sim）
- **机载 failsafe**：链路/电量/GPS 三触发，PX4 语义
- **感知闭环**：合成目标世界 → 相机投影 → 地理定位 → 目标跟踪（投影简化）
- **角色调度**：Leader/Worker/Relay 状态机 + 多目标分配（Batch F，可解释规则）
- **灾害应急通讯组网**：QoS 优先级队列 + 分簇路由 + 异构链路桥接 + Budget 模式 +
  丐版 Mesh(ESP-NOW/LoRa) + AMG8833 热源搜救 + 卫星中继增强(天通/铱星/星链) +
  厂商协议适配(海康/大华/宇视/ONVIF) + 灾区通信隔离 + 灾害态势面板（P2）
- **动态 MAX_HOPS 集成（FR-18）**：DynamicMaxHops 按网络节点数自适应跳数上限
  （≤20→15, 21-50→20, >50→25, 上限30），`dynamicMaxHopsEnabled` 默认 false 向后兼容（P3）
- **真实卫星接入预留**：天通/铱星/星链三种卫星通信系统占位实现类，统一 SatelliteLink
  接口框架，为真实卫星硬件接入预留接口（P3）
- **代码审查**：6 轮收敛性审查完成，累计修复 52 个问题（4C + 12M + 5m + 11P1 + 20 新增），
  6942 单测全绿（Java surefire 实测；前端已有 728 例 vitest——api.js 会话/预算    档位/WS URL、组件逻辑、孪生同步换算与分桶、M11 决策三帧归一化；Playwright
    真浏览器 E2E 4 例已于 2026-10-04 补齐，见 docs/devops-enhancement-plan.md CI7）
  > 第六轮（2026-10-02）明细见 CHANGELOG「Unreleased — 第六轮审查」。此前此处写
  > 「6 轮 / 32 问题 / 旧值 3230 单测」，其中 3230 已过期两年多、且第 6 轮在 CHANGELOG
  > 无记录——第六轮补齐了这条记录，单测数则由新增的 CI 门禁持续保证不会再次过期。
- **新功能扩展方案全部完成**：P0–P3 + Wave 1-2（M0a–M13、4a、P2、P3）+ 代码审查全部收尾
- **消息/命令生产者清零（2026-10-05）**：52 条自定义消息与 8 条自定义 MAV_CMD 在
  仓库内全部有真实生产者——最后一轮补齐 6 类 WS 帧（M10 的 30048-30050、4a 的
  30057-30059）与 4 条 MAV_CMD（30080-30082 环境配置 REST、30085 载荷查询），
  详见 CHANGELOG「Unreleased — 边界清零」与 README 边界条目（M10 补记在案）。
- **低空经济需求调研 v2**：67 个来源、逐条核验，形成合规/付费场景/出海三优先级建设基线

## 二、分阶段里程碑

### M0 基座补齐（通信 + 环境，两条线可并行）
| 编号 | 方向 | 交付物 | 依赖 |
|---|---|---|---|
| M0a | **mesh 组网落地** | 一跳静态中继代码 + 单测 + e2e-mesh，预留动态路由扩展点 | mesh-relay-design.md（方案已细化） |
| M0b | **环境气象机制** | 温度/湿度/天气/风力模型 + 告警 + 对应 MAVLink 消息 | 无 |

- M0a 是「多终端」的通信地基；M0b 是「喷洒(风)/物流(天气)/表演(风)」的横切能力。
- **第一批先做 M0a**：方案已细化、风险最低、见效最快，且是 M1 的前置。

### M1 多终端协同演示切片（编队表演 + 灯光）——用户首选
| 交付物 | 说明 |
|---|---|
| 编队队形生成 | 几何队形（横列/纵列/V 形/圆环）导航点下发 |
| 动作同步 | 队内时间/相位同步（基于心跳时钟），多机齐动 |
| 灯光控制 | MAVLink LED/灯光命令建模 + 模拟器灯效 + GCS 观察 |
| e2e | 3+ 机编队起飞 → 队形变换 → 灯光闪烁 → 返航，全程可演示 |

依赖：M0a（多机通信）、Baseline（角色调度 Batch F）。

### M2 行业应用：执行机构抽象 + 喷洒/物流
| 交付物 | 说明 |
|---|---|
| Actuator 抽象 | 通用执行机构接口（喷洒泵/抛投器），模拟器造假数据源 |
| 喷洒任务类型 | 航线喷洒 + 流量控制 + 药量监测（受 M0b 风影响） |
| 抛投/物流 | 抓取/投放机构 + 负载模型 + 配送站点序列 |

依赖：M0b（风/天气）、M0a（集群作业）。

### M3 感知成像增强：多光谱/热成像/避障
| 交付物 | 说明 |
|---|---|
| 真实 CV 接入点 | 把投影简化替换为模型输出 (u,v,kind) 的接入点做实 |
| 多光谱/热成像 | 遥感载荷抽象（NDVI/温度场），替换数据源不变链路 |
| 避障/深度感知 | 空间感知升级：深度/点云抽象 + 避障命令 |

依赖：Baseline（CaptureService 真值通道已预留替换点）。

### M4 硬件数据接入抽象：相控阵雷达/动力气动/其余遥感
| 交付物 | 说明 |
|---|---|
| 相控阵雷达载荷 | 协议抽象 + 扫描/目标接入（软件层，接真雷达时替换数据） |
| 动力系统气动级 | 旋翼气动模型升级（推力/转速/桨效，替换 DronePhysics 运动学） |
| 遥感扩展 | LiDAR/IMU 融合等（M3 传感器抽象体系复用） |

依赖：M3（传感器抽象体系）。

### M5 应急 mesh 自愈组网（灾害通讯地基）
| 交付物 | 说明 |
|---|---|
| 多跳动态路由 | AODV-lite 协议：RREQ/RREP/RERR，按需建路，帧级 TTL/hopCount |
| 拓扑发现 | 周期 HELLO 广播，邻居表维护（sysid→addr→lastSeen→linkQuality） |
| 自愈重构 | 邻居超时 → 标记链路断 → 触发 RERR → 受影响节点重新 RREQ |
| 路由度量 | 跳数 × W1 + RSSI × W2 + 端到端延迟 × W3 |
| 网状拓扑 | 不限链式，支持任意 DAG/网格拓扑 |
| MAVLink 新消息 | MeshHeartbeat(30030) / MeshRouteRequest(30031) / MeshRouteReply(30032) / MeshRouteError(30033) / MeshNeighborTable(30034) |

依赖：M0a（一跳中继基础）。**M5 是 M6/M7/M8/M9 的核心地基。**

### M6 移动基站载荷抽象（无人机即基站）
| 交付物 | 说明 |
|---|---|
| 基站制式 | LTE micro-cell / WiFi mesh / LoRa 三种制式抽象，统一接口 |
| 覆盖模型 | 与地形、飞行高度、发射功率相关 |
| 容量模型 | 并发用户数 / 吞吐量 / 时延，超载触发拒绝或负载均衡 |
| 终端接入仿真 | 地面终端（手机/对讲机/传感器）注册、心跳、漫游切换 |
| 跨无人机漫游 | 终端从机 A 覆盖区移到机 B 覆盖区，无缝切换 |
| MAVLink 新消息 | CellTowerStatus(30035) / CellTowerConfig(30036) / CellHandover(30037) / GroundTerminalRegister(30038) |

依赖：M5（mesh 自愈组网提供机间通信 backbone）。

### M7 多层级中继：空-空-星-地（卫星中转）
| 交付物 | 说明 |
|---|---|
| LEO 星座模型 | 卫星轨道运动、可见窗口计算、过境切换、链路参数（延迟/带宽/中断） |
| 层级定义 | L0: 地面终端 → L1: 低空 mesh → L2: 高空中继机 → L3: LEO 卫星 → L4: 地面站 |
| 层级路由 | 近端优先：L1 可达不升 L2；不可达逐级升级 |
| 卫星链路模型 | 高延迟(50-500ms)、可中断（过境窗口）、带宽受限 |
| 跨层级切换 | 按策略：延迟最优 / 带宽最优 / 可靠性最优 |
| MAVLink 新消息 | SatLinkStatus(30039) / SatPassSchedule(30040) / HierarchicalRouteDecision(30041) |

依赖：M5（mesh 路由基础）。

### M8 复杂地形适配（山地/森林/沼泽/老城/超高层）
| 交付物 | 说明 |
|---|---|
| 地形分类 | 山地/丘陵/森林/沼泽/老城密集/超高层/自然保护区 → TerrainType 枚举 |
| RF 传播增强 | 植被衰减(ITU-R P.833)、建筑穿透(ITU-R P.2109)、沼泽反射、多径、机间传播 |
| 飞行约束 | 限飞区（自然保护区）、安全高度（超高层附近）、风切变（山地）、沼泽禁飞 |
| 灾害地形变更 | 地震→建筑倒塌→遮挡模型动态更新；泥石流→地形高程变更 |
| MAVLink 新消息 | TerrainTypeMap(30042) / TerrainUpdate(30043) / FlightRestriction(30044) |

依赖：M5（mesh 路由需地形感知做 NLOS 中继规划）。

### M9 应急任务编排（全流程闭环）
| 交付物 | 说明 |
|---|---|
| 全流程编排 | 灾区测绘 → 覆盖规划 → 组网部署 → 持续服务 → 自愈重构 |
| 覆盖优化 | 给定灾区范围 + 可用无人机数 → 最优部署方案 |
| 动态重构 | 无人机损毁 / 电量不足 → 重新规划拓扑 + 通知终端漫游 |
| 优先级调度 | 搜救通讯 > 指挥通讯 > 灾区测绘 > 常规巡检 |
| 灾害场景预设 | 地震/泥石流/火灾 预设场景，一键启动对应编排 |
| MAVLink 新消息 | EmergencyMissionPlan(30045) / CoverageOptimization(30046) / EmergencyPriority(30047) |

依赖：M5 + M6 + M7 + M8（全部完成后才能编排）。

### M10 集群智能调度（多机任务分配 + 冲突避免） ✅ 已完成（WS 帧生产者补齐 2026-10-05）
| 交付物 | 说明 |
|---|---|
| 任务分配引擎 | 综合评分算法：能力匹配(40%) + 电量因子(30%) + 距离因子(20%) + 优先级(10%) |
| 冲突避免 | 航迹交叉检测 + 时空预留 + 安全距离约束 |
| 任务队列管理 | 优先级队列 + 全量重分配（无人机损毁后触发） |
| MAVLink 新消息 | TaskAssignmentMsg(30048) / ConflictAlertMsg(30049) / TaskStatusMsg(30050) |

> **2026-10-05 补记**：30048/30049/30050 三帧接上云端生产者，不再是"仅协议
> 定义"——`TaskAssignmentService` 在 assign/reassign/poll 及新增 REST
> `/tasks/{id}/start|complete` 生命周期端点上发布任务帧与状态帧
> （ASSIGNED/IN_PROGRESS/COMPLETED/ABORTED 四态）；新增 `ConflictScanService`
> 5s 周期 + POST `/scheduling/conflicts/scan` 对在线无人机 4D 轨迹预测两两
> 扫描发布 30049（type 映射 HEAD-ON→COLLISION、CROSSING/OVERTAKE→PATH，
> severity 按冲突倒计时分档）。诚实边界：TaskStatus FAILED(3) 无生命周期
> 路径；ConflictType AIRSPACE(0) 不属机对扫描；taskId 为字符串哈希 u32
> 非可逆映射。

依赖：Baseline（DeviceRegistry 多机状态）。

### M11 自主决策引擎（AI 飞行策略） ✅ advisory + 执行级 + ADAPT_PATH 任务改写均已接线（执行级默认关闭，2026-10-04；GCS 可视化 + 复合任务尾 2026-10-05）

> ⚠️ **产品层已冻结（2026-11-29 裁定）**，见 `PRODUCT-POSITIONING.md` §1.5：不再新增功能、不进销售叙事、
> 不进定价档承诺；本节保留工程实现状态记录。解冻条件见 §1.5「延伸闸门」。

> **状态沿革**：第六轮审查发现全部代码（`io.aerofleet.sim.ai` 14 类 3513 行）只被
> 单元测试引用、从未执行，状态由「✅ 已完成」改为「库已完成 / 未接线」。同日完成
> **advisory 接线**：新增 `AutonomyAdvisor`，`VirtualDrone.tickOnce` 以 1Hz 驱动
> `DecisionEngine` 评估态势，主决策类型**变化沿**经 STATUSTEXT 下发建议文本。
> 2026-10-04 完成**执行级接线**：新增 `AutonomyExecutor`，与 advisory 共用同一
> 变化沿——RTL / EMERGENCY_LAND 经与 failsafe 同一条 RTL 程序落地，AVOID 压全局
> 巡航限速 50%，`DECISION_EVENT(30051)` 首次有了机载生产者。四条仲裁：
> **默认关闭**（`--autonomy-exec`）、**FailsafeController 永远优先**（任一触发沿
> 激活即不抢杆并复位限速）、**仅 ARMED/MISSION 可执行**、变化沿驱动。
> 同日补齐 **ADAPT_PATH 执行级**：`VirtualDrone.executeAdaptivePath` 对剩余
> 任务航段（全 NAV_WAYPOINT 且 ≥2 个）跑 `AdaptivePathStrategy.adaptPath`
> 三算法（风补偿 / 能耗最优速度 / Dubins 30m 圆弧尖角平滑），尖角插点经
> `MissionStore.replaceTail` 原地改写任务尾部，同一拍公告
> `ADAPTIVE_PATH(30052)` 真实新航点（此前全仓零生产者）；能耗速度经巡航限速
> 表达且 clamp ≤1.0（只能降不能升），路径无变化则不发公告。M12 的
> `SensorFusionEngine`（EKF）与 `VideoStreamAnalyzer`（经典 CV）已于同日经
> `EdgeInferenceRunner` 接入（见下节），「其余策略/规划器仍只被 ai 包内引用」
> 的边界收窄为其余 7 类。2026-10-05 补齐 **GCS 可视化**：决策三帧
> （30051 / 30052 / 30053）此前经 cloud-backend WS 转发后在前端零消费，
> gcs-web 新增「AI 决策」面板（tab `aidecision`）展示决策事件流 / 自适应
> 航迹改写 / 边缘任务三条事件流（`utils/aiDecision.js` 纯函数归一化，13 例
> vitest）——AI 为什么改航、改成了什么，操作员自此在 GCS 可见。同日补齐
> **复合任务尾**：含拍照/悬停/RTL 等非航点指令的任务此前整体跳过适配（一条
> 拍照指令就废掉全部改写），现只平滑剩余头部连续 NAV_WAYPOINT 段，段终点
> 之后的项原样拼接（仅重编 seq，指令/坐标/参数一字不动）——真实航测任务的
> 典型形态（航点串 + 相机触发 + 返航）自此可被适配；ai 包 7 类「未接线」
> 守卫同日加完备性断言（新增行为类不归类即判红，数据/值类型白名单显式化）。

| 交付物 | 说明 |
|---|---|
| 决策引擎 | 策略模式：返航(RTH) / 避障 / 自适应航迹，按场景切换 |
| 返航策略 | 电量/GPS/链路触发，最短安全路径 |
| 避障策略 | 雷达/视觉感知输入 → 速度限制 / 航点偏移 / 紧急悬停 |
| 自适应航迹 | 风/天气感知 → 航迹动态调整（复用 M0b 气象数据） |
| MAVLink 新消息 | DecisionEventMsg(30051) / AdaptivePathMsg(30052) |

依赖：M0b（气象数据）、M4（雷达感知）。

### M12 边缘计算节点（机载 AI 推理 + 传感器融合） ✅ 边缘协调 + 机载推理均已接线（2026-10-04；2026-10-05 30014 逐目标上报）

> ⚠️ **产品层已冻结（2026-11-29 裁定）**，见 `PRODUCT-POSITIONING.md` §1.5：不再新增功能、不进销售叙事、
> 不进定价档承诺；本节保留工程实现状态记录。解冻条件见 §1.5「延伸闸门」。

> **状态沿革**：第六轮审查（2026-10-02）核实本里程碑曾被误标「✅ 已完成」——当时
> 边缘协调链路（cloud-backend `/api/v1/edge/*` 任务分发与结果聚合）真实可用，但
> 机载侧 `io.aerofleet.sim.edge` 6 类（`SensorFusionEngine` 9 维 EKF、
> `VideoStreamAnalyzer` 经典 CV）实现完整、单测全绿，**只被自己的测试引用**，据此
> 改标「⚠️」。2026-10-04 补齐机载接线：`EdgeInferenceRunner`（drone-sim）将两个
> 引擎接入 `VirtualDrone` 遥测主循环——2Hz 喂 GPS / IMU 速度 / LiDAR(在环时) 观测，
> 1Hz 下发 `SENSOR_FUSION_DATA(30054)`；2Hz 拍帧经 `ShotImageWriter.renderGray`
> （160×90 原始灰度，噪声 σ=6 防帧差假阳性）喂视频分析，检出即发
> `EDGE_TASK_STATUS(30053)`（视频/融合各一路任务 id）——两条消息首次有了机载
> 生产者。被动观测、**默认常开无开关**：融合结果不回写 `DronePhysics`（飞控仍用
> 真值），不驱动执行机构；`EdgeNode` 充当机载侧任务登记簿，云端调度仍以
> `/api/v1/edge/*` 为准（完整口径见 README「已知边界」）。
>
> **30014 生产者补齐（2026-10-05）**：视觉链路逐目标记录接入上报——`VideoStreamAnalyzer`
> 新增 `analyzeFrameDetailed`（与主管线共享实现，保留逐目标边界框/类别/置信度/
> 质心跟踪 ID），`EdgeInferenceRunner.visionCycle` 对每个已分类目标（vehicle→
> kind 0、person→kind 1）发一条 `VISION_DETECTION(30014)`（M3 消息，此前全仓
> 零生产者）；unknown 亮区不占协议 kind 枚举，跳过不上报。

| 交付物 | 说明 |
|---|---|
| 边缘节点框架 | EdgeNode 抽象：任务接收 → 本地推理 → 结果上报 |
| 视频流分析 | 视频帧捕获 → 目标检测(模拟) → 结果回传 |
| 传感器融合 | IMU + GPS + 气压 + 视觉 → 融合状态估计（卡尔曼滤波简化） |
| 边缘协调 | cloud-backend 统一调度边缘任务分发 + 结果聚合 |
| MAVLink 新消息 | EdgeTaskStatusMsg(30053) / SensorFusionDataMsg(30054) |

依赖：M3（感知成像）、M11（决策引擎）。

### M13 数字孪生与预测（虚拟镜像 + 趋势预测） ✅ 实时同步已接线（2026-10-04；2026-10-05 GPI 兜底 + 30056 生产者）

> ⚠️ **产品层已冻结（2026-11-29 裁定）**，见 `PRODUCT-POSITIONING.md` §1.5：不再新增功能、不进销售叙事、
> 不进定价档承诺；本节保留工程实现状态记录。解冻条件见 §1.5「延伸闸门」。

> **状态沿革**：第六轮审查（2026-10-02）核实本里程碑曾被误标「✅ 已完成」——孪生
> REST 面（`/api/v1/twin/*` 的 state/predict/compare）真实存在且可用，但唯一写入入口
> `DigitalTwinService.syncTwin` **只有测试调用，没有任何生产链路把遥测喂给它**，
> 真实运行中孪生状态恒为空，「实时镜像」语义不成立，据此改标「⚠️」。2026-10-04
> 补齐接线：新增 `TwinSyncListener`（cloud-backend twin 包）监听 MAVLink 事件总线——
> SYS_STATUS(1) 记录每机电量、SENSOR_FUSION_DATA(30054) 换算融合态喂 `syncTwin`
> （喂入源选 M12 的 EKF 融合态而非 GLOBAL_POSITION_INT 原始 GPS——兑现本节
> 「依赖 M12 边缘传感器融合数据源」，融合态是更好的物理态估计），并在每次同步后以
> 1Hz 节拍发布 `TWIN_STATE_SYNC(30055)`——该消息此前全仓零生产者，现经
> /ws/telemetry 以 "twin-state-sync" 帧按租户可见性广播给 GCS。REST predict/compare
> 自此基于真实遥测工作。gcs-web 数字孪生面板已消费该帧（2026-10-04「实时孪生
> 同步」卡片）。2026-10-05 补齐 GPI 兜底：无新鲜融合态的设备（从未收到 30054
> 或距上次超过 3s——未运行机载边缘栈 EdgeInferenceRunner，或边缘栈停发）由
> `GLOBAL_POSITION_INT(33)` 原始 GPS 兜底喂 `syncTwin`（融合态新鲜时 GPI 不
> 竞争），此前「未运行边缘栈的设备不进孪生」的边界自此消除。仍存的语义边界：
> `driftMeters` 语义为相邻两次同步的位移（孪生与物理态云内同源，非与独立
> 实测的偏差）。
>
> **30056 生产者补齐（2026-10-05）**：`TwinController` 的 /predict 端点在孪生
> 有状态时把预测结果发布为 `PREDICTION_RESULT(30056)`——时域末端点
> （predictedLat/Lon/Alt 取 horizon 秒后的落点）+ 轨迹点数 + 模型置信度，
> 经 WS_TYPE_MAP 以 "prediction-result" 帧按租户可见性广播（该消息此前与
> 30055 一样全仓零生产者）。空轨迹（孪生无状态）不发布；compare 端点内部的
> 1 秒近似预测属虚实对比用途，不发布。

| 交付物 | 说明 |
|---|---|
| 数字孪生服务 | 实时同步物理无人机状态 → 虚拟镜像（双向状态同步） |
| 轨迹预测 | 基于运动学模型 + 历史航迹 → 短期轨迹预测 |
| 场景回放 | 历史飞行数据 → 时间轴回放 + 对比分析 |
| 孪生对比 | 物理实体 vs 虚拟孪生 → 偏差检测 + 告警 |
| MAVLink 新消息 | TwinStateSyncMsg(30055) / PredictionResultMsg(30056) |

依赖：M12（边缘传感器融合数据源）。

### P2 灾害应急通讯组网扩展 ✅ 已完成
| 交付物 | 说明 |
|---|---|
| QoS 优先级队列 | 灾害场景通讯资源受限下的优先级保障（搜救>指挥>测绘>常规），带宽与转发资源按优先级分配 |
| 分簇路由 | 无人机群按地理/拓扑自动分簇，簇头负责簇内聚合与簇间转发，减少全局路由开销 |
| 异构链路桥接 | WiFi/LTE/LoRa/卫星等多链路碎片化覆盖下自动探测可用链路并按策略切换/聚合 |
| 灾区通信隔离 | 灾区内部通讯隔离保护，指定通道对外回传，防止外部干扰 |
| 灾害通信监控 | 实时监控灾区链路质量、节点存活、带宽利用率等指标 |
| 灾害态势面板 | GCS 端统一态势感知面板，可视化灾区通讯拓扑、链路状态、节点健康度 |
| 厂商协议适配层 | 海康/大华/宇视/ONVIF 统一适配，设备发现/视频拉取/PTZ 控制/事件订阅 |
| Emergency Budget 模式 | 两级预算：EMERGENCY_TOY（百元级，ESP-NOW+AMG8833+LED/蜂鸣器）/ EMERGENCY_STANDARD（千元级，LoRa Mesh+多链路+卫星中继） |
| 复杂地形飞行约束 | 地震倒塌遮挡动态更新、泥石流地形高程变更、火灾烟尘能见度影响 |
| 卫星中继增强 | 天通（高轨稳定覆盖）/铱星（低轨低延迟）/星链（低轨星座带宽最优），按灾区位置自动选择 |
| 空地协同指挥流程 | 六阶段指挥流程深化，空（无人机侦察/中继）地（安防设备/地面终端）协同 |
| 丐版 Mesh 路由 | ESP-NOW（近距离低延迟）/LoRa（远距离窄带），多跳转发+自愈重构，AODV-lite 轻量化替代 |
| AMG8833 热源搜救 | 8×8 红外热传感器阵列，废墟下热源检测与人员搜救 |
| LED/蜂鸣器控制 | 机载声光指引，帮助地面搜救人员定位无人机与标记目标 |
| LoRa 回传通道 | 窄带备用链路，主链路全部中断时保障最低限度指令传达 |
| GCS Emergency UI 适配 | Budget 模式切换/丐版 Mesh 拓扑可视化/热源搜救标记/声光控制面板 |
| MAVLink 新消息 | QoSRouteDecisionMsg(30060) / ClusterFormationMsg(30061) / DisasterModeStatusMsg(30062) / BuzzerControlMsg(30063) |

依赖：M5–M9（应急组网/基站/中继/地形/编排）、4a（空地一体化应急指挥）。

---

## Phase 2：合规与商业化（基于低空经济需求调研 v2）

> 需求基线来源：`docs/low-altitude-economy-demand-research.md`（67 源、逐条核验）
> 核心判断：合规是 2026-11-01 后的入场券；付费场景核心在"识别率/误检比/处理时间"指标层 + 机巢管控；
> 破局点在"跨品牌中立 + 数据闭环 + 合规自动化"而非功能堆砌。

### C 系列 — 合规入场券（P0，2026-11-01 过渡期硬 deadline）✅ 五项均已落地（2026-10-06 状态翻正）

> **状态翻正说明（2026-10-06）**：本节此前把 C1–C5 全部列为「待做」，而逐条核对代码
> 后确认**五项均已实现**。这是一次文档滞后于代码的净损失——C 系列带 2026-11-01 硬
> deadline，却被写成未来工作，任何读路线图做入场合规判断的人都会得出相反结论。
> 下表的「现状」列与代码路径是本轮核对结果，不是推断。

| 编号 | 方向 | 现状 | 代码实证 |
|---|---|---|---|
| C1 | **UOM 数据对接层** | ✅ 已完成（2026-10-12 深化：sim 侧状态机） | `cloud/regulator/` 23 文件；`RegulatorReportSink` 接口 + `UomReportSink`/`SimReportSink`/`NoopReportSink`；独立 `regulator-sim` 模块模拟 6 个 UOM 端点（`/api/verify\|activate\|cancel\|telemetry\|records` + `/api/reset` 用例间隔离）+ `--delay-ms`/`--error-rate` 故障注入；**`ActivationStateMachine`**：按 serialNo 的激活生命周期（幂等激活重试返同 ID / telemetry 需有效激活 / 注销后拒绝 / null 与空白序列号明确拒绝不炸连接）；`scripts/e2e-regulator.ps1`（32 KB）端到端 FR-31~39 |
| C2 | **运行识别（RID）广播** | ✅ 已完成 | `cloud/rid/` 14 文件 + drone-sim `rid/RidBroadcaster`；`OPEN_DRONE_ID_*` 官方 msgId **12900–12915**（6 条，取官方值而非自造）；`scripts/e2e-rid.ps1`（18 KB）覆盖 BROADCASTING/BasicId/Location/System + 停止后转 BROADCASTING_ERROR |
| C3 | **电子围栏硬拦截** | ✅ 已完成 | `geofence/GeofenceInterceptService` + `InterceptChain` + `InterceptVerdict` + `InterceptLogStore`；ARM/TAKEOFF 前拦截，**异常时 fail-safe DENY**（`InterceptChain` javadoc 明载）；限飞区数据源 `RestrictionDataSource` + `LocalFileRestrictionSource` + `MockRestrictionSource` |
| C4 | **PostgreSQL 持久化** | ✅ 已完成（主数据域 + 最后已知位置/电量/飞行态） | Flyway **21 个迁移**（`db/migration/V1…V22`，无 V7）；prod `ddl-auto=validate`；CI `integration` job 在真 PostgreSQL 15 上跑 Pass C（Flyway + validate + 设备登记落行） |
| C5 | **MAVLink v2 signing** | ✅ 已完成 | `MavlinkSignerFactory` **按 sysid 取签名器**（多机密钥）+ `MavlinkSigningConfiguration` 条件装配（此前四个注入点全是 `@Autowired(required=false)` 而裸 `@SpringBootApplication` 不扫 `io.aerofleet.mavlink.*`，开关打开也不签名）；`link-sim` 两个安全画像 `tamper`/`unsigned`；`scripts/e2e-signing.ps1`（37 KB，6 场景）；**验签路径已纳入 CI**（`UdpGatewaySigningTest` 8 例 + 变异测试）；密钥轮换端点就位（`SigningKeyStoreWriter` + `/api/v1/mavlink/signing/*`） |

- C1/C3/C4/C5 互相独立，可并行；C2 依赖 C1（RID 上报复用 RegulatorReportSink 通道）。
- **2026-11-01 是硬 deadline**：GB 46750 过渡期截止，不具备运行识别功能不应运行。
  → C2 已就绪，**该 deadline 的技术前置已满足**。
- **C 系列剩余缺口（不是"未实现"，是"未闭合"或"生产阶段边界"）**：
  > 本节 2026-10-10 按代码实测修订。此前把 ① ② 写成"功能缺失"，逐条核对后
  > 确认**言过其实**：① 的持久化链路本来就在工作，② 的验签也本来就 fail-closed。
  > 真正的问题是"**没人验证它在工作**"——已由新增测试补上。修订依据与证据见
  > `docs/roadmap-c-drift.md` 与 `C4TelemetryRestoreTest` / `UdpGatewaySigningTest`。

  ① **C4 完整轨迹历史仍在内存，重启后只剩"最后已知"一个点**：
     `DeviceRegistry` 有 `aerofleet.device-registry.persist`（base 默认 false、
     prod 显式 true），落库的是 `devices` 表的登记/在线/租户等 provisioning 字段；
     **最后已知位置与电量**另由 `drone_last_known_position`（V5）经
     `FlightTrackStore` 按 `PERSIST_INTERVAL` 节流落库、`@PreDestroy` 兜底、
     `@PostConstruct` 启动加载——**这条链是通的**（`C4TelemetryRestoreTest` 4 例钉住）。
     `mode`/`armed`/`protocol` 三个飞行态字段 V25 起也已落库并恢复
     （`DeviceFlightStateRestoreTest` 4 例）。**完整轨迹历史也已重建（2026-10-26 起闭合，#174）**：
     启动时 `FlightTrackStore.loadLastKnownPositions()` 末尾调
     `restoreTrackHistoryFromFlightLog()`，把每架已知机最近 ≤`maxPoints` 点从
     `flight_log` 灌回内存 deque（JSONL/DB 两路由 `FlightLogService.recentTrack` 统一处理；
     与 lastKnown 重叠的 ts ≥ 的点跳过、容量照旧截尾）——锚点
     `FlightTrackStore.java:115-169`，5 例钉住（`FlightTrackStoreRestoreTest`：
     JSONL 全链 / 重叠过滤 / 容量截尾 / DB 倒序反转 / 无 service 安全跳过）。
     **剩余边界（已知、非缺陷）**：纯 JSONL-only 模式（无 repository）启动时无
     lastKnown 可锚、不枚举 sysid 恢复——历史由 `trackFor`/`recentTrack` 按需提供
     （测试类 javadoc 已声明）。
     两个非显而易见行为：落库是**异步**的（`BatchedWriteQueue`，50 条/200ms）；
     恢复值**最多滞后一个节流周期**。已知局限：kill -9/OOM 不经历离线转换，
     最近一次 mode/armed 会丢。

  ② **C5 签名 staging 已 strict；prod 默认开启但 permissive（strict 未切）**：
     `mavlink.signing.enabled` 四个 profile 均已显式声明；**staging 自 2026-10-11 起为
     `true` + `reject-unsigned=true`（第二步已完成）**；**prod 自 2026-12-02 起为
     `true` + `reject-unsigned=false`（permissive，第 1 步），strict 未切（需单独拍板）**。
     打开 strict 是**机队范围的行为变更**——
     MAVLink v2 签名块 `linkId(1)|timestamp(6)|signature(6)` **没有 key id 字段**，
     打开即硬切换、无宽限期，未换密钥设备的帧会被整体拒绝。验签能力**本就
     fail-closed**：`MavlinkParser` 完整解析 13 字节签名块，
     `UdpGateway` 拒绝未签名帧、**按来源 sysid 取密钥**、取不到就拒、
     timestamp 防重放（`UdpGatewaySigningTest` 8 例 + 变异测试）。
     密钥轮换端点已就位（`SigningKeyStoreWriter` 原子落库 +
     `GET/POST /api/v1/mavlink/signing/*`），**刻意不提供宽限期**——协议上做不到。
     正确顺序的三步现状：**①** drone-sim 侧签名（CI 每次 flight e2e 都走签名帧通路）
     ✅ → **②** staging 观察 `signingStats`（实测 `verified=1259 rejected=0`，且先修掉了
     timestamp 非单调造成的 635 条误拒）✅ → **③** staging 收紧 `reject-unsigned`
     ✅（2026-10-11）→ **④** prod 第 1 步 ✅ **2026-12-02 起默认开启（permissive）**；
     strict（第 2 步）尚未拍板。2026-10-26 曾决定保持关闭，现按后续决策更新为
     permissive 开启；`prodProfileIsPermissive` 测试钉住当前姿态。
     这三步的姿态被 `MavlinkSigningConfigurationTest` 的两个用例钉死
     （`stagingProfileAssemblesStrict` / `prodProfileIsPermissive`），改动会被 CI 拦下。

  ③ **C1/C2 的对端都是模拟器**（`regulator-sim` / drone-sim），未与真实 UOM 平台联调。
     **2026-10-26 起立项为外部依赖主线**：真实 UOM 联调就绪清单五项见
     `docs/decisions-2026-10-26.md` 决策二；仓内可先行的差异比对框架与真实现骨架
     与用户侧「确定 UOM 对接主体」并行。GB 46750 过渡期 deadline（2026-11-01）
     针对真实运行航空器，本系统无真机在飞故不构成违约事件，不为赶日期做假动作。

  > **给后来者**：这一节曾**四次**滞后于代码（2026-10-06 的 C1-C5 全部"待做"实则均已
  > 实现；2026-10-10 修订的 ① ②；2026-10-28 复核发现 ① 的"完整轨迹历史需从 flight_log
  > 重建"实则早已闭合——#174 建的 `restoreTrackHistoryFromFlightLog` 就是照着这行写的，
  > 但正文没跟着更新）。读它做计划前请先按文中给出的**文件:行号或测试类名**核一遍。

### F 系列 — 付费场景核心（P1）

| 编号 | 方向 | 交付物 | 依赖 |
|---|---|---|---|
| F1 | **真 CV 接入 + 评测指标层** ✅ | 外部视觉源接入（`aerofleet.vision.source=external` 条件装配 + endpoint/timeout，缺失时 WARN 回退 truth）+ 三指标滑窗评测（frames/recall/latencyP95 + 85%/15% 参考线，`/api/v1/cv-eval/metrics?source=`）+ GCS CvEvalPanel + e2e-cv-eval 真飞 12 断言（2026-09-29 交付）；真实 ONNX/外部推理服务部署属生产阶段 | M3（感知成像）✅ |
| F2 | **机巢管控 + 上云 API 适配器** ✅ | Dock 状态机（开关门/换电/温控/健康）+ 无人值守定时任务；DJI Cloud API 适配器（物模型形状命令通道，sim 回环默认 / MQTT 生产 seam）；机巢利用率与运维健康度度量；GCS 机巢面板（2026-10-08 交付：9 态状态机 / 四道门控 / 日结度量 / drone-sim `dock` 子命令 / e2e-dock 全绿） | C4（持久化）✅ |
| F3 | **行业航线库** ✅ | 四类模板生成器（杆塔环绕/光伏弓字形/管线采样/岸线环）+ GCS 模板面板 + e2e 真飞（2026-10-08 交付） | Baseline（航线规划）✅ |
| F4 | **缺陷报告与工单闭环** ✅ | 缺陷领域模型（自动晋升 + 10m 去重）+ 报告导出（json/csv/md）+ 工单状态机 + 复检闭环（真拍照比对，2026-10-08 交付） | F1（CV 接入）✅ |
| F5 | **多品牌双栈网关** ✅ | DeviceGateway SPI + 协议标记 + CommandRouter 三态路由（mavlink 栈适配完整；dji-cloud 标记就位、真实对端属生产阶段，命令明确拒绝不假接线）（2026-10-08 交付） | C1（协议抽象）✅ |
| F6 | **RTK 高精度链路** ✅ | GPS_FIX_TYPE 精度等级全链（sim --rtk → 快照派生 → REST/WS → GCS 徽标），fix_type 5/6 口径对齐 PX4（2026-10-08 交付）；**2026-10-26 起为上界语义**——5/6 仅在新鲜度窗口内真的收到 GPS_RTCM_DATA 改正数时上报（GAPS §十.10-1 裁决 B 案，e2e 注入/断链双向断言）；NTRIP 服务层拉流→转发已交付（`aerofleet.ntrip.enabled` 缺省关、config-gated），真实 caster 对端属生产阶段 | Baseline（遥测）✅ |

- F1/F3/F5/F6 互相独立；F2 依赖 C4（机巢状态需持久化）；F4 依赖 F1（缺陷识别先于工单）。

### E 系列 — 差异化与出海（P2）

| 编号 | 方向 | 交付物 | 依赖 |
|---|---|---|---|
| E1 | **ROC"一控多机"席位** ✅ | 席位化交互（一操作员≤9 架）+ 批量指令逐机结果 + 警情驱动三因子建议与确认派飞 + GCS RocPanel + e2e 双机全链（2026-10-09 交付） | M10（集群调度）✅ |
| E2 | **侦测接入** ✅ | 反制雷达侦测数据源 SPI + 模拟源 + 非合作目标态势聚合（近域告警三段语义）+ GCS 侦测态势面板；**只接侦测不做反制**（2026-10-09 交付） | 4a ✅ |
| E3 | **出海合规抽象** ✅ | U-space 四服务接口（net-rid/geo-awareness/flight-authorization/traffic，USSP 角色形状）+ Remote ID 三套映射（GB46750/ASTM F3411/EU 2019/945）+ e2e 13 断言（2026-10-09 交付）；真实 USSP 互联属生产阶段 | C1+C2 ✅ |
| E4 | **5G-A 通感感知数据源预留** ✅ | 复用同一 SensingSource SPI（ISAC 模拟源 + rangeM 接入映射样板），真实网元接入属生产阶段（2026-10-09 交付） | M7 ✅ |
| E5 | **GB28181 视频接入** ✅ | 国标形状层（20 位编码/PTZ 指令码/SIP 信令/Catalog 解析）+ VendorAdapter 接入，22 例逐字节断言（2026-10-08）；**SIP 传输（#258）→ RTP/PS 媒体面（#263）→ 适配器三层接线（#272）均已交付**（信令 8 例 / 媒体 37 例 / 接线 16 例，含真 UDP 回环）；**未接**：真实设备互操作、H.264 解码、跨机收流 | 4a（ONVIF 已有）✅ |
| E6 | **运营报表与单位经济** ✅ | 架次分割+三维聚合+参数化成本模型（cost-per-hour 部署方填）+ GCS 面板 + e2e 真飞对账（2026-10-08 交付） | C4（持久化）✅ |

- E1/E2/E4/E5 互相独立；E3 依赖 C1+C2（合规抽象先行）；E6 依赖 C4（数据持久化）。

### 商业模式定位

目标客群排序：**①行业业主自建**（电力/能源集团级管控，三峡式，千万级、无准入壁垒、验收口径清晰）→ **②中小运营者合规+运营底座**（CCAR-92 持续符合性、报备工作流，月费/年费）→ **③地方政府平台分包/技术供应**（不直接投亿级大标，做中标签约方的平台层供应商）。

产品形态：专有软件（Proprietary，非开源，见 `LICENSE`）+ 私有化交付（政企/信创）+ 按接入设备/机位订阅；避开"纯 SaaS 公有云收费"。

## 三、性能优化

| 编号 | 方向 | 交付物 |
|---|---|---|
| P1 | UDP 接收线程零分配 | **已评估（2026-10-12）：不改造**。基准实测（docs/performance.md）：解析吞吐 213 万帧/秒 vs 实际负载 45 帧/秒（余量 4.7 万倍；50 机×50Hz 仍余 850 倍）；每帧分配 192B、单帧最坏 2.4μs。零拷贝改造会改变 MavlinkFrame API 语义并波及全部 payload 消费方（payload 逃逸给异步 WS 推送，池化有竞态风险）——数字不支持。重开条件：实测负载达 10 万帧/秒量级，或满载遥测下 GC 日志出现可观测 young GC 停顿（需先复现） |
| P2 | WebSocket 批量推送 | ✅ 已实现为 **1Hz 全量批量帧**（`TelemetryPusher` `@Scheduled(fixedDelay=1000)`：把所有在线机快照打包成单帧、按租户广播；类注释明确"浏览器不会被 10–50Hz 原始 MAVLink 流淹没"）。与原设计的 50ms 窗口聚合口径不同，但"减少广播次数/不淹浏览器"的目标已达成 |

## 四、工程完善（6 方向）

| 方向 | 交付物 | 状态 |
|---|---|---|
| ① 安全认证 | JWT 令牌 + Spring Security + dev-mode 白名单 + 多租户隔离 + 审计日志 + License 管理 | ✅ 已完成 |
| ② 可观测性 | Micrometer 指标 + 健康检查 + 结构化日志(logback-spring.xml) | ✅ 已完成 |
| ③ API 文档 | OpenAPI 3.0 + Swagger UI + 全局 Bearer 认证配置 | ✅ 已完成 |
| ④ 集成测试 | CI 集成测试脚本 + GitHub Actions integration job | ✅ 已完成 |
| ⑤ 前端增强 | 实时遥测图表 + 仪表盘面板 + 移动端响应式 + 38 个功能面板 | ✅ 已完成 |
| ⑥ 部署运维 | Dockerfile(3) + docker-compose + K8s 清单(7) + Helm chart(7) + nginx | ✅ 已完成 |

## 五、依赖图

```
M0a(mesh一跳) ──┐
                ├──► M1(编队表演) ──► 演示闭环
M0b(气象) ──────┼──► M2(喷洒/物流)
                └──► (横切，供 M1/M2/M11 复用)

Baseline(感知) ──► M3(成像增强) ──► M4(硬件抽象)

M0a ──► M5(mesh自愈) ──┬──► M6(移动基站) ──┐
                        ├──► M7(星-空-地) ──┤
                        └──► M8(复杂地形) ──┤
                                             └──► M9(应急编排)

Baseline ──► M10(集群调度)
M0b + M4 ──► M11(自主决策)
M3 + M11 ──► M12(边缘计算) ──► M13(数字孪生)

M5+M6+M7+M8+M9 ──► 4a(空地一体化应急指挥) ──► P2(灾害应急通讯组网扩展)

═══ Phase 2：合规与商业化 ═══

C1(UOM对接) ──┬──► C2(RID广播) ──► E3(出海合规抽象)
              └──► F5(双栈网关)
C3(围栏硬拦截)     C4(PostgreSQL) ──┬──► F2(机巢管控)
                                    └──► E6(运营报表)
C5(v2 signing)

M3 ──► F1(CV+指标层) ──► F4(工单闭环)
Baseline ──► F3(航线库) / F6(RTK)
M10 ──► E1(ROC一控多机)
4a ──► E2(侦测接入) / E5(GB28181)
M7 ──► E4(5G-A通感)
```

- M0a / M0b / M3 彼此独立，可并行；M1 依赖 M0a；M2 依赖 M0a+M0b；M4 依赖 M3。
- M5 依赖 M0a；M6/M7/M8 依赖 M5 且可并行；M9 依赖 M5+M6+M7+M8。
- M10 依赖 Baseline；M11 依赖 M0b+M4；M12 依赖 M3+M11；M13 依赖 M12。
- P2 依赖 M5–M9 + 4a，是灾害应急通讯组网的全面扩展。
- 相控阵雷达、真实气动、真实 CV、移动基站、卫星链路均为「软件层协议抽象 + 模拟器假数据源」，未来接真硬件替换数据源，架构不变。

## 六、执行纪律

1. 每个里程碑走完整 SDD；单个里程碑内尽量原子化（2–4h/任务）。
2. 代码严格落在已有模块边界内：`cloud-backend`(调度/API)、`drone-sim`(载荷/执行)、
   `mavlink-core`(新消息)、`link-sim`(中继/链路)、`gcs-web`(观察)。
3. 每个里程碑必须有回归基线：现有 6942 单测（Java） + e2e 脚本不回归。4. 边界诚实声明：工作量 = 协议抽象 + 假数据源，非真硬件实现。
5. **MAVLink msgId 全局唯一且避开官方分配带**：2026-10 治理搬迁后自定义消息统一使用私有方言段 **30000-30099**（common.xml 官方拥有 msgId 300-10000 分配带，旧 420-483 段位于其中，420/437/440 已与官方 RADIO_RC_CHANNELS / AVAILABLE_MODES_MONITOR / ILLUMINATOR_STATUS 实锤冲突，全部 51 条已等差平移 +29580）。已分配：30000-30021(M0a-M4)、30030-30047(M5-M9)、30048-30056(M10-M13)、30057-30059(4a 安防报警)、30060-30063(P2 灾害应急通讯组网扩展)、30064-30066（热成像热点 / 遥感设备环境读数 / Mesh 载荷）、30067（逐机蜂窝链路质量遥测 CELLULAR_LINK_STATUS）；新增从 **30068+** 起分配，30068-30099 为增长预留。**自定义 MAV_CMD 同步治理（2026-10）**：8 条自定义命令（原 310-312/320-322/420/421）已搬入私有区命令子段 **30080-30087**（命令与消息分属不同命名空间，数值不冲突；分段纯为日志可读性，常量收口 `MavEnums.MAV_CMD_NEXUS_*`，守卫测试防回退）。冲突防护：`scripts/mavlink-compatibility-check.py --self-test` 内嵌 392 个官方已分配 msgId 快照逐条核对。Phase 2 预估 msgId 区间：C2(RID) 使用 `OPEN_DRONE_ID_*` 官方消息族（msgId 12900-12999，MAVLink 官方分配），C5(signing) 使用 MAVLink v2 签名帧（不占新 msgId），其余 C/F/E 系列按需从 30068+ 分配。
