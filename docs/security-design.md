# NexusSky 安全设计文档

## 1. JWT 认证架构

### 1.1 JwtTokenProvider 实现

JWT 令牌的生成与验证由 `JwtTokenProvider`（`cloud-backend/src/main/java/io/aerofleet/cloud/security/JwtTokenProvider.java`）负责。

**支持的签名算法**：

| 算法 | 配置 | 适用场景 | 密钥来源 |
|---|---|---|---|
| RS256（默认推荐） | `jwt.algorithm=RS256` | 多实例部署，私钥签发、公钥验证 | `jwt.private-key` + `jwt.public-key`（PEM Base64） |
| HS256（兼容回退） | `jwt.algorithm=HS256` | 单实例或兼容旧配置 | `jwt.secret` 或 `aerofleet.security.jwt-secret`（≥32 字节） |

**算法选择逻辑**（`JwtTokenProvider` Spring 注入构造函数）：

1. `RS256` + 已配置 RSA 密钥 → 使用非对称签名
2. `RS256` + `jwt.generate-keys=true` → 自动生成 RSA 密钥对（仅开发环境，生产环境抛 `IllegalStateException`）
3. `RS256` + 无 RSA 密钥 → 回退到 HS256（记录 WARN 日志）
4. `HS256` → 使用对称签名

**生产环境约束**：
- `jwt.generate-keys=true` 在 `prod` profile 下抛异常，防止重启后所有 JWT token 失效
- 生产环境必须配置 `jwt.private-key` / `jwt.public-key` 或使用 HS256 + `AEROFLEET_JWT_SECRET` 环境变量

### 1.2 JWT Claims 结构

```json
{
  "iss": "aerofleet",
  "sub": "<username>",
  "iat": <issuedAt>,
  "exp": <expiresAt>,
  "type": "access",
  "role": "ADMIN|OPERATOR|OBSERVER",
  "tenant_id": <integer|null>
}
```

- `sub`：用户名（主题）
- `role`：用户角色枚举名称（`Role.name()`）
- `tenant_id`：租户 ID（`null` 表示全局管理员）
- `type`：固定值 `"access"`

**Token 生成方法**：

```java
// 不含 role/tenant_id（向后兼容）
JwtTokenProvider.generateToken(String username, Duration expiry)

// 含 role 和 tenant_id
JwtTokenProvider.generateToken(String username, Role role, Integer tenantId, Duration expiry)
```

默认有效期：3600 秒（1 小时），通过 `aerofleet.security.jwt-expiry` 配置。

### 1.3 认证流程

**SecurityConfig**（`cloud-backend/src/main/java/io/aerofleet/cloud/security/SecurityConfig.java`）配置两种模式：

**开发模式**（`aerofleet.security.dev-mode=true`）：
- 禁用 CSRF
- 允许所有请求（`anyRequest().permitAll()`）
- 不强制 JWT 认证

**生产模式**（`aerofleet.security.dev-mode=false`）：
- 无状态会话（`SessionCreationPolicy.STATELESS`）
- `/api/v1/auth/**` 公开（登录注册端点）
- `/actuator/health*` 公开（健康检查）
- `/ws/**` 公开（WebSocket handshake 在 `TelemetryWebSocketHandler` 中认证）
- 其余 `/api/**` 需要认证
- 认证链顺序：`ApiKeyFilter` → `oauth2ResourceServer(JWT)` → `TenantFilter`

### 1.4 前端 Token 管理

前端 Token 管理在 `gcs-web/src/api.js` 中实现：

- Token 存储在 `sessionStorage`（key: `nexus_auth_token`），页面刷新后可恢复，关闭浏览器即清除
- `setAuthToken(token)` 验证 JWT 格式（三段 `header.payload.signature`）后才存储
- 每次请求自动添加 `Authorization: Bearer <token>` Header
- 401 响应自动清除 Token 并跳转登录页
- 请求超时通过 `AbortController` 实现（默认 15 秒）

## 2. 角色权限模型

### 2.1 Role 枚举

`Role`（`cloud-backend/src/main/java/io/aerofleet/cloud/security/Role.java`）定义三个角色：

| 角色 | ordinal | 权限范围 |
|---|---|---|
| `ADMIN` | 0 | 全部权限（用户管理、租户管理、配置、审计日志、任务、设备） |
| `OPERATOR` | 1 | 任务管理 + 设备控制（创建/取消任务、下发指令、编队） |
| `OBSERVER` | 2 | 只读（查询设备状态、遥测、任务列表） |

权限层级用 ordinal 表示：用户 ordinal <= 要求 ordinal 即有权限。ADMIN 可以访问所有标注了 `@RequireRole` 的端点。

### 2.2 @RequireRole 注解

`RequireRole`（`cloud-backend/src/main/java/io/aerofleet/cloud/security/RequireRole.java`）是方法级注解，声明接口方法所需的最小角色：

```java
@PostMapping("/tasks")
@RequireRole(Role.OPERATOR)
public Result createTask(@RequestBody TaskRequest req) { ... }
```

### 2.3 RoleInterceptor 拦截器

`RoleInterceptor`（`cloud-backend/src/main/java/io/aerofleet/cloud/security/RoleInterceptor.java`）在请求处理前拦截校验：

**跳过校验的条件**（任一满足即放行）：
- `aerofleet.security.dev-mode=true`（开发模式）
- `aerofleet.security.rbac-enabled=false`（**base 默认 true**；`application.properties:59`，
  dev profile 不设该键而靠 `dev-mode=true` 旁路，`application-test.properties:10` 显式 false，
  prod/staging 各自显式 true）
- 目标方法（或其所属类）显式标注了 `@PermitAll`
- 非控制器方法（静态资源等）

**默认拒绝（2026-10-01 翻转）**：方法与其类既没有 `@RequireRole` 也没有 `@PermitAll` 时返回
403，响应体 `{"error":"forbidden: endpoint has no role declaration"}`。
此前这里是"无注解即放行"（旧 `RoleInterceptor:78-80`），后果不是"某个端点忘了设角色"，
而是**每新增一个端点默认就没有鉴权、且运行时毫无信号**。翻转后：

| 项 | 数值（实测口径：反射枚举 `@RestController` 的映射方法） |
|---|---|
| 端点方法总数 | 342（190 GET / 126 POST / 13 PUT / 13 DELETE / 0 PATCH） |
| 翻转前已标注 | 70（21 ADMIN + 46 OPERATOR + 3 OBSERVER，全为方法级） |
| 翻转时未标注 | 272（180 GET + 92 写）——已全部收口 |
| 收口规则 | 读=类级 `@RequireRole(OBSERVER)`；写=方法级 `OPERATOR`，配置/用户/密钥/租户/围栏/模板/license 面=`ADMIN`；匿名入口只有 `AuthController#login`、`#refresh` 两处 `@PermitAll` |
| 声明优先级 | 方法级覆盖类级（两种注解同规则）；同一元素并存时 `@RequireRole` 胜出（收紧优先）。已由 `RoleInterceptorTest` 逐条钉住（16 例） |

> 注：上表为 2026-10-01 翻转时点的实测快照（总数 342）。截至 2026-10-02 复测，端点方法总数为
> 345（190 GET / 128 POST / 13 PUT / 14 DELETE / 0 PATCH），仍未声明角色的端点为 0。

两点容易被忽略的事实：
1. **角色层级是向上满足的**：`hasPermission = userRole.ordinal() <= requiredRole.ordinal()`
   且 `Role` 声明顺序为 ADMIN→OPERATOR→OBSERVER，所以 ADMIN 令牌能过任何门——翻转不会
   锁死管理员界面，受影响的是 OBSERVER/OPERATOR 的可达面。
2. **`@PermitAll` 只放开 RBAC，不放开认证**：生产模式下 Spring Security 仍是
   `anyRequest().authenticated()`（`SecurityConfig.java:76`），匿名请求先吃 401。
   所以 `@PermitAll` 的真实语义是"已认证的任意角色可用"。

