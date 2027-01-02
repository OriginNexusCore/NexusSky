# NexusSky API 参考

> 更新至 2026-12-14：440 个 REST API 端点（85 个含端点 Controller；完整归类见文末）
>
> 基础设施：Spring Boot + MAVLink 协议 + JWT 认证 + OpenAPI 3.0: 注解
>
> 认证方式：除 `POST /api/v1/auth/login` 与 `POST /api/v1/auth/refresh` 外，所有端点要求
> `Authorization: Bearer <JWT>` 请求头（或 `X-API-Key`，两者等效）。在此之上还有 RBAC 角色门：
> **每个端点都必须显式声明**角色（`@RequireRole`）或公开（`@PermitAll`），自 2026-10-01 起
> 缺声明即 403（旧行为是缺声明即放行），覆盖率由 `RbacEndpointCoverageTest` 逐端点校验。
> 角色层级向上满足——`ADMIN` 可满足 `OPERATOR`/`OBSERVER` 要求；`OBSERVER` 只读，
> 写端点普遍要求 `OPERATOR`，用户/API Key/租户/地理围栏/场景模板/license 面要求 `ADMIN`。
>
> **列表上限**：列表端点接受可选 `limit` 查询参数（缺省 200、上限 2000，超出截到上限；
> 未传与 `<=0` 都走缺省）。当前覆盖 `GET /api/v1/delivery2/tasks`、`GET /api/v1/show/tasks`、
> `GET /api/v1/orch/plans`、`GET /api/v1/mapping/tasks`、`GET /api/v1/docks`、
> `GET /api/v1/users`、`GET /api/v1/tenants`、`GET /api/v1/webhooks`。
> `GET /api/v1/audit` 与飞行日志沿用更宽的独立上限（缺省 200、上限 5000）。
>
> **设备与边缘上报的凭据（对外契约）**：`POST /api/v1/edge/results`、`POST /api/v1/loRa/alarm`、
> `POST /api/v1/offline-alarm/batch-upload`、`POST /api/v1/offline-alarm/flush`、
> `POST /api/v1/alarms/events` 要求 `OPERATOR` 档凭据。凭据有两条路：
> 1. **运营态（推荐）**：ADMIN 给每台设备签独立 Key——登记设备（`POST /api/v1/devices/{sysid}`）、
>    归属租户（`PUT /api/v1/devices/{sysid}/tenant`）、签发（`POST /api/v1/auth/api-key` 带
>    `sysid`）。每机一密钥，撤销/轮换粒度=单台设备（见"API Key 管理"章节）。
> 2. **零状态引导**：部署方注入 `AEROFLEET_SECURITY_DEVICE_INGEST_API_KEY`（>=16 位），
>    启动时引导一条 `keyId=device-ingest` 的共享 API Key（库里只存 SHA-256 哈希）；
>    不注入则不介入。**这是整个部署一把共享 key**，只解决"新部署还没有账号发凭据"的
>    冷启动，运营请切换到设备 Key。
> 另：告警 SSE（`GET /api/v1/alarms/stream`）走 `EventSource`，无法携带 `Authorization` 头，
> 因此生产模式下当前不可订阅（已知未闭合项）。

## 目录