覆盖率由 `RbacEndpointCoverageTest` 在单测里用反射逐个校验（有未声明端点即红并列出
`Controller#method [VERB path]`）。故意不用文本扫描：早前一版 awk 门禁会把方法签名里的
`@RequestBody` 当成注解行，把"未声明"从 272 少报成 99——**会静默少报的安全门禁比没有门禁更糟**。

**校验流程**：
1. 从 `Authorization: Bearer <token>` 提取 JWT
2. 解码 JWT，提取 `role` claim
3. 将 role 字符串解析为 `Role` 枚举（大小写不敏感）
4. 判断 `userRole.ordinal() <= requiredRole.ordinal()`
5. 校验失败返回 403：`{"error":"forbidden: requires role XXX"}`

### 2.4 角色分配决策树

基于 RBAC 注解批量回填经验（来源：2026-09-19-rbac-annotation-batch-backfill-role-decision-tree），角色分配遵循以下决策树：

| 操作语义 | 角色 | 示例端点 |
|---|---|---|
| 设备实时控制 | OPERATOR | `POST /api/v1/drones/{sysid}/commands`、`POST /api/v1/drones/{sysid}/joystick` |
| 任务管理 | OPERATOR | `POST /api/v1/spray`、`POST /api/v1/formation`、`POST /api/v1/formation/{id}/command`（type=TAKEOFF）、`POST /api/v1/delivery` |
| 应急操作 | OPERATOR | `POST /api/v1/emergency/...`、`POST /api/v1/autodispatch/trigger` |
| 系统配置 | ADMIN | `PUT /api/v1/sat-link/strategy`、`POST /api/v1/celltowers/{sysid}/config` |
| 用户/租户管理 | ADMIN | `POST /api/v1/users`、`POST /api/v1/tenants` |
| 审计日志 | ADMIN | `GET /api/v1/audit/...` |
| 全局基础设施视图（无租户过滤，D4） | ADMIN | `GET /api/v1/mesh/topology`、`/mesh/links`、`/celltowers`、`/celltowers/handovers`、`/rid/status`、`/emergency-command`（2026-12-23 收紧；单点 `/.../{sysid}` 仍走设备可见性守卫） |
| 纯查询 GET | 不加注解 | `GET /api/v1/drones`、`GET /api/v1/drones/{sysid}/telemetry` |

### 2.5 前端角色显示

前端根据 JWT 中的 `role` 字段控制 UI：

- `App.jsx` 中 `isAdmin = currentUser.role === 'ADMIN'`，ADMIN 可看到"租户管理"和"用户管理"面板
- 顶部导航栏显示角色中文名：ADMIN→管理员，OPERATOR→操作员，OBSERVER→观察者

## 3. API Key 管理机制

### 3.1 ApiKeyController

`ApiKeyController`（`cloud-backend/src/main/java/io/aerofleet/cloud/security/ApiKeyController.java`）提供四个端点：

| 端点 | 方法 | 功能 |
|---|---|---|
| `POST /api/v1/auth/api-key` | `createApiKey` | 生成 API Key（需 JWT 认证）；body 带 `sysid` 时签发**设备 Key** |
| `POST /api/v1/auth/api-key/{keyId}/rotate` | `rotateApiKey` | 轮换 API Key（可带 `graceHours` 宽限期） |
| `DELETE /api/v1/auth/api-key/{keyId}` | `revokeApiKey` | 撤销 API Key（需 JWT 认证） |
| `GET /api/v1/auth/api-key` | `listApiKeys` | 列出当前用户的 API Key（脱敏显示） |

**API Key 格式**：`nsk_<32位随机hex>`（前缀 `nsk_` = NexusSky Key）

**设备 Key（`sysid` 绑定）**：`POST /api/v1/auth/api-key` 带 `{"name":..., "sysid":42}` 时签发绑定单台设备的 Key：

- 设备须已在 `DeviceRegistry` 登记（`POST /api/v1/devices/{sysid}`），否则 404；
- 设备须已归属租户（`PUT /api/v1/devices/{sysid}/tenant`），否则 400 fail-closed——未归属设备的
  数据任何租户都不可见，发了 Key 就是写黑洞；
- Key 的 `role` 固定 `OPERATOR`（设备永远不需要 ADMIN）、`tenantId` 取自设备行、`userId` 为空；
- 租户级非 ADMIN 签发者只能给**本租户**设备签 Key（跨租户 403），全局管理员（无 `tenant_id`
  claim）与 ADMIN 角色不受限——与撤销/轮换同口径。

**轮换（`POST /{keyId}/rotate {graceHours?}`）**：

- `graceHours=0`（默认）：旧 Key 立即撤销，响应 `oldKeyRevoked=true`；
- `graceHours>0`（上限 8760=一年）：旧 Key 的 `expiresAt` **缩短**到 `now+graceHours`（若原有
  剩余更短则保持不变），宽限期内新旧并存，边缘设备可以从容换钥；不撤销，宽限期自然到期；
- 新 Key 继承旧 Key 的全部绑定（tenantId/userId/sysid/scopes/role）与**剩余有效期**
  （永久 Key 保持永久；已过期 Key 轮换=重新计时 365 天）；
- 明文新 Key 仅在轮换响应里返回一次。

**安全设计**：
- 使用 `SecureRandom` 生成 32 字节随机数（64 hex 字符）
- 数据库中只存储 SHA-256 哈希（`keyHash`），不存储明文
- 明文 API Key 仅在创建/轮换时返回一次，后续不可查看
- 列表接口返回脱敏 Key（前4后4字符，中间 `****`）
- 默认有效期 365 天

### 3.2 ApiKeyFilter

`ApiKeyFilter`（`cloud-backend/src/main/java/io/aerofleet/cloud/security/ApiKeyFilter.java`）在 Spring Security 链中执行：

**认证流程**（缓存优先，认证路径零数据库写）：
1. 从 `X-API-Key` Header 读取 API Key
2. 计算 SHA-256 哈希
3. 查 `ApiKeyCache`（60s TTL 内存缓存）；未命中才查库并回填
4. 检查是否过期（缓存条目不缓存判定结果，`expiresAt` 每次用当前时钟重算）
5. 设置 `SecurityContextHolder`（`ApiKeyAuthenticationToken`）
6. 设置 `TenantContext` 和 `ApiKeyContext`（ThreadLocal，含 `sysid`）
7. `lastUsedAt` 交给 `ApiKeyLastUsedTracker` 合并写（30s 周期批量刷库，每 Key 至多每 30s 一次 UPDATE）

**行为规则**：
- 开发模式（`dev-mode=true`）：跳过
- 无 `X-API-Key` Header：跳过，交由 JWT 认证链处理
- API Key 无效：跳过，交由 JWT 认证链处理
- finally 块始终清理 `ApiKeyContext` 和 `TenantContext`，防止线程池复用导致上下文泄漏

**性能与一致性语义**（`ApiKeyCache` / `ApiKeyLastUsedTracker`）：

- 缓存命中时认证路径**零数据库 IO**（此前是每请求一次 SELECT + 一次同步 UPDATE——遥测
  高频腿上这是两倍写放大）；
- **撤销/轮换在本 JVM 内即时生效**（控制器操作后 `invalidate` 对应哈希）；
  多节点部署下其他节点的正缓存至多 60s 后过期——这是明示的一致性上界，不是漏洞：
  管理面操作走哪个节点，哪个节点就立即生效，其余节点最迟一分钟收敛。要求跨节点即时
  撤销的部署应把管理流量固定打到同一节点（LB 会话亲和）或等 TTL 收敛；
- 不存在/已撤销的 Key 也缓存（负缓存，同样 60s），错误 Key 重复打入库不重复打库——
  负缓存有 4096 条上限，超出不再新增，防哈希喷射撑爆内存；
- `lastUsedAt` 语义从"精确到请求"退化为"精确到 30s 周期"（运维观测用途，够用）；
  进程退出时 `@PreDestroy` 兜底 flush 一次。

### 3.3 ApiKeyEntity 数据模型

`ApiKeyEntity` 字段：

| 字段 | 类型 | 说明 |
|---|---|---|
| `keyId` | String | 展示标识（`nsk_<tenantId>_<8位hex>`） |
| `keyHash` | String | SHA-256 哈希（64 hex 字符） |
| `maskedKey` | String | 脱敏 Key（前4后4） |
| `tenantId` | Integer | 租户 ID |
| `userId` | Integer | 用户 ID（设备 Key 恒为 null） |
| `sysid` | Integer | 设备绑定（1..254；null=普通 Key，非 null=设备 Key，撤销/轮换粒度为单台设备） |
| `name` | String | 用户自定义名称 |
| `scopes` | String | 权限范围（JSON 数组字符串） |
| `role` | String | 角色（设备 Key 固定 OPERATOR；供 `RoleInterceptor` 在纯 Key 调用下判定） |
| `createdAt` | Instant | 创建时间 |
| `expiresAt` | Instant | 过期时间 |
| `lastUsedAt` | Instant | 最后使用时间 |
| `revoked` | boolean | 是否已撤销 |

> 注（2026-12-20 起）：`scopes` 已在 `RoleInterceptor` 参与授权，是 **role 之上的进一步限制**
> （不是能力放大器）：空/`[]`/`*` 保留历史 role-only 语义；`read`、`write`；
> `drone:read`/`drone:write`（也接受 `drones:` 拼写，路径限 `/api/v1/drones`、`/api/v1/devices`）；
> `mission:write`（`/api/v1/drones/.../mission`）；`ingest`（四条摄取腿的 POST：`edge/results`、
> `loRa/alarm`、`offline-alarm/batch-upload|flush`、`alarms/events`）。
> 未知 scope 在签发时 400，已经带未知 scope 的 key 会在授权处 403 fail-closed；
> 既有带自由文本 scopes 的 key 需要重建为已知 scope 或空 scopes。
> 设备 Key 的 `sysid` 绑定在 `DeviceRegistry.get/all` 的可见性判定中强制（设备 Key 只能
> 看到绑定那一台机，同租户其它机也不可见）；它仍然是 `role` + 可见性两层约束之上的第三层。

### 3.4 设备/边缘摄取凭据的引导（`DeviceIngestKeyBootstrapRunner`）

RBAC 默认拒绝后，四条上报腿（`POST /api/v1/edge/results`、`/loRa/alarm`、
`/offline-alarm/batch-upload` 与 `/flush`、`/alarms/events`）要求 `OPERATOR`。而生产模式下
它们本来就 over `anyRequest().authenticated()`（`SecurityConfig.java:76`）——匿名上报一直是
401，问题不是"这轮改坏了"，而是**仓库里从来没有发放凭据的路径**：唯一发 `X-API-Key` 的调用方
是 sdk-java 的 `NexusSkyClient`，而铸 key 的 `GET /api/v1/mavlink/signing/keys` 与
`POST /api/v1/mavlink/signing/keys/{sysid}/rotate` 又要求 `ADMIN`，
新部署会卡在"先要有账号才能发凭据、先要有凭据才能上报"。

引导手法与 `AdminBootstrapRunner` 同构：

- 配置 `aerofleet.security.device-ingest-api-key`（compose 里对应
  `AEROFLEET_SECURITY_DEVICE_INGEST_API_KEY`）；**留空即完全不介入**，出厂与 CI 行为不变。
- 非空时按固定 `keyId=device-ingest` 创建或覆写一条 `api_keys` 记录，`role=OPERATOR`，
  库里只存 SHA-256 哈希；长度 <16 拒绝引导，避免弱密钥出厂。
- 轮换=改环境变量重启（同一 keyId 覆写，不会在表里堆积）。

**定位：引导，不是运营**。这把共享 key 解决的是零状态启动（鸡生蛋：先要有账号才能发凭据），
生产运营应尽快切换到 3.1 的**设备 Key**（每台设备独立签发、独立撤销/轮换，粒度=单机）；
启动日志会 WARN 提醒这一点。每设备 key 的发放路径：登记设备 → 归属租户 →
`POST /api/v1/auth/api-key {"name":..., "sysid":N}`（CI `ci-integration-test.sh` Pass B
断言 8 是这条流程的端到端实证，含"撤销后同 key 再摄取必须 401"的缓存失效验证）。

**已闭合（feat/sse-stream-token，2026-10-03）**：

SSE 的 `Authorization` 头问题（`EventSource` 带不了自定义头，故 prod 下
`GET /api/v1/alarms/stream` 此前不可订阅）已通过短命单次用流令牌解决：

- 前端每次订阅前先 `POST /api/v1/auth/stream-token`（正常认证头：JWT Bearer / API Key），
  换取 60 秒内有效的一次性 opaque `streamToken`；
- 再以 `GET .../stream?streamToken=<token>` 开流 —— URL 里只走短命 opaque 令牌，
  **不把长效 JWT bearer 暴露给访问/代理日志**（这是与 `/ws` 握手 `?token=` 取 JWT 做法的刻意不同：
  WS 握手是短请求，访问日志暴露面小；SSE 流 URL 会长期驻留）；
- 令牌在服务端原子消费（`ConcurrentHashMap.remove`），重放同令牌必 401；
- 同一用户并存上限 8 枚（重连风暴淘汰最早的），全局上限 4096 枚，超限拒发（503）；
- 租户域（三态：null=全局 / 租户 ID / `NO_ACCESS` 哨兵）随令牌绑定，消费时原样恢复进
  `TenantContext`，保证 SSE 轮询的租户可见性与请求链一致（修复了此前轮询任务
  跑在调度线程、`ThreadLocal` 取 `null` 被当成全局管理员的跨租户泄漏）；
- 多节点部署：令牌存储是 JVM 内 `ConcurrentHashMap`，与 `ApiKeyCache` 同运维语义
  （撤销传播上界 = 一次 TTL 60 秒，需会话亲和或接受跨节点 401 后前端重签重连）。

设计细节见 `StreamTokenService`、`StreamTokenFilter`、`AuthController#stream-token`
与本节下方 §3.5。

### 3.5 SSE 流令牌（EventSource 无自定义头的解决）

`StreamTokenService` / `StreamTokenFilter` / `AuthController#stream-token`（`cloud-backend/src/main/java/io/aerofleet/cloud/security/`）解决浏览器 `EventSource` 无法携带 `Authorization` 头的问题：

**为什么不用 JWT-in-query**：与 WebSocket 握手的 `?token=`（那是 JWT、长效 bearer）不同，SSE 流的 URL 会长期驻留在访问/代理日志里，把长效 JWT 放进 URL 等同于把 bearer 暴露给所有能看到访问日志的人。流令牌是**签发式、60 秒 TTL、单次用 opaque 令牌**（Base64url 43 字符，32 字节熵），泄露窗口只有一次连接建立。

**链路**：
1. 前端 `fetchStreamToken()` → `POST /api/v1/auth/stream-token`（正常认证头：JWT `Bearer` / `X-API-Key`）；
2. 服务端签发 `token`（绑定签发现场的 `subject` / `role` / `tenantScope` 三态值）；
3. 前端用 `GET /api/v1/alarms/stream?streamToken=<token>` 或 `GET /api/v1/surveillance/devices/{id}/events?streamToken=<token>` 开流；
4. `StreamTokenFilter` 在两条 SSE 路径上消费令牌（`ConcurrentHashMap.remove` = 原子单次用），设置 `StreamTokenAuthenticationToken`（`ROLE_STREAM_TOKEN`）；
5. `RoleInterceptor` 增加第三角色来源（SecurityContext 流令牌 → `getRole()`），与 JWT / API Key 同序解析；
6. `TenantContext` 恢复签发时的三态租户域（`resolveTenantScope` 的已解析结果原样传入，不重解析、不放大权限）。