- [无人机控制](#无人机控制)
- [飞行追踪](#飞行追踪)
- [电子围栏](#电子围栏)
- [远程锁机](#远程锁机)
- [安防监控](#安防监控)
- [报警联动](#报警联动)
- [应急指挥](#应急指挥)
- [编队表演](#编队表演)
- [喷洒物流](#喷洒物流)
- [视觉感知](#视觉感知)
- [硬件抽象](#硬件抽象)
- [通信组网](#通信组网)
- [集群调度](#集群调度)
- [AI 决策](#ai-决策)
- [边缘计算](#边缘计算)
- [数字孪生](#数字孪生)
- [环境气象](#环境气象)
- [安全认证](#安全认证)
- [审计日志](#审计日志)
- [许可证](#许可证)
- [自动出警](#自动出警)
- [语音指挥](#语音指挥)
- [空地协同](#空地协同)
- [通信自适应](#通信自适应)
- [灾害通信](#灾害通信)
- [健康管理](#健康管理)
- [智能巡检](#智能巡检)
- [航拍测绘](#航拍测绘)
- [编排管理](#编排管理)
- [场景管理](#场景管理)
- [编队表演-灯光秀](#编队表演-灯光秀)
- [物流配送2](#物流配送2)
- [数字孪生-城市](#数字孪生-城市)
- [离线自治](#离线自治)
- [LoRa 回传](#lora-回传)
- [用户管理](#用户管理)
- [租户管理](#租户管理)
- [API Key 管理](#api-key-管理)
- [Webhook 管理](#webhook-管理)
- [OpenAPI 导出](#openapi-导出)
- [监管合规](#监管合规)
- [Remote ID](#remote-id)
- [限飞区](#限飞区)
- [设备归属](#设备归属)
- [CV 评测](#cv-评测)

---

## 无人机控制

### 基础路径 `/api/v1/drones`

**Controller**: `api/DroneController` | **Tag**: 无（Fleet REST API）

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| GET | `` | 无人机列表（在线/离线、电量、模式、位置、最后心跳） | - | 200 List<DroneSummary> |
| GET | `/{sysid}` | 单无人机详情（含最近 20 条告警） | - | 200 DroneDetail / 404 |
| GET | `/{sysid}/telemetry` | 获取遥测数据快照 | - | 200 Telemetry / 404 |
| GET | `/{sysid}/track` | 飞行轨迹（最近 200 点，时间升序） | - | 200 List<TrackPoint> / 404 |
| GET | `/{sysid}/mission` | 下载当前任务；离线时回读云端快照 | - | 200 {status,count,items,source,updatedAt?} / 无快照时 error |
| POST | `/{sysid}/joystick` | 虚拟摇杆（MANUAL_CONTROL 透传，轴值 -1000..1000） | {x,y,z,r} | 200 {status:"ok"} |
| POST | `/{sysid}/mission` | 上传航点任务；飞控确认成功后保存云端快照 | {items:[{cmd,lat,lon,alt,holdTime}]} | 200 {status,uploaded,source?,updatedAt?} |
| POST | `/{sysid}/commands` | 发送飞行命令（arm/disarm/start_mission/rtl/takeoff/raw） | {type,alt?,cmd?,p1..p7?} | 200 {status,result} |

#### 端点详情

**GET /api/v1/drones**
- 响应: 200 - 无人机摘要列表（含 sysid、online、battery、mode、position、lastHeartbeat）

**GET /api/v1/drones/{sysid}**
- 路径参数: `sysid` (int) - 无人机系统 ID
- 响应: 200 - 无人机详情；404 - 无人机未注册

**GET /api/v1/drones/{sysid}/telemetry**
- 路径参数: `sysid` (int) - 无人机系统 ID
- 响应: 200 - 完整遥测 JSON；404 - 无人机未注册

**GET /api/v1/drones/{sysid}/track**
- 路径参数: `sysid` (int) - 无人机系统 ID
- 响应: 200 - `[{lat,lon,alt,ts}, ...]`，最旧在前，最近 200 点；404 - 无人机未注册

**GET /api/v1/drones/{sysid}/mission**
- 路径参数: `sysid` (int) - 无人机系统 ID
- 响应: 200 - 在线下载 `{status:"ok", count, items:[{seq,command,lat,lon,alt,holdTime,frame}], source:"drone"}`；离线且存在云端快照时同样返回 `status:"ok"`，`source:"cloud"` 且带 `updatedAt`。离线且无快照返回 `{status:"error", result}`。任务快照按当前租户隔离。

**POST /api/v1/drones/{sysid}/joystick** （需 OPERATOR 角色）
- 路径参数: `sysid` (int) - 无人机系统 ID
- 请求体: `{x:int, y:int, z:int, r:int}`（x/y/r ∈ [-1000,1000]，z ∈ [0,1000]）
- 响应: 200 - `{status:"ok"}`；400 - 轴值越界；404 - 无人机未注册

**POST /api/v1/drones/{sysid}/mission** （需 OPERATOR 角色）
- 路径参数: `sysid` (int) - 无人机系统 ID
- 请求体: `{items:[{cmd:String, lat:double, lon:double, alt:double, holdTime:double}, ...]}`（最多 1000 个航点）
- 响应: 200 - `{status, uploaded, error?}`；飞控确认成功时额外返回 `source:"cloud"` 与 `updatedAt`，失败不覆盖上一份成功快照；400 - items 为空、字段非法或超过 1000；404 - 无人机未注册

**POST /api/v1/drones/{sysid}/commands** （需 OPERATOR 角色）
- 路径参数: `sysid` (int) - 无人机系统 ID
- 请求体: `{type:"arm"|"disarm"|"start_mission"|"rtl"|"takeoff"|"raw", alt?:double, cmd?:int, p1..p7?:double}`
- 响应: 200 - `{status:"ok", result:"ACCEPTED"|"MAV_RESULT_*"}`；400 - 不支持的命令类型；404 - 无人机未注册

**curl 示例**:
```bash
# 获取无人机列表
curl -H "Authorization: Bearer <token>" http://localhost:8080/api/v1/drones

# 上传航点任务
curl -X POST -H "Authorization: Bearer <token>" -H "Content-Type: application/json" \
  -d '{"items":[{"cmd":"waypoint","lat":22.59,"lon":113.93,"alt":50,"holdTime":2}]}' \
  http://localhost:8080/api/v1/drones/1/mission

# 解锁起飞
curl -X POST -H "Authorization: Bearer <token>" -H "Content-Type: application/json" \
  -d '{"type":"arm"}' http://localhost:8080/api/v1/drones/1/commands
```

### 基础路径 `/api/v1/flightlog`

**Controller**: `api/FlightLogController` | 飞行日志查询 API

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| GET | `` | 查询飞行日志（支持 day/type/sysid/limit 过滤） | - | 200 List<LogEntry> |
| GET | `/track` | 查询指定无人机某日轨迹 | - | 200 List<{lat,lon,alt,ts}> |

#### 端点详情

**GET /api/v1/flightlog**
- 查询参数: `day` (String, 可选, YYYY-MM-DD, 默认今天), `type` (String, 可选, telemetry|alert|mission|connectivity), `sysid` (int, 可选), `limit` (int, 默认 200, 上限 5000)
- 响应: 200 - 日志条目列表
- 顺序: 按时间**升序**；`limit` 取的是最新的 N 条而不是最旧的 N 条
  （JSONL 用定长环形缓冲；`persist-to-db=true` 时把租户过滤与 `LIMIT` 一起下推 SQL，
  不再把整天数据取回内存再截尾）
- 保留: `aerofleet.flightlog.retention-days`（默认 30）每天 03:30 由 `FlightLogRetentionJob`
  删除更早的 `flight_log` 行与 JSONL 文件；`<=0` 关闭清理
- 冷归档（默认开启）: 删除前先把 `timestamp < cutoff` 的行导出为 CSV.gz + 清单
  （`FlightLogArchiveService`），校验通过才删；开关 `aerofleet.flightlog.archive.enabled`
  （`false` 退回直接删、不归档）、目录 `aerofleet.flightlog.archive.dir`
  （默认 `./flight-logs/archive`）、游标批大小 `aerofleet.flightlog.archive.fetch-size`（默认 1000）。
  归档文件可用 `scripts/flight-log-archive-restore.py` 回灌（校验 sha256 → COPY → 行数核对）

**GET /api/v1/flightlog/track**
- 查询参数: `day` (String, 可选, 默认今天), `sysid` (int, 必填),
  `limit` (int, 可选, 默认 0 = 当天**完整**轨迹; `>0` = 最新 N 点, 上限 5000)
- 响应: 200 - `[{lat,lon,alt,ts}, ...]`，顺序始终为旧→新（`limit` 取的是末尾最新 N 点）
- `limit` 省略/0 保证法证与遗失无人机搜索拿到**完整**轨迹；主地图只画最新
  `MAX_TRACK_POINTS`(1500) 点，因此显式传 `limit=1500`，避免为 1500 点拉回
  单机单日约 8.6 万行（DB 路径把租户过滤与 `LIMIT` 一起下推）

**curl 示例**:
```bash
curl -H "Authorization: Bearer <token>" \
  "http://localhost:8080/api/v1/flightlog?day=2026-09-20&type=alert&limit=100"
```

---

## 飞行追踪

### 基础路径 `/api/v1/tracking`

**Controller**: `tracking/TrackingController` | **Tag**: Tracking - 无人机追踪 REST API：飞行轨迹查询、历史轨迹回放、遗失辅助查找

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| GET | `/{sysid}/track` | 获取飞行轨迹（按时间升序，最新在末尾） | - | 200 List<TrackPoint> |
| GET | `/{sysid}/replay` | 历史轨迹回放（按时间范围查询） | - | 200 List<TrackPoint> |
| GET | `/{sysid}/last-known` | 获取最后已知位置 | - | 200 TrackPoint / 200 null |
| GET | `/lost` | 获取失联无人机列表 | - | 200 List<LostAlert> |
| GET | `/{sysid}/search-guide` | 获取辅助查找信息（最后位置+轨迹方向+电量+预计坠落范围） | - | 200 SearchGuide / 404 |
| GET | `/scan` | 触发一次失联检测扫描（管理端点） | - | 200 {newlyLost,totalLost} |

#### 端点详情

**GET /api/v1/tracking/{sysid}/track**
- 路径参数: `sysid` (int) - 无人机系统 ID
- 查询参数: `limit` (Integer, 可选) - 最多返回 N 条，<=0 表示不限制
- 响应: 200 - 轨迹点列表；404 - 无人机未注册

**GET /api/v1/tracking/{sysid}/replay**
- 路径参数: `sysid` (int) - 无人机系统 ID
- 查询参数: `from` (long, 默认 0, epoch ms, 0=不限起始), `to` (long, 默认 0, epoch ms, 0=不限结束), `limit` (int, 默认 1000)
- 响应: 200 - 轨迹点列表（按时间升序）；404 - 无人机未注册

**GET /api/v1/tracking/{sysid}/last-known**
- 路径参数: `sysid` (int) - 无人机系统 ID
- 响应: 200 - 最新轨迹点（有注册但无轨迹时返回 null body）；404 - 无人机未注册

**GET /api/v1/tracking/lost**
- 响应: 200 - 失联无人机列表（含告警时间、最后位置、电量等）

**GET /api/v1/tracking/{sysid}/search-guide**
- 路径参数: `sysid` (int) - 无人机系统 ID
- 响应: 200 - 辅助查找信息；404 - 无人机未注册或无查找信息

**GET /api/v1/tracking/scan**
- 响应: 200 - `{newlyLost:List<int>, totalLost:int}`（本次扫描新失联的 sysid 列表）

**curl 示例**:
```bash
# 历史轨迹回放
curl -H "Authorization: Bearer <token>" \
  "http://localhost:8080/api/v1/tracking/1/replay?from=1695600000000&to=1695603600000&limit=500"

# 获取失联无人机列表
curl -H "Authorization: Bearer <token>" http://localhost:8080/api/v1/tracking/lost
```

---

## 电子围栏

### 基础路径 `/api/v1/geofence`

**Controller**: `geofence/GeofenceController` | **Tag**: Geofence - 电子围栏 REST API：围栏区域 CRUD、越界历史查询、手动检查

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| POST | `/zones` | 创建围栏区域（支持 CIRCLE 和 POLYGON） | Zone | 200 Zone / 400 |
| GET | `/zones` | 列出所有围栏区域 | - | 200 {items,total} |
| GET | `/zones/{id}` | 获取单个围栏区域 | - | 200 Zone / 404 |
| PUT | `/zones/{id}` | 更新围栏区域 | Zone | 200 Zone / 404 / 400 |
| DELETE | `/zones/{id}` | 删除围栏区域 | - | 200 {deleted,id} / 404 |
| GET | `/breaches` | 获取越界历史（支持 sysid/zoneId 过滤） | - | 200 {items,total} |
| POST | `/check` | 手动触发一次全量围栏检查 | - | 200 {newEvents,count,timestamp} |

#### 端点详情

**POST /api/v1/geofence/zones**
- 请求体（圆形）: `{id:int, name:String, type:"CIRCLE", centerLat:double, centerLon:double, radiusM:double, action:"WARN"|"LOCK_RTH", enabled?:boolean}`
- 请求体（多边形）: `{id:int, name:String, type:"POLYGON", points:[{lat:double,lon:double}, ...], action:"WARN"|"LOCK_RTH", enabled?:boolean}`（至少 3 个点）
- 响应: 200 - 围栏详情；400 - 请求体格式错误

**GET /api/v1/geofence/zones**
- 响应: 200 - `{items:[Zone], total:int}`

**GET /api/v1/geofence/zones/{id}**
- 路径参数: `id` (int) - 围栏 ID
- 响应: 200 - 围栏详情；404 - 围栏不存在

**PUT /api/v1/geofence/zones/{id}**
- 路径参数: `id` (int) - 围栏 ID
- 请求体: 同 POST（body 中的 id 会被强制设为路径 id）
- 响应: 200 - 更新后的围栏；404 - 围栏不存在；400 - 请求体格式错误

**DELETE /api/v1/geofence/zones/{id}**
- 路径参数: `id` (int) - 围栏 ID
- 响应: 200 - `{deleted:true, id:int}`；404 - 围栏不存在

**GET /api/v1/geofence/breaches**
- 查询参数: `sysid` (Integer, 可选) - 按无人机过滤, `zoneId` (Integer, 可选) - 按围栏过滤
- 响应: 200 - `{items:[BreachEvent], total:int}`

**POST /api/v1/geofence/check**
- 响应: 200 - `{newEvents:[BreachEvent], count:int, timestamp:long}`（检查所有在线无人机位置是否越界）

**curl 示例**:
```bash
# 创建圆形围栏
curl -X POST -H "Authorization: Bearer <token>" -H "Content-Type: application/json" \
  -d '{"id":1,"name":"base","type":"CIRCLE","centerLat":22.5,"centerLon":113.9,"radiusM":500,"action":"WARN"}' \
  http://localhost:8080/api/v1/geofence/zones

# 手动触发全量检查
curl -X POST -H "Authorization: Bearer <token>" http://localhost:8080/api/v1/geofence/check
```

---

## 远程锁机

### 基础路径 `/api/v1/drone-lock`

**Controller**: `drone/DroneLockController` | **Tag**: Drone Lock - 无人机远程锁定/解锁

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| POST | `/{sysid}/lock` | 锁定无人机（下发 DISARM/FORCE_LAND/RETURN_TO_LAUNCH；ACK accepted 后才记锁） | LockRequest | 200 LockState / 404 / 400 |
| POST | `/{sysid}/unlock` | 解锁无人机（清除锁定守卫；不代替重新 arm） | LockRequest | 200 LockState / 404 / 400 |
| GET | `/{sysid}` | 获取锁定状态 | - | 200 LockState / 404 |
| GET | `/locked` | 获取所有已锁定无人机 | - | 200 List<LockState> |
| GET | `/all` | 获取所有无人机锁定状态 | - | 200 List<LockState> |
| DELETE | `/{sysid}` | 清除锁定状态记录（管理端点） | - | 200 {status,sysid} / 404 |

#### 端点详情

**POST /api/v1/drone-lock/{sysid}/lock**
- 路径参数: `sysid` (int) - 无人机系统 ID
- 请求体: `{reason:String, lockedBy:String, action:"DISARM"|"FORCE_LAND"|"RETURN_TO_LAUNCH"}`
- 动作映射: `DISARM`→`MAV_CMD_COMPONENT_ARM_DISARM(400, p1=0)`；`FORCE_LAND`→`MAV_CMD_NAV_LAND(21)`；`RETURN_TO_LAUNCH`→`MAV_CMD_NAV_RETURN_TO_LAUNCH(20)`。
- 响应: 200 - 已收到飞控 ACCEPTED ACK 并记录锁定（幂等，已锁定返回当前状态）；404 - 无人机未注册；400 - 参数非法、设备离线、命令被拒或 ACK 超时（均不记锁）。
- 锁定期间 `DroneCommandService` 的通用入站命令/手动控制/任务发送会以 `drone <sysid> is locked` 拒绝，解锁后恢复。

**POST /api/v1/drone-lock/{sysid}/unlock**
- 路径参数: `sysid` (int) - 无人机系统 ID
- 请求体: `{unlockedBy:String}`
- 响应: 200 - 解锁后的状态（清除命令守卫；不自动重新 arm）；404 - 无人机未注册；400 - 未锁定或 unlockedBy 缺失

**GET /api/v1/drone-lock/{sysid}**
- 路径参数: `sysid` (int) - 无人机系统 ID
- 响应: 200 - 锁定状态；404 - 无人机未注册

**GET /api/v1/drone-lock/locked**
- 响应: 200 - 当前处于锁定状态的无人机列表

**GET /api/v1/drone-lock/all**
- 响应: 200 - 所有有锁定记录的无人机状态

**DELETE /api/v1/drone-lock/{sysid}**
- 路径参数: `sysid` (int) - 无人机系统 ID
- 响应: 200 - `{status:"ok", sysid:int}`；404 - 无人机未注册

**curl 示例**:
```bash
# 锁定无人机（强制降落）
curl -X POST -H "Authorization: Bearer <token>" -H "Content-Type: application/json" \
  -d '{"reason":"违规飞行","lockedBy":"admin","action":"FORCE_LAND"}' \
  http://localhost:8080/api/v1/drone-lock/1/lock

# 查询所有已锁定无人机
curl -H "Authorization: Bearer <token>" http://localhost:8080/api/v1/drone-lock/locked
```

---

## 安防监控

### 基础路径 `/api/v1/surveillance`

**Controller**: `surveillance/SurveillanceController` | **Tag**: Surveillance - 安防设备 REST API：ONVIF 设备全生命周期管理、RTSP 流、PTZ 控制、事件订阅

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| POST | `/devices` | 注册安防设备 | DeviceRegister | 200 Device / 400 |
| GET | `/devices` | 列出所有安防设备 | - | 200 {count,devices} |
| GET | `/devices/{id}` | 获取设备详情 | - | 200 Device / 404 |
| DELETE | `/devices/{id}` | 注销设备 | - | 200 {status,id} / 404 |
| POST | `/devices/{id}/status` | 置位设备状态（ONLINE/OFFLINE/FAULT/MAINTENANCE，需 OPERATOR） | {status} | 200 Device / 400 / 404 |
| POST | `/devices/{id}/channels` | 置位在线通道数（部分通道离线：4 路中 2 路在线，需 OPERATOR） | {onlineCameras} | 200 Device / 400 / 404 |
| GET | `/devices/{id}/stream` | 获取 RTSP 流 URL（按厂商路由） | - | 200 {deviceId,channel,rtspUrl} / 400 / 404 / 502 |
| POST | `/devices/{id}/ptz` | PTZ 控制（按厂商路由；契约 camelCase，国标适配器内翻译） | {cmd} | 200 {status,cmd,result} / 400 / 404 / 502 |
| POST | `/discover` | 发现子网内设备 | {subnet} | 200 {subnet,count,devices} / 400 / 502 |
| POST | `/rapid-deploy` | 一键扫描子网并自动注册布控球设备 | {subnet,username?,password?} | 200 {subnet,count,results} / 400 / 502 |
| POST | `/scan` | 仅扫描子网发现设备（不注册） | {subnet} | 200 {subnet,count,results} / 400 / 502 |
| GET | `/devices/{id}/events` | 订阅设备事件（SSE，每 15 秒心跳，按厂商路由） | - | 200 text/event-stream / 404 / 501 / 502 |
| GET | `/events` | 查询全局安防事件列表（分页） | - | 200 {items,total,page,size} / 400 |

#### 端点详情

**POST /api/v1/surveillance/devices**
- 请求体: `{id:String, name:String, vendor:"HIKVISION"|"DAHUA"|"UNIVIEW"|"ONVIF"|"GB28181"|"RTMP", ip:String, port:int, username:String, password:String, channels:int?}`
  （`channels` 可选，视频总通道数，默认 1，取值 [1,255]；注册时 onlineCameras=channels 全在线）
- 响应: 200 - 设备详情（含能力信息与 totalCameras）；400 - 参数错误

**GET /api/v1/surveillance/devices/{id}/events**
- 语义: **按厂商路由**——订阅/退订经设备所属 VendorAdapter（ONVIF 模拟模式走模拟回调表，
  live 模式走 WS-BaseNotification PullPoint；海康/大华/宇视目前是模拟实现）。
  连接结束/超时/出错经同一适配器退订（handle 契约统一）
- 前置检查在**建立 SSE 之前**完成——不先回 200 再挂一条永远没有事件的流：
  - 适配器声明自己不实现事件订阅 → **501**（当前为海康/大华/宇视等模拟适配器；GB28181 自
    #272 起真发 SUBSCRIBE、NOTIFY 按 RFC 3265 分发到回调，`supportsEventSubscription()` 已为 true）；
  - live ONVIF 订阅失败（设备无 Events 服务 / 鉴权被拒 / 连不上）→ **502**
- 响应: 200 - SSE 流（`stream-established` 注释先行；每 15s `heartbeat` 注释；事件以
  `surveillance-event` 事件推送，`data` 是设备原始通知——live ONVIF 为
  `NotificationMessage` XML，未做主题归一化）；设备不存在 → 200 + 流内错误终止（SSE 语义）
- live ONVIF 轮询：`PullMessages` 每秒一次、每次最多 16 条；连续 3 次失败后停止并记
  ERROR、订阅从活跃表摘除（**不静默重连**）；订阅到期不自动续期

**POST /api/v1/surveillance/devices/{id}/status** （需 OPERATOR 角色）
- 请求体: `{status:"ONLINE"|"OFFLINE"|"FAULT"|"MAINTENANCE"}`
- 语义: FAULT/MAINTENANCE 是人工运维置位——**心跳与离线扫描不覆盖**（心跳只把 OFFLINE 拉回 ONLINE），恢复需显式置回 ONLINE；协议 `SurveillanceStatusMsg(30059).status` 四态值域由此全部可达
- 响应: 200 - 设备详情；400 - status 非法；404 - 设备不存在

**POST /api/v1/surveillance/devices/{id}/channels** （需 OPERATOR 角色）
- 请求体: `{onlineCameras:int}`，取值 `[0, totalCameras]`
- 语义: **部分通道离线**的真实表达（4 路中 2 路在线）。运维对"设备侧通道故障"的手动标记：
  链路断（设备 OFFLINE）时由扫描归零、心跳恢复时默认全恢复——本端点不受心跳影响
- 响应: 200 - 设备详情（含 onlineCameras）；400 - 越界；404 - 设备不存在

**GET /api/v1/surveillance/devices/{id}/stream**
- 路径参数: `id` (String) - 设备 ID
- 查询参数: `channel` (int, 默认 1) - 通道号，必须 >= 1
- 响应: 200 - `{deviceId, channel, rtspUrl}`（URL 中凭据脱敏）；404 - 设备不存在；502 - 获取流 URL 失败

**POST /api/v1/surveillance/devices/{id}/ptz**
- 路径参数: `id` (String) - 设备 ID
- 请求体: `{cmd:"up"|"down"|"left"|"right"|"zoomIn"|"zoomOut"|"stop"}`
- 响应: 200 - `{status:"ok", cmd, result}`；400 - cmd 非法；404 - 设备不存在；502 - PTZ 控制失败

**POST /api/v1/surveillance/discover**
- 请求体: `{subnet:String}`（CIDR 格式，如 "192.168.1.0/24"）
- 响应: 200 - `{subnet, count, devices:[Device]}`；400 - subnet 缺失；502 - 发现失败

**POST /api/v1/surveillance/rapid-deploy**
- 请求体: `{subnet:String, username:String?, password:String?}`（默认 admin/admin123）
- 响应: 200 - `{subnet, count, results:[{deviceId,ip,vendor,status,message,rtspUrl}]}`

**GET /api/v1/surveillance/devices/{id}/events** （SSE）
- 路径参数: `id` (String) - 设备 ID
- 响应: 200 - `text/event-stream`，事件名 `surveillance-event`，每 15 秒心跳注释；404 - 设备不存在

**GET /api/v1/surveillance/events**
- 查询参数: `page` (int, 默认 0), `size` (int, 默认 20, 范围 [1,1000]), `deviceId` (String, 可选)
- 响应: 200 - `{items, total, page, size, deviceId?}`

**curl 示例**:
```bash
# 注册安防设备
curl -X POST -H "Authorization: Bearer <token>" -H "Content-Type: application/json" \
  -d '{"id":"cam-001","name":"前门摄像头","vendor":"HIKVISION","ip":"192.168.1.100","port":80,"username":"admin","password":"admin123"}' \
  http://localhost:8080/api/v1/surveillance/devices

# PTZ 控制
curl -X POST -H "Authorization: Bearer <token>" -H "Content-Type: application/json" \
  -d '{"cmd":"left"}' http://localhost:8080/api/v1/surveillance/devices/cam-001/ptz
```

---

## 报警联动

### 基础路径 `/api/v1/alarms`

**Controller**: `alarm/AlarmController` | **Tag**: Alarm - 报警联动 REST API：报警事件接收/查询/确认、联动规则 CRUD、SSE 实时推送、一键应急响应

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| POST | `/events` | 接收报警事件（存储+匹配规则+执行联动） | AlarmEvent | 200 {eventId,matchedCount,executions} |
| GET | `/events` | 查询报警事件列表（分页/筛选） | - | 200 {items,total,page,size} |
| GET | `/events/{id}` | 获取报警事件详情 | - | 200 Event / 404 |
| POST | `/events/{id}/ack` | 确认报警（需 OPERATOR） | - | 200 {eventId,acknowledged} / 404 |
| POST | `/events/ack-batch` | 批量确认报警（需 OPERATOR） | {eventIds} | 200 {totalRequested,successCount,failedIds} / 400 |
| POST | `/events/{id}/respond` | 一键应急响应（需 OPERATOR） | - | 200 {commandId,eventId,status,message} / 404 |
| GET | `/stream` | 报警事件 SSE 实时推送（每 2 秒轮询，每 15 秒心跳） | - | 200 text/event-stream |
| GET | `/linkage-logs` | 查询联动执行日志 | - | 200 {items,total,limit} |
| GET | `/rules` | 列出联动规则 | - | 200 {items,total} |
| POST | `/rules` | 创建联动规则（需 OPERATOR） | Rule | 200 {ruleId,created} / 400 |
| PUT | `/rules/{id}` | 更新联动规则（需 OPERATOR） | Rule | 200 {ruleId,updated} / 404 / 400 |
| DELETE | `/rules/{id}` | 删除联动规则（需 OPERATOR） | - | 200 {ruleId,deleted} / 404 |
| POST | `/rules/{id}/test` | 测试联动规则（模拟触发，需 OPERATOR） | {lat?,lon?,deviceId?} | 200 {ruleId,testEventId,matched,matchedCount,executions} / 404 |

#### 端点详情

**POST /api/v1/alarms/events**
- 请求体: `{id?:String, sourceDeviceId:String, sourceDeviceName:String, eventType:"MOTION"|"INTRUSION"|"FIRE"|"DOOR"|"CUSTOM", severity:"INFO"|"WARN"|"CRITICAL", description:String, lat:double, lon:double, alt:double, timestampMs?:long}`
- 响应: 200 - `{eventId, matchedCount:int, executions:[{ruleId,actionType,status,planId,taskTemplate?,error?}], timestamp}`

**GET /api/v1/alarms/events**
- 查询参数: `page` (int, 默认 0), `size` (int, 默认 20), `severity` (String, 可选, INFO/WARN/CRITICAL), `type` (String, 可选, MOTION/INTRUSION/FIRE/DOOR/CUSTOM)
- 响应: 200 - `{items:[Event], total, page, size}`

**POST /api/v1/alarms/events/ack-batch** （需 OPERATOR 角色）
- 请求体: `{eventIds:[String]}`
- 响应: 200 - `{totalRequested, successCount, failedIds:[String], timestamp}`；400 - eventIds 缺失或为空

**POST /api/v1/alarms/events/{id}/respond** （需 OPERATOR 角色）
- 路径参数: `id` (String) - 报警事件 ID
- 响应: 200 - `{commandId, eventId, status:"EXECUTING"|"FAILED", message, timestamp}`；404 - 报警事件不存在

**GET /api/v1/alarms/stream** （SSE）
- 响应: 200 - `text/event-stream`，事件名 `alarm-event`，每 2 秒轮询新事件推送，每 15 秒心跳

**GET /api/v1/alarms/linkage-logs**
- 查询参数: `limit` (int, 默认 100) - 最多返回条数
- 响应: 200 - `{items:[{eventId,ruleId,actionType,status,planId,error?,timestampMs}], total, limit}`

**POST /api/v1/alarms/rules** （需 OPERATOR 角色）
- 请求体: `{id?:String, name:String, enabled?:boolean, matchEventType?:String, matchSeverity:"INFO"|"WARN"|"CRITICAL", matchDeviceIds:[String], actionType:"DEPLOY_DRONE"|..., droneCount:int, targetLat?:double, targetLon?:double, targetRadiusM:double, altitudeM:double, taskTemplate?:String}`
- 响应: 200 - `{ruleId, created:true}`；400 - 规则参数非法

**curl 示例**:
```bash
# 接收报警事件
curl -X POST -H "Authorization: Bearer <token>" -H "Content-Type: application/json" \
  -d '{"sourceDeviceId":"cam-001","sourceDeviceName":"前门摄像头","eventType":"INTRUSION","severity":"CRITICAL","description":"检测到入侵","lat":22.59,"lon":113.93,"alt":0}' \
  http://localhost:8080/api/v1/alarms/events

# SSE 订阅报警事件
curl -N -H "Authorization: Bearer <token>" http://localhost:8080/api/v1/alarms/stream
```

---

## 应急指挥

### 基础路径 `/api/v1/emergency-command`

**Controller**: `mission/EmergencyCommandController` | **Tag**: EmergencyCommand - 应急指挥工作流 REST API：接报→研判→部署→执行→评估→总结全生命周期管理

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| POST | `` | 创建指挥命令（接报，需 OPERATOR） | CommandCreate | 200 Command / 400 |
| GET | `` | 列出指挥命令（支持阶段筛选） | - | 200 {commands,total} |
| GET | `/{id}` | 获取命令详情 | - | 200 Command / 404 |
| POST | `/{id}/assess` | 研判（需 OPERATOR） | {assessmentResult,operator} | 200 Command / 400 |
| POST | `/{id}/deploy` | 部署（需 OPERATOR） | {planName,strategy,estimatedDurationMin,communicationRelay,operator} | 200 Command / 400 |
| POST | `/{id}/execute` | 开始执行（需 OPERATOR） | {operator} | 200 Command / 400 |
| POST | `/{id}/evaluate` | 评估（需 OPERATOR） | {evaluationResult,operator} | 200 Command / 400 |
| POST | `/{id}/close` | 总结关闭（需 OPERATOR） | {summary,operator} | 200 Command / 400 |
| POST | `/{id}/one-click` | 一键应急响应（自动走完接报→研判→部署→执行，需 OPERATOR）；编排启动失败时 currentPhase=FAILED（不再假报 EXECUTING） | - | 200 Command（EXECUTING 或 FAILED）/ 400 |
| GET | `/{id}/history` | 获取阶段转移历史 | - | 200 {commandId,currentPhase,history} / 404 |

#### 端点详情

**POST /api/v1/emergency-command** （需 OPERATOR 角色）
- 请求体: `{incidentType:String, severity:"INFO"|"WARN"|"CRITICAL", lat:double, lon:double, alt:double, description:String, reporterName:String, reporterContact:String}`
- 约束: lat ∈ [-90,90]，lon ∈ [-180,180]
- 响应: 200 - 指挥命令详情；400 - 参数非法

**GET /api/v1/emergency-command**
- 查询参数: `phase` (String, 可选) - 按阶段过滤（RECEIVED/ASSESSED/DEPLOYED/EXECUTING/EVALUATED/CLOSED/FAILED；FAILED 为编排/执行启动失败的终态）
- 响应: 200 - `{commands:[Command], total}`

**POST /api/v1/emergency-command/{id}/deploy** （需 OPERATOR 角色）
- 请求体: `{planName:String, strategy:String, estimatedDurationMin:int, communicationRelay:String, operator:String}`
- 约束: estimatedDurationMin > 0
- 响应: 200 - 部署后的命令；400 - 命令不存在或参数非法

### 基础路径 `/api/v1/emergency`

**Controller**: `api/EmergencyOrchController` | 应急任务编排 REST 端点（M9 应急任务编排，FR-30）

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| POST | `/orch/start` | 启动编排计划（自定义参数，需 OPERATOR） | {scenarioType,centerLat,centerLon,radius,droneIds} | 200 {planId,status,timestamp} |
| POST | `/orch/{planId}/abort` | 中止编排计划（需 OPERATOR） | - | 200 {planId,status,timestamp} / 404 |
| GET | `/orch/{planId}` | 查询计划状态 | - | 200 Plan / 404 |
| GET | `/orch/{planId}/progress` | 查询阶段进度 | - | 200 Progress / 404 |
| GET | `/orch/{planId}/coverage` | 查询覆盖信息 | - | 200 Coverage / 404 |
| POST | `/orch/{planId}/replan` | 重规划（需 OPERATOR） | {reason} | 200 {newPlanId,status} / 404 |
| POST | `/orch/{planId}/priority` | 调整任务优先级（需 OPERATOR） | {taskId,priority,reason} | 200 Result / 404 |
| GET | `/orch/{planId}/priority/queue` | 查询优先级队列 | - | 200 Queue / 404 |
| GET | `/scenarios` | 查询场景预设列表 | - | 200 {scenarios} |
| POST | `/scenarios/{type}/start` | 加载预设并启动（需 OPERATOR） | {centerLat,centerLon,radius,droneIds} | 200 {planId,status} / 404 |

#### 端点详情

**POST /api/v1/emergency/orch/start** （需 OPERATOR 角色）
- 请求体: `{scenarioType:int, centerLat:int, centerLon:int, radius:int, droneIds:[int]}`
- 响应: 200 - `{planId:long, status:"RUNNING", timestamp:long}`

**POST /api/v1/emergency/scenarios/{type}/start** （需 OPERATOR 角色）
- 路径参数: `type` (int) - 场景类型
- 请求体: `{centerLat:int, centerLon:int, radius:int, droneIds:[int]}`（缺失参数用预设默认值填充）
- 响应: 200 - `{planId, status:"RUNNING"}`；404 - 场景类型不存在

**curl 示例**:
```bash
# 创建应急指挥命令
curl -X POST -H "Authorization: Bearer <token>" -H "Content-Type: application/json" \
  -d '{"incidentType":"FIRE","severity":"CRITICAL","lat":22.59,"lon":113.93,"alt":0,"description":"仓库火灾","reporterName":"张三","reporterContact":"13800138000"}' \
  http://localhost:8080/api/v1/emergency-command

# 一键应急响应
curl -X POST -H "Authorization: Bearer <token>" \
  http://localhost:8080/api/v1/emergency-command/cmd-001/one-click

# 启动编排计划
curl -X POST -H "Authorization: Bearer <token>" -H "Content-Type: application/json" \
  -d '{"scenarioType":3,"centerLat":225900000,"centerLon":1139300000,"radius":1000,"droneIds":[1,2,3]}' \
  http://localhost:8080/api/v1/emergency/orch/start
```

---

## 编队表演

### 基础路径 `/api/v1/formation`

**Controller**: `mission/FormationController` | 编队 REST 端点（FR-04/FR-11/FR-13~FR-17）

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| POST | `` | 创建编队（FR-14） | FormationCreateRequest | 200 {formationId,assignments,state,leader} |
| GET | `/{id}` | 查询编队状态（FR-13） | - | 200 FormationView / 404 |
| POST | `/{id}/command` | 下发编队命令（FR-15） | CommandRequest | 200 {formationId,results} |
| POST | `/{id}/transition` | 队形变换（FR-04） | TransitionRequest | 200 {formationId,newShape,waypoints} / 400 |
| POST | `/{id}/lights` | 灯光控制（FR-11） | LedControlCommand | 200 {formationId,results} |
| GET | `/{id}/lights` | 查询灯光状态（FR-13） | - | 200 {formationId,on,pattern,...} / 404 |
| DELETE | `/{id}/members/{sysid}` | 单机脱离（FR-17） | - | 200 {formationId,removedSysid,state,members} |
| POST | `/{id}/dissolve` | 解散编队（FR-16） | - | 200 {formationId,results} |

#### 端点详情

**POST /api/v1/formation**
- 请求体: FormationCreateRequest（含编队几何、成员、间距、航向等）
- 响应: 200 - `{formationId, assignments, state, leaderSysid}`

**GET /api/v1/formation/{id}**
- 路径参数: `id` (int) - 编队 ID
- 响应: 200 - `{formationId, state, shape, spacing, heading, leader, version, members:[{sysid,online,targetLat,targetLon,targetAlt}]}`；404 - 编队不存在

**POST /api/v1/formation/{id}/command**
- 请求体: `{type:"TAKEOFF"|"TRANSITION"|"LIGHTS"|"RTL"|"DISSOLVE", alt?:double, newShape?:Shape, steps?:int, ledCommand?:LedControlCommand}`
- 响应: 200 - `{formationId, results:Map<sysid,AckResult>}`

**POST /api/v1/formation/{id}/transition**
- 请求体: `{newShape:Shape, steps:int}`（steps >= 1）
- 响应: 200 - `{formationId, newShape, waypoints:Map<sysid,List<GeoPos>>}`；400 - steps < 1

**POST /api/v1/formation/{id}/lights**
- 请求体: LedControlCommand（含 on, pattern, brightness, freq, sync, colorR/G/B）
- 响应: 200 - `{formationId, results:Map<sysid,AckResult>}`

**DELETE /api/v1/formation/{id}/members/{sysid}**
- 路径参数: `id` (int) - 编队 ID, `sysid` (int) - 无人机系统 ID
- 响应: 200 - `{formationId, removedSysid, state, members}`

**curl 示例**:
```bash
# 查询编队状态
curl -H "Authorization: Bearer <token>" http://localhost:8080/api/v1/formation/1

# 队形变换
curl -X POST -H "Authorization: Bearer <token>" -H "Content-Type: application/json" \
  -d '{"newShape":"DIAMOND","steps":10}' \
  http://localhost:8080/api/v1/formation/1/transition

# 解散编队
curl -X POST -H "Authorization: Bearer <token>" http://localhost:8080/api/v1/formation/1/dissolve
```

---

## 喷洒物流

### 基础路径 `/api/v1/spray`

**Controller**: `mission/SprayController` | 喷洒 REST 端点（FR-32）

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| POST | `` | 创建喷洒任务（FR-12，需 OPERATOR） | SprayTaskRequest | 200 {taskId,segments,state,totalArea} / 400 |
| GET | `/{id}` | 查询喷洒任务状态（FR-15） | - | 200 {taskId,state,coveredArea,coverageRate,...} / 404 |
| POST | `/{id}/control` | 控制喷洒任务（FR-14，需 OPERATOR） | {action} | 200 {taskId,results} / 409 |

#### 端点详情

**POST /api/v1/spray** （需 OPERATOR 角色）
- 请求体: SprayTaskRequest（含 waypoints，至少 2 个点）
- 响应: 200 - `{taskId, segments, state, totalArea}`；400 - waypoints 少于 2 个

**GET /api/v1/spray/{id}**
- 路径参数: `id` (int) - 任务 ID
- 响应: 200 - `{taskId, state, coveredArea, coverageRate, remainingChemical, currentSegment, segmentCount}`；404 - 任务不存在

**POST /api/v1/spray/{id}/control** （需 OPERATOR 角色）
- 请求体: `{action:"START"|"PAUSE"|"STOP"|"EMERGENCY_STOP"}`
- 响应: 200 - `{taskId, results:Map<sysid,AckResult>}`；409 - 无人机离线

### 基础路径 `/api/v1/delivery`

**Controller**: `mission/DeliveryController` | 配送/物流 REST 端点（FR-33/FR-34）

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| POST | `` | 创建配送任务（FR-23，需 OPERATOR） | DeliveryRequest | 200 {deliveryId,sites,state} / 400 |
| GET | `/{id}` | 查询配送任务状态（FR-25） | - | 200 DeliveryView / 404 |
| POST | `/{id}/control` | 控制配送任务（推进/跳过站点，需 OPERATOR） | {action} | 200 {deliveryId,results} / 409 |
| GET | `/{id}/payload` | 查询当前负载清单（FR-34） | - | 200 {deliveryId,payloads,totalWeight,totalVolume,combinedCenterOfGravity} / 404 |

#### 端点详情

**POST /api/v1/delivery** （需 OPERATOR 角色）
- 请求体: DeliveryRequest（含 sites 列表，不能为空）
- 响应: 200 - `{deliveryId, sites, state}`；400 - sites 为空

**GET /api/v1/delivery/{id}**
- 路径参数: `id` (int) - 配送 ID
- 响应: 200 - `{deliveryId, state, progress, currentIndex, remainingSites, sites:[{index,lat,lon,alt,payloadId,payloadWeightKg,payloadVolumeL,dropAccuracyM,state,arriveTimeMs,dropTimeMs}]}`；404 - 配送不存在

**POST /api/v1/delivery/{id}/control** （需 OPERATOR 角色）
- 请求体: `{action:"START"|"DROP"|"SKIP"|"RESET"|"FINISH"}`
- 响应: 200 - `{deliveryId, results}`；409 - 无人机离线

**curl 示例**:
```bash
# 控制喷洒任务
curl -X POST -H "Authorization: Bearer <token>" -H "Content-Type: application/json" \
  -d '{"action":"START"}' http://localhost:8080/api/v1/spray/1/control

# 查询配送负载
curl -H "Authorization: Bearer <token>" http://localhost:8080/api/v1/delivery/1/payload
```

---

## 视觉感知

### 基础路径 `/api/v1/vision`

**Controller**: `api/VisionController` | 智能成像端点：拍照→地理定位→真值评分；环绕→逐照片跟踪；实时跟踪查询

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| POST | `/drones/{sysid}/capture` | 拍照并地理定位（需 OPERATOR） | - | 200 CaptureResult / 500 |
| POST | `/drones/{sysid}/orbit` | 启动环绕飞行（异步，需 OPERATOR） | {lat,lon,radiusM,altM,photos} | 202 {jobId,state,photosRequested,sysid} / 400 / 409 |
| GET | `/jobs/{jobId}` | 查询环绕任务进度 | - | 200 JobView / 404 |
| GET | `/drones/{sysid}/tracks` | 查询跟踪目标列表 | - | 200 {sysid,tracks} |

#### 端点详情

**POST /api/v1/vision/drones/{sysid}/capture** （需 OPERATOR 角色）
- 路径参数: `sysid` (int) - 无人机系统 ID
- 查询参数: `source` (String, 可选) - 图片源，`pixels` 运行 E2 像素管线
- 响应: 200 - 拍照+地理定位+真值评分结果

**POST /api/v1/vision/drones/{sysid}/orbit** （需 OPERATOR 角色）
- 路径参数: `sysid` (int) - 无人机系统 ID
- 请求体: `{lat:double, lon:double, radiusM:double(默认25), altM:double(默认60), photos:int(默认4)}`
- 响应: 202 - `{jobId, state, photosRequested, sysid}`（异步启动，2 分钟飞行）；400 - 参数错误；409 - 已有在飞任务

**GET /api/v1/vision/jobs/{jobId}**
- 路径参数: `jobId` (String) - 任务 ID
- 响应: 200 - 任务状态+逐站点进度+最终结果；404 - 任务不存在

**GET /api/v1/vision/drones/{sysid}/tracks**
- 路径参数: `sysid` (int) - 无人机系统 ID
- 响应: 200 - `{sysid, tracks:[{trackId, state, hits, kind, lastSeen:{lat,lon}, predicted:{lat,lon}}]}`

### 基础路径 `/api/v1/thermal`

**Controller**: `api/ThermalController` | 热成像 REST 端点（FR-28）

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| POST | `/tasks` | 创建热成像任务（FR-28，需 OPERATOR） | {sysid,region,hotspotThreshold} | 200 TaskView / 400 |
| GET | `/tasks/{taskId}` | 查询任务状态+温度场结果（FR-28） | - | 200 TaskView / 404 |

### 基础路径 `/api/v1/multispectral`

**Controller**: `api/MultispectralController` | 多光谱 REST 端点（FR-27）

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| POST | `/tasks` | 创建多光谱任务（FR-27，需 OPERATOR） | {sysid,bands,region} | 200 TaskView / 400 |
| GET | `/tasks/{taskId}` | 查询任务状态+NDVI 结果（FR-27） | - | 200 TaskView / 404 |

### 基础路径 `/api/v1/link-sim`

**Controller**: `linksim/LinkSimControlController` | link-sim 运行时损伤控制转发（P2 #20）

透明转发到本机 link-sim 的控制面（默认 `http://127.0.0.1:14601/profile`）；
link-sim 必须以 `--control-port 14601` 启动，否则读/写都返回 503。
参数校验（字段/范围/互斥）的权威在 link-sim 侧，云端只做鉴权、超时与错误映射。

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| GET | `/control` | 当前画像/模式 + 上下行十元组参数 + 累计统计 + 参数上限 + 画像清单（需 OBSERVER） | - | 200 视图 / 503 控制面未启动 / 504 超时 |
| PATCH | `/control` | 换画像 / 恢复默认 / 改损伤参数（需 **OPERATOR**） | 见下 | 200 应用后视图 / 400 参数非法 / 503 / 504 / 502 上游异常 |

**PATCH 请求体**（三种互斥形态，可加 `direction=uplink|downlink|both`，默认 both）：

| 形态 | 示例 | 语义 |
|------|------|------|
| 整画像切换 | `{"profile":"lte-edge"}` | 两个方向都回到该画像的 Gilbert-Elliot 默认值 |
| 恢复默认 | `{"reset":true}` | 丢弃自定义改动，回到**当前**画像默认值 |
| 局部更新 | `{"delayMs":120,"jitterMs":0,"dropPct":5,"bandwidthKbps":8000,"partitionCycleSec":25,"partitionDownSec":2.5}` | 未给出的字段保持当前值；含 `dropPct` 即把丢包模型切为**独立随机**（`dropModel=uniform`） |

**GET 视图字段**（`/control` 200 响应）：

| 字段 | 含义 |
|------|------|
| `profile` | 当前画像名（上下行不同时为 `a/b`） |
| `mode` | `profile` / `custom` / `mixed`（一侧自定义一侧画像） |
| `profiles` | 可供切换的画像名清单（取自 `LinkProfile` 枚举） |
| `envCoupled` | link-sim 是否带 `--env-coupled`（只读开关状态） |
| `uplink` / `downlink` | 每个方向：`delayMs` `jitterMs` `dropModel`(ge/uniform) `dropPct` `pGoodDrop`… `pBadToGood` `bandwidthKbps` `partitionCycleSec` `partitionDownSec` `stats{forwarded,dropped,dropPct,avgDelayMs}` |
| `limits` | 参数上限（`delayMsMax` 5000、`jitterMsMax` 5000、`bandwidthKbpsMax` 1000000、`partitionCycleSecMax` 3600、`partitionDownSecMax` 3600） |

> **安全边界**：link-sim 控制端口只绑 `127.0.0.1` 且**无应用层鉴权**——对外可达的只有
> 本控制器（写操作 OPERATOR）。`aerofleet.linksim.control-url` 指向非回环地址会让该
> 副作用面暴露，配置项注释已写明。安全画像（`tamper`/`unsigned`）不支持控制通道：
> link-sim 见到 `--control-port` 直接退出 1。

### 基础路径 `/api/v1/obstacle`

**Controller**: `api/ObstacleController` | 避障 REST 端点（FR-25/FR-26/FR-29）

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| POST | `/config` | 配置避障（FR-25，需 ADMIN） | {sysid,safetyDistanceM,emergencyHoverM,mode,enabled,maxSpeedMs} | 200 ConfigView / 400 |
| GET | `/config/{sysid}` | 查询避障配置（FR-25） | - | 200 ConfigView / 404 |
| GET | `/status/{sysid}` | 避障状态查询（FR-26） | - | 200 StatusView |
| POST | `/{sysid}/release` | 紧急悬停解除（FR-29，需 OPERATOR） | - | 200 {sysid,released} |

#### 端点详情

**POST /api/v1/thermal/tasks** （需 OPERATOR 角色）
- 请求体: `{sysid:int, region:Map, hotspotThreshold:double(默认50.0)}`
- 约束: hotspotThreshold ∈ [-273.15, 1000]
- 响应: 200 - 任务详情+温度场结果；400 - sysid 缺失或阈值越界

**POST /api/v1/multispectral/tasks** （需 OPERATOR 角色）
- 请求体: `{sysid:int, bands:[String](默认["NIR","RED"]), region:Map}`
- 响应: 200 - 任务详情+NDVI 结果；400 - sysid 缺失

**POST /api/v1/obstacle/config** （需 ADMIN 角色）
- 请求体: `{sysid:int, safetyDistanceM:double, emergencyHoverM:double, mode:"WAYPOINT_OFFSET"|"SPEED_LIMIT"|"EMERGENCY_HOVER"|"DISABLED", enabled:boolean, maxSpeedMs:double}`
- 响应: 200 - `{sysid, safetyDistanceM, emergencyHoverM, mode, enabled, maxSpeedMs}`

**GET /api/v1/obstacle/status/{sysid}**
- 路径参数: `sysid` (int) - 无人机系统 ID
- 响应: 200 - `{sysid, currentThreat, nearestDistance, nearestDirectionDeg, inEmergencyHover, lastReportTime, lastCommandTime}`

**curl 示例**:
```bash
# 启动环绕飞行
curl -X POST -H "Authorization: Bearer <token>" -H "Content-Type: application/json" \
  -d '{"lat":22.5912,"lon":113.935,"radiusM":25,"altM":60,"photos":4}' \
  http://localhost:8080/api/v1/vision/drones/1/orbit

# 创建热成像任务
curl -X POST -H "Authorization: Bearer <token>" -H "Content-Type: application/json" \
  -d '{"sysid":1,"region":{"lat":22.59,"lon":113.93,"radius":100},"hotspotThreshold":60}' \
  http://localhost:8080/api/v1/thermal/tasks

# 紧急悬停解除
curl -X POST -H "Authorization: Bearer <token>" http://localhost:8080/api/v1/obstacle/1/release
```

---

## 硬件抽象

### 基础路径 `/api/v1`（HardwareDataController，聚合雷达/动力/LiDAR/IMU 端点）

**Controller**: `api/HardwareDataController` | 硬件数据 REST 端点（M4 硬件抽象，FR-24~FR-28）

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| POST | `/radar/config` | 配置雷达扫描（FR-24，需 ADMIN） | RadarConfig | 200 ConfigView / 400 |
| GET | `/radar/config/{sysid}` | 查询雷达配置（FR-24） | - | 200 ConfigView / 404 |
| GET | `/radar/status/{sysid}` | 查询扫描状态（FR-24） | - | 200 StatusView |
| GET | `/radar/targets/{sysid}` | 查询目标列表（FR-25） | - | 200 {sysid,count,targets} |
| POST | `/rotor/config` | 配置气动参数（FR-26，需 ADMIN） | RotorConfig | 200 ConfigView / 400 |
| GET | `/rotor/telemetry/{sysid}` | 查询气动遥测（FR-26） | - | 200 TelemetryView |
| GET | `/lidar/data/{sysid}` | 查询 LiDAR 数据（FR-27） | - | 200 {sysid,nearestDistance,pointCount,density,avgIntensity} / 404 |
| GET | `/imu/data/{sysid}` | 查询 IMU 数据（FR-28） | - | 200 {sysid,accelX/Y/Z,gyroX/Y/Z,magX/Y/Z,tempC} / 404 |

#### 端点详情

**POST /api/v1/radar/config** （需 ADMIN 角色）
- 请求体: `{sysid:int(1-255), mode:"SECTOR_SCAN"|"FULL_SCAN"|..., azimCenter:double(0-359), azimWidth:double(1-360), elevCenter:double(-90~90), beamWidth:double(1-30), range:double(10-10000), scanPeriodMs:int(100-10000), enabled:boolean}`
- 响应: 200 - 雷达配置详情；400 - 参数越界

**GET /api/v1/radar/targets/{sysid}**
- 路径参数: `sysid` (int) - 无人机系统 ID
- 响应: 200 - `{sysid, count, targets:[{targetId, distance, azimDeg, elevDeg, radialVelocity, rcs, trackState, timestamp}]}`

**POST /api/v1/rotor/config** （需 ADMIN 角色）
- 请求体: `{sysid:int(1-254), rotorCount:int(1-12), diameter:double(>0), pitch:double(0-30), maxRpm:double(0-20000), airDensity:double(>0)}`
- 响应: 200 - `{sysid, rotorCount, diameter, pitch, maxRpm, airDensity}`

**GET /api/v1/rotor/telemetry/{sysid}**
- 路径参数: `sysid` (int) - 无人机系统 ID
- 响应: 200 - `{sysid, rotorIndex, rpm, thrust, power, totalThrust, totalPower, lastUpdateTime}`

**curl 示例**:
```bash
# 配置雷达扫描
curl -X POST -H "Authorization: Bearer <token>" -H "Content-Type: application/json" \
  -d '{"sysid":1,"mode":"SECTOR_SCAN","azimCenter":0,"azimWidth":90,"elevCenter":0,"beamWidth":5,"range":500,"scanPeriodMs":1000,"enabled":true}' \
  http://localhost:8080/api/v1/radar/config

# 查询 IMU 数据
curl -H "Authorization: Bearer <token>" http://localhost:8080/api/v1/imu/data/1
```

> **注**: `vision/RadarController`、`vision/RotorController`、`vision/ObstacleAvoidanceController` 为 `@Service` 内部组件，不直接暴露 REST 端点，其能力通过 `HardwareDataController` 和 `ObstacleController` 对外提供。

---

## 通信组网

### 基础路径 `/api/v1/mesh`

**Controller**: `api/MeshController` | Mesh 拓扑 REST 端点（M5 应急 mesh，FR-28；拓扑只读 + 业务载荷逐目的地发送）

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| GET | `/topology` | 获取全网拓扑 | - | 200 {version,nodeCount,nodes} |
| GET | `/topology/{sysid}` | 获取单节点拓扑 | - | 200 NodeView / 404 |
| GET | `/routes/{sysid}` | 获取单节点路由表（云端派生最短路） | - | 200 {sysid,routeCount,routes} / 404 |
| GET | `/neighbors/{sysid}` | 获取单节点邻居表 | - | 200 {sysid,neighborCount,neighbors} / 404 |
| GET | `/links` | 获取所有链路及质量分级（A-B 与 B-A 合并） | - | 200 {linkCount,links} |
| POST | `/payload` | 逐目的地发送业务载荷 MESH_PAYLOAD（30066，需 OPERATOR） | {targetSysids,payloadType,payloadBase64,ttl} | 200 {requested,sent,failed,results} / 400 |

### 基础路径 `/api/v1/celltowers`

**Controller**: `api/CellTowerController` | 基站拓扑 REST 端点（M6 移动基站载荷抽象）

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| GET | `` | 获取全网基站拓扑 | - | 200 {version,towerCount,terminalCount,towers} |
| GET | `/{sysid}` | 获取单基站状态 | - | 200 TowerView / 404 |
| PUT | `/{sysid}/config` | 下发基站配置（FR-CT-05，需 ADMIN） | ConfigRequest | 200 ConfigView / 400 / 502 |
| GET | `/{sysid}/terminals` | 获取基站接入终端列表 | - | 200 {sysid,terminalCount,terminals} |
| POST | `/{sysid}/handover` | 触发漫游切换（FR-HO-03，需 OPERATOR） | HandoverRequest | 200 {terminalId,fromSysid,toSysid,reason,status} / 400 / 502 |
| GET | `/handovers` | 获取漫游切换历史 | - | 200 {count,handovers} |

### 基础路径 `/api/v1/sat-link`

**Controller**: `api/SatLinkController` | 卫星链路 REST 端点（M7 星-空-地多层级中继）

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| GET | `/status` | 获取所有卫星链路状态 | - | 200 {version,satCount,links} |
| GET | `/status/{satId}` | 获取单星链路状态 | - | 200 LinkView / 404 |
| GET | `/passes` | 获取所有过境计划 | - | 200 {passCount,passes} |
| GET | `/passes/{satId}` | 获取单星过境计划 | - | 200 {satId,passCount,passes} / 404 |
| GET | `/routes` | 获取最近路由决策历史 | - | 200 {routeCount,routes} |
| GET | `/strategy` | 获取当前切换策略 | - | 200 {strategy,validStrategies} |
| PUT | `/strategy` | 设置切换策略（运行时热更新，需 ADMIN） | {strategy} | 200 {strategy,message} / 400 |
| GET | `/constellation` | 获取星座配置（FR-4.4.3） | - | 200 {simulated,note,linkCount} |

### 基础路径 `/api/v1/terrain`

**Controller**: `api/TerrainController` | 地形 REST 端点（M8 复杂地形适配，FR-31）

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| GET | `/map` | 获取当前地形分区图 | - | 200 {available,version,mapWidth,...} |
| GET | `/restrictions` | 获取飞行限制区列表 | - | 200 {count,restrictions} |
| GET | `/changes` | 获取地形变更历史（分页） | - | 200 {offset,limit,count,changes} |
| POST | `/build` | 触发地形建图（需 OPERATOR） | BuildRequest | 202 {status,originLat,...} |

#### 端点详情

**PUT /api/v1/celltowers/{sysid}/config** （需 ADMIN 角色）
- 路径参数: `sysid` (int, 1-255) - 基站系统 ID
- 请求体: `{cellType:int(0=LTE,1=WIFI,2=LORA), txPowerDbm:int(-10~30), maxTerminals:int(1-1000), frequencyChannel:int(0-1000)}`
- 响应: 200 - `{sysid, cellType, txPowerDbm, maxTerminals, frequencyChannel, status:"sent"}`

**POST /api/v1/celltowers/{sysid}/handover** （需 OPERATOR 角色）
- 请求体: `{terminalId:int, toSysid:int, reason:int(0=SIGNAL_WEAK,1=LOAD_BALANCE,2=CELL_SHUTDOWN)}`
- 响应: 200 - `{terminalId, fromSysid, toSysid, reason, status:"sent"}`

**PUT /api/v1/sat-link/strategy** （需 ADMIN 角色）
- 请求体: `{strategy:"NEAR_FIRST"|"DELAY_OPTIMAL"|"BANDWIDTH_OPTIMAL"|"RELIABILITY_OPTIMAL"}`
- 响应: 200 - `{strategy, message:"strategy updated successfully"}`；400 - 策略非法

**POST /api/v1/terrain/build** （需 OPERATOR 角色）
- 请求体: `{originLat:double, originLon:double, widthM:double, heightM:double, gridResolution:double}`
- 响应: 202 - `{status:"accepted", originLat, originLon, widthM, heightM, gridResolution, message}`（异步建图）

**curl 示例**:
```bash
# 获取 Mesh 全网拓扑
curl -H "Authorization: Bearer <token>" http://localhost:8080/api/v1/mesh/topology

# 下发基站配置
curl -X PUT -H "Authorization: Bearer <token>" -H "Content-Type: application/json" \
  -d '{"cellType":0,"txPowerDbm":20,"maxTerminals":50,"frequencyChannel":100}' \
  http://localhost:8080/api/v1/celltowers/1/config

# 设置卫星切换策略
curl -X PUT -H "Authorization: Bearer <token>" -H "Content-Type: application/json" \
  -d '{"strategy":"DELAY_OPTIMAL"}' http://localhost:8080/api/v1/sat-link/strategy
```

---

## 集群调度

### 基础路径 `/api/v1/scheduling`

**Controller**: `scheduling/SchedulingController` | M10 集群调度 REST API

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| POST | `/tasks` | 创建调度任务（需 OPERATOR） | TaskRequest | 200 AssignmentResult |
| GET | `/tasks` | 列出所有调度任务 | - | 200 Map<taskId,AssignmentResult> |
| DELETE | `/tasks/{id}` | 取消调度任务（需 OPERATOR） | - | 200 {taskId,cancelled} |
| POST | `/tasks/{id}/start` | 启动任务（需 OPERATOR） | - | 200 状态视图 |
| POST | `/tasks/{id}/complete` | 完成任务（需 OPERATOR） | - | 200 状态视图 |
| POST | `/tasks/{id}/fail` | 标记任务执行失败（需 OPERATOR，B4） | - | 200 {taskId,failed} |
| POST | `/tasks/{id}/retry` | 失败重试：原请求重新分配（需 OPERATOR） | - | 200 {taskId,retried,sysid?} |
| POST | `/conflicts/check` | 检查冲突 | {lat1,lon1,alt1,v1,h1,lat2,lon2,alt2,v2,h2} | 200 ConflictResult / 400 |
| POST | `/conflicts/scan` | 机队冲突扫描（两两 4D 检测，逐冲突对发布 30049） | - | 200 {conflictCount,conflicts} |
| POST | `/reservations` | **提交 4D 空域预约**（冲突 409 + 发布 AIRSPACE 类型 30049） | {sysid,lat,lon,alt,startTime,endTime,radius} | 200 {status:"reserved"} / 409 {conflictType:"AIRSPACE",conflictSysid} |
| GET | `/reservations` | 当前 4D 空域预约快照 | - | 200 {count,reservations:[…]} |
| DELETE | `/reservations/{sysid}` | 释放某机全部预约（任务提前完成/撤防让出时空块，需 OPERATOR） | - | 200 {sysid,released} |
| GET | `/status` | 调度状态 | - | 200 {totalTasks,status} |

#### 端点详情

**POST /api/v1/scheduling/tasks** （需 OPERATOR 角色）
- 请求体: TaskRequest（含 taskId, taskType, priority 等）
- 响应: 200 - 任务分配结果

**POST /api/v1/scheduling/conflicts/check**
- 请求体: `{lat1:double, lon1:double, alt1:double, v1:double, h1:double, lat2:double, lon2:double, alt2:double, v2:double, h2:double}`（两架无人机的位置/速度/航向）
- 响应: 200 - 冲突检测结果；400 - 缺少必填字段

**POST /api/v1/scheduling/tasks/{id}/retry** （需 OPERATOR 角色）
- 语义: 失败重试——用分配时的原请求快照重新评分分配（**可能换机**）。failTask 之后
  任务死守原记录，retry 补上重新分配入口。上限默认 1 次
  （`aerofleet.scheduling.retry.max`，防死循环）
- 响应: 200 - `{taskId, retried:true|false, sysid?}`；false = 无请求快照/超上限/无可用机
  （宽容语义，与 fail/release 端点一致）

**POST /api/v1/scheduling/tasks/{id}/fail** （需 OPERATOR 角色）
- 语义: **执行尝试后失败**（任务已开始执行、执行侧报失败）——发布 `TaskStatusMsg(30050)` 的 **FAILED(3)** 帧（该协议值此前不可达）；任务记录**保留**可查
- 与取消（`DELETE /tasks/{id}`，ABORTED）的区分：取消是主动放弃、记录移除；失败是执行结果、记录保留
- 响应: 200 - `{taskId, failed:true|false}`（未知任务 failed=false，与 start/complete/cancel 的宽容语义一致）

**跨租户 / 不存在的宽容语义（2026-12-29 决策 2A，保留 200+false）**：`DELETE /tasks/{id}` 与
`POST /tasks/{id}/start|complete|fail|retry` 对「任务不存在」与「他租户任务」都返回 **200 + 布尔
false**（`cancelled/started/completed/failed/retried:false`），不改 404——不区分不存在与不可见
（不泄露存在性），调用方把 false 当「未生效」处理（与 fail / release 端点一致）。

**POST /api/v1/scheduling/reservations** （需 OPERATOR 角色）
- 请求体: `{sysid:int, lat:double, lon:double, alt:double, startTime:double, endTime:double, radius:double}`
  时间为 **epoch 毫秒（绝对时间）**——相对秒在落库后重启会语义断裂（相对窗口无绝对锚点），
  故 2026-10-10 随持久化升级；区块为球体近似（中心点 + 水平半径，垂直间隔取系统最小 10m）
- 响应: 200 - `{status:"reserved", sysid}`；**409** - `{status:"rejected", conflictType:"AIRSPACE", conflictSysid, conflictDistanceM}`
  （冲突时同时发布 `ConflictAlertMsg(30049)` 的 **AIRSPACE** 类型帧——空域预约冲突是该协议枚举值的唯一生产者）；400 - 缺少必填字段
- **持久化**：`aerofleet.scheduling.reservation.persist=true` 时预约落库（V26 `airspace_reservations`），
  重启恢复未过期预约并清理过期；false（默认）= 纯内存（与 C4 device-registry.persist 同模式）
- **自动预约（首个生产调用者）**：任务分配成功即自动占块——
  `assignTask`/`assignTasks` 两条路径均生效。窗口=分配时刻起固定时长
  （`aerofleet.scheduling.reservation.auto-window-ms`，默认 30 分钟，到期自动清理），
  半径以任务坐标为中心（`aerofleet.scheduling.reservation.auto-radius-m`，默认 500m）。
  **软约束**：冲突不硬拦截分配（硬拦截要把预约检查塞进评分主路径），仅发
  AIRSPACE 冲突帧上态势面——冲突先可见，是否收紧由运营数据决定

**GET /api/v1/scheduling/reservations**
- 响应: 200 - `{count, reservations:[{sysid,lat,lon,alt,startTime,endTime,radius}]}`（时间同为 epoch 毫秒）

**DELETE /api/v1/scheduling/reservations/{sysid}** （需 OPERATOR 角色）
- 语义: 释放该无人机的**全部**预约（清内存 + 删库）——运营场景"任务提前完成/撤防，
  时空块不必等窗口过期"。返回释放条数；无预约返回 `{released:0}`（宽容语义）
- 落库的预约带**归属租户**列（`tenant_id`，V27；从认证上下文取，可空）
  ——语义是审计记录（"谁的调度占了这块空域"），**不参与冲突判定**（空域是物理的，跨租户同样冲突）

### 基础路径 `/api/v1/squad`

**Controller**: `api/SquadController` | Squad/编队端点：角色状态机 + 多目标分派

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| GET | `/roles` | 当前角色状态 | - | 200 {version,leader,drones} |
| POST | `/assign` | 重计算并分派环绕任务（需 OPERATOR） | - | 200 {assignments,...} |
| POST | `/leader/{sysid}` | 手动设置长机（需 OPERATOR） | - | 200 RolesView |

#### 端点详情

**GET /api/v1/squad/roles**
- 响应: 200 - `{version, leader, drones:[{sysid, role, battery, online}]}`

**POST /api/v1/squad/assign** （需 OPERATOR 角色）
- 响应: 200 - 分派结果（含 assignments 详情）

**POST /api/v1/squad/leader/{sysid}`** （需 OPERATOR 角色）
- 路径参数: `sysid` (int) - 新长机系统 ID
- 响应: 200 - 更新后的角色视图

**curl 示例**:
```bash
# 创建调度任务
curl -X POST -H "Authorization: Bearer <token>" -H "Content-Type: application/json" \
  -d '{"taskId":"task-001","taskType":"SURVEY","priority":1}' \
  http://localhost:8080/api/v1/scheduling/tasks

# 编队分派
curl -X POST -H "Authorization: Bearer <token>" http://localhost:8080/api/v1/squad/assign
```

---

## AI 决策

### 基础路径 `/api/v1/ai`

**Controller**: `ai/DecisionMonitorController` | M11 决策监控 REST API

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| GET | `/decisions` | 获取所有无人机决策 | - | 200 Map<sysid,List<Decision>> |
| GET | `/decisions/{sysid}` | 获取单机决策列表 | - | 200 List<Decision> |

#### 端点详情

**GET /api/v1/ai/decisions**
- 响应: 200 - 所有无人机决策列表（按 sysid 分组）

**GET /api/v1/ai/decisions/{sysid}**
- 路径参数: `sysid` (int) - 无人机系统 ID
- 响应: 200 - 指定无人机的决策列表

**curl 示例**:
```bash
curl -H "Authorization: Bearer <token>" http://localhost:8080/api/v1/ai/decisions
```

---

## 边缘计算

### 基础路径 `/api/v1/edge`

**Controller**: `edge/EdgeCoordinationController` | M12 边缘协同 REST API

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| POST | `/results` | 提交边缘计算结果 | {sysid,taskId,type,...} | 200 {status:"OK"} |
| GET | `/tasks` | 获取所有边缘任务 | - | 200 Map<sysid,List<Result>> |
| GET | `/fusion/{sysid}` | 获取融合数据 | - | 200 List<Result> |

#### 端点详情

**POST /api/v1/edge/results**
- 请求体: `{sysid:int, taskId:String, type:String, ...}`（含任务结果数据）
- 响应: 200 - `{status:"OK"}`

**GET /api/v1/edge/fusion/{sysid}**
- 路径参数: `sysid` (int) - 无人机系统 ID
- 响应: 200 - 指定无人机的融合数据列表

**curl 示例**:
```bash
# 提交边缘计算结果
curl -X POST -H "Authorization: Bearer <token>" -H "Content-Type: application/json" \
  -d '{"sysid":1,"taskId":"task-001","type":"DETECTION","result":"person"}' \
  http://localhost:8080/api/v1/edge/results
```

---

## 数字孪生

### 基础路径 `/api/v1/twin`

**Controller**: `twin/TwinController` | M13 数字孪生 REST API

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| GET | `/state` | 获取所有数字孪生状态 | - | 200 Collection<TwinState> |
| GET | `/state/{sysid}` | 获取单机数字孪生状态 | - | 200 TwinState |
| GET | `/predict/{sysid}` | 轨迹预测 | - | 200 PredictionResult |
| GET | `/compare/{sysid}` | 虚实对比（实测态 vs 模型预测态） | - | 200 ComparisonResult |

#### 端点详情

**GET /api/v1/twin/state**
- 响应: 200 - 所有数字孪生状态集合

**GET /api/v1/twin/state/{sysid}**
- 路径参数: `sysid` (int) - 无人机系统 ID
- 响应: 200 - 指定无人机的数字孪生状态（含 lat/lon/alt/heading/velocity/battery/syncTimestamp）

**GET /api/v1/twin/predict/{sysid}**
- 路径参数: `sysid` (int) - 无人机系统 ID
- 查询参数: `horizon` (int, 默认 30) - 预测时间范围（秒）
- 响应: 200 - 预测结果（含轨迹点列表）

**GET /api/v1/twin/compare/{sysid}**
- 路径参数: `sysid` (int) - 无人机系统 ID
- 响应: 200 - 虚实对比结果（含位置/速度等偏差指标）

**curl 示例**:
```bash
# 轨迹预测（60 秒）
curl -H "Authorization: Bearer <token>" "http://localhost:8080/api/v1/twin/predict/1?horizon=60"

# 虚实对比
curl -H "Authorization: Bearer <token>" http://localhost:8080/api/v1/twin/compare/1
```

---

## 环境气象

### 基础路径 `/api/v1/env-alerts`

**Controller**: `telemetry/EnvAlertController` | 环境告警查询 API（M0b，FR-23 后端接入）

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| GET | `` | 查询环境告警历史（含环境告警 + STATUSTEXT 映射告警，按时间倒序） | - | 200 List<AlertEntry> |

#### 端点详情

**GET /api/v1/env-alerts**
- 查询参数: `day` (String, 可选, YYYY-MM-DD, 默认今天), `sysid` (Integer, 可选, 过滤特定无人机), `limit` (int, 默认 100, 上限 5000)
- 响应: 200 - 告警列表，每条含 `{t, type, sysid, severity, text}`

**curl 示例**:
```bash
curl -H "Authorization: Bearer <token>" \
  "http://localhost:8080/api/v1/env-alerts?day=2026-09-20&sysid=1&limit=100"
```

---

## 安全认证

### 基础路径 `/api/v1/auth`

**Controller**: `security/AuthController` | 认证端点：登录与令牌刷新

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| POST | `/login` | 用户登录，返回 JWT 令牌 | {username,password} | 200 {token,expiresIn,username,role,tenantId} / 400 / 401 / 429 |
| POST | `/stream-token` | 签发 SSE 流令牌（EventSource 无头通道） | -（认证头携带） | 200 {token,expiresIn:60} / 403（无角色）/ 503（容量满） |
| POST | `/refresh` | 刷新令牌 | - | 200 {token,expiresIn,role,tenantId} / 401 |

#### 端点详情

**POST /api/v1/auth/login**
- 请求体: `{username:String, password:String}`
- 频率限制: 每 IP 每分钟最多 10 次尝试，超限返回 429
- 响应: 200 - `{token:String, expiresIn:long, username:String, role:String, tenantId:Integer|null}`；400 - 缺少用户名/密码；401 - 凭据无效；429 - 频率超限

**POST /api/v1/auth/stream-token**（需任何已认证角色：JWT / API Key 均可签发，流令牌本身不可再签）
- 请求头: `Authorization: Bearer <JWT>` 或 `X-API-Key: <key>`
- 响应: 200 - `{token:String (43 字符 opaque Base64url), expiresIn:60}`（60 秒 TTL、单次用）；
  403 - 当前凭证无可解析角色（无 JWT 头也无 API Key 角色记录）；
  503 - 全局并存令牌已达 4096 上限（拒发，客户端应稍后重试，非永久失败）
- 语义: 签发时绑定 `subject`（JWT `sub` 或 API Key `keyId`）+ `role`（与 `RoleInterceptor` 同解码顺序，JWT claim 优先，其次 `ApiKeyContext.getRole()`）+ `tenantScope`（签发时 `TenantContext.getEffectiveTenantId()` 三态值：null=全局 / 租户 ID / `NO_ACCESS`），消费时原样恢复进 `TenantContext`。
- 设计取舍: 与 `/ws` 握手的 `?token=`（那是长效 JWT、握手是一次性短请求、访问日志暴露小）刻意不同 —— SSE 流的 URL 会长期驻留在日志里，故用短命单次 opaque 令牌（60 秒 TTL），重放窗口仅一次连接建立。
- 消费路径: `GET /api/v1/alarms/stream?streamToken=<token>` / `GET /api/v1/surveillance/devices/{id}/events?streamToken=<token>`
- Pass B 断言 9（`ci-integration-test.sh`）为本端点提供端到端闭环证据：签发 → 开流 `-m 3` 掐断得到 200 头 → 同令牌复用 401 → 无凭证 401。

**POST /api/v1/auth/refresh**
- 请求头: `Authorization: Bearer <token>`
- 响应: 200 - `{token:String, expiresIn:long, role:String, tenantId:Integer|null}`；401 - 令牌缺失/无效/过期

**curl 示例**:
```bash
# 登录
curl -X POST -H "Content-Type: application/json" \
  -d '{"username":"admin","password":"admin"}' \
  http://localhost:8080/api/v1/auth/login

# 刷新令牌
curl -X POST -H "Authorization: Bearer <old-token>" \
  http://localhost:8080/api/v1/auth/refresh
```

---

## 审计日志

### 基础路径 `/api/v1/audit`

**Controller**: `audit/AuditController` | 审计日志查询与哈希链校验端点

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| GET | `/logs` | 查询审计日志（需 ADMIN，按作用域） | - | 200 List<{timestamp,userId,action,target,detail,ip,tenantId,prevHash,entryHash}> |
| GET | `/verify` | 校验哈希链完整性（需全局 ADMIN） | - | 200 {ok,checked,brokenAtId,reason,truncated} |

#### 端点详情

**GET /api/v1/audit/logs** （需 ADMIN 角色）
- 查询参数: `limit` (Integer, 可选) - 最大返回条数，缺省 **200**、上限 **5000**（非正数按 1 处理）。
  **不提供"取全部"入口**：`audit_log` 是只增表（每个写请求一行），且 `aerofleet.audit.retention-days`
  默认 0（永不删除），全表返回会把整张表读进堆再序列化
- **租户作用域（V52 `tenant_id` 列）**：读取按认证上下文限定——
  - **全局管理员**（全局作用域）可见全平台记录；
  - **租户 ADMIN** 只能读到 `tenant_id` 等于本租户的记录（`AuditService.findRecentForTenant`）；
  - **无租户作用域**（NO_ACCESS 哨兵）直接 `403 Forbidden`。
  - 历史行 `tenant_id` 为 `null`（V52 之前采集），只出现在全局管理员视图中，不进任何租户视图。
- 响应: 200 - 审计日志列表，每条含 `{timestamp, userId, action, target, detail, ip, tenantId, prevHash, entryHash}`；
  `entryHash` = SHA-256(prevHash + 时间戳毫秒 + 各字段)，`prevHash` 指向上一条的 `entryHash`（首条为 64 个 0）
- **哈希链口径**：`tenant_id` **不纳入** `entryHash` 规范串（见 V52 迁移注释）。因此新列不破坏历史链
  可校验性，但新列本身不受哈希防篡改保护——这是刻意取舍（历史链完整性优先于新字段防篡改）。

**GET /api/v1/audit/verify** （需 ADMIN 角色）
- 响应: 200 - `{ok, checked, brokenAtId, reason, truncated}`；`ok=false` 时 `brokenAtId` 为首个断链记录 id，
  `checked` 为已通过校验的条数
- `truncated=true`：链首之前还有已不存在的记录，`ok` 只描述现存链段。两种合法来源——
  纯内存模式下容量裁剪掉窗口外的旧条目；或 `aerofleet.audit.retention-days > 0` 时保留任务按时间
  删除了过期历史行（删除只切链**前缀**，链尾与新记录照常续接）。未启用保留（默认 `=0`）时
  "链首不接创世哈希"不按截断处理，仍判 `ok=false`——防止"有人删了最早的审计行"被静默放行

**curl 示例**:
```bash
curl -H "Authorization: Bearer <token>" "http://localhost:8080/api/v1/audit/logs?limit=100"
curl -H "Authorization: Bearer <token>" "http://localhost:8080/api/v1/audit/verify"
```

---

## 许可证

### 基础路径 `/api/v1/license`

**Controller**: `license/LicenseController` | License 管理 REST 端点

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| GET | `/info` | 查询当前 License 信息 | - | 200 {tenantId,productName,maxDevices,...} |
| POST | `/activate` | 激活 License | {activationCode,tenantId,machineId} | 200 {success,message} |
| GET | `/verify` | 验证 License 有效性 | - | 200 {valid,expired,active,devEdition} |

#### 端点详情

**GET /api/v1/license/info**
- 响应: 200 - `{tenantId, productName, maxDevices, expiryDate, issuedAt, issuedTo, active, expired, devEdition}`

**POST /api/v1/license/activate**
- 请求体: `{activationCode:String, tenantId:String, machineId:String}`
- 响应: 200 - `{success:boolean, message:String}`

**GET /api/v1/license/verify**
- 响应: 200 - `{valid:boolean, expired:boolean, active:boolean, devEdition:boolean}`

**curl 示例**:
```bash
# 查询 License 信息
curl -H "Authorization: Bearer <token>" http://localhost:8080/api/v1/license/info

# 激活 License
curl -X POST -H "Authorization: Bearer <token>" -H "Content-Type: application/json" \
  -d '{"activationCode":"XXXX-XXXX-XXXX","tenantId":"tenant-001","machineId":"mac-001"}' \
  http://localhost:8080/api/v1/license/activate
```

---

## 自动出警

### 基础路径 `/api/v1/autodispatch`

**Controller**: `autodispatch/AutoDispatchController` | **Tag**: AutoDispatch - 自动出警 REST API：报警触发无人机自动派遣、出警历史/活跃任务查询、配置管理

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| POST | `/trigger` | 手动触发自动出警 | {lat,lon,alarmId?,droneCount} | 200 {dispatchId,status,dispatchedDrones,message,timestamp} / 429 License 并发机队超限 |
| GET | `/history` | 查询出警历史 | - | 200 {items,total} |
| GET | `/active` | 查询进行中的出警任务 | - | 200 {items,total} |
| POST | `/{dispatchId}/abort` | 中止出警任务 | - | 200 {dispatchId,status,abortTime} / 404 |
| GET | `/config` | 获取自动出警配置 | - | 200 {enabled,minBatteryPct,maxDispatchDistanceM,defaultDroneCount,hoverAltitudeM,hoverDurationSec} |
| PUT | `/config` | 更新自动出警配置（字段级合并） | {enabled?,minBatteryPct?,maxDispatchDistanceM?,defaultDroneCount?,hoverAltitudeM?,hoverDurationSec?} | 200 Config |

#### 端点详情

**POST /api/v1/autodispatch/trigger**
- 请求体: `{lat:double, lon:double, alarmId:String?, droneCount:int}`（alarmId 缺失时自动生成 `manual-<timestamp>`）
- 响应: 200 - `{dispatchId, status:"SUCCESS"|"PARTIAL"|"NO_DRONE"|"FAILED", dispatchedDrones:[{sysid,taskAssigned,estimatedArrivalSec}], message, timestamp}`；400 - 请求体格式错误。status 语义：SUCCESS=全部送达、PARTIAL=部分送达、NO_DRONE=无可用无人机、FAILED=选中了但一架都没送达（上传超时/被拒/命令面缺席）；`taskAssigned` 即该架是否真的收到任务

**GET /api/v1/autodispatch/history**
- 查询参数: `limit` (int, 默认 100) - 最多返回条数
- 响应: 200 - `{items:[{dispatchId,alarmId,triggerTime,lat,lon,status,dispatchedDrones,abortTime,completeTime}], total}`

**POST /api/v1/autodispatch/{dispatchId}/abort**
- 路径参数: `dispatchId` (String) - 派遣 ID
- 响应: 200 - `{dispatchId, status, abortTime}`；404 - 出警任务不存在

**PUT /api/v1/autodispatch/config**
- 请求体: `{enabled?:boolean, minBatteryPct?:int, maxDispatchDistanceM?:int, defaultDroneCount?:int, hoverAltitudeM?:int, hoverDurationSec?:int}`（未提供的字段保留原值）
- 响应: 200 - 更新后的完整配置

**curl 示例**:
```bash
# 手动触发自动出警
curl -X POST -H "Authorization: Bearer <token>" -H "Content-Type: application/json" \
  -d '{"lat":39.9,"lon":116.3,"alarmId":"alarm-001","droneCount":2}' \
  http://localhost:8080/api/v1/autodispatch/trigger

# 查询进行中的出警任务
curl -H "Authorization: Bearer <token>" http://localhost:8080/api/v1/autodispatch/active
```

### 基础路径 `/api/v1/voice-intercom`

**Controller**: `autodispatch/VoiceIntercomController` | **Tag**: VoiceIntercom - 语音对讲 REST API：双向对讲启停、状态查询、广播喊话

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| POST | `/{sysid}/start` | 启动双向语音对讲（当前未实现真实音频下行，固定 501） | - | 501 {sysid,status:"UNSUPPORTED",message,...} |
| POST | `/{sysid}/stop` | 停止语音对讲（当前未实现，固定 501） | - | 501 {sysid,status:"UNSUPPORTED",message,...} |
| GET | `/{sysid}/status` | 语音对讲状态查询 | - | 200 {sysid,status:"UNSUPPORTED",message,...} |
| POST | `/{sysid}/broadcast` | 广播喊话（文本转语音；当前未实现真实下行） | {text,volume?} | 501 {sysid,status:"UNSUPPORTED",message,volume,timestamp} / 400 |

#### 端点详情

**POST /api/v1/voice-intercom/{sysid}/start**
- 路径参数: `sysid` (int) - 无人机系统 ID
- 响应: **501** - `{sysid, status:"UNSUPPORTED", startTimeMs:0, stopTimeMs:0, message}`；当前没有真实音频/TTS 下行通道，不伪造 ACTIVE。

ECHO `POST /api/v1/voice-intercom/{sysid}/broadcast`
- 请求体: `{text:String, volume:int?}`（volume 默认 0，使用设备默认值）
- 响应: **501** - `{sysid, status:"UNSUPPORTED", message:"voice downlink is not implemented; no audio was sent", volume, timestamp}`；400 - 文本为空或过长（`status:"FAILED"`）。不写入“已发送”广播历史。

### 基础路径 `/api/v1/video-stream`

**Controller**: `autodispatch/VideoStreamController` | **Tag**: VideoStream - 视频流回传 REST API：无人机 RTSP 流 URL、启停控制、状态查询

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| GET | `/{sysid}/url` | 获取无人机视频流 URL（RTSP） | - | 200 {sysid,url,protocol:"RTSP"} |
| POST | `/{sysid}/start` | 启动视频流推送 | - | 200 {sysid,url,status,startTimeMs,stopTimeMs} / 404 |
|7 POST | `/{sysid}/stop` | 停止视频流 | - | 200 {sysid,url,status,startTimeMs,stopTimeMs} |
| GET | `/{sysid}/status` | 视频流状态查询 | - | 200 {sysid,url,status,startTimeMs,stopTimeMs} |
| GET | `/active` | 查询所有活跃视频流 | - | 200 {items,total} |

**curl 示例**:
```bash
# 获取视频流 URL
curl -H "Authorization: Bearer <token>" http://localhost:8080/api/v1/video-stream/1/url

# 启动视频流推送
curl -X POST -H "Authorization: Bearer <token>" http://localhost:8080/api/v1/video-stream/1/start
```

---

## 语音指挥

### 基础路径 `/api/v1/voice-cmd`

**Controller**: `voicecmd/VoiceCommandController` | **Tag**: Voice Command - 语音/自然语言指挥 REST API：语音解析、指令执行、语音播报

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| POST | `/parse` | 解析语音文本为结构化指令 | {text} | 200 ParsedCommand / 400 |
| POST | `/execute` | 执行解析后的指令 | ParsedCommand | 200 ExecutionResult / 404 |
| POST | `/confirm/{pendingId}` | 确认待确认的高优先级指令 | - | 200 ExecutionResult / 404 |
| POST | `/broadcast/{sysid}` | 发送语音播报到操作员 | {text} | 200 BroadcastResult / 404 |
| GET | `/broadcast/{sysid}/status` | 获取状态播报文本 | - | 200 {text} / 404 |
| GET | `/broadcast/{sysid}/alert` | 获取告警播报文本 | - | 200 {text,alertType} / 404 |
| GET | `/history` | 查询指令历史 | - | 200 List<ExecutionResult> |
| GET | `/pending` | 查询待确认指令 | - | 200 List<{pendingId,command}> |

#### 端点详情

**POST /api/v1/voice-cmd/parse**
- 请求体: `{text:String}`（非空）
- 响应: 200 - ParsedCommand（含 action、sysid、params 等）；400 - 缺少 text 字段

**POST /api/v1/voice-cmd/execute**
- 请求体: ParsedCommand（从 /parse 获取的结构化指令）
- 响应: 200 - ExecutionResult（含 status、message）；404 - 无人机未注册
- 注: 指令经 MAVLink 真实下发并依据飞控 ACK 生成结果：TAKEOFF/LAND/RETURN/PHOTO 走
  COMMAND_LONG（未指定高度的起飞默认 10m）；FLY_TO 需显式经纬度+高度（单航点任务上传并启动，
  覆盖机上原任务）；HOVER/RECORD/SET_ALTITUDE/SET_SPEED 无对应命令通路，返回 REJECTED
- 注: 高优先级指令需二次确认，返回 status=PENDING_CONFIRMATION

**POST /api/v1/voice-cmd/confirm/{pendingId}**
- 路径参数: `pendingId` (String) - 待确认指令 ID
- 响应: 200 - 确认后的执行结果（下发失败时 status=FAILED）；404 - 待确认指令不存在

**curl 示例**:
```bash
# 解析语音文本
curl -X POST -H "Authorization: Bearer <token>" -H "Content-Type: application/json" \
  -d '{"text":"1号机起飞"}' http://localhost:8080/api/v1/voice-cmd/parse

# 发送语音播报
curl -X POST -H "Authorization: Bearer <token>" -H "Content-Type: application/json" \
  -d '{"text":"请立即离开限制区域"}' http://localhost:8080/api/v1/voice-cmd/broadcast/1
```

---

## 空地协同

### 基础路径 `/api/v1/air-ground`

**Controller**: `mission/emergency/AirGroundCoordinationController` | **Tag**: AirGroundCoordination - 空地协同指挥 REST API：态势融合、报警触发侦察、PTZ 联动追踪、六阶段指挥流程

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| GET | `/situation` | 获取空地协同态势融合视图（需 OBSERVER） | - | 200 SituationView |
| POST | `/recon` | 从安防告警触发无人机自动侦察（需 OPERATOR） | AlarmEvent | 200 {planId,status,eventId,timestamp} / 400 / 503 |
| POST | `/ptz-track` | 无人机目标触发安防 PTZ 联动追踪（需 OPERATOR） | {lat,lon,alt,targetType,confidence,sourceSysid} | 200 {result,targetType,confidence,sourceSysid,timestamp} / 400 |
| POST | `/start` | 启动空地协同指挥六阶段流程（需 OPERATOR） | {alarmEventId} | 200 {status,coordinationId,cmdId,planId,phase} / 400 / 404 |
| GET | `/evaluate/{coordinationId}` | 执行评估阶段并获取评估结果（需 OBSERVER） | - | 200 EvaluationResult / 404 |
| GET | `/report/{coordinationId}` | 执行总结阶段并获取指挥报告（需 OBSERVER） | - | 200 CoordinationReport / 404 |

#### 端点详情

**GET /api/v1/air-ground/situation** （需 OBSERVER 角色）
- 响应: 200 -
  `{surveillanceDevices: [{id,name,vendor,ip,port,status,capabilities,rtspUrl,lastHeartbeatMs}],
    droneStatuses: [{sysid,online,lat,lon,alt,batteryPct,batteryKnown,missionPhase}],
    coordinationTasks: [{coordinationId,alarmEventId,planId,phase,status,name,startTimeMs,droneIds}],
    alarmEvents: [...], meshTopology: {nodeCount,linkCount,coverageRate}, unacknowledgedAlarmCount, generatedAtMs}`
- `droneStatuses` 取自机队注册表（`gateway.DeviceRegistry.all()`），**不是**编排计划的副产品：
  这里曾经是一个恒空的 `return List.of()`，导致指挥面板的"空中单位"与 mesh 拓扑恒零。
- `batteryPct` 是**夹取后的展示值**：未上报（`-1`）会被夹成 0，与"真的 0%"同形。
  要区分两者必须读 `batteryKnown`——平均电量等算术已按该标志过滤。
- `lat/lon/alt`：遥测未上报时按 DTO 约定给 0（`Double.NaN` 不透传，避免非法 JSON 字面量）。
- `coordinationTasks` 按 `startTimeMs` **倒序**（最新在前）；展示层自己截断，后端不限 5 条。
- 前端消费方：`gcs-web/src/components/UnifiedCommandPanel.jsx` 的"空地协同态势"三列。
  契约测试 `gcs-web/test/unifiedCommandWiring.test.jsx` 钉住"这三列读的就是上面这几个键名"
  （此前前端读的是 `aerialUnits|drones|groundUnits|groundPersonnel`，与后端对不上，三列永远显示"暂无"）。

**POST /api/v1/air-ground/recon** （需 OPERATOR 角色）
- 请求体: `{eventType:"MOTION"|"INTRUSION"|"FIRE"|"DOOR"|"CUSTOM", severity:"INFO"|"WARN"|"CRITICAL", sourceDeviceId:String, sourceDeviceName:String, description:String, lat:double, lon:double, alt:double, timestampMs?:long}`
- 响应: 200 - `{planId:long, status:"RUNNING"|"FAILED", eventId, timestamp}`；400 - 参数非法；503 - 编排服务不可用

**POST /api/v1/air-ground/ptz-track** （需 OPERATOR 角色）
- 请求体: `{lat:double, lon:double, alt:double, targetType:"PERSON"|"VEHICLE"|"STRUCTURE"|"FIRE_SOURCE"|"UNKNOWN", confidence:double(0.0~1.0), sourceSysid:int}`
- 响应: 200 - `{result:"TRACKING"|"NO_DEVICE"|"LOW_CONFIDENCE"|"FAILED", targetType, confidence, sourceSysid, timestamp}`

**POST /api/v1/air-ground/start** （需 OPERATOR 角色）
- 请求体: `{alarmEventId:String}`
- 响应: 200 - `{status:"RUNNING", coordinationId, cmdId, planId, phase, alarmEventId, timestamp}`；404 - 报警事件不存在

**GET /api/v1/air-ground/evaluate/{coordinationId}** （需 OBSERVER 角色）
- 响应: 200 - `{coordinationId, coverageRate, deviceCoverageRate, connectivityRate, timing:{receiveToAssessSec,assessToDeploySec,deployToExecuteSec,totalResponseSec}, consumption:{droneCount,deviceCount,avgBatteryPct,meshNodes}}`

**curl 示例**:
```bash
# 触发无人机侦察
curl -X POST -H "Authorization: Bearer <token>" -H "Content-Type: application/json" \
  -d '{"eventType":"FIRE","severity":"CRITICAL","sourceDeviceId":"cam-001","description":"火灾报警","lat":30.5,"lon":!114.3,"alt":0}' \
  http://localhost:8080/api/v1/air-ground/recon

# 启动空地协同指挥流程
curl -X POST -H "Authorization: Bearer <token>" -H "Content-Type: application/json" \
  -d '{"alarmEventId":"evt-uuid-001"}' http://localhost:8080/api/v1/air-ground/start
```

---

## 通信自适应

### 基础路径 `/api/v1/comm-adapt`

**Controller**: `commadapt/CommSituationController` | **Tag**: CommAdapt - 多模态通信自适应 REST API：通信质量监控、链路切换建议、故障切换管理、拓扑可视化

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| GET | `/quality/{sysid}` | 获取单机通信质量评分 | - | 200 {sysid,overallScore,grade,bestLinkType,details} / 404 |
| GET | `/quality/fleet` | 获取机队通信质量总览 | - | 200 {items,total} |
| GET | `/recommendations` | 获取链路切换建议 | - | 200 {items,total} |
| POST | `/switch/{sysid}` | 手动切换链路 | {targetLink} | 200 {sysid,fromLink,toLink,status,timestamp,message} / 400 / 404 |
| GET | `/failover/history/{sysid}` | 获取故障切换历史 | - | 200 {items,total} / 404 |
| GET | `/topology` | 获取通信拓扑（三种链路状态） | - | 200 {MESH,SATELLITE,CELLULAR,failedDrones,failedCount} |
| GET | `/config` | 获取自适应配置 | - | 200 {switchThreshold,failoverThreshold,detectionIntervalMs,autoSwitchEnabled,minStableTimeMs} |
| PUT | `/config` | 更新自适应配置（字段级合并） | {switchThreshold?,failoverThreshold?,detectionIntervalMs?,autoSwitchEnabled?,minStableTimeMs?} | 200 Config |

#### 端点详情

**GET /api/v1/comm-adapt/quality/{sysid}**
- 路径参数: `sysid` (int) - 无人机系统 ID
- 响应: 200 - `{sysid, overallScore:int, grade:"EXCELLENT"|"GOOD"|"FAIR"|"POOR"|"CRITICAL", bestLinkType:"MESH"|"SATELLITE"|"CELLULAR", simulated:boolean, dataSource:"SIMULATED"|"MEASURED", details:[{linkType,latencyMs,bandwidthKbps,rssiDbm,packetLossPct,jitterMs,timestamp,sysid,score,simulated:boolean,measuredFields:string[]}]}`；404 - 无人机未注册或无质量数据
- 注意：mesh（邻居表 RSSI）、卫星（SAT_LINK_STATUS 延迟/带宽）与蜂窝（CELLULAR_LINK_STATUS 30067 延迟/带宽/RSSI/丢包）链路指标均已接入设备遥测——收到实测帧且在 30s 新鲜窗口内时 `dataSource=MEASURED`，`measuredFields` 逐字段标注哪些指标来自真实遥测；未列出的字段仍是占位值。蜂窝遥测由 `drone-sim --cellular-link`（默认关）以 `simFlag=1` 上报（真实模组接入前诚实标注仿真来源）；未开启时蜂窝仍为占位值。三类遥测帧的 `timestamp` 均为 u32 毫秒（epoch ms 低 32 位），服务端按模 2^32 计算样本年龄（49.7 天回绕安全）。`dataSource=SIMULATED` 的条目不得用于对外承诺。

**POST /api/v1/comm-adapt/switch/{sysid}**
- 请求体: `{targetLink:"MESH"|"SATELLITE"|"CELLULAR"}`
- 响应: 200 - `{sysid, fromLink, toLink, status:"SUCCESS"|"FAILED", timestamp, message}`；400 - targetLink 缺失或非法；404 - 无人机未注册

**curl 示例**:
```bash
# 获取单机通信质量
curl -H "Authorization: Bearer <token>" http://localhost:8080/api/v1/comm-adapt/quality/1

# 手动切换链路到卫星
curl -X POST -H "Authorization: Bearer <token>" -H "Content-Type: application/json" \
  -d '{"targetLink":"SATELLITE"}' http://localhost:8080/api/v1/comm-adapt/switch/1
```

---

### 基础路径 `/api/v1/link-quality`

**Controller**: `commadapt/LinkQualityLedgerController` | **Tag**: LinkQualityLedger - 连接质量历史台账 REST API：按租户读取连接质量日快照（计费第 4 刀）

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| GET | `` | 查询本租户连接质量历史（全局管理员返回全部租户） | - | 200 {tenantId,linkQuality} |

#### 端点详情

**GET /api/v1/link-quality**
- 响应: 200 - `{tenantId, linkQuality:[{tenantId,periodDay,sampleCount,avgScore,avgRssiDbm,avgLatencyMs,avgPacketLossPct,avgJitterMs,avgBandwidthKbps,gradeA,gradeB,gradeC,gradeD,gradeF,dominantBestLink,qualityLabel,computedAt}]}`；qualityLabel 为日均分映射的连接质量分级（良好 ≥80 / 不稳定 60–79 / 断联 <60）

**curl 示例**:
```bash
# 查询本租户连接质量历史
curl -H "Authorization: Bearer <token>" http://localhost:8080/api/v1/link-quality
```

---

### 基础路径 `/api/v1/drone-status`

**Controller**: `health/DroneStatusLedgerController` | **Tag**: DroneStatusLedger - 无人机状态历史台账 REST API：按租户读取无人机状态日快照（计费第 5 刀）

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| GET | `` | 查询本租户无人机状态历史（全局管理员返回全部租户） | - | 200 {tenantId,droneStatus} |

#### 端点详情

**GET /api/v1/drone-status**
- 响应: 200 - `{tenantId, droneStatus:[{tenantId,periodDay,sampleCount,droneCount,avgScore,gradeA,gradeB,gradeC,gradeD,gradeF,statusHealthy,statusWarning,statusCritical,dominantGrade,statusLabel,computedAt}]}`；statusLabel 为日均分映射的无人机状态分级（良好 ≥80 / 不良 60–79 / 无法工作 <60）

**curl 示例**:
```bash
# 查询本租户无人机状态历史
curl -H "Authorization: Bearer <token>" http://localhost:8080/api/v1/drone-status
```

---

### 基础路径 `/api/v1/env-weather`

**Controller**: `env/EnvWeatherLedgerController` | **Tag**: EnvWeatherLedger - 环境气象条件历史台账 REST API：按租户读取环境气象日快照（计费第 6 刀）

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| GET | `` | 查询本租户环境气象历史（全局管理员返回全部租户） | - | 200 {tenantId,envWeather} |

#### 端点详情

**GET /api/v1/env-weather**
- 响应: 200 - `{tenantId, envWeather:[{tenantId,periodDay,sampleCount,droneCount,clearCount,cloudyCount,rainCount,snowCount,fogCount,dominantWeather,avgTemperature,avgHumidity,avgWindSpeed,avgWindDirection,avgGust,avgVisibility,avgRainRate,computedAt}]}`；dominantWeather 为当日出现最多的天气名（晴朗/多云/雨/雪/雾）

**curl 示例**:
```bash
# 查询本租户环境气象历史
curl -H "Authorization: Bearer <token>" http://localhost:8080/api/v1/env-weather
```

---

### 基础路径 `/api/v1/payload-env`

**Controller**: `env/EnvPayloadLedgerController` | **Tag**: EnvPayloadLedger - 遥感设备环境源历史台账 REST API：按租户读取遥感载荷设备环境日快照（计费第 7 刀）

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| GET | `` | 查询本租户遥感设备环境历史（全局管理员返回全部租户） | - | 200 {tenantId,payloadEnv} |

#### 端点详情

**GET /api/v1/payload-env**
- 响应: 200 - `{tenantId, payloadEnv:[{tenantId,periodDay,sampleCount,droneCount,avgDeviceTempC,maxDeviceTempC,avgHumidity,avgWindResistance,maxWindResistance,dominantPayloadType,computedAt}]}`；dominantPayloadType 为当日出现最多的载荷类型名（热成像/多光谱/激光雷达/RGB）

**curl 示例**:
```bash
# 查询本租户遥感设备环境历史
curl -H "Authorization: Bearer <token>" http://localhost:8080/api/v1/payload-env
```

---

## 灾害通信

### 基础路径 `/api/v1/disaster`

**Controller**: `api/controller/DisasterCommController` | 灾害通信监控 REST API（P2 灾害应急通讯组网扩展）

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| GET | `/status` | 获取灾害模式状态 | - | 200 {mode,triggerReason,timestamp,...} |
| POST | `/activate` | 手动激活灾害模式 | - | 200 {mode,triggerReason,timestamp,message} |
| POST | `/deactivate` | 手动退出灾害模式 | - | 200 {mode,triggerReason,timestamp,message} |
| GET | `/clusters` | 获取分簇拓扑 | - | 200 {clusters,...} |
| GET | `/qos` | 获取 QoS 优先级队列状态 | - | 200 {qos,...} |
| GET | `/links` | 获取异构链路桥接状态 | - | 200 {links,...} |

**curl 示例**:
```bash
# 获取灾害模式状态
curl -H "Authorization: Bearer <token>" http://localhost:8080/api/v1/disaster/status

# 手动激活灾害模式
curl -X POST -H "Authorization: Bearer <token>" http://localhost:8080/api/v1/disaster/activate
```

---

## 健康管理

### 基础路径 `/api/v1/health`

**Controller**: `health/HealthController` | **Tag**: Health - 无人机健康管理 REST API：健康评分查询、机队总览、历史趋势、部件详情、告警

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| GET | `/{sysid}` | 获取单机健康评分 | - | 200 HealthScore / 404 |
| GET | `/fleet` | 获取机队健康总览 | - | 200 List<HealthScore> |
| GET | `/{sysid}/history` | 获取健康评分历史（按时间升序） | - | 200 List<HealthScore> / 404 |
| GET | `/{sysid}/components/{component}` | 获取单部件详情 | - | 200 ComponentScore / 404 |
| GET | `/warnings` | 获取所有健康告警（WARNING/CRITICAL） | - | 200 List<ComponentScore> |

#### 端点详情

**GET /api/v1/health/{sysid}**
- 路径参数: `sysid` (int) - 无人机系统 ID
- 响应: 200 - HealthScore（含总体分数、等级、各部件评分）；404 - 无人机未注册或尚无评分

**GET /api/v1/health/{sysid}/components/{component}**
- 路径参数: `sysid` (int), `component` (String) - 部件类型：BATTERY/MOTOR/VIBRATION/TEMPERATURE/COMMUNICATION/IMU/GPS
- 响应: 200 - ComponentScore（含评分、状态、原始指标、维护建议）；404 - 无人机未注册或部件无评分

### 基础路径 `/api/v1/maintenance`

**Controller**: `health/MaintenanceController` | **Tag**: Maintenance - 维护管理 REST API：维护记录 CRUD、预测性维护建议、维护计划

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| GET | `/records` | 查询维护记录（支持 sysid/status 筛选） | - | 200 List<MaintenanceRecord> |
| POST | `/records` | 创建维护记录 | MaintenanceRecord | 200 MaintenanceRecord / 400 |
| PUT | `/records/{id}` | 更新维护记录（部分更新） | MaintenanceRecord | 200 MaintenanceRecord / 404 |
| GET | `/predictions` | 获取所有预测性维护建议 | - | 200 List<MaintenancePrediction> |
| GET | `/predictions/{sysid}` | 获取单机预测性维护建议 | - | 200 List<MaintenancePrediction> |
| GET | `/schedule` | 获取维护计划（SCHEDULED+IN_PROGRESS，按时间升序） | - | 200 List<MaintenanceRecord> |

#### 端点详情

**POST /api/v1/maintenance/records**
- 请求体: `{sysid:int(>0), componentType:String, maintenanceType:String, status?:"SCHEDULED"|"IN_PROGRESS"|"COMPLETED"|"CANCELLED", scheduledDate?:LocalDate, technician?:String, notes?:String, cost?:double}`
- 响应: 200 - 创建后的维护记录（id 自动生成）；400 - sysid/componentType/maintenanceType 缺失

**curl 示例**:
```bash
# 获取单机健康评分
curl -H "Authorization: Bearer <token>" http://localhost:8080/api/v1/health/1

# 创建维护记录
curl -X POST -H "Authorization: Bearer <token>" -H "Content-Type: application/json" \
  -d '{"sysid":1,"componentType":"MOTOR","maintenanceType":"REPLACE","status":"SCHEDULED"}' \
  http://localhost:8080/api/v1/maintenance/records
```

---

## 智能巡检

### 基础路径 `/api/v1/inspection`

**Controller**: `inspection/InspectionController` | **Tag**: Inspection - 无人机集群智能巡检 REST API：任务管理、航线规划、异常检测、报告生成

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| POST | `/tasks` | 创建巡检任务（基于模板，自动规划航线） | {templateId,sysid,startLat,startLon,area?} | 200 TaskSummary / 400 |
| GET | `/tasks` | 列出巡检任务（支持状态筛选） | - | 200 List<TaskSummary> |
| GET | `/tasks/{id}` | 获取任务详情（含航点列表） | - | 200 TaskDetail / 404 |
| POST | `/tasks/{id}/start` | 启动巡检任务 | - | 200 TaskSummary |
| POST | `/tasks/{id}/abort` | 中止巡检任务 | - | 200 TaskSummary |
| GET | `/tasks/{id}/progress` | 查询任务进度 | - | 200 ProgressMap |
| GET | `/templates` | 列出巡检模板预设 | - | 200 List<TemplateSummary> |

#### 端点详情

**POST /api/v1/inspection/tasks**
- 请求体: `{templateId:String, sysid:int, startLat:double, startLon:double, area?:{type:"polygon"|"circle", points?:[{lat,lon}], centerLat?, centerLon?, radiusM?}}`
- 响应: 200 - `{id, templateId, status:"PENDING", assignedSysid, progressPct, waypointCount, photosCaptured, anomaliesFound}`；400 - 模板不存在或参数非法

### 基础路径 `/api/v1/inspection/reports`

**Controller**: `inspection/InspectionReportController` | **Tag**: InspectionReport - 巡检报告 REST API：报告查询、异常清单、照片列表、导出

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| GET | `/{taskId}` | 获取巡检报告 | - | 200 ReportView / 404 |
| GET | `/{taskId}/anomalies` | 获取异常清单 | - | 200 List<AnomalyView> |
| GET | `/{taskId}/photos` | 获取照片列表（带 GPS 标注） | - | 200 List<PhotoView> |
| POST | `/{taskId}/export` | 导出报告（JSON/CSV） | {format} | 200 String (JSON/CSV) |

**curl 示例**:
```bash
# 创建巡检任务
curl -X POST -H "Authorization: Bearer <token>" -H "Content-Type: application/json" \
  -d '{"templateId":"power-line","sysid":1,"startLat":22.59,"startLon":113.93}' \
  http://localhost:8080/api/v1/inspection/tasks

# 导出巡检报告（CSV）
curl -X POST -H "Authorization: Bearer <token>" -H "Content-Type: application/json" \
  -d '{"format":"csv"}' http://localhost:8080/api/v1/inspection/reports/task-001/export
```

---

## 航拍测绘

### 基础路径 `/api/v1/mapping`

**Controller**: `mapping/MappingController` | **Tag**: Mapping - 无人机航拍测绘 REST API：灾害区域快速测绘，生成正射影像/三维模型/DEM

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| POST | `/tasks` | 创建测绘任务（自动规划航线） | CreateTaskRequest | 200 {id,name,type,status,assignedSysid,altitudeM,overlapPct,sidelapPct,gsdCm,waypointCount} / 400 |
| GET | `/tasks` | 列出测绘任务（可选状态筛选） | - | 200 List<TaskSummary> |
| GET | `/tasks/{id}` | 获取任务详情（含区域和航点） | - | 200 TaskDetail / 404 |
| POST | `/tasks/{id}/start` | 启动测绘任务 | - | 200 {id,status,startTime} / 404 / 400 |
| POST | `/tasks/{id}/abort` | 中止测绘任务 | - | 200 {id,status,endTime} / 404 / 400 |
| GET | `/tasks/{id}/waypoints` | 获取航线规划航点列表 | - | 200 List<MappingWaypoint> / 404 |
| GET | `/tasks/{id}/photos` | 获取任务采集的照片列表 | - | 200 List<CapturedPhoto> / 404 |
| GET | `/tasks/{id}/result` | 获取任务的测绘成果 | - | 200 List<MappingResult> / 404 |
| POST | `/tasks/{id}/process` | 触发测绘成果生成 | - | 200 {id,status,photosProcessed,resultsCount} / 404 / 400 |
| GET | `/results` | 列出所有测绘成果 | - | 200 List<MappingResult> |
| GET | `/results/{id}/download` | 下载测绘成果（返回下载链接） | - | 200 {id,type,status,downloadUrl,fileSizeMB} / 404 |

#### 端点详情

**POST /api/v1/mapping/tasks**
- 请求体: `{name:String, type:"ORTHO_PHOTO"|"DEM"|"THREE_D_MODEL"|"MIXED", sysid?:Integer, altitudeM?:Double(默认100), overlapPct?:Double(默认80), sidelapPct?:Double(默认60), cameraAngleDeg?:Double(默认0), area?:{type:"polygon"|"circle", points?:[{lat,lon}], centerLat?, centerLon?, radiusM?}}`
- 响应: 200 - 任务创建结果（含 gsdCm 地面分辨率、waypointCount 航点数）；400 - name/type 缺失

**POST /api/v1/mapping/tasks/{id}/process**
- 响应: 200 - `{id, status:"COMPLETED", photosProcessed, resultsCount}`；400 - 任务不在 IN_PROGRESS 状态

**curl 示例**:
```bash
# 创建正射影像测绘任务
curl -X POST -H "Authorization: Bearer <token>" -H "Content-Type: application/json" \
  -d '{"name":"灾区测绘","type":"ORTHO_PHOTO","sysid":1,"altitudeM":80,"area":{"type":"circle","centerLat":22.59,"centerLon":113.93,"radiusM":500}}' \
  http://localhost:8080/api/v1/mapping/tasks

# 触发成果生成
curl -X POST -H "Authorization: Bearer <token>" http://localhost:8080/api/v1/mapping/tasks/<id>/process
```

---

0
---

## 编排管理

### 基础路径 `/api/v1/orch`

**Controller**: `orch/OrchestrationController` | 编排计划 REST 端点：创建、查询、生命周期管理和进度查询

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| POST | `/plans` | 创建编排计划 | CreatePlanRequest | 200 {planId,status:"DRAFT"} / 429 License 并发机队超限 |
| GET | `/plans` | 列出所有编排计划 | - | 200 List<OrchestrationPlanEntity> |
| GET | `/plans/{planId}` | 查询指定计划详情 | - | 200 OrchestrationPlanEntity / 404 |
| POST | `/plans/{planId}/start` | 启动计划 | - | 200 {planId,status:"RUNNING"} |
| POST | `/plans/{planId}/pause` | 暂停计划 | - | 200 {planId,status:"PAUSED"} |
| POST | `/plans/{planId}/resume` | 恢复计划 | - | 200 {planId,status:"RUNNING"} |
| POST | `/plans/{planId}/abort` | 中止计划 | - | 200 {planId,status:"ABORTED"} |
| GET | `/plans/{planId}/progress` | 查询步骤进度 | - | 200 List<TaskStepEntity> |

#### 端点详情

**POST /api/v1/orch/plans**
- 请求体: `{name:String, resourcePool:[int], steps:[{stepId, module:"DRONE"|"FORMATION"|"SPRAY"|..., action:"TAKEOFF"|"LAND"|..., params?:String, requiredResources?:String, dependsOn?:String, continueOnFailure?:Boolean, timeoutMs?:Long}], triggers?:[{triggerId, type:"CONDITION"|"TIMER", condition?:String, action:"START"|"ABORT"|"PAUSE"|"RESUME", targetPlanId?:Long}]}`
- 响应: 200 - `{planId:long, status:"DRAFT"}`

**curl 示例**:
```bash
# 创建编排计划
curl -X POST -H "Authorization: Bearer <token>" -H "Content-Type: application/json" \
  -d '{"name":"应急侦察编排","resourcePool":[1,2,3],"steps":[{"stepId":"s1","module":"DRONE","action":"TAKEOFF"}]}' \
  http://localhost:8080/api/v1/orch/plans

# 启动计划
curl -X POST -H "Authorization: Bearer <token>" http://localhost:8080/api/v1/orch/plans/1/start
```

---

## 场景管理

### 基础路径 `/api/v1/scenarios/templates`

**Controller**: `scenario/ScenarioTemplateController` | **Tag**: ScenarioTemplate - 应急救援场景模板管理：CRUD 与按灾害类型筛选

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| GET | `` | 列出所有场景模板（预设+自定义） | - | 200 List<ScenarioTemplate> |
| GET | `/{id}` | 获取模板详情 | - | 200 ScenarioTemplate / 404 |
| POST | `` | 创建自定义模板 | ScenarioTemplate | 200 ScenarioTemplate / 400 |
| PUT | `/{id}` | 更新模板 | ScenarioTemplate | 200 ScenarioTemplate / 404 |
| DELETE | `/{id}` | 删除模板（预设不可删除） | - | 200 {deleted,id} / 404 |
| GET | `/by-type/{disasterType}` | 按灾害类型筛选 | - | 200 List<ScenarioTemplate> |

#### 端点详情

**POST /api/v1/scenarios/templates**
- 请求体: ScenarioTemplate（含 name, disasterType:"FIRE"|"FLOOD"|"EARTHQUAKE"|"MUDSLIDE"|"CHEMICAL_LEAK"|"MASS_EVENT", severityLevel, description, droneCount, radiusKm, hoverAltitudeM, durationMin, collaborationStrategy, communicationMode）
- 响应: 200 - 创建后的模板（id 自动生成 `custom-<seq>`，含 createdAt/updatedAt）；400 - name 为空

**GET /api/v1/scenarios/templates/by-type/{disasterType}**
- 路径参数: `disasterType` - FIRE/FLOOD/EARTHQUAKE/MUDSLIDE/CHEMICAL_LEAK/MASS_EVENT

### 基础路径 `/api/v1/scenarios/launch`

**Controller**: `scenario/ScenarioLaunchController` | **Tag**: ScenarioLaunch - 应急救援场景一键启动、状态查询与中止

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| POST | `/{templateId}` | 一键启动场景 | {lat,lon,overrides?} | 200 LaunchResult / 404 |
| GET | `/active` | 查询进行中的场景 | - | 200 List<LaunchRecord> |
| GET | `/history` | 查询历史启动记录 | - | 200 List<LaunchRecord> |
| POST | `/{launchId}/abort` | 中止场景执行 | - | 200 {launchId,status:"ABORTED"} / 404 |
| GET | `/{launchId}/status` | 查询场景执行状态 | - | 200 LaunchRecord / 404 |

#### 端点详情

**POST /api/v1/scenarios/launch/{templateId}**
- 路径参数: `templateId` (String) - 模板 ID
- 请求体: `{lat:double, lon:double, overrides?:{droneCount?,radiusKm?,hoverAltitudeM?,durationMin?}}`
- 响应: 200 - LaunchResult（含 launchId, planId, templateId, templateName, centerLat, centerLon, assignedDrones, roleAssignments, launchStatus, status, startTime, estimatedCoveragePct, message）；404 - 模板不存在

### 基础路径 `/api/v1/scenarios/drill`

**Controller**: `scenario/ScenarioDrillController` | **Tag**: ScenarioDrill - 应急救援场景演练：模拟执行与评估报告

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| POST | `/{templateId}` | 启动演练（模拟执行，不实际起飞） | - | 200 DrillResult / 404 |
| GET | `/{drillId}/result` | 获取演练评估报告 | - | 200 DrillResult / 404 |
| GET | `/history` | 演练历史 | - | 200 List<DrillResult> |

#### 端点详情

**POST /api/v1/scenarios/drill/{templateId}**
- 路径参数: `templateId` (String) - 模板 ID
- 响应: 200 - DrillResult（含 drillId, templateId, passed:[], failed:[], score:double, recommendations:[]）；404 - 模板不存在
- 注: 演练以模拟方式执行，检查模板配置合理性（参数校验、协同策略匹配、通信模式适配等）

**curl 示例**:
```bash
# 一键启动场景
curl -X POST -H "Authorization: Bearer <token>" -H "Content-Type: application/json" \
  -d '{"lat":30.5,"lon":114.3}' http://localhost:8080/api/v1/scenarios/launch/fire-large-001

# 启动演练
curl -X POST -H "Authorization: Bearer <token>" http://localhost:8080/api/v1/scenarios/drill/fire-large-001
```

---

## 编队表演-灯光秀

### 基础路径 `/api/v1/show`

**Controller**: `show/ShowController` | **Tag**: Show - 无人机编队表演 REST API：队形管理、表演任务、动作序列、音乐同步

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| POST | `/formations` | 创建队形定义 | {name,type,droneCount,spacingM,parameters?} | 200 FormationSummary / 400 |
| GET | `/formations` | 列出所有队形定义 | - | 200 List<FormationSummary> |
| GET | `/formations/{id}` | 获取队形详情 | - | 200 FormationSummary / 404 |
| POST | `/formations/{id}/positions` | 计算队形位置（输入 droneCount） | {droneCount} | 200 {formationId,formationType,droneCount,spacingM,positions} / 404 |
| POST | `/tasks` | 创建表演任务 | {name,formationId,droneSysids,durationSec,altitudeM,centerLat,centerLon} | 200 TaskSummary / 400 / 404 |
| GET | `/tasks` | 列出所有表演任务（可选状态筛选） | - | 200 List<TaskSummary> |
| GET | `/tasks/{id}` | 获取任务详情 | - | 200 TaskDetail / 404 |
| POST | `/tasks/{id}/start` | 启动表演任务 | - | 200 TaskSummary / 404 |
| POST | `/tasks/{id}/abort` | 中止表演任务 | - | 200 TaskSummary / 404 |
| GET | `/tasks/{id}/actions` | 获取动作序列（如未生成则自动编排） | - | 200 List<ActionSummary> / 404 |
| POST | `/tasks/{id}/music-sync` | 配置音乐同步（BPM、起始偏移） | {musicUrl,bpm,startTimeOffsetSec} | 200 {taskId,musicUrl,bpm,startTimeOffsetSec,beatDurationSec,syncedBeatTimes} / 400 / 404 |

#### 端点详情

**POST /api/v1/show/formations**
- 请求体: `{name:String, type:"GRID"|"CIRCLE"|"HEART"|"STAR"|"SPIRAL"|"DIAMOND"|"CUSTOM", droneCount:int(1-100), spacingM:double(>0,<=500), parameters?:Map<String,Double>}`
- 响应: 200 - `{id, name, type, droneCount, spacingM, parameters}`；400 - 参数非法

**POST /api/v1/show/tasks**
- 请求体: `{name:String, formationId:String, droneSysids:[int], durationSec:int, altitudeM:double, centerLat:double, centerLon:double}`
- 响应: 200 - `{id, name, formationId, status:"PENDING", droneSysids, durationSec, altitudeM, centerLat, centerLon}`；400 - name/formationId 缺失；404 - 队形不存在

**curl 示例**:
```bash
# 创建队形定义
curl -X POST -H "Authorization: Bearer <token>" -H "Content-Type: application/json" \
  -d '{"name":"心形","type":"HEART","droneCount":20,"spacingM":2.0}' \
  http://localhost:8080/api/v1/show/formations

# 配置音乐同步
curl -X POST -H "Authorization: Bearer <token>" -H "Content-Type: application/json" \
  -d '{"musicUrl":"https://example.com/music.mp3","bpm":120,"startTimeOffsetSec":0.5}' \
  http://localhost:8080/api/v1/show/tasks/task-001/music-sync
```

---

## 物流配送2

### 基础路径 `/api/v1/delivery2`

**Controller**: `delivery2/DeliveryController2` | **Tag**: Delivery2 - 无人机物流配送 REST API：应急物资空投、医疗样本运输、偏远地区配送

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| POST | `/tasks` | 创建配送任务 | DeliveryTask2 | 200 DeliveryTask2 / 400 |
| GET | `/tasks` | 列出配送任务 | - | 200 List<DeliveryTask2> |
| GET | `/tasks/{id}` | 获取任务详情 | - | 200 DeliveryTask2 / 404 |
| POST | `/tasks/{id}/start` | 启动配送 | - | 200 DeliveryTask2 / 400 / 404 |
| POST | `/tasks/{id}/abort` | 中止配送 | - | 200 DeliveryTask2 / 400 / 404 |
| GET | `/tasks/{id}/route` | 获取优化路线 | - | 200 OptimizedRoute / 404 |
| POST | `/tasks/{id}/deliver` | 执行投放 | {method} | 200 {taskId,method,status,landingSite?} / 400 / 404 |
| GET | `/tasks/{id}/status` | 配送状态追踪 | - | 200 DeliveryStatus / 404 |
| POST | `/tasks/{id}/confirm` | 确认签收 | - | 200 {taskId,confirmed,status} / 400 / 404 |
| GET | `/landing-sites` | 搜索降落点 | - | 200 List<LandingSite> |

#### 端点详情

**POST /api/v1/delivery2/tasks**
- 请求体: `{type:"EMERGENCY_SUPPLY"|"MEDICAL_SAMPLE"|"REMOTE_DELIVERY", senderLat:double, senderLon:double, receiverLat:double, receiverLon:double, payload:{weightKg:double(>0), description?:String}, priority?:int}`
- 响应: 200 - 创建后的配送任务（id 自动生成 `DT-<timestamp>-<seq>`）；400 - type/senderLat/senderLon/receiverLat/receiverLon/payload 缺失

**POST /api/v1/delivery2/tasks/{id}/deliver**
- 请求体: `{method:"AIR_DROP"|"LAND_DELIVER"|"ROPE_LOWER"}`
- 响应: 200 - `{taskId, method, status:"DELIVERED", landingSite?}`；400 - method 缺失或任务不在 IN_PROGRESS 状态；LAND_DELIVER 需要降落点

**GET /api/v1/delivery2/landing-sites**
- 查询参数: `lat` (double, 必填), `lon` (double, 必填), `radius` (double, 默认 5.0) - 搜索半径 km
- 响应: 200 - 降落点列表

**curl 示例**:
```bash
# 创建配送任务
curl -X POST -H "Authorization: Bearer <token>" -H "Content-Type: application/json" \
  -d '{"type":"EMERGENCY_SUPPLY","senderLat":30.5,"senderLon":114.3,"receiverLat":30.6,"receiverLon":114.4,"payload":{"weightKg":5.0,"description":"急救药品"}}' \
  http://localhost:8080/api/v1/delivery2/tasks

# 执行投放
curl -X POST -H "Authorization: Bearer <token>" -H "Content-Type: application/json" \
  -d '{"method":"AIR_DROP"}' http://localhost:8080/api/v1/delivery2/tasks/DT-001/deliver
```

---

## 数字孪生-城市

### 基础路径 `/api/v1/city-twin/simulation`

**Controller**: `citytwin/SimulationController` | **Tag**: CityTwin-Simulation - 灾害模拟推演：洪水、火灾、地震、疏散模拟及结果查询

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| POST | `/flood` | 洪水模拟 | - (查询参数) | 200 DisasterSimulation / 400 |
| POST | `/fire` | 火灾模拟 | - (查询参数) | 200 DisasterSimulation / 400 |
| POST | `/earthquake` | 地震模拟 | - (查询参数) | 200 DisasterSimulation / 400 |
| POST | `/evacuation` | 疏散模拟 | - (查询参数) | 200 DisasterSimulation / 400 |
| GET | `/{id}` | 获取模拟结果 | - | 200 DisasterSimulation |
| GET | `/history` | 模拟历史 | - | 200 List<DisasterSimulation> |

#### 端点详情

**POST /api/v1.0/city-twin/simulation/flood**
- 查询参数: `centerLat` (double, 必填), `centerLon` (double, 必填), `radiusKm` (double, 必填, >0), `depthM` (double, 必填, >0), `durationMin` (int, 必填, >0)
- 响应: 200 - DisasterSimulation；400 - 参数越界

**POST /api/v1/city-twin/simulation/fire**
- 查询参数: `centerLat`, `centerLon`, `radiusKm`(>0), `windSpeed`(>=0), `durationMin`(>0)

**POST /api/v1/city-twin/simulation/earthquake**
- 查询参数: `centerLat`, `centerLon`, `magnitude`(6(>0), `durationMin`(>0)

**POST /api/v1/city-twin/simulation/evacuation**
- 查询参数: `centerLat`, `centerLon`, `radiusKm`(>0)

### 基础路径 `/api/v1/city-twin/situation`

**Controller**: `citytwin/SituationController` | **Tag**: CityTwin-Situation - 实时态势叠加：当前态势、历史态势、无人机位置、告警标记

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| GET | `/current` | 获取当前态势快照 | - | 200 RealtimeSituation |
| GET | `/history` | 获取历史态势（按时间范围） | - | 200 List<RealtimeSituation> |
| GET | `/drones` | 获取所有无人机位置 | - | 200 List<DronePosition> |
| GET | `/alerts` | 获取所有告警标记 | - | 200 List<AlertMarker> |

**GET /api/v1/city-twin/situation/history**
- 查询参数: `from` (long, 默认 0, epoch ms), `to` (long, 默认 0=当前时间)

### 基础路径 `/api/v1/city-twin/playback`

**Controller**: `citytwin/PlaybackController` | **Tag**: CityTwin-Playback - 历史回放：无人机轨迹回放、告警事件回放、综合态势回放

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| GET | `/drones/{sysid}` | 无人机轨迹回放 | - | 200 List<DronePosition> |
| GET | `/alerts` | 告警事件回放 | - | 200 List<AlertMarker> |
| GET | `/situation` | 综合态势回放 | - | 200 List<RealtimeSituation> |

**GET /api/v1/city-twin/playback/drones/{sysid}**
- 查询参数: `from` (long, 默认 0), `to` (long, 默认 0=当前时间)

### 基础路径 `/api/v1/city-twin/markers`

**Controller**: `citytwin/MarkerController` | **Tag**: CityTwin-Markers - 态势标绘：在地图上创建、更新、删除点/线/面/圆/文本标记

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| GET | `` | 列出所有标绘 | - | 200 List<SituationMarker> |
| POST | `` | 创建标绘 | SituationMarker | 200 SituationMarker |
| DELETE | `/{id}` | 删除标绘 | - | 200 (void) |
| PUT | `/{id}` | 更新标绘 | SituationMarker | 200 SituationMarker |

> **口径（2026-12-29 决策 6A）**：标绘是**指挥中心共享图层**——`SituationMarker` 不带租户归属，全体指挥中心共享同一张态势标绘图（读 OBSERVER / 写 OPERATOR）；不做租户隔离，租户私有标注属另一资源类型。

### 基础路径 `/api/v1/city-twin/models`

**Controller**: `citytwin/CityModelController` | **Tag**: CityTwin-Models - 城市三维模型管理：模型注册、查询、删除、刷新

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| GET | `` | 列出所有城市模型 | - | 200 List<CityModel> |
| GET | `/{id}` | 获取模型详情 | - | 200 CityModel |
| POST | `` | 上传/注册新模型 | CityModel | 200 CityModel |
| DELETE | `/{id}` | 删除模型 | - | 200 (void) |
| PUT | `/{id}/refresh` | 刷新模型数据（更新时间戳） | - | 200 CityModel |

**curl 示例**:
```bash
# 洪水模拟
curl -X POST -H "Authorization: Bearer <token>" \
  "http://localhost:8080/api/v1/city-twin/simulation/flood?centerLat=30.5&centerLon=114.3&radiusKm=2.0&depthM=1.5&durationMin=60"

# 获取当前态势
curl -H "Authorization: Bearer <token>" http://localhost:8080/api/v1/city-twin/situation/current
```

---

## 离线自治

### 基础路径 `/api/v1/offline-alarm`

**Controller**: `surveillance/offline/OfflineAlarmController` | **Tag**: OfflineAlarm - 安防设备离线自治 REST API

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| POST | `/batch-upload` | 批量上传离线缓存的报警事件 | JsonArray | 200 {status,accepted,rejected,pendingCount} / 400 / 503 |
| GET | `/pending` | 获取待上传的离线报警列表 | - | 200 {count,alarms} / 503 |
| GET | `/cache-stats` | 获取缓存统计信息 | - | 200 Stats / 503 |
| POST | `/flush` | 手动触发批量上传到 AlarmEventStore | - | 200 {uploaded,remaining,status} / 503 |
| POST | `/edge-ai/trigger` | 模拟触发一次边缘 AI 检测 | {deviceId,deviceName,detectType,lat,lon,description} | 200 {status,deviceId,detectType,message} / 400 / 503 |
| GET | `/edge-ai/stats` | 获取边缘 AI 检测统计 | - | 200 Stats / 503 |
| POST | `/edge-ai/configure` | 配置设备的启用检测类型 | {deviceId,enabledTypes:[...]} | 200 {status,deviceId,enabledTypes} / 400 / 503 |

#### 端点详情

**POST /api/v1/offline-alarm/batch-upload**
- 请求体: JSON 数组，每个元素包含 `{deviceId, deviceName?, eventType?, severity?, description?, lat?, lon?, alt?, timestampMs?}`
- 响应: 200 - `{status:"ok", accepted:int, rejected:int, pendingCount:int}`；400 - body 不是 JSON 数组；503 - 离线报警缓存服务不可用

**POST /api/v1/offline-alarm/edge-ai/trigger**
- 请求体: `{deviceId:String, deviceName:String, detectType:"PERSON"|"VEHICLE"|"FIRE"|"ANIMAL", lat:double, lon:double, description:String}`
- 响应: 200 - `{status:"TRIGGERED"|"SKIPPED", deviceId, detectType, message}`

---

## LoRa 回传

### 基础路径 `/api/v1/loRa`

**Controller**: `api/controller/LoRaRelayController` | **Tag**: LoRaRelay - LoRa 回传报警 REST API：接收布控球经无人机 mesh 路由的回传告警

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| POST | `/alarm` | 接收 LoRa 回传告警 | LoRaAlarmDto | 200 {eventId,status,latencyMs,...} / 503 |
| GET | `/stats` | 获取 LoRa 回传通道统计信息 | - | 200 Stats / 503 |

**curl 示例**:
```bash
# 接收 LoRa 回传告警
curl -X POST -H "Authorization: Bearer <token>" -H "Content-Type: application/json" \
  -d '{"deviceId":"cam-001","eventType":"INTRUSION","severity":"CRITICAL","lat":30.5,"lon":114.3}' \
  http://localhost:8080/api/v1/loRa/alarm
```

---

## 用户管理

### 基础路径 `/api/v1/users`

**Controller**: `security/UserController` | 用户管理 CRUD API，ADMIN 可管理本租户用户

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| GET | `` | 列出当前租户的用户（全局管理员列出所有用户）（需 ADMIN） | - | 200 List<UserResponse> |
| GET | `/{id}` | 获取指定用户详情（需 ADMIN） | - | 200 UserResponse / 404 |
| POST | `` | 创建用户（username 必须唯一，需 ADMIN） | {username,password,role,tenantId?,enabled?} | 201 UserResponse / 400 |
| PUT | `/{id}` | 更新用户（不允许修改 username，需 ADMIN） | {role?,enabled?,tenantId?,password?} | 200 UserResponse / 404 |
| DELETE | `/{id}` | 删除用户（不允许删除自己，需 ADMIN） | - | 204 / 400 / 404 |

#### 端点详情

**POST /api/v1/users** （需 ADMIN 角色）
- 请求体: `{username:String, password:String, role:"ADMIN"|"OPERATOR"|"OBSERVER", tenantId?:Integer, enabled?:Boolean(默认true)}`
- 响应: 201 - `{id, username, role, tenantId, enabled, createdAt}`（不含 passwordHash）；400 - username 已存在或 role 非法

**PUT /api/v1/users/{id}** （需 ADMIN 角色）
- 请求体: `{role?:String, enabled?:Boolean, tenantId?:Integer, password?:String}`（局部更新：省略的字段保持原值，`enabled` 不传不会重新启用已禁用账号；不允许修改 username，请求体里的 `username` 被忽略）
- 响应: 200 - 更新后的用户（不含 passwordHash）；400 - role 非法；404 - 用户不存在

**DELETE /api/v1/users/{id}** （需 ADMIN 角色）
- 响应: 204 - 删除成功；400 - 不允许删除自己；404 - 用户不存在
- 注: 跨租户访问控制：非全局管理员只能访问本租户用户

---

## 租户管理

### 基础路径 `/api/v1/tenants`

**Controller**: `security/TenantController` | 租户管理 CRUD API，仅 ADMIN 可操作

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| GET | `` | 列出所有租户（需 ADMIN） | - | 200 List<TenantResponse> |
| GET | `/{id}` | 获取指定租户详情（需 ADMIN） | - | 200 TenantResponse / 404 |
| POST | `` | 创建租户（code 必须唯一，需 ADMIN） | {name,code,enabled?} | 201 TenantResponse / 400 |
| PUT | `/{id}` | 更新租户（需 ADMIN） | {name,code,enabled?} | 200 TenantResponse / 404 / 409 |
| DELETE | `/{id}` | 删除租户（不允许删除有用户的租户或自己所属租户，需 ADMIN） | - | 204 / 400 / 404 |

#### 端点详情

**POST /api/v1/tenants** （需 ADMIN 角色）
- 请求体: `{name:String, code:String, enabled?:Boolean(默认true)}`
- 响应: 201 - `{id, name, code, enabled, createdAt}`；400 - code 已存在

**DELETE /api/v1/tenants/{id}** （需 ADMIN 角色）
- 响应: 204 - 删除成功；400 - 不允许删除有用户的租户或自己所属租户；404 - 租户不存在

**curl 示例**:
```bash
# 创建用户
curl -X POST -H "Authorization: Bearer <token>" -H "Content-Type: application/json" \
  -d '{"username":"operator1","password":"pass123","role":"OPERATOR","tenantId":1}' \
  http://localhost:8080/api/v1/users

# 创建租户
curl -X POST -H "Authorization: Bearer <token>" -H "Content-Type: application/json" \
  -d '{"name":"租户A","code":"TENANT_A","enabled":true}' \
  http://localhost:8080/api/v1/tenants
```

---

## API Key 管理

### 基础路径 `/api/v1/auth/api-key`

**Controller**: `security/ApiKeyController` | API Key 管理端点（所有端点需 JWT 认证，不能用 API Key 创建/管理 API Key）

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| POST | `` | 生成 API Key（明文仅返回一次；带 `sysid` 签发设备 Key） | {name,scopes?,expiresAt?,sysid?} | 201 {keyId,apiKey,maskedKey,name,scopes,role,sysid?,createdAt,expiresAt,warning} / 400 / 404 |
| POST | `/{keyId}/rotate` | 轮换 API Key（新明文仅返回一次） | {graceHours?:int(0..8760)} | 201 {keyId,apiKey,oldKeyId,oldKeyRevoked\|oldKeyExpiresAt,graceHours} / 400 / 403 / 404 |
| DELETE | `/{keyId}` | 撤销 API Key（本 JVM 缓存即时失效） | - | 200 {keyId,revoked:true} / 403 / 404 |
| GET | `` | 列出当前用户的 API Key（脱敏显示） | - | 200 List<{keyId,maskedKey,name,scopes,sysid?,createdAt,expiresAt,lastUsedAt,revoked}> |

#### 端点详情

**POST /api/v1/auth/api-key**
- 请求体: `{name:String, scopes?:[String], expiresAt?:String(ISO-8601, 默认365天), sysid?:int(1..254)}`
- 响应: 201 - `{keyId, apiKey:"nsk_<64hex>", maskedKey:"nsk_****<last4>", name, scopes, role, sysid?, createdAt, expiresAt, warning:"This is the only time the full API Key will be shown."}`
- 设备 Key（带 `sysid`）: 设备须已登记（404）且已归属租户（400 fail-closed）；
  `role` 固定 `OPERATOR`、`tenantId` 取自设备行、租户级非 ADMIN 签发者仅限本租户设备（403）
- `scopes`（2026-12-20 起）是 role 之上的能力限制：空/`[]`/`*` 为历史 role-only；
  `read`、`write`、`drone:read`、`drone:write`、`drones:read`、`drones:write`、`mission:write`、
  `ingest` 为已知值，未知 scope 签发返回 400（已存在的未知 scope key 授权时 403 fail-closed）。
  `ingest` 只允许四条摄取腿 POST（`edge/results`、`loRa/alarm`、`offline-alarm/batch-upload|flush`、`alarms/events`）
- 设备 Key 的 `sysid` 绑定在设备可见性（`DeviceRegistry.get/all`）强制执行：只能看到绑定机；
  这是叠加在 role + scopes 之上的约束，不是替代
- 安全设计: 数据库只存储 SHA-256 哈希，明文 API Key 仅在创建时返回一次

**POST /api/v1/auth/api-key/{keyId}/rotate**
- 请求体: `{graceHours?:int}`（默认 0=立即撤销旧 Key；1..8760=宽限期，旧 Key 的
  `expiresAt` 缩短到 `now+graceHours`，宽限期内新旧并存）
- 响应: 201 - `{keyId(新), apiKey(新明文，仅此一次), oldKeyId, oldKeyRevoked|oldKeyExpiresAt, graceHours}`
- 新 Key 继承旧 Key 的全部绑定（tenantId/userId/sysid/scopes/role）与剩余有效期
- 撤销/轮换在本 JVM 即时生效；多节点下其余节点至多 60s（缓存 TTL）后收敛

**DELETE /api/v1/auth/api-key/{keyId}**
- 路径参数: `keyId` (String) - API Key 标识（非完整 Key）
- 响应: 200 - `{keyId, revoked:true}`；403 - 跨租户撤销被拒绝；404 - Key 不存在

**curl 示例**:
```bash
# 生成普通 API Key
curl -X POST -H "Authorization: Bearer <token>" -H "Content-Type: application/json" \
  -d '{"name":"SDK集成Key","scopes":["drone:read","mission:write"]}' \
  http://localhost:8080/api/v1/auth/api-key

# 给设备 sysid=42 签发独立摄取 Key（须先登记并归属租户）
curl -X POST -H "Authorization: Bearer <token>" -H "Content-Type: application/json" \
  -d '{"name":"drone-42","sysid":42}' \
  http://localhost:8080/api/v1/auth/api-key

# 轮换（2 小时宽限期：新旧并存，边缘设备从容换钥）
curl -X POST -H "Authorization: Bearer <token>" -H "Content-Type: application/json" \
  -d '{"graceHours":2}' \
  http://localhost:8080/api/v1/auth/api-key/nsk_7_ab12cd34/rotate

# 列出 API Key
curl -H "Authorization: Bearer <token>" http://localhost:8080/api/v1/auth/api-key
```

---

## Webhook 管理

### 基础路径 `/api/v1/webhooks`

**Controller**: `webhook/WebhookController` | Webhook 管理端点（租户隔离）

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| POST | `` | 注册 webhook | {url,secret?,events} | 201 {id,url,events,enabled,createdAt} / 400 / 503 |
| GET | `` | 列出当前租户的 webhook（不含 secret） | - | 200 List<{id,url,events,enabled,createdAt,updatedAt}> / 503 |
| DELETE | `/{id}` | 注销 webhook | - | 200 {id,deleted:true} / 404 / 503 |

#### 端点详情

**POST /api/v1/webhooks**
- 请求体: `{url:String(http://或https://), secret?:String, events:[String](非空)}`
- 响应: 201 - `{id, url, events, enabled:true, createdAt}`；400 - url 缺失/格式错误/events 为空（SSRF 防护：URL 格式校验）

---

## OpenAPI 导出

### 基础路径 `/api/v1/openapi`

**Controller**: `api/OpenApiExportController` | OpenAPI Spec 导出端点（需认证；覆盖全仓 **440 端点 / 386 路径**；仅 `springdoc.api-docs.enabled=true` 时可导出——prod 默认开、staging 默认关，关闭时 503）

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| GET | `/json` | 导出 OpenAPI JSON spec | - | 200 application/json / 503 |
| GET | `/yaml` | 导出 OpenAPI YAML spec | - | 200 application/yaml / 503 |

**curl 示例**:
```bash
# 导出 OpenAPI JSON
curl -H "Authorization: Bearer <token>" http://localhost:8080/api/v1/openapi/json

# 导出 OpenAPI YAML
curl -H "Authorization: Bearer <token>" http://localhost:8080/api/v1/openapi/yaml
```

---

## 监管合规

### 基础路径 `/api/v1/regulator`

**Controller**: `regulator/RegulatorController` | 实名验证、激活/注销上报与合规状态查询；写操作需 OPERATOR，已注销（CANCELLED）的无人机拒绝所有监管操作（409）

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| POST | `/verify` | 实名登记状态验证（需 OPERATOR） | {sysid,productSerialNo,realNameCertNo} | 200 {sysid,verifyStatus,ownerName,registerDate} / 409 |
| POST | `/activate` | 激活上报（需 OPERATOR，前置 VERIFIED） | {sysid,productSerialNo,activationTime,latitude,longitude} | 200 {sysid,success,activationId} / 409 |
| POST | `/cancel` | 注销上报（需 OPERATOR，前置 ACTIVATED/OPERATING） | {sysid,productSerialNo,cancellationReason} | 200 {sysid,success,cancellationId} / 409 |
| GET | `/status/{sysid}` | 单机合规状态详情 | - | 200 / 404 |
| GET | `/status` | 全部合规状态列表 | - | 200 List |

#### 端点详情

**POST /api/v1/regulator/verify** （需 OPERATOR 角色）
- 请求体: `{sysid:int, productSerialNo:String, realNameCertNo:String}`
- 向监管平台发起实名登记状态验证，验证成功将合规状态流转为 VERIFIED；已 CANCELLED 的无人机返回 409
- 响应: 200 - `{sysid, verifyStatus, ownerName, registerDate, errorMessage?}`（结果脱敏）

**POST /api/v1/regulator/activate** （需 OPERATOR 角色）
- 前置校验合规状态为 VERIFIED，否则 409；`activationTime=0` 时由服务端补当前时间；成功流转为 ACTIVATED 并启动遥测上报
- 响应: 200 - `{sysid, success, activationId, errorMessage?}`

**POST /api/v1/regulator/cancel** （需 OPERATOR 角色）
- 前置校验合规状态为 ACTIVATED/OPERATING，否则 409；先停止遥测上报再注销，成功流转为 CANCELLED
- 响应: 200 - `{sysid, success, cancellationId, errorMessage?}`

**GET /api/v1/regulator/status/{sysid}**
- 响应: 200 - `{sysid, productSerialNo, status, activationId, cancellationId, lastVerifyTime, lastActivationTime, lastTelemetryReportTime}`；404 - 记录不存在

**GET /api/v1/regulator/status**
- 响应: 200 - 上述结构的列表

**curl 示例**:
```bash
# 实名验证
curl -X POST -H "Authorization: Bearer <token>" -H "Content-Type: application/json" \
  -d '{"sysid":1,"productSerialNo":"SN-001","realNameCertNo":"CERT-001"}' \
  http://localhost:8080/api/v1/regulator/verify

# 查询合规状态
curl -H "Authorization: Bearer <token>" http://localhost:8080/api/v1/regulator/status/1
```

---

## Remote ID

### 基础路径 `/api/v1/rid`

**Controller**: `rid/RidController` | Remote ID 状态查询、配置更新与广播控制；写操作需 OPERATOR，响应中 operatorId 脱敏（保留前 4 位 + `*`）

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| GET | `/status/{sysid}` | 单机 RID 状态详情 | - | 200 / 404 |
| GET | `/status` | 全部 RID 状态列表 | - | 200 List |
| POST | `/config` | 更新 RID 配置（需 OPERATOR） | {operatorId?,operatorLat?,operatorLon?,defaultSelfId?} | 200 配置（operatorId 脱敏） |
| POST | `/broadcast/{sysid}/start` | 启动 RID 广播（需 OPERATOR） | - | 200 {sysid,action,ridStatus} |
| POST | `/broadcast/{sysid}/stop` | 停止 RID 广播（需 OPERATOR） | - | 200 {sysid,action,success,ridStatus} |

#### 端点详情

**GET /api/v1/rid/status/{sysid}**
- 响应: 200 - `{sysid, ridStatus, lastReceivedTime, basicId?, location?, system?, selfId?, operatorId?}`；
  `location` 含 `status/latitude/longitude/altitudeBarometric/altitudeGeodetic/direction/speedHorizontal/speedVertical/timestamp`，
  `system` 含操作者位置与区域统计（areaCount/areaRadius/areaCeiling/areaFloor），`operatorId` 脱敏；404 - RID 状态记录不存在

**GET /api/v1/rid/status**
- 响应: 200 - 上述结构的列表

**POST /api/v1/rid/config** （需 OPERATOR 角色）
- 请求体: `{operatorId?:String, operatorLat?:double, operatorLon?:double, defaultSelfId?:String}`，仅更新出现的字段
- 响应: 200 - `{operatorId(脱敏), operatorLat, operatorLon, defaultSelfId}`

**POST /api/v1/rid/broadcast/{sysid}/start** （需 OPERATOR 角色）
- 将指定无人机的 RID 状态置为 BROADCASTING（无快照时先初始化）
- 响应: 200 - `{sysid, action:"start", ridStatus}`

**POST /api/v1/rid/broadcast/{sysid}/stop** （需 OPERATOR 角色）
- 将 RID 状态回退到 NOT_BROADCASTING；`BROADCASTING_ERROR` 状态不允许直接回退（返回 `success=false` 与 error 说明）
- 响应: 200 - `{sysid, action:"stop", success, ridStatus?, error?}`

**curl 示例**:
```bash
# 更新操作者信息
curl -X POST -H "Authorization: Bearer <token>" -H "Content-Type: application/json" \
  -d '{"operatorId":"110101199001011234","operatorLat":30.5,"operatorLon":104.1}' \
  http://localhost:8080/api/v1/rid/config

# 启动 RID 广播
curl -X POST -H "Authorization: Bearer <token>" \
  http://localhost:8080/api/v1/rid/broadcast/1/start
```

---

## 限飞区

### 基础路径 `/api/v1/geofence`

**Controller**: `geofence/RestrictionController` | 限飞区列表、缓存状态、手动刷新与拦截日志查询（与电子围栏 `/api/v1/geofence` 相互独立）

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| GET | `/restriction/zones` | 当前缓存的限飞区列表 | - | 200 {items,total,stale} |
| GET | `/restriction/status` | 缓存状态与连通状态 | - | 200 {…,connected} |
| POST | `/restriction/refresh` | 手动刷新限飞区缓存（需 OPERATOR） | - | 200 {success,zoneCount,…} |
| GET | `/intercept/logs` | 拦截日志列表（可按 sysid 过滤） | - | 200 {items,total} |

#### 端点详情

**GET /api/v1/geofence/restriction/zones**
- 响应: 200 - `{items: [{zoneId, name, type, fenceType, source, fetchedAtMs, …}], total, stale}`；
  CIRCLE 类型带 `centerLat/centerLon/radiusM`，POLYGON 类型带 `points` 顶点列表

**GET /api/v1/geofence/restriction/status**
- 响应: 200 - 缓存状态（缓存条数、最后刷新时间、数据源类型、是否 stale）+ `connected`（缓存非空且非 stale 时为 true）

**POST /api/v1/geofence/restriction/refresh** （需 OPERATOR 角色）
- 触发缓存立即刷新
- 响应: 200 - `{success, zoneCount, previousCount, wasStale, nowStale, timestamp}`；刷新后仍 stale 时 `success=false`

**GET /api/v1/geofence/intercept/logs**
- 查询参数: `sysid` (Integer, 可选) - 按无人机过滤
- 响应: 200 - `{items: [{sysid, command, lat, lon, verdict, reason?, zoneInfo?, timestampMs}], total, maxLogs, evictedCount}`
- **`items` 是进程内环形缓冲，不是历史档案**：上限由 `aerofleet.geofence.intercept.log-max-size`
  决定（默认 1000），超出丢最旧；`evictedCount` 给出"本进程内已经丢了多少条"。
  重启即清零，跨重启的拦截证据目前**没有落库通路**（已登记
  `docs/persistence-and-dead-surface-audit.md` §3.2）。客户端若需要完整审计链，
  必须自行周期采集，不能把 `total` 读成"历史总数"。

**curl 示例**:
```bash
# 查询限飞区列表
curl -H "Authorization: Bearer <token>" http://localhost:8080/api/v1/geofence/restriction/zones

# 手动刷新缓存
curl -X POST -H "Authorization: Bearer <token>" http://localhost:8080/api/v1/geofence/restriction/refresh
```

---

## 设备归属

### 基础路径 `/api/v1/devices`

**Controller**: `gateway/DeviceProvisioningController` | 设备登记与租户归属管理，全部端点需 ADMIN；prod 白名单模式下这是首台设备的登记入口

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| GET | `/unassigned` | 待归属设备 sysid 列表（需 ADMIN） | - | 200 {sysids} |
| POST | `/{sysid}` | 登记设备进白名单（需 ADMIN） | {tenantId?} | 201/200 / 400 / 404 / 429 License maxDevices 超限 |
| DELETE | `/{sysid}` | 撤销设备登记（需 ADMIN） | - | 200 / 404 |
| PUT | `/{sysid}/tenant` | 绑定或解绑租户（需 ADMIN） | {tenantId} | 200 / 400 / 404 |

#### 端点详情

**GET /api/v1/devices/unassigned** （需 ADMIN 角色）
- 响应: 200 - `{sysids: [...]}`——尚未归属任何租户的设备（UDP 上报自动注册但未显式归属的快照）

**POST /api/v1/devices/{sysid}** （需 ADMIN 角色）
- 路径参数: `sysid` 取值 1..254，越界返回 400
- 请求体: 可选 `{tenantId: int}`，缺省登记为未归属；tenant 不存在返回 404
- 响应: 201（新建）/ 200（已存在，`alreadyRegistered=true`）- `{sysid, tenantId, persisted, alreadyRegistered}`；
  `persisted=false`（dev/test 默认）时注册表为内存态、不跨重启保留，prod profile 已开启持久化
- **maxDevices**：新登记占 License 名额，超限返回 429（计数口径=当前已知设备数，含遥测自动发现）；重复登记已知 sysid 不重复计数

**DELETE /api/v1/devices/{sysid}** （需 ADMIN 角色）
- 撤销登记（白名单移除；持久化开启时连库行一起删）
- 响应: 200 - `{sysid, deregistered:true, persisted}`；404 - 设备未知

**PUT /api/v1/devices/{sysid}/tenant** （需 ADMIN 角色）
- 请求体: `{tenantId: int}` 绑定；`{"tenantId": null}` 解绑；缺字段返回 400
- 响应: 200 - `{sysid, tenantId, assigned}`；404 - tenant 不存在，或设备未知（需先上线心跳，或持久化下已入库）

**curl 示例**:
```bash
# 登记设备并归属到租户 2
curl -X POST -H "Authorization: Bearer <token>" -H "Content-Type: application/json" \
  -d '{"tenantId":2}' http://localhost:8080/api/v1/devices/1

# 解绑租户
curl -X PUT -H "Authorization: Bearer <token>" -H "Content-Type: application/json" \
  -d '{"tenantId":null}' http://localhost:8080/api/v1/devices/1/tenant
```

---

## CV 评测

### 基础路径 `/api/v1/cv-eval`

**Controller**: `vision/CvEvalController` | CV 检测三指标（识别率/误检比/处理时间）聚合查询与评测窗口重置；评测为拍摄主路径的纯旁路，进程内滑动窗口（默认 500 帧，重启清零）

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| GET | `/metrics` | 三指标聚合查询 | - | 200 指标聚合 |
| POST | `/reset` | 清空评测窗口（需 OPERATOR） | - | 200 {ok:true} |

#### 端点详情

**GET /api/v1/cv-eval/metrics**
- 查询参数: `source` (String, 可选) - 检测源过滤（truth / vision-source / pixels / external，空 = 全部）
- 响应: 200 - `{frames, recall, falseDetectionRatio, latencyAvgMs, latencyP95Ms, windowSize, truePositives, falsePositives, truthTotal, byKind:[{kind, truth, truePositives, falsePositives, recall, falseDetectionRatio}], reference:{recall:0.85, falseDetectionRatio:0.15}, perFrame:[最近 50 帧摘要]}`
- 指标口径：recall = ΣTP/Σ真值数，falseDetectionRatio = ΣFP/(ΣTP+ΣFP)，latency 为检测+定位端到端 ms（avg 与 p95）；分母为零时对应指标为 `null`（前端显示 "--"）

**POST /api/v1/cv-eval/reset** （需 OPERATOR 角色）
- 响应: 200 - `{ok: true}`

**curl 示例**:
```bash
# 查询三指标（按检测源过滤）
curl -H "Authorization: Bearer <token>" "http://localhost:8080/api/v1/cv-eval/metrics?source=vision-source"
```

---

## 行业航线模板

### 基础路径 `/api/v1/route-templates`

**Controller**: `route/RouteTemplateController` | 四类行业航线模板生成（F3）——输出可直接下发到 `POST /api/v1/drones/{sysid}/mission`

| 方法 | 路径 | 说明 | 权限 |
|------|------|------|------|
| POST | `/generate` | `{type: tower|solar|pipeline|shoreline, ...参数}` → 航点任务 | OPERATOR |
| POST | `/defect-recheck` | 缺陷复检航线：按未消缺缺陷的杆塔号生成 tower 复检航线（P1-8） | OPERATOR |

**类型参数**：tower（towers 坐标序列/orbitRadiusM/orbitPoints/hoverSec）；solar（polygon/lineSpacingM/directionDeg）；
pipeline（line/stepM）；shoreline（polygon/stepM/offsetM）。响应含 waypoints + legs（tower 按塔分段）+ estKm。
参数非法返回 400+字段名；航点上限 990。

**defect-recheck**：入参 `{ towerNos?: string[], workOrderId?: number, altM?, orbitRadiusM?, orbitPoints?, hoverSec? }`（至少给一个）。
行为：挑**未消缺（OPEN/CONFIRMED）**且**带杆塔号**的缺陷（按 towerNos 过滤或取工单 `workOrderId` 挂接的缺陷），
按塔分组（同塔多笔取最新立案坐标做锚点），复用 tower 模板生成航线；已消缺的塔不飞。
响应在 tower 视图基础上增加 `towerCount` / `towers[]`（每塔 defectIds、anchorDefectId）/
`sourceDefectIds` / `unlinkedDefectIds`（无杆塔号的缺陷不飞，计入此列表）。
**不驱动飞控**：生成的航点经既有 mission 链路下发。

---

## 非合作目标侦测态势（E2/E4）

### 基础路径 `/api/v1/sensing`

**Controller**: `sensing/SensingController` | 反制雷达侦测 + 5G-A 通感统一态势（**只读，无控制**）

| 方法 | 路径 | 说明 | 权限 |
|------|------|------|------|
| GET | `/tracks?source=&alertOnly=` | 非合作目标航迹（来源过滤/仅告警） | OBSERVER |
| GET | `/sources` | 来源清单（类型/标识/累计航迹数） | OBSERVER |

**告警口径**：航迹距本仓在线设备 < `aerofleet.sensing.proximity-alert-m`（默认 1000m）
标记 alert；进入/离开/再进入三段语义（不重复刷屏）。TTL `track-ttl-ms`（默认 30s）。
**立场：只接侦测不做反制**——真实厂商 SDK/ISAC 网元接入属生产阶段。

---

## U-space 出海合规（E3）

### 基础路径 `/api/v1/uspace`

**Controller**: `uspace/UspaceController` | U-space 四服务（USSP 角色形状）+ Remote ID 三套标准映射

| 方法 | 路径 | 说明 | 权限 |
|------|------|------|------|
| GET | `/net-rid?format=gb46750\|astm\|eu` | 网络识别（RID 快照按标准映射） | OBSERVER |
| GET | `/geo-awareness?lat=&lon=&radiusM=` | 地理感知（周边限飞区） | OBSERVER |
| POST | `/flight-authorization` | 飞行授权（{uasId,lat,lon} → AUTHORIZED/DENIED） | OPERATOR |
| GET | `/traffic?lat=&lon=&radiusM=` | 交通信息（周边在线机，脱敏） | OBSERVER |

**标准映射口径**：`RemoteIdMapper` 纯函数——ASTM F3411 速度 0.25m/s 单位→节、
精度档位→厘米表；EU 2019/945 为 ASTM 超集（UAS 注册号/UA 分类/UOM 换名）。
分段广播容错：缺失段输出 null（缺报如实呈现）。**USSP 对外互联属生产阶段**。

---

## ROC 一控多机席位

### 基础路径 `/api/v1/roc`

**Controller**: `roc/RocController` | 一控多机席位 + 警情驱动调度（E1，对表深圳 1+7+N）

| 方法 | 路径 | 说明 | 权限 |
|------|------|------|------|
| POST | `/seats` | 创建席位（operatorName 唯一） | OPERATOR |
| GET | `/seats` | 席位列表 | OBSERVER |
| GET | `/seats/{id}` | 席位视图（机队实时快照） | OBSERVER |
| PUT | `/seats/{id}/fleet` | 机队绑定（全量替换，≤9 架） | OPERATOR |
| POST | `/seats/{id}/commands` | 批量指令（action: arm/takeoff/rtl/land；逐机结果） | OPERATOR |
| POST | `/seats/{id}/incidents` | 警情登记（P0-P2）→ 三因子建议 | OPERATOR |
| GET | `/seats/{id}/incidents` | 警情列表 | OBSERVER |
| POST | `/seats/{id}/incidents/{iid}/dispatch` | 确认派飞（arm→任务上传→start） | OPERATOR |

**评分口径**：距离 0.5 + 电量 0.3 + 空闲 0.2 线性加权；仅席位内在线非 armed 机参与；
全忙建议为空不硬塞。**只建议不执行**——dispatch 由操作员显式确认。

---

## 运营报表

### 基础路径 `/api/v1/operations`

**Controller**: `report/OperationsReportController` | 架次/时长/里程/能耗/成本核算（E6）

| 方法 | 路径 | 说明 | 权限 |
|------|------|------|------|
| GET | `/report?from=&to=&groupBy=day\|drone\|tenant` | 运营报表聚合（窗口上限 31 天） | OBSERVER |

**架次口径**：telemetry 帧 armed 连续段 = 架次（断档 30s 切分）；成本 = 时长(h) ×
`aerofleet.report.cost-per-hour`（默认 0，参数化口径）。响应含 summary/groups/topSorties。

---

## 缺陷报告与工单闭环

### 基础路径 `/api/v1/defects`

**Controller**: `defect/DefectController` | 缺陷立案/去重、工单状态机、复检闭环、报告导出（F4）

| 方法 | 路径 | 说明 | 权限 |
|------|------|------|------|
| POST | `/` | 人工立案（note 必填） | OPERATOR |
| GET | `/?status=` | 缺陷列表（可按状态过滤） | OBSERVER |
| GET | `/{id}` | 缺陷详情 | OBSERVER |
| POST | `/{id}/status` | 状态裁决（OPEN/CONFIRMED/DISMISSED/RECTIFIED，RECTIFIED 须带 note） | OPERATOR |
| POST | `/work-orders` | 从缺陷列表创建工单（defectIds ≥1） | OPERATOR |
| GET | `/work-orders` | 工单列表 | OBSERVER |
| POST | `/work-orders/{id}/transition` | 流转（action: dispatch/start/resolve/cancel） | OPERATOR |
| POST | `/work-orders/{id}/verify` | 复检（真拍一张 + 逐缺陷 10m 比对） | OPERATOR |
| GET | `/report?from=&to=&format=` | 报告导出（json/csv/md） | OBSERVER |

**工单状态机**：OPEN→DISPATCHED→IN_PROGRESS→RESOLVED→VERIFIED；RESOLVED 复检命中→REOPENED（回流程）；
任意未终态可 CANCEL（记原因，并释放缺陷占用）；VERIFIED/CANCELLED 终态。非法转移 409。

**缺陷状态与闭环**：OPEN / CONFIRMED / DISMISSED / RECTIFIED。工单只能挂 OPEN/CONFIRMED
（DISPATCHABLE），且同一缺陷不得同时挂两张未终态工单。复检通过时工单转 VERIFIED、
**挂着的缺陷同步落库 RECTIFIED**（note 带工单号与帧号）——否则已消缺点位再次被拍到
会被去重折叠进旧缺陷，复发无声消失。复检命中则缺陷一条不改（保持可再派单）。
报告 `summary.defectsRectified` / `summary.defectClosureRatePct` 给出闭环数。

**自动晋升**：拍照响应 detection 的 confidence ≥ 0.6（`aerofleet.defect.auto-promote-confidence` 可配）
自动立案；同 kind 且 ≤10m 复现只更新不重复立案。

**curl 示例**:
```bash
# 建工单
curl -X POST -H "Authorization: Bearer <token>" -H "Content-Type: application/json" \
  -d '{"defectIds":[1,2],"title":"A区巡检缺陷"}' "http://localhost:8080/api/v1/defects/work-orders"
## 机巢管控

### 基础路径 `/api/v1/docks`

**Controller**: `dock/DockController` | 机巢（无人值守机场）注册/查询/动作命令/OSD 摄取/度量聚合/定时任务管理（F2，机巢管控 + 上云 API 适配器）

| 方法 | 路径 | 说明 | 请求体 | 响应 |
|------|------|------|--------|------|
| POST | `/` | 注册机巢（需 ADMIN） | {name, sn, model?, lat?, lon?, droneSysid?}（name/sn 必填，经纬度越界或 sysid≤0 → 400） | 201 机巢视图 / 400 校验失败 / 409 重复 SN |
| GET | `/` | 机巢列表（需 OBSERVER） | - | 200 [机巢视图] |
| GET | `/{id}` | 详情 + 最近 20 条状态迁移（需 OBSERVER） | - | 200 详情 / 404 |
| POST | `/{id}/commands` | 动作命令（需 OPERATOR） | {method} | 200 受理 / 409 非法状态 / 404 / 504 通道故障 |
| POST | `/osd` | OSD 心跳摄取（机巢 → 云，需 OPERATOR） | {sn, state?, temperature?, batteryPct?, droneSysid?} | 200 机巢视图 / 404 |
| GET | `/{id}/metrics` | 利用率与运维健康度聚合（需 OBSERVER） | ?days=N（默认 7，上限 90） | 200 度量 / 404 |
| POST | `/{id}/schedules` | 创建无人值守定时任务（需 OPERATOR） | {name, cron, waypoints?, enabled?} | 201 / 400 非法 cron / 404 |
| GET | `/{id}/schedules` | 定时任务列表（需 OBSERVER） | - | 200 / 404 |
| POST | `/{id}/schedules/{sid}/enable` | 启用/停用（需 ADMIN） | {enabled} | 200 / 404 |
| DELETE | `/{id}/schedules/{sid}` | 删除定时任务（需 ADMIN） | - | 200 / 404 |
| GET | `/{id}/runs` | 无人值守运行记录（架次结果 + 关联 inspectionTaskId，需 OBSERVER） | - | 200 [运行记录] / 404 |

#### 命令 method 取值

`door_open`（开门，仅 IDLE/CHARGING）、`door_close`（关门，仅 OPEN）、`battery_swap`（换电，仅 IDLE/CHARGING 门关）、`reboot`（重启，FAULT/MAINTENANCE/各稳态）。非法迁移返回 **409** + 当前状态名；命令经 DJI Cloud API 物模型形状下发——下行 `{tid,bid,timestamp,gateway,method,data}`、应答 `{tid,bid,timestamp,gateway,method,data:{result,output}}`（`tid`/`bid` 为 UUID 文本，`gateway` 为机巢序列号，设备消息在 `data.output`；字段集按官方 `dji-sdk/Cloud-API-Doc` v1.18 逐字段对齐并由契约测试锁死）。通道超时/机巢拒绝返回 **504**，状态机回滚不留中间态。

#### 度量口径

`sorties`（无人值守任务 OK 架次）、`flightMinutes`（任务飞行分钟）、`doorCycles`（开门次数，机械寿命口径）、`availabilityPct`（在线时长/窗口时长）、`utilizationPct`（flightMinutes/(480×天数)）、`avgChargeTimeMin`（充电段均值，无充电起始返回 `null`）；数据源 `dock_state_log` + `dock_run_log`，查询时按需重算当天（幂等），小时级定时重算历史。

**curl 示例**:
```bash
# 开门（409 时响应点名当前状态）
curl -X POST -H "Authorization: Bearer <token>" -H "Content-Type: application/json" \
  -d '{"method":"door_open"}' "http://localhost:8080/api/v1/docks/1/commands"
```

---

## 场景注册表（V43）

三张场景缺口表的读写入口。写端点需 `OPERATOR`，读端点 `OBSERVER` 可用；
归属前缀 `/api/v1/scenarios` 登记为 `core` 模块（fail-closed 门禁要求）。
数据模型与字段含义见 [docs/capacity-planning.md](capacity-planning.md) §7。

| 方法 | 路径 | 角色 | 说明 |
|---|---|---|---|
| POST | `/api/v1/scenarios/balcony-drop-points` | OPERATOR | 登记阳台落点（buildingId/floor/lat/lon/altM 必填，maxPayloadKg/allowedFromMs/allowedToMs 可选） |
| GET | `/api/v1/scenarios/balcony-drop-points?buildingId=` | OBSERVER | 查询落点，`buildingId` 可选，最多 200 行 |
| POST | `/api/v1/scenarios/agri-supply-ledger` | OPERATOR | 记一笔农资流水（supplyType/action/quantity/unit 必填） |
| GET | `/api/v1/scenarios/agri-supply-ledger?taskId=` | OBSERVER | 按任务查农资流水，最多 200 行 |
| POST | `/api/v1/scenarios/emergency-node-roles` | OPERATOR | 登记应急节点角色（sysid/role 必填；role ∈ CONTROL/COMMS/RELAY/EXECUTOR） |
| GET | `/api/v1/scenarios/emergency-node-roles?planId=` | OBSERVER | 按预案查节点角色，最多 200 行 |
| PUT | `/api/v1/scenarios/balcony-drop-points/{id}` | OPERATOR | 部分更新阳台落点（只更新 body 中出现的字段） |
| DELETE | `/api/v1/scenarios/balcony-drop-points/{id}` | OPERATOR | 删除阳台落点 |
| PUT | `/api/v1/scenarios/agri-supply-ledger/{id}` | OPERATOR | 部分更新农资流水（用于纠错；正常路径应 append-only） |
| DELETE | `/api/v1/scenarios/agri-supply-ledger/{id}` | OPERATOR | 删除农资流水（纠错用） |
| PUT | `/api/v1/scenarios/emergency-node-roles/{id}` | OPERATOR | 部分更新应急节点角色 |
| DELETE | `/api/v1/scenarios/emergency-node-roles/{id}` | OPERATOR | 删除应急节点角色 |

写入成功返回 `{"id": "<UUID>", "created": true}`；PUT 返回 `{"id": "...", "updated": true}`，
DELETE 返回 `{"id": "...", "deleted": true}`；PUT 未提供可更新字段返回 400，id 不存在返回 404。
查询直接返回行数组。所有读写按当前租户过滤（无请求上下文时按默认租户 1）。

---

## 附录

### 错误响应格式

所有错误响应统一使用以下 JSON 格式：

```json
{
  "error": "错误描述信息",
  "timestamp": 1695600000000
}
```

常见 HTTP 状态码：

| 状态码 | 含义 | 触发场景 |
|--------|------|----------|
| 200 | 成功 | 正常请求 |
| 202 | 已接受（异步处理） | 环绕飞行、地形建图 |
| 400 | 请求参数错误 | 参数缺失/格式错误/越界 |
| 401 | 未认证 | 缺少/无效 JWT 令牌 |
| 403 | 禁止访问 | 角色权限不足 |
| 404 | 资源不存在 | 无人机/设备/任务未找到 |
| 409 | 冲突 | 无人机离线/已有在飞任务 |
| 429 | 频率超限 | 登录频率限制 |
| 502 | 网关错误 | ONVIF/MAVLink 通信失败 |

### 角色权限说明

| 角色 | 说明 | 典型端点 |
|------|------|----------|
| ADMIN | 管理员 | 雷达配置、基站配置、卫星策略、审计日志 |
| OPERATOR | 操作员 | 飞行命令、任务创建、报警确认、应急响应 |
| OBSERVER | 观察者（只读） | 状态/遥测/轨迹等查询类端点（类级 `@RequireRole(OBSERVER)`） |

### SSE 事件流

支持 SSE（Server-Sent Events）的端点：

| 端点 | 事件名 | 心跳间隔 | 超时时间 |
|------|--------|----------|----------|
| GET /api/v1/alarms/stream | `alarm-event` | 15 秒 | 30 分钟 |
| GET /api/v1/surveillance/devices/{id}/events | `surveillance-event` | 15 秒 | 30 分钟 |

SSE 客户端示例（JavaScript）：
```javascript
const es = new EventSource('http://localhost:8080/api/v1/alarms/stream', {
  withCredentials: true
});
es.addEventListener('alarm-event', (e) => {
  const event = JSON.parse(e.data);
  console.log('报警事件:', event);
});
es.onerror = (e) => {
  console.error('SSE 连接错误:', e);
  es.close();
};
```

### 模块与 Controller 映射

| 模块 | Controller | 基础路径 | 端点数 |
|------|-----------|----------|--------|
| 无人机控制 | DroneController | /api/v1/drones | 8 |
| 机巢管理 | DockController | /api/v1/docks | 12 |
| 无人机控制 | FlightLogController | /api/v1/flightlog | 2 |
| 飞行追踪 | TrackingController | /api/v1/tracking | 6 |
| 电子围栏 | GeofenceController | /api/v1/geofence | 7 |
| 远程锁机 | DroneLockController | /api/v1/drone-lock | 6 |
| 安防监控 | SurveillanceController | /api/v1/surveillance | 14 |
| 感知 | SensingController | /api/v1/sensing | 2 |
| 报警联动 | AlarmController | /api/v1/alarms | 13 |
| 应急指挥 | EmergencyCommandController | /api/v1/emergency-command | 10 |
| 应急指挥 | EmergencyOrchController | /api/v1/emergency | 10 |
| 编队表演 | FormationController | /api/v1/formation | 8 |
| 航线模板 | RouteTemplateController | /api/v1/route-templates | 2 |
| 喷洒物流 | SprayController | /api/v1/spray | 4 |
| 喷洒物流 | DeliveryController | /api/v1/delivery | 7 |
| 视觉感知 | VisionController | /api/v1/vision | 4 |
| 视觉感知 | ThermalController | /api/v1/thermal | 3 |
| 视觉感知 | MultispectralController | /api/v1/multispectral | 2 |
| 视觉感知 | ObstacleController | /api/v1/obstacle | 4 |
| 硬件抽象 | HardwareDataController | /api/v1 | 8 |
| 通信组网 | MeshController | /api/v1/mesh | 6 |
| 通信组网 | CellTowerController | /api/v1/celltowers | 6 |
| 通信组网 | SatLinkController | /api/v1/sat-link | 8 |
| 通信组网 | TerrainController | /api/v1/terrain | 4 |
| 集群调度 | SchedulingController | /api/v1/scheduling | 13 |
| 集群调度 | SquadController | /api/v1/squad | 3 |
| AI 决策 | DecisionMonitorController | /api/v1/ai | 2 |
| 边缘计算 | EdgeCoordinationController | /api/v1/edge | 3 |
| 数字孪生 | TwinController | /api/v1/twin | 4 |
| 环境气象 | EnvAlertController | /api/v1/env-alerts | 1 |
| 环境覆盖 | EnvOverrideController | /api/v1/env | 4 |
| 安全认证 | AuthController | /api/v1/auth | 3 |
| 签名密钥 | MavlinkSigningKeyController | /api/v1/mavlink/signing | 3 |
| 签名姿态 | MavlinkSigningPostureController | /api/v1/mavlink/signing/posture | 3 |
| 审计日志 | AuditController | /api/v1/audit | 2 |
| 许可证 | LicenseController | /api/v1/license | 3 |
| 自动出警 | AutoDispatchController | /api/v1/autodispatch | 6 |
| 自动出警 | VoiceIntercomController | /api/v1/voice-intercom | 4 |
| 自动出警 | VideoStreamController | /api/v1/video-stream | 5 |
| 语音指挥 | VoiceCommandController | /api/v1/voice-cmd | 8 |
| 空地协同 | AirGroundCoordinationController | /api/v1/air-ground | 6 |
| 通信自适应 | CommSituationController | /api/v1/comm-adapt | 8 |
| 灾害通信 | DisasterCommController | /api/v1/disaster | 6 |
| 健康管理 | HealthController | /api/v1/health | 5 |
| 健康管理 | MaintenanceController | /api/v1/maintenance | 6 |
| 智能巡检 | InspectionController | /api/v1/inspection | 7 |
| 智能巡检 | InspectionReportController | /api/v1/inspection/reports | 4 |
| 运营报表 | OperationsReportController | /api/v1/operations | 1 |
| 航拍测绘 | MappingController | /api/v1/mapping | 11 |
| 编排管理 | OrchestrationController | /api/v1/orch | 8 |
| 场景管理 | ScenarioTemplateController | /api/v1/scenarios/templates | 6 |
| 场景管理 | ScenarioLaunchController | /api/v1/scenarios/launch | 5 |
| 场景管理 | ScenarioDrillController | /api/v1/scenarios/drill | 3 |
| 编队表演-灯光秀 | ShowController | /api/v1/show | 11 |
| 物流配送2 | DeliveryController2 | /api/v1/delivery2 | 10 |
| 数字孪生-城市 | SimulationController | /api/v1/city-twin/simulation | 6 |
| 数字孪生-城市 | SituationController | /api/v1/city-twin/situation | 4 |
| 数字孪生-城市 | PlaybackController | /api/v1/city-twin/playback | 3 |
| 数字孪生-城市 | MarkerController | /api/v1/city-twin/markers | 4 |
| 数字孪生-城市 | CityModelController | /api/v1/city-twin/models | 5 |
| 离线自治 | OfflineAlarmController | /api/v1/offline-alarm | 7 |
| LoRa 回传 | LoRaRelayController | /api/v1/loRa | 2 |
| 用户管理 | UserController | /api/v1/users | 5 |
| 租户管理 | TenantController | /api/v1/tenants | 5 |
| API Key 管理 | ApiKeyController | /api/v1/auth/api-key | 4 |
| Webhook 管理 | WebhookController | /api/v1/webhooks | 3 |
| OpenAPI 导出 | OpenApiExportController | /api/v1/openapi | 2 |
| 监管合规 | RegulatorController | /api/v1/regulator | 5 |
| ROC 上报 | RocController | /api/v1/roc | 8 |
| 缺陷管理 | DefectController | /api/v1/defects | 9 |
| Remote ID | RidController | /api/v1/rid | 5 |
| U-space 空域 | UspaceController | /api/v1/uspace | 4 |
| 限飞区 | RestrictionController | /api/v1/geofence | 4 |
| 设备归属 | DeviceProvisioningController | /api/v1/devices | 4 |
| 视觉感知 | CvEvalController | /api/v1/cv-eval | 2 |
| 视频融合 | VideoFusionController | /api/v1/video-fusion | 5 |
| 链路仿真 | LinkSimControlController | /api/v1/link-sim | 2 |
| 故障演练（开关） | FaultInjectionController | /api/v1/test/fault | 1 |
| 场景注册表 | ScenarioRegistryController | /api/v1/scenarios | 12 |
| 自动命令审批 | ApprovalController | /api/v1/approvals | 4 |
| 计量台账 | UsageController | /api/v1/usage | 1 |
| 连接质量历史 | LinkQualityLedgerController | /api/v1/link-quality | 1 |
| 无人机状态历史 | DroneStatusLedgerController | /api/v1/drone-status | 1 |
| 环境气象历史 | EnvWeatherLedgerController | /api/v1/env-weather | 1 |
| 遥感设备环境历史 | EnvPayloadLedgerController | /api/v1/payload-env | 1 |
| **合计** | **85 个含端点的 Controller** | | **439** |

> **注**：代码实测 88 个标注 `@RestController` 的类，其中 **85 个含方法级映射，共 440 个端点**（232 GET / 170 POST / 18 PUT / 19 DELETE / 1 PATCH）；`ApiExceptionHandler`、`OpenApiConfig`、`LicenseModuleMap` 无方法级映射。`vision/RadarController`、`vision/RotorController`、`vision/ObstacleAvoidanceController` 为 `@Service` 内部组件，不直接暴露 REST 端点。上表 85 行（含仅演练开关开启时存在的 `FaultInjectionController` 与 `delivery2/DeliveryController2`），端点列之和 = 440。