**容量与多节点**：
- 单 `subject` 并存未用令牌 ≤ 8 枚（超出淘汰最早，防重连风暴）；全局 ≤ 4096 枚（超出拒发 503）。
- 存储为 JVM 内 `ConcurrentHashMap`（与 `ApiKeyCache` 同运维语义）：多节点部署下撤销/失效传播上界 = 60 秒 TTL，需会话亲和（L4 负载均衡）或接受跨节点 401 后前端重签重连（现成 5 秒回退循环已覆盖）。
- `AlarmController.streamEvents()` 的轮询任务原本跑在调度线程上、直接读 `TenantContext.getEffectiveTenantId()`（后台线程 `null` → 当成全局管理员 → **跨租户泄漏**），本轮修复为在订阅时于请求线程捕获 `tenantScope` 并传入 `store.query(..., tenantScope)` / `store.count(tenantScope)`，保证 SSE 增量推送与租户隔离口径一致。

**与 WS 握手的对称**：
- `/ws/**` 握手仍用 `?token=`（JWT），因为握手是一次性短请求，访问日志暴露面小；
- `/api/v1/alarms/stream` / `/api/v1/surveillance/devices/{id}/events` 改用 `?streamToken=`（opaque 短令牌），因为流 URL 长期可见。
- 两条路径在 `SecurityConfig` 均注册为 `addFilterBefore(StreamTokenFilter, UsernamePasswordAuthenticationFilter.class)`；
- 开发模式（`dev-mode=true`）跳过过滤（与 `ApiKeyFilter` 同姿势），不破坏现有测试。

**WS 连接限流的 IP 取信门（2026-11-16 认证链人工复核 ②）**：`/ws/telemetry` 的 per-IP 连接上限（`aerofleet.ws.max-connections-per-ip`）默认按 remote address 分桶；仅当 `aerofleet.security.trust-forwarded-for=true` 时采用 `X-Forwarded-For` 首段——与 `AuthController.extractClientIp`、`AuditInterceptor` 同一开关与默认。握手头客户端可控，默认信任等于每换一个头就是一个新桶，per-IP 上限形同虚设（跨租户上限按 JWT 绑定，不受影响）；反向代理部署应显式开启该开关并确保入口代理覆写 XFF。

**Pass B 断言 9（`ci-integration-test.sh`）** 为本功能提供端到端闭环证据：签发 → 开流 `-m 3` 掐断得到 200 头 → 同令牌重用 401 → 无凭证 401。

## 4. 租户隔离机制

### 4.1 TenantContext

`TenantContext`（`cloud-backend/src/main/java/io/aerofleet/cloud/security/TenantContext.java`）基于 ThreadLocal 存储当前请求的租户 ID：

- `setTenantId(Integer tenantId)` — 设置租户 ID（null 表示全局管理员）
- `getTenantId()` — 获取租户 ID
- `getEffectiveTenantId()` — 获取有效租户 ID（优先 ApiKeyContext，降级 TenantContext）
- `clear()` — 清理 ThreadLocal（必须在请求结束时调用）

**有效租户 ID 查找顺序**：
1. `ApiKeyContext.getTenantId()` — API Key 认证时设置的租户 ID
2. `TenantContext.getTenantId()` — JWT 认证时由 TenantFilter 设置的租户 ID
3. 返回 null 表示全局管理员或未认证（不进行租户过滤）

### 4.2 TenantFilter

`TenantFilter` 在 Spring Security 链中 `UsernamePasswordAuthenticationFilter` 之后执行，从 JWT 提取 `tenant_id` claim 设置到 `TenantContext`。

### 4.3 TenantInterceptor

`TenantInterceptor`（`cloud-backend/src/main/java/io/aerofleet/cloud/tenant/TenantInterceptor.java`）实现 API 限流（按租户 / 客户端 IP 滑动窗口），**不负责**租户数据隔离（隔离由 4.2 TenantFilter / ApiKeyFilter + 三态租户域承担）。

**限流 key 解析**（只读认证链已写入的 `TenantContext`，本类不写租户上下文）：
1. 有真实租户归属（`TenantContext.getEffectiveTenantId()` 非 null 且非 `NO_ACCESS`）→ 按租户分桶，同一租户的所有凭证共享额度
2. 其余（未认证、全局管理员、`NO_ACCESS`、dev-mode 跳过租户上下文）→ 按客户端 IP 分桶

> 历史实现曾从客户端可控的 `X-Tenant-Id` header 提取租户并写入一个无人消费的 String ThreadLocal：既不参与数据隔离，又允许轮换 header 无限获取新限流桶绕过限流，该路径已移除。

**限流机制**：
- 优先使用 Redis 分布式限流（`RedisRateLimiter`，多实例共享计数）
- Redis 不可用时回退到内存滑动窗口限流（单机模式）
- 默认限制：每限流 key 每分钟 100 次 API 调用（`aerofleet.tenant.rate-limit=100`）
- 超限返回 429：`{"code":429,"error":"Too Many Requests","message":"API 调用频率超限，请稍后重试"}`
- 内存限流窗口每 60 秒自动清理过期条目（`@Scheduled(fixedRate=60000)`）

### 4.4 租户隔离在业务层的应用

- **WebhookService**：注册时绑定当前租户 ID，查询和推送时仅访问当前租户的 webhook（`TenantContext.getEffectiveTenantId()`）
- **ApiKeyController**：列表查询时按 tenantId 或 userId 过滤
- **JPA 查询**：所有 Repository 的查询方法包含 `tenantId` 参数过滤

### 4.5 路径带 `{sysid}` 的端点：SysidVisibilityInterceptor

`SysidVisibilityInterceptor`（`cloud-backend/src/main/java/io/aerofleet/cloud/security/SysidVisibilityInterceptor.java`）
由 `SecurityInterceptorConfig` 注册到 `/api/**`，排在 RBAC 角色拦截器之后。它读取路径模板里的 `sysid`
变量，按 `DeviceRegistry.get()` 的同一口径判断当前租户域是否可见：

| 情形 | 结果 |
|---|---|
| sysid 不是已登记的设备（基站、卫星、地面中继等基础设施，或不存在） | 放行，交控制器按原语义处理 |
| 已登记，且对当前租户域可见 | 放行 |
| 已登记但不可见（他租户的设备；或未归属设备而会话带租户域 / `NO_ACCESS`） | 404 `{"error":"sysid N unknown or not visible"}`，控制器不被触达 |

无租户域的会话（全局管理员、dev-mode）在 `DeviceRegistry` 那里本就是全可见，单租户私有化部署不受影响。

**为什么是拦截器**（2026-12-21 审计）：可见性判断此前只在 `DroneController.require()` 与个别控制器里有；
按 `@PathVariable("sysid")` 扫全仓，另有 11 个控制器共 25 个端点直接拿 sysid 调下游服务——视频流启停、
语音广播、视觉环绕（会给无人机下飞行任务）、配送控制、指派长机等。任何租户的操作员枚举 1~255 就能对
别租户的无人机下令。按路径变量名集中拦截，新增端点自动受保护，不依赖每个控制器记得调 `require()`。

**解析与控制器绑定同源（安全复审发现）**：Spring 给 `@PathVariable int` 绑定值时接受 `0x` 前缀、
正负号并忽略内部空白（`1%202` 绑成 12）。守卫如果自己写一套更严格的解析并在解析失败时放行，
就会留下「守卫看不懂、控制器却绑得上」的缝（`/video-stream/0x1/start` 可穿过守卫绑成 sysid=1）。
因此守卫用 Spring 同一套转换器取值，且**解析不出来一律按不可见拒绝**（fail-closed）——全仓
`{sysid}` 路径变量都是 int，解析不出的请求控制器本来也绑不上；解析不出的原始值不进响应体也不进日志。

**设备 Key 只能寻址自己那台**：`ApiKeyContext.getSysid()` 非空表示绑定单台设备的 Key。此前
「绑定单台设备」只是签发时的描述，全仓没有任何执行点——一把绑单机的 Key 可以操作整个租户的设备。
现在守卫对此强制：绑定设备之外的任何 sysid（包括同租户的其它设备）一律 404。

**覆盖边界（2026-12-27 立项 H2 收口后）**：

- **路径 `{sysid}` + 查询 `?sysid=`**：都由 `SysidVisibilityInterceptor` 统一守卫（查询参数解析不出 int
  时交回控制器 400；已登记但不可见/设备 Key 不符 → 404；未登记/基础设施放行）。
- **请求体 `sysid` / `sysids` / `targetSysids`**：由 `SysidVisibilityBodyAdvice`（`RequestBodyAdvice`）
  统一校验——严格口径（未登记/不可见一律 404），全局域（dev/test/后台线程）直接跳过；
  `@SysidCheckExempt(reason = "…")` 为显式豁免，全仓仅 1 处：`POST /api/v1/auth/api-key`
  （设备 Key 签发自有 403/404/400 契约）。新端点无需记得调用即自动受保护。
- **唯一口径组件** `TenantVisibilityGuard`（`isVisible` / `requireVisible`）：设备 Key 绑定 →
  `NO_ACCESS` 恒不可见 → 全局域全见 → 否则 `DeviceRegistry.get(sysid) != null`（严格：未登记/不可见均不可见）。
  新代码一律走该组件并用于列表过滤（调度预约快照、热成像/多光谱任务详情、拦截日志、维护记录/计划/预测）。
- **资源 ID 归属（立项 H3）**：`emergency-command`（`EmergencyCommand.tenantId`）、`autodispatch`
  （`DispatchRecord.tenantId` + V53 `dispatch_history.tenant_id`）、`roc/seats`（`Seat.tenantId`）
  按「创建时记租户、不可见与不存在同一响应」隔离；`GET /vision/jobs/{jobId}` 按 `job.sysid`
  的守卫可见性判定。`emergency/orch` 的 `checkTenantAccess` 收紧为口径-3（二轮 H8）：null-tenant 计划
  （全局管理员启动 / MAVLink 隐式创建 / 历史行）仅全局域可操作，租户域一律 404/拒绝。
- **仍登记的边界（不隐瞒）**：`TelemetrySnapshotListener` 任意 HEARTBEAT 即注册设备（prod/staging
  有 `deviceWhitelistEnabled=true` 兜底，dev 无上限）；`DeviceProvisioning` 的
  `GET /devices/unassigned` 未按租户过滤、`PUT /devices/{sysid}/tenant` 跨租户 403 而 POST/DELETE
  用 404 掩蔽；geofence breaches 按围栏租户过滤（调度线程对全体无人机生成事件，租户自己围栏的
  越界历史可能带他租户无人机信息）；`POST /alarms/events` 同租户 id 重放仍允许覆盖（跨租户已 409）。
- **二轮补丁（2026-12-27 H5–H8，详见 `decisions-2026-12-27-tenant-surface-hardening.md` §7）**：
  请求体设备引用扩到**全部以 `Sysid`/`Sysids` 结尾的字段**（反射门禁 `SysidBodyFieldCoverageTest`
  挡新增漏网）；巡检 / 喷洒 / 表演 / 调度任务、监控设备、报警联动规则按「未归属仅全局 / 按 id 404」收口；
  机队级读面（健康、RID、锁定）过滤 + 机械清单测试 `TenantReadLeakInventoryTest`；编排 / 报警链的事件与
  副作用按口径-7 作用域（紧急事件显式带租户、触发器暂停 / 恢复不越域、规则覆盖跨租户 404）。
- **三轮（PR-D 遥测派生读面，2026-12-29，详见 `decisions-2026-12-27-tenant-surface-hardening.md` §7.8）**：
  遥测派生的机队级读面逐面过滤——Mesh 拓扑（快照 / 邻居 / 链路 / 派生路由）、基站拓扑（快照 / 切换历史）、
  灾害通信（簇 / QoS / 桥接）、通信态势（机队质量 / 切换建议 / 失联名单）、卫星链路路由决策（按上报节点 +
  `pathNodes` 中已登记设备；sat 状态 / 过境计划属公共基础设施不参与）、空地协同（协同记录 / 评估 / 报告）；
  离线报警缓存补租户归属（`OfflineAlarmEvent.tenantId`，读 / 刷按租户域，flush 带事件租户落 `AlarmEvent`）；
  台账 / 维护预测与计划 / video-fusion 核验通过无需改。
- **WS 推送租户化（PR-E，2026-12-29，详见 decisions §7.11）**：`broadcastByTenantScope` 逐租户域渲染 +
  `DeviceRegistry.isVisibleToScope` 显式域可见性；Mesh / CellTower / DisasterComm 三个 pusher 改逐域渲染
  （嵌套 snapshot 与 from/to 事件不再退回公共广播；状态帧等无 sysid 的标量仍走公共基础设施通道）。
- **复核 Low 项收口（2027-01-02，详见 decisions §7.12）**：离线报警统计按租户域分桶
  （`/edge-ai/stats` 计数 / 时间与 `/cache-stats` 的 `evictedCount`；全局域仍为进程总账）；
  WS 逐域渲染的 Mesh / CellTower / DisasterComm 在租户域无可发内容时不发空帧，
  Mesh / CellTower / SatLink 租户域帧的 `version` 改为域内内容版本（`ScopedVersion`），
  SatLink 另按域内容指纹去重——不再借全局版本计数器或空帧节奏泄露他租户活动。
- 回归测试：`SysidVisibilityInterceptorTest`（规则 12 例 + 真实 MVC 拦截器链 6 例）、
  `TenantVisibilityGuardTest`、`SysidVisibilityBodyAdviceTest`、`TenantSurfaceChainTest`（链级：
  body/query sysid 404、列表过滤、资源 ID 归属、报警 upsert 409、ApiKey 豁免回归）、
  `TenantReadLeakInventoryTest`（机队级读面清单）、
  `VisionJobTenantTest`、`TenantFilterTest`（非整数 tenant_id → 缺 tenant 同口径）。

## 5. 加密方案

### 5.1 AES-GCM 加密（Webhook Secret）

`WebhookService`（`cloud-backend/src/main/java/io/aerofleet/cloud/webhook/WebhookService.java`）使用 AES-GCM 加密 Webhook 的 HMAC 签名密钥：

**加密配置**：
- 算法：`AES/GCM/NoPadding`
- GCM Tag 长度：128 位
- IV 长度：12 字节（随机生成）
- 密钥派生：从 `aerofleet.encryption.key` 配置值派生
- 存储格式：Base64(IV + ciphertext + GCM tag)

**加密流程**（`encryptSecret`）：
1. 随机生成 12 字节 IV
2. 使用派生密钥和 GCM 参数初始化 Cipher
3. 加密明文 secret
4. 将 IV 和密文拼接后 Base64 编码存储

**解密流程**（`decryptSecret`）：
1. Base64 解码，分离 IV（前 12 字节）和密文
2. 使用相同密钥和 IV 解密
3. 解密失败时返回原值（兼容旧明文数据）

### 5.2 AES-GCM 加密（安防设备密码）

`PasswordConverter`（`cloud-backend/src/main/java/io/aerofleet/cloud/surveillance/PasswordConverter.java`）是 JPA `AttributeConverter`，对 `SurveillanceDeviceEntity` 的 password 字段进行 AES 加密：

**加密配置**：
- 算法：`AES/GCM/NoPadding`
- GCM Tag 长度：128 位
- IV 长度：12 字节（每行随机生成，`SecureRandom`）
- 密钥派生：SHA-256(配置密钥) 取前 16 字节（AES-128）
- 密钥来源：`aerofleet.encryption.key`（prod/staging 为 `${AEROFLEET_ENCRYPTION_KEY}`，**无默认值**）
- 存储格式：Base64(IV + ciphertext + GCM tag)

**加密流程**（`convertToDatabaseColumn`）：
1. 随机生成 12 字节 IV
2. 用派生密钥和 GCM 参数初始化 Cipher
3. 加密明文密码
4. 将 IV 与密文拼接后 Base64 编码存库

**解密流程**（`convertToEntityAttribute`）：
1. Base64 解码，分离 IV（前 12 字节）与密文
2. 用相同密钥与 IV 解密
3. **解密失败时返回原值**（兼容历史明文行）——见下方"遗留兼容"

**遗留兼容（重要）**：`convertToEntityAttribute` 在解密失败时**静默返回原值**并记 WARN。
这是为兼容历史明文数据而设，但也意味着**密钥配错不会报错，而是把密文当明文返回**
（下游拿到的是 Base64 串而非真实密码）。判断：这是**有意的降级**，因为安防设备密码
仅在对接厂商平台时使用，配错密钥的表现是"对接失败"而非"数据损坏"；
但运维排查时容易误判为"厂商平台故障"。故排障清单中应包含"确认 `AEROFLEET_ENCRYPTION_KEY` 与落库时一致"。

**历史迁移（2026-10-01，commit `d292314`）**：

| 项 | 迁移前 | 迁移后 |
|---|---|---|
| 算法 | `AES/ECB/PKCS5Padding` | `AES/GCM/NoPadding` |
| IV | 无（ECB 不需要） | 12 字节随机，随密文存储 |
| 完整性 | 无 | 128 位 GCM tag（AEAD） |
| 密钥默认值 | 硬编码 `aerofleet-dev-encryption-key` | 已移除，prod/staging 无默认值 |

> **ECB 的问题**：相同明文产生相同密文，可被频率分析识别出"哪些设备用了同一密码"。
> 迁移后每行密文因随机 IV 而不同，且 GCM 提供篡改检测。

> **文档同步说明**：本节曾长期描述为 `AES-ECB/PKCS5Padding`（含"兼容性考虑"的解释），
> 而代码在 `d292314` 已改为 GCM——属于**文档落后于代码**的漂移。2026-10-06 已据实修正。

### 5.3 密钥配置

| 配置项 | 默认值 | 生产环境要求 |
|---|---|---|
| `aerofleet.encryption.key` | **base 无默认值**（dev/test 各有独立开发密钥；prod/staging 为 `${AEROFLEET_ENCRYPTION_KEY}` 且无默认值） | 必须通过环境变量设置，未设即启动失败 |
| `aerofleet.security.jwt-secret` | 空 | HS256 模式下必须配置（≥32 字节） |
| `jwt.private-key` / `jwt.public-key` | 空 | RS256 生产模式必须配置 |
| `AEROFLEET_JWT_SECRET` | — | 生产环境环境变量 |

> **2026-10-01 起 fail-fast**（`application.properties:171-179`）：base properties
> **不再提供明文默认密钥**。此前 base 硬编码 `aerofleet-dev-encryption-key`，
> 而 prod/staging 都没覆盖它 → 生产用一把**写在公开仓库里**的密钥加密安防设备口令与
> webhook 密钥；且 `PasswordConverter#deriveKey` 的「空值则抛异常」检查因拿到的不是空值而**从未触发**。
> 现在：dev/test 各用自己的密钥，prod/staging 无默认值——**未设环境变量即启动失败**。

## 6. 安全加固清单

### 6.1 SSRF 防护

`WebhookService.validateWebhookUrl()` 实现 SSRF 防护：

- 必须以 `http://` 或 `https://` 开头
- 禁止 `localhost` 主机名
- 解析 host 为 IP 地址，检查是否为私有地址段：
  - `10.x.x.x`、`172.16-31.x.x`、`192.168.x.x`（siteLocalAddress）
  - `127.x.x.x`（loopbackAddress）
  - `169.254.x.x`（linkLocalAddress）
  - `0.0.0.0`（anyLocalAddress）

### 6.2 频率限制

| 维度 | 限制 | 配置 | 实现 |
|---|---|---|---|
| 租户 / 客户端 IP API 调用 | 100 次/分钟 | `aerofleet.tenant.rate-limit` | `TenantInterceptor` |
| 单 sysid MAVLink 帧数 | 100 帧/秒 | `aerofleet.udp.max-frame-rate-per-sysid` | `UdpGateway` |
| WebSocket 单 IP 连接数 | 10 | `aerofleet.ws.max-connections-per-ip` | `TelemetryWebSocketHandler` |
| WebSocket 单租户连接数 | 20 | `aerofleet.ws.max-connections-per-tenant` | `TelemetryWebSocketHandler` |

### 6.3 CORS 配置

| 环境 | 允许的源 | 配置 |
|---|---|---|
| 开发 | `http://localhost:5173,http://localhost:3000,http://localhost:8080` | `application-dev.properties` |
| 生产 | `https://aerofleet.io,https://gcs.aerofleet.io,https://admin.aerofleet.io` | `application-prod.properties` |

WebSocket CORS 通过 `WebSocketConfig.registerWebSocketHandlers()` 的 `setAllowedOrigins()` 配置。

### 6.4 UDP 网关安全

| 配置 | 开发环境 | 生产环境 | 说明 |
|---|---|---|---|
| `aerofleet.udp.bind-address` | `0.0.0.0` | `${AEROFLEET_UDP_BIND_ADDRESS:0.0.0.0}`（**默认仍为 0.0.0.0**） | 网卡绑定地址；见下方"为什么生产默认仍是 0.0.0.0" |
| `aerofleet.udp.device-whitelist-enabled` | `false` | `true` | 只接受已注册 sysid 的帧 |
| `aerofleet.device-registry.persist` | `false` | `true` | **必须与上一行成对**：白名单只认注册表里的 sysid，而陌生 sysid 的帧在进注册表之前就被丢弃。若注册表只在内存里，重启后 ADMIN 登记过的条目随之消失，白名单会重新变成"首台设备永远进不来"的死锁 |
| `aerofleet.udp.max-frame-rate-per-sysid` | `100` | `100` | 单 sysid 每秒最大帧数 |

`aerofleet.mission.persist` 控制每架无人机最近一次成功上传/下载的任务快照是否写入
`drone_missions`：dev/test 默认 `false`，prod/staging 为 `true`。开启后启动时水合，
离线下载可回读；撤销设备会同步删除任务行，设备改归属会同步任务租户。它不持久化
MAVLink 传输序号、等待中的 future、超时句柄、UDP 路由或限流窗口等运行时状态。

**为什么生产默认仍是 `0.0.0.0`（2026-10-06 复核修正）**

本节曾表述为"生产应绑定内网网卡 IP"。复核后确认：**在容器化部署下保持 `0.0.0.0` 才是正确的**，理由是
绑定具体 IP 会失效或带来更大风险：

| 部署形态 | 绑定具体 IP 的问题 |
|---|---|
| K8s（`deploy/k8s`、`deploy/helm`） | Pod IP **每次重建都会变**，写死 IP → 绑定失败或绑定到不存在的接口，UDP 网关直接起不来 |
| docker-compose（`deploy/docker`） | 容器内需监听所有接口才能被 `ports:` 映射，绑 `127.0.0.1` 则映射失效 |

正确的隔离手段**不是**绑 IP，而是**网络层收口**（本项目已实施）：

- `deploy/helm/nexussky/templates/networkpolicy.yaml` 与 `deploy/k8s/networkpolicy.yaml`
  已把 cloud-backend 的入站精确限制为 `8080/TCP`（同命名空间 + ingress-nginx）与
  `14550/UDP`（仅同命名空间）——**UDP 网关只对本命名空间的 Pod 可达**。
- 注意：`cloud-backend` 的 Service **不暴露 UDP 端口**（只有 `http/TCP`）。因为
  sim 经 REST 注册上报地址后，backend 按源地址**直连 Pod IP**，不经 Service。

**何时才需要设置 `AEROFLEET_UDP_BIND_ADDRESS`**：裸机/VM 直接跑 jar（非容器），
且主机有多个网卡、需限定只在内网网卡上收 MAVLink 帧时。此时按需设为其内网 IP。

> **注**：该环境变量在 `application-prod.properties:89` 已预留覆盖入口，
> 但 `deploy/` 下的 K8s 与 docker-compose 模板**均未注入**——这是**有意不注入**，
> 因为上述两种形态下绑具体 IP 都会有害。若未来出现"裸机多网卡"的交付形态，
> 需在对应部署文档中补上该变量的设置指引。

设备登记入口：`POST /api/v1/devices/{sysid}`（ADMIN，可选 `{"tenantId":N}`）——这是白名单唯一的注册腿。
撤销用 `DELETE /api/v1/devices/{sysid}`（ADMIN）：内存条目与 `devices` 行一起清掉，撤销后该 sysid
的帧重新被拒。登记后设备才可能被接受，其首帧再由心跳监听器置为在线；未登记设备的帧被
`UdpGateway.onFrame` 丢弃，打 `Rejected frame from unregistered sysid=...` WARN。

### 6.5 错误信息脱敏

`ApiExceptionHandler`（`cloud-backend/src/main/java/io/aerofleet/cloud/api/exception/ApiExceptionHandler.java`）：

- 生产模式（`dev-mode=false`）：500 错误只返回 `"internal server error"`，不泄露堆栈/类名
- 开发模式（`dev-mode=true`）：500 错误返回 `"internal error: <详细消息>"`，便于调试
- 完整异常堆栈始终记录到服务端日志

### 6.6 API Key 日志脱敏

`ApiKeyFilter.maskForLog()` 在日志中脱敏显示 API Key：仅保留前 8 和后 4 字符，中间用 `****` 替代。

### 6.7 RestTemplate 超时

`WebhookService` 的 RestTemplate 配置：
- 连接超时：5 秒（`factory.setConnectTimeout(5000)`）
- 读取超时：10 秒（`factory.setReadTimeout(10000)`）

防止目标 URL 响应缓慢时线程长时间阻塞。

### 6.8 HMAC 签名验证

Webhook 推送使用 HMAC-SHA256 签名：
- 签名密钥（secret）在存储前经过 AES-GCM 加密
- 推送时解密 secret，计算 HMAC-SHA256 签名
- 签名放入 `X-Webhook-Signature` Header
- 签名失败时跳过推送（不返回空签名），记录 WARN 日志

### 6.9 生产环境安全配置汇总

`application-prod.properties` 中的安全相关配置：

```properties
aerofleet.security.dev-mode=false          # 启用认证
aerofleet.security.rbac-enabled=true       # 启用 RBAC
aerofleet.security.jwt-secret=${AEROFLEET_JWT_SECRET}  # 环境变量注入
aerofleet.security.users=${AEROFLEET_USERS}            # 环境变量注入
aerofleet.license.enabled=true             # 启用 License 校验
aerofleet.audit.enabled=true               # 启用审计日志
aerofleet.udp.device-whitelist-enabled=true # 启用设备白名单
aerofleet.device-registry.persist=true      # 白名单的成对项：登记条目必须跨重启保留
aerofleet.mission.persist=true              # 最近成功任务快照跨重启保留，供离线回读
springdoc.swagger-ui.enabled=false         # 禁用 Swagger UI
management.endpoint.health.show-details=when-authorized  # 健康详情需认证
```

## 7. 链路签名（MAVLink v2 signing）

上行/下行 UDP 帧可附加官方 MAVLink v2 签名块，防止地面命令被注入或重放。

### 7.1 线上格式（与官方逐字节对等）

签名帧在 CRC 之后追加 **13 字节**：

| 偏移 | 字段 | 宽度 | 说明 |
|---|---|---|---|
| 0 | `link_id` | 1 B | 链路标识，多密钥库可按 sysid 配置 |
| 1 | `timestamp` | 6 B | **小端** 48 位，单位 10 微秒，纪元 2015-01-01T00:00:00Z |
| 7 | `signature` | 6 B | `SHA-256(secret_key ++ 帧头至CRC ++ link_id ++ timestamp)` 的前 6 字节（sha256_48） |

签名覆盖**含 STX 的整帧**（帧头至 CRC），口令以"前置后整体求摘要"的方式参与，
**不是 HMAC**——旧实现用 HMAC-SHA256 截 8 字节、时间戳按大端写入（签名块共 15 字节），
与 PX4/pymavlink 混流既验不过签名又会因帧长差 2 字节错帧。

### 7.2 重放规则（`TimestampTracker`）

- 流标识是三元组 `(link_id, system_id, component_id)`；只按 link_id 分桶会让共用同一
  linkId 的多台设备互相顶高基准，把正常流量误判为重放。
- 已见过的流：`timestamp` 必须**严格大于**上次值，相等即拒（旧实现 `>=` 放行相等值，
  等于允许原帧重放一次）。
- 新出现的流：允许落后本地时间最多 **60 秒** = 6,000,000 tick（旧实现阈值 500 tick 且
  时间戳单位口径也不对）。

### 7.3 开关与装配

`mavlink.signing.enabled`（默认 false）、`secret-key`、`key-store-path`、
`reject-unsigned`（默认 true，fail-closed）。

装配曾长期是断的：`UdpGateway` 的四个签名注入点都是 `@Autowired(required=false)`，
而 `CloudBackendApplication` 是不带 `scanBasePackages` 的裸 `@SpringBootApplication`
（只扫 `io.aerofleet.cloud`），签名类却在 `io.aerofleet.mavlink.security` 包里，
mavlink-core 也没有自动配置文件 → 四个字段恒为 null，开关打开也不签名，连配置类的
启动校验都不执行。现由 `cloud-backend` 的 `MavlinkSigningConfiguration`
（`@ConditionalOnProperty(mavlink.signing.enabled=true)`）按开关条件装配：关着时不创建
任何签名 bean（出厂行为不变），打开后缺口令会在启动阶段直接失败而不是静默明文。
`MavlinkSigningConfigurationTest` 用 `ApplicationContextRunner` 双向断言这两点。

### 7.4 互通性怎么证明的

不靠"自己签自己验"。`scripts/mavlink-signing-vectors.py` 用独立参考实现 **pymavlink**
打包并签名 5 条固定输入的消息（HEARTBEAT、GLOBAL_POSITION_INT、尾零裁剪的 HEARTBEAT、
奇数长度 payload 的 RADIO_STATUS、含负浮点的 ATTITUDE），把完整帧 hex 与期望签名作为
**已知答案向量**写进 `MavlinkSigningVectorTest`：Java 侧算出的 6 字节签名必须逐字节相同，
解码 pymavlink 帧再重编码必须逐字节还原。向量生成器自身还做了两道自检（pymavlink 能验过
自己的帧 + 按规范公式独立重算签名）。

字节层之外还有 `scripts/e2e-signing.ps1` 的 6 个场景（本机 43 条断言全绿，2026-10-01）：
正常签名通信、篡改检测、未签名拒绝、密钥不匹配、多机密钥分发、签名未启用兼容。
其中"篡改"与"未签名"这两条以前从未真正端到端成立过——link-sim 的损伤画像改的是载荷、
且剥签名后不重算 CRC，帧在解析阶段就因 CRC 失败被丢掉，压根到不了验签。现在断言用的是
backend 日志里真实出现过的那一行，例如
`拒绝未签名帧：sysid=1 msgId=242 (rejectUnsigned=true)` 与
`签名验证失败：sysid=1 linkId=1 msgId=33`，配对 link-sim 侧的 `stripped=3` / `tampered=3`。

### 7.5 已知边界

- 出厂默认 `mavlink.signing.enabled=false`——这是**决策**，不是待办（2026-10-03 定）：
  链路签名要求链上所有端点共享口令，而实际用户的存量无人机/地面站出厂并不配置签名，
  默认打开等于首启即断链。它按 GB 42590 数据链路安全项的定位留给需要的部署**显式开启**
  （开启而缺密钥 → 启动即失败，见 7.3，不存在"半开"状态）。默认值翻转的先决条件是
  真机联调证据（见下"未与真机联调"条），在那之前不动。
  > **2026-10-11 进展**：**staging 已先开启并收紧为 strict**
  > （`enabled=true` + `reject-unsigned=true`）。
  > 放宽范围发生在 staging，不是出厂默认值——两者是两件事。姿态由
  > `MavlinkSigningConfigurationTest` 的两个用例钉死，改动需显式改测试。
  > **2026-12-02 进展**：**prod 也翻了——但只翻到第 1 步 permissive**
  > （`enabled=true` + `reject-unsigned=false`），且 `secret-key` 改为**无默认值**
  > ⇒ **未注入 `MAVLINK_SIGNING_SECRET_KEY` 即启动失败**（fail-closed）。
  > 翻这步的理由是"链路层此前在生产上完全没有认证"，而不是"链路签名已被真机验证过"；
  > **strict（第 2 步）仍不落地**，其进入条件见 `docs/signing-prod-rollout.md` §3。
  > 决策条目与未满足的重开条件见 `docs/decisions-2026-10-26.md` 决策三。
- 口令与密钥库都是**明文**：`secret-key` 写在配置里（走命令行会进进程列表），
  `key-store-path` 指向的 JSON 不做加密。
  > **轮换端点已补**（原文此处写"也没有轮换端点"，已被代码推翻）：`SigningKeyStoreWriter`
  > 原子落盘 + `GET/POST /api/v1/mavlink/signing/*`。刻意不提供 `graceHours`——
  > 签名块无 key id，协议上做不到新旧并存。
  > 部署侧注入落点（helm `mavlinkSigning` / k8s / docker-compose 的 `MAVLINK_SIGNING_*`）
  > 亦已补齐，并纳入 `scripts/check-deploy-secrets.sh` 的泄漏扫描与占位串门禁。
- 多机模式（`key-store-path`）现在确实按 sysid 取口令（`MavlinkSignerFactory` →
  `SigningKeyManager.keyFor()`），但**未命中该 sysid 时会回退 `defaultKey`**；
  要"只认密钥库里列出的机子"，必须显式不配 `defaultKey`，否则陌生 sysid 的签名帧
  会被拿去和 `defaultKey` 比对（比对失败仍拒，但这不是一次成员白名单检查）。
- ~~`MavlinkParser` 层只切帧、不验签~~ **此断言已被代码推翻**：`MavlinkParser.java:77,106-118`
  完整解析 13 字节签名块（linkId/timestamp/signature）；验签在 `UdpGateway.verifyFrame`。
- ~~时间戳由毫秒时钟换算，粒度是 1 毫秒（100 tick）~~ **已被推翻**（2026-10-11）：
  改为 per-stream `nextTimestamp()` 严格单调递增——同一毫秒内连发多帧不再需要调用方自增。
  实测修掉 staging 下 635 条「疑似重放」误拒（`verified=613 → 1259`，`rejected → 0`）。
- 重放与时间戳回退只有单元测试证据：link-sim 的损伤画像会篡改签名字节、剥离签名块，
  但不会转发一条已签名的原帧来触发重放分支。
- ~~签名统计只进日志，既无指标也无告警~~ **已补指标（2026-10-11）**：
  `aerofleet.signing.{verified,unsigned}` 两个 Counter +
  `aerofleet.signing.rejected{reason=...}`（reason 取五值：`unsigned` / `no-key` /
  `bad-signature` / `timestamp-replay` / `error`），随既有
  `micrometer-registry-prometheus` 经 `/actuator/prometheus` 导出。
  此前 `micrometer-registry-prometheus` 早已接好、`prometheus` 端点早已暴露，
  而签名统计是 `UdpGateway` 里的纯内存计数器、每 60s 打一条 `log.info` 就清零——
  等于**本系统最该被监控的安全计数器对已在采集的 Prometheus 不可见**：
  有人在爆破签名时 `rejected` 在涨，但没有任何东西能据此告警。

  建议告警表达式（**未内置**，按环境实际标签名调整）：

  ```promql
  # 验签拒绝突增——总体信号，优先看 reason 标签定位方向
  rate(aerofleet_signing_rejected_total[5m]) > 0

  # 有帧带着有效签名但来源 sysid 取不到口令：最值得警惕的一类
  # （既可能是密钥没同步，也可能是有人在用不属于自己的 sysid 试探）
  rate(aerofleet_signing_rejected_total{reason="no-key"}[5m]) > 0

  # 重放尝试
  increase(aerofleet_signing_rejected_total{reason="timestamp-replay"}[10m]) > 0

  # fail-closed 姿态下 unsigned 应恒为 0；非零说明姿态被改回去了
  rate(aerofleet_signing_unsigned_total[5m]) > 0
  ```

  ⚠️ 最后一条同时是「收紧是否生效」的观测证据：staging 自 2026-10-11 起
  `reject-unsigned=true`，该计数器应恒为 0；若它开始动，说明有人把配置退回了 permissive。
  > 注意：收紧为 `reject-unsigned=true` 后 **`unsigned` 计数恒为 0**（未签名帧直接计入
  > `rejected`）。定位"谁还在发未签名帧"要改看
  > `WARN 拒绝未签名帧：sysid=<id> msgId=<id>` 这行日志——它带 sysid 与 msgId。

## 8. UDP 摄入面威胁与缓解（2026-11-17 威胁建模 ④）

UDP MAVLink 摄入（`UdpGateway`，默认端口 14550）是**无连接、无认证**的接入面：准入控制=设备白名单（prod 默认开）+ 每 sysid 滑动窗口限速（100/s，关键帧独立预算 50/s）+ MAVLink v2 签名验签（`mavlink.signing.enabled`，**prod 自 2026-12-02 起默认开启，第 1 步 permissive**：`reject-unsigned=false`，即未签名帧仍放行但记账，见 §7 的 C5 分阶段收紧流程）。按此姿态逐项过 threat model：

| 威胁 | 现状 | 处置 |
|---|---|---|
| sysid=0 畸形/伪造帧 | 白名单与限速都以 `sysid > 0` 为前提，sysid=0 帧曾双双旁路（无限帧直达 ingest 事件扇出） | **已修**：准入即拒（`frame-invalid-sysid` 指标），不区分 dev/prod |
| 假冒已注册 sysid 抢路由 | `RouteTable.learn` 是 last-writer-wins、源地址无认证；单帧即可把该机的命令重定向到攻击者地址（路由 5min 老化前可持续，1 帧/5min 即可维持） | **可观测性已补**：`aerofleet.udp.route.changed` 计数 + 同 sysid 60s 内换源 ≥3 次 WARN；**根治=完成 §7 的签名收紧**（reject-unsigned=true 后未签名帧全拒，假冒失效）——多 link-sim 代理下源地址合法交替，代码层节流/滞回会误伤，不做 |
| GCS_SYSID=255 免白名单/免限速 | 有意设计（发现心跳依赖，测试钉住） | 注记：255 可被同网段任意主机假冒且不受限速；签名收紧后一并覆盖 |
| bind 默认 0.0.0.0（prod 亦然） | env `AEROFLEET_UDP_BIND_ADDRESS` 可覆盖，部署文档已示内网卡绑定 | 注记：改默认会破坏真机部署，部署侧处置 |
| MQTT 巢网关 / DJI 上云 API | 出站客户端连运维配置的 broker；凭据走配置无字面量；dji-cloud.enabled 默认关、fail-closed | 已接受（同外部推理/ISC「对端=运维配置」先例） |
| GB28181 设备侧接线缺失 | ~~`learnContact` 生产零调用方 ⇒ contacts 恒空~~ → **已接线**：REGISTER 服务（`aerofleet.gb28181.device-password` 配置后启动期绑定 SIP 端口，RFC 2617 Digest，nonce 一次性池/TTL 5min/容量防线 1024）+ NOTIFY 来源=learned contact 逐地址校验 + Call-ID 随机化；未配置口令时维持 fail-closed 现状 | **已实现**（威胁建模 ⑤ 接线前置清单三条全部落实；MD5 为 RFC 2617 协议强制，同 ONVIF SHA-1 先例） |
| RTMP 适配器 | 纯地址推导、零出站连接；凭据 RFC 3986 编码入 URL（协议惯例）+ 日志掩码 | 无面 |

告警建议（Prometheus）：`rate(aerofleet_udp_route_changed_total[1m])` 突增；`rate(aerofleet_udp_ingest_dropped_total{reason="frame-invalid-sysid"}[5m]) > 0`（非零即有人在探测）。
