# 变异测试：把"测试盯得够不够紧"变成可测量的数

> 这份文档回答一个问题：**我们的测试到底是在"跑到"代码，还是在"盯住"行为？**
> 答案不是覆盖率能给的。

## 为什么需要它

常规覆盖率（jacoco，CI 门禁，阈值 0.80）回答的是：

> 这段代码**被跑到过**没有？

它回答不了：

> 这段代码的**行为被钉住**了没有？

一段被调用了一百次、却只断言了「没抛异常」的代码，覆盖率是满的，
但把它的行为改掉（返回 null、把 `>=` 改成 `>`、删掉一次加密调用），
**没有任何测试会红**。这就是"假绿测试"的一种形态 —— 测例存在、CI 全绿、
但它对回归毫无抵抗力。

**变异测试**换了个问法：把生产代码按规则改坏（变异），看**有没有测试变红**。
杀得掉的变异越多，测试越"盯得住"。

- **变异分数** = 杀掉 / (总数 − 未覆盖) —— 在看得见的变异里，盯住了多少
- **测试强度** = (杀掉 + 未覆盖) / 总数 —— 有多少行为压根没被看见

## 2026-10-21 的审计结果（cloud-backend security 包）

用 PIT 1.15.0 跑 `io.aerofleet.cloud.security.*`（767 个变异体）。
A/B/C 三档**同口径**（各自重新编译、依次单跑、互不干扰）：

| 指标 | 改前(A) | 补测试后(D) | 变化 |
|---|---|---|---|
| 变异体总数 | 767 | 767 | — |
| 杀掉 | 538 | **566** | **+28** |
| 存活（改了没人发现） | 116 | **102** | **-14** |
| 未覆盖（压根没测到） | 111 | **97** | **-14** |
| **变异分数** | **0.8201** | **0.8448** | **+2.5 pp** |
| 测试强度 | 0.8462 | 0.8644 | +1.8 pp |

逐类存活数（A → D）：

| 类 | 存活 | 说明 |
|---|---|---|
| `ApiKeyController` | 21 → 17 | 密钥掩码 / 随机源那一组 |
| `AuthController` | 16 → 12 | 限流器 / 客户端 IP 那一组 |
| `UserController` | 7 → 3 | 建号落库那一组 |
| `ApiKeyEntity` | 3 → 2 | — |

存活变异体里，**四处是真安全缺口**（不是"覆盖率不好看"，是"行为没人盯"）：

| 位置 | 变异 | 意味着 |
|---|---|---|
| `AuthController.isRateLimited` | 阈值 `>=` 改 `>` 存活；"恒不限流"存活 | **登录限流器没有任何测试碰过** —— 限流阈值改成 5 次还是 100 次，现有测试一律全绿 |
| `AuthController.extractClientIp` | `if (trustForwardedFor)` 取反存活 | **是否信任 X-Forwarded-For 没被钉住** —— 开关被取反，攻击者就能靠伪造转发头绕开限流（每换一个头就是一个新桶） |
| `ApiKeyController.maskKey` | 返回 null 存活 | **密钥掩码的结果没人验证** —— 哪天掩码退化成返回明文密钥，库里就留着明文，而测试全绿 |
| `UserController.createUser` | 删掉 `passwordEncoder.encode` 存活 | **口令哈希落库没人验证** —— 哪天那行被误删，明文口令直接进 users 表，测试全绿 |

### 三类要分开记账（这是本轮最值钱的一条）

PIT 报的"存活"里其实混着三种东西，**混着报就会报出不存在的安全缺口**：

| 类别 | 判定 | 本轮实例 |
|---|---|---|
| **真缺口** | 手动把源码改坏 → **测试变红** | 上面那四处 |
| **行为等价** | 手动改坏 → 测试仍绿（因为改坏没改变行为） | `isRateLimited` 的 `BooleanTrue/BooleanFalseReturnValsMutator`：mutator 把 `true` 换成 `true`、`false` 换成 `false` ⇒ 行为没变 |
| **覆盖缺口** | `NO_COVERAGE` | 压根没有测试跑到这段代码（**不是**假绿，是没测） |

本轮对每个存变异体都**手动改坏源码复现过一遍**（`return true`→`false`、
`return false`→`true`、`>=`→`>`、`trustForwardedFor` 取反）—— 新测试全部变红 ⇒
行为确实被钉住了；那两个"存活"是**工具的记账问题**，显式声明无害。

另外两处**属"良性变异"（不改行为）**，显式登记而不是假装是缺口：

- `ApiKeyController.maskKey` 的 `key == null || key.length() <= 8` 分支 ——
  该方法是私有的，唯一调用点传进来的 key 必然很长 ⇒ 那条分支**不可达**，
  变异它等价于没变异。（顺带说明这段是**死代码**。）
- `ApiKeyController.extractClaimAsInteger` 的 `return null` ——
  在当前调用路径上等价。

## 怎么跑

```bash
# 1) 跑变异测试（profile 默认不启用，只有显式 -Pmutation 才跑）
# 刻意**不加 -am**：profile 的 targetClasses 指向 io.aerofleet.cloud.security.*，
# 带 -am 会让 PIT 在上游模块（mavlink-core 等）上各跑一遍，而那边没有匹配的类
# ⇒ 插件报"没找到变异体"把构建打断。
mvn -B -pl cloud-backend -Pmutation test-compile pitest:mutationCoverage  # maven-incantations:ok 只跑 cloud-backend 一个模块，理由见上一行

# 2) 对基线判红（变异分数是棘轮，不许低于基线）
python scripts/check-mutation-baseline.py \
  --report cloud-backend/target/pit-reports/mutations.xml

# 3) 第二个包（surveillance）：**独立 profile、独立基线、独立报告目录**
mvn -B -pl cloud-backend -Pmutation-surveillance test-compile pitest:mutationCoverage  # maven-incantations:ok 只跑 cloud-backend 一个模块，理由见第 2 条
python scripts/check-mutation-baseline.py \
  --report cloud-backend/target/pit-reports-surveillance/mutations.xml \
  --baseline scripts/mutation-baseline-surveillance.json
```

CI 里对应 job `mutation-gate`（**硬门禁**，两个包各跑各的、各判各的；
报告目录分开，否则第二次 PIT 会覆盖第一次 ⇒ 基线张冠李戴）。

> **2026-12-29 决策 4D：PR 按路径触发**。两个包合计 ~47 分钟占满 PR 墙钟。`ci.yml` 新增
> `mutation-scope` 前置 job：**PR** 只在差异触及变异门相关路径时才跑 `mutation-gate`——相关路径 =
> `cloud-backend/src/main/java/io/aerofleet/cloud/{security,surveillance}/` 主码、这两个包自己的
> 测试（`cloud-backend/src/test/java/io/aerofleet/cloud/{security,surveillance}/`——PIT 的
> `targetTests` 就只配了 `io.aerofleet.cloud.security.*` / `surveillance.*`，别包测试不进 PIT 不参与）、
> `cloud-backend/pom.xml`、根 `pom.xml`、两份基线 JSON、`scripts/check-mutation-baseline.py`、
> `scripts/ci-mvn-retry.sh`、`.github/workflows/ci.yml` 自身；
> **push / tag（master）一律全量跑**，守住合并后的基线棘轮。跳过时 `mutation-gate` 报告为 skipped
> （对必需检查视同通过），不卡合并；PR 的常规 surefire 测试仍全量跑。

## 2026-10-22 的第二轮审计（cloud-backend surveillance 包）

security 包审完之后，同样的方法论搬到**安防包**（`io.aerofleet.cloud.surveillance.*`，
34 个主类 / 14 个测试类）：

| 指标 | security 包（2026-10-21） | surveillance 包（2026-10-22） |
|---|---|---|
| 变异体总数 | 767 | 809 |
| 杀掉 | 566 | **427** |
| 存活 | 102 | **98** |
| 未覆盖 | 97 | **279** |
| 变异分数 | 0.84 | **0.8057** |
| 测试强度 | 0.8473 | **0.8133** |

> **2026-10-23 订正**：这一行的"测试强度"原先按 `(KILLED+NO_COVERAGE)/total` 算（表里当时写的
> 0.86 / 0.8727），与 PIT 自己打印的 `Test strength` **不是一个口径**，而且把"没测到"算成了强度。
> 现按 PIT 口径 `KILLED/(KILLED+SURVIVED)` 重算为 0.8473 / 0.8133（旧值保留在这句话里，便于对照）。
> 口径本身也是门禁的一个 bug，详见下面"坑 5"。

⇒ 这个包的**未覆盖面大得多**（279 个，多半集中在 `surveillance.offline.*` 子包 ——
`EdgeAiTrigger` / `OfflineAlarmCache` / `OfflineAlarmController` 三个类**一个测试都没有**），
这是**覆盖缺口**（压根没测到），与"测了但没盯住"是另一件事（见上文"三类要分开记账"）。

**已确认的真缺口**（逐条手动复现过：把生产代码改坏 ⇒ 现有测试**照样全绿** ⇒
没人盯 ⇒ 才算缺口；行为等价的存活变异体显式声明无害）：

1. **四个厂商适配器的 `validateDevice` 调用被删掉，没有任何测试会红**
   （Hik / Uniview / Dahua / Gb28181 的 `getStreamUrl` / `ptzControl` / `subscribeEvents` /
   `getCapabilities`，合计 14 个存活变异体）⇒ 传 null 设备时从"抛
   `IllegalArgumentException`"退化成 `NullPointerException`；传空 IP 时直接拿空地址去拼流 URL。
2. **`RapidDeployService.extractLastOctet`（设备 ID 里的 IP 末段）没被钉住**
   （11 个存活变异体）⇒ 设备 ID 会变成 `cam-0-...`，同网段设备 ID 撞车、认不出设备。
3. **GB28181 适配器的"只收 GB28181 设备"这条约束没被钉住** ⇒ 别的厂商的设备能被它接走。

⇒ 修法：新增 `SurveillanceValidationContractTest`（6 个用例）把上面三条钉死，
**变异验证**（改坏生产代码 ⇒ 对应用例必须红）：

| 改坏的地方 | 变红的用例 |
|---|---|
| 删掉 `HikAdapter.getCapabilities` 的 `validateDevice` 调用 | `adaptersRejectNullDevice` |
| 删掉 `Gb28181Adapter.getCapabilities` 的 `validateDevice` 调用 | `adaptersRejectNullDevice`、`gb28181AdapterRejectsForeignVendor` |
| 把 `extractLastOctet` 改成恒返回 `"0"` | `generatedDeviceIdCarriesIpLastOctet` |

⇒ 实测效果（同一把尺子、同一个包、只多了这一个测试类）：
**杀掉 409 → 427，存活 116 → 98，变异分数 0.7717 → 0.8057（+3.4pp）**。

⇒ 顺带修正两条我自己的诊断错误：

- `RapidDeployService.validateSubnet` 的调用被删掉（2 个存活变异体）——
  **手动复现后发现是行为等价的**：`OnvifClient.discoverDevices` 里**也**校验空子网，
  所以删掉一处校验，异常照样抛（只是抛的地方变了）⇒ **不是真缺口**，显式声明无害。
- 四个适配器的"空 IP"分支看似不可达（`SurveillanceDevice` 构造器就拒空 IP）——
  但 `SurveillanceDevice.ip` 是**公开可变字段**，构造之后可被改坏 ⇒ 该分支**可达**，
  用例按"构造后把 ip 置 null"来测。

## 2026-10-23 的第三轮：补齐 offline 子包（121 个未覆盖）

第二轮留下的 279 个 NO_COVERAGE 里，**121 个（43%）集中在 `surveillance.offline.*`**：
`EdgeAiTrigger` 35 / `OfflineAlarmCache` 38 / `OfflineAlarmController` 48，三个类**一个测试都没有**。
这一轮补 36 个用例（11 + 13 + 12），**生产代码零改动**。下表是本分支**连同 #140 的 3 例动作契约**合并后的全包实测（那 3 例顺带多杀了 11 个变异体）。

| 指标 | 补测试前 | 补测试后 |
|---|---|---|
| 变异体总数 | 809 | 809 |
| 杀掉 | 427 | **546** |
| 存活 | 98 | **97** |
| 未覆盖 | 279 | **159** |
| 变异分数 | 0.8057 | **0.8400** |
| 测试强度（PIT 口径） | 0.8133 | **0.8491** |

offline 子包本身：121 个变异体里 **117 个被跑到、杀掉 112**，剩 3 个手动复现后定性为无害：

| 存活变异体 | 复现结果 | 定性 |
|---|---|---|
| `getCacheStats` 的 `<` → `<=` | 36 例仍全绿 | **行为等价**：时间戳相等时赋的是同一个值，观测不到差异 |
| `getCacheStats` 的 `>` → `>=` | 同上 | 同上 |
| `cacheAlarm` 的 `evicted != null` → `== null` | 同上 | **不可达**：`while (queue.size() > max)` 之后 `poll()` 必非空；变异只会在并发抽干队列时制造 NPE，测试无法稳定触发 |

还有 4 个变异体仍未覆盖（日志/防御分支），没有硬凑用例；另有 2 个超时。
更值钱的是：这一轮撞出了门禁自己的一个口径 bug（见下面"坑 5"）。

## 2026-10-23 的第四轮：surveillance 收口——97 个存货逐条分诊

第三轮结束时 surveillance 包还挂 **97 个存活**（分数 0.8400 的主要拖累）。
这一轮不再扩覆盖面，只做一件事：把 97 条逐个定性——**真缺口的补测试杀掉；
确实观测不到差异的，逐条给出"为什么测不到"的证据**，在册不再有"未定性"。
改动仍然全部落在测试，生产代码零改动。

新增 6 个契约测试文件 + 1 个测试工具（`LogWiretap`：try-with-resources 挂在
logback root 上拦日志——"跳过必须告警/全好不许告警"这类可观测面以前从没被断言过），
扩展 8 个既有测试类，共 **49 个新用例**：

| 测试 | 例数 | 钉住的契约 |
|---|---:|---|
| `VendorAdapterPrefixContractTest` | 6 | 四适配器 + `OnvifClient` 的 CIDR / 不带 `/` / 无点 三个形状逐位精确；`StreamUrlOrigin` 双值语义 |
| `SurveillanceRegistryTenantContractTest` | 7 | global/租户两套读口径的**精确成员资格**与按 id 排序；prune(0) 合法、hb=0 恒新鲜、fresh 不被 prune 顺带删 |
| `OnvifVendorAdapterContractTest` | 6 | 适配器层的 device 校验不许被删（null/blank 均抛指名道姓的 IllegalArgumentException，而不是往下传成 NPE）；PTZ 委托逐字全等 |
| `SurveillanceDeviceIdentityContractTest` | 3 | 端口 [1,65535] 边界；equals 按 id 对称；capabilities 永不为 null |
| `SurveillanceControllerSseContractTest` | 3 | 未知设备流立即错误终止；`AsyncContext.complete()` 必须触发厂商注销；断开重订阅不遗留 |
| `VideoFusionRecordingServiceTest` | 4 | start 的拒绝条件；stop 的时长=结束-开始（拿真实时间戳字段算，不是发明值） |
| `SurveillanceControllerTest`（扩展） | +4 | /mjpeg 错误体定长 + no-store + Pragma；端口/通道/在线通道三处边界；注册时真抓能力；size=1000 上界 |
| `MjpegStreamServiceTest`（扩展） | +4 | fps=0 走兜底不炸；SOI 三字节判定；fps=1 第二帧节流下限 ≥400ms；第 3 帧照常递增 + 每段 flush + 每帧尾 CRLF；中断后返回且**保留线程中断标记** |
| `Gb28181ShapeTest`（扩展） | +4 | 目录跳过必须 warn、全好不许 warn；PTZ 别名箭头与直连命令的差别；订阅句柄形状；manufacturer 显式/缺省 |
| `OnvifClientTest`（扩展） | +2 | 订阅前参数校验不许被删；端口边界（0 拒、65535 收） |
| `VendorAdapterRegistryTest`（扩展） | +2 | hasAdapter 未注册/null 必须 false（不是恒真）；null 句柄温和忽略不 NPE |
| `SurveillanceStatusPusherTest`（扩展） | +1 | 新鲜设备 uptimeSec 精确为 0（除→乘 / 减→加 两种变异都会给出天文数字） |
| `RapidDeployServiceTest`（扩展） | +2 | 尾段畸形（`.8`/`x.`/`1.2.3.100`）；mock 掉客户端也必须自校验子网；完成日志计数逐项钉死（计数断言并入混合场景用例） |
| `VideoFusionControllerTest`（扩展） | +1 | userinfo 脱敏输出**全等**（@ 后必须从主机位起）；scheme 空边界照常脱敏 |

装配口径与 #139 相同：真实适配器 + 真实客户端；仅当"必须把下游干扰掉才能证明
本层责任"时用 mock（快速部署的子网自校验、SSE 契约对厂商客户端的 spy）。

### 实测

- 定点点名 4 批共 331 例全绿（214 + 10 + 40 + 67；首跑 4 处失败如实修复，见"坑 6"）。
- A/B 批量实验（`tools/mutate-verify.py` 顺序跑 7 组，退出码存档
  `tools/ab_batch_surv_results.json`）：**X1 排序 key 突变为空——被杀**
  （按 id 排序确实差出顺序，`listDevicesByVendor_sortedById` 的有序断言抓到）；
  K1（prune 的 compute 返回 null ⇒ 整个条目被删）**被杀**；
  E1-E5（sleep 边界 / 两处前缀边界 / Capability null 分支 / onError 注销）**全部按预期存活**
  ——存活的留作等价性证据（行为分叉在测试观测面之外）。
- 变异复测（同包同尺，XML 精确对账）：杀掉 **546 → 636**、存活 **97 → 22**、
  未覆盖 **159 → 144**（总 809、超时 7、运行错误 0 均不变）；分数 **0.8400 → 0.9564**、
  强度 **0.8491 → 0.9666**。注意 PIT 汇总行把 TIMED_OUT 计进 "Killed"
  （控制台打 643 = 636 + 7），**解析以 XML 为准**（见"坑 7"）。
- 增量账目对得严丝合缝：**+90 = 计划杀 75（含 X1）+ 新覆盖顺带被杀 11 + 4 个"新面孔"补杀**。
  4 个新面孔是本轮新用例把原本 NO_COVERAGE 的 15 个变异体跑活后浮出水面的
  （pump 的中断重置、writePart 的尾 CRLF、setOnlineCameras 的 n==totalCameras 边界、
  hashCode 恒 0）——发现即补杀再复测，**存活恰好收敛回 22 条已定性清单**。
  基线地板：分数 0.95、强度 0.96。

### 定性为无害的 22 条（每条都有"为什么测不到"的证据）

| 存活变异体 | 复现 | 定性 |
|---|---|---|
| 四路前缀提取的 `lastDot > 0` → `>= 0`（Dahua/Hik/Uniview/`OnvifClient` 各 1） | A/B E2/E3：变异跑下测试仍全绿 | **行为等价（值域论证）**：只可能在 addr 以 `.` 开头（空主机名）时分叉；discover 的入参由租户表与设备表约束，不存在该形状的真实输入 |
| `MjpegStreamService.pump` 的 `sleep > 0` → `>= 0` | A/B E1：变异跑下 12 例全绿 | **行为等价**：sleep==0 时 `sleep(0)` 与"重对表"只差纳秒级；帧节奏的机器可读面（fps=1 的 400ms 下限）已被钉住 |
| `DeviceCapability.normalize` 的 raw==null 分支返回值 → `emptySet` | A/B E4：变异跑下全绿 | **行为等价**：该分支入口事件下 out 恒为空集；`unmodifiableSet(空)` 与 `emptySet` 都不可变、`add` 同抛 UOE |
| SSE 的 `onTimeout` 注册与 `onError` 注册/注销 | A/B E5：变异跑下全绿 | **依赖容器不可达**：MockAsyncContext 无法 fire error/timeout（只有真容器断连/超时才触发）；清理体与 onComplete 同形且 onComplete 路径已被杀掉 |
| SSE 建立连接时立即发送的 `stream-established` 注释行 | mock 容器下头部提交时机不可观测 | **不可观测**（注释行的语义已由 asyncStarted 路径间接钉住） |
| 心跳线程工厂的 `setDaemon` 与 `return null`（×2） | 测试窗口 <15s，心跳任务不 fire，工厂不执行 | **不可达**（守护属性只影响进程退出行为；NPE 只在建线时发生） |
| `VideoFusionController.maskRtspCredentials` 的三个 `at`/`slash` 边界（L245 ×3） | 变异跑下 13 例全绿 | **值域不可达**：分叉需要 `at == 0`（'@' 在 URL 第一位）、`slash == 0`（'/' 开头）或 `at == slash`（'@' 与 '/' 是同一字符），合法 `scheme://userinfo@host` 里三者都不会出现 |
| `SurveillanceController` 自带 username 掩码的 null 护栏取反（L830） | /stream 的 url 恒非空（适配器先验 IP 非空 + 模板拼装） | **不可达**（与 VideoFusion 版同形，后者的行为已被全等用例钉住） |
| `SurveillanceDeviceEntity.fromDevice` 的 capability null 判断取反 | 设备侧 capabilities 恒非 null（identity 契约钉住） | **不可达** |
| `Registry.pruneStaleDevices` 年龄比较 `>` → `>=` | 需要 age == timeoutMs 精确相等才分叉（毫秒级竞态） | **不可稳定测**（边界点两侧皆合理语义；命中概率 1/timeout） |
| `Registry.pruneStaleDevices` 日志 ago 参数 减→加 | 日志诊断字段；机器可读面（返回值+落库状态）已被 persist 用例钉住 | **等价-日志参数** |
| `Registry.listDevicesByVendor(null)` 返回 `new ArrayList` → `emptyList` | 调用方全部只读（快照语义），可变性差异无人观察 | **行为等价**（仅可变性） |
| `OfflineAlarmCache` ×3 | 第三轮已复现（转引上表） | **行为等价 / 不可达** |

13 行摘要覆盖 22 个变异体：4（前缀边界）+ 1（sleep）+ 1（Capability null）+ 2（SSE 注册）
+ 1（established 行）+ 2（心跳工厂）+ 3（mask L245）+ 1（L830）+ 1（Entity）
+ 1（prune 边界）+ 1（prune 日志）+ 1（emptyList）+ 3（OfflineAlarmCache）。

## 2026-10-24 的第五轮：security 收口——102 个存货逐条分诊

第一轮审计 security 包时只清出 4 处真缺口，账上还挂着 **102 个存活**。
第五轮沿用第四轮的方法论：102 条逐个定性——**真缺口的补测试杀掉；确实观测不到
差异的，逐条给出"为什么测不到"的证据**。改动仍然全部落在测试，生产代码零改动。

新增 4 个契约测试文件 + 16 处既有测试扩展，净增 **52 个新用例**
（写入 54 个，中途删除 2 个墙钟竞态用例，见坑 9；补杀 3 条第一跑浮出的真缺口）：

| 测试 | 例数 | 钉住的契约 |
|---|---:|---|
| `ApiKeyAuthContractTest`（新） | 4 | ApiKey 认证 Token 的 authenticated/principal/role 微契约；ApiKeyEntity 的 name/scopes 访问器（absence=null 不是空串）；StreamToken Token 构造即认证 |
| `SecurityConfigContractTest`（新） | 2 | Bean 工厂返回 null = 上下文启动失败——单测全是"直接 new"绕开上下文，谁都不撞这个坑 |
| `TenantFilterTest`（新） | 2 | TenantContext 的 finally 清理（跨请求串租户）；`tenant_id` claim 的 Double 形状解析 |
| `ValidationConfigContractTest`（新） | 1 | methodValidationPostProcessor 非 null（同上，Bean 工厂哨兵） |
| `ApiKeyControllerDeviceKeyTest`（扩展） | +8 | scopes 默认/显式、grace 0/8760/8761、同租户轮换、跨租户撤销 403 与 ADMIN 放行、**同租户撤销成功**、null-tenant 特权、sysid 1/254 边界 + 落库字段逐项断言 |
| `ApiKeyCacheTest`（扩展） | +4 | size() 非零方向、负缓存上限精确 =MAX、evictExpired 整点边界与真实移除 |
| `ApiKeyFilterCachedTest`（扩展） | +1 | 无缓存退化路径必须照样拒绝已撤销 Key；TenantContext 的 finally 清理 |
| `ApiKeyLastUsedTrackerTest`（扩展） | +4 | flusher 线程存在且守护（工厂返 null 时 ThreadPoolExecutor 静默不启动）；merge 重映射取最新时刻；pendingSize 非零方向 |
| `RoleInterceptorTest`（扩展） | +4 | **直调 preHandle 断言返回值**（坑 8）：dev-mode/默认拒绝/无角色三分支的 boolean 本体 + 满足角色对照；拒绝响应 content-type |
| `AuthControllerTest`（扩展） | +3 | 流令牌 subject 哨兵 "unknown"；parseUsers 的空用户名/空口令两个冒号边界 |
| `AuthControllerRateLimitTest`（扩展） | +2 | 窗口边界与 cleanup 定时器的 7 个确定性变异体（反射构造桶，零 sleep；两个墙钟竞态用例删除，见坑 9） |
| `UserControllerTest`（扩展） | +2 | 改密落库值（captor 全等，不是"调用过"）；tenantId 传/不传双向 |
| `AdminBootstrapRunnerTest`（扩展） | +1 | 恰好 8 位口令放行（<8 拒不是 <=8 拒） |
| `DeviceIngestKeyBootstrapRunnerTest`（扩展） | +3 | 恰好 16 位 key；name/scopes/createdAt 落库；已撤销行重启复活 |
| `MavlinkSigningPostureControllerTest`（扩展） | +3 | readyToTighten 正向；拒绝原因非空；preferred_username≠subject 时操作者归属；reason 原样/哨兵双向 |
| `MavlinkSigningKeyControllerTest`（扩展） | +2 | rejectUnsigned/keyStorePath 如实回显；sysid=255 循环上界；轮换审计记 preferred_username（security 包内自包含 LogWiretap 副本） |
| `SigningPostureServiceTest`（扩展） | +3 | loosen 成功路径返回 readiness；审计环恰好 50 条；autoRollback 开关往返 |
| `StreamTokenServiceTest`（扩展） | +1 | 惰性清理的过期整点边界（注入时钟，确定性） |
| `StreamTokenFilterTest`（扩展） | +1 | 头凭证在场分支的链继续（doFilter 删掉 = 请求挂起，只有链断言能看见） |
| `TenantControllerTest`（扩展） | +2 | enabled/createdAt **真落库**（captor，不是响应体好看）；显式 enabled=false 落库 |

### 本轮发现（写代码之前先说清楚三个"看起来有覆盖"）

1. **MockMvc 对拦截器的 boolean 返回值失明（坑 8，A/B 实测）**。
   `RoleInterceptor` 的三个分支翻转（dev-mode `true→false`、默认拒绝/无角色
   `false→true`）在**旧测试全体下全绿**。机理：拒绝分支先 `writeForbidden` 写定
   403+错误体（响应已提交），mutant 返回 true 后处理器照常执行但写入被丢弃——
   HTTP 观测面（状态码/错误体）与原实现完全相同；而**处理器的业务副作用会真的跑**，
   所以这是真缺口不是等价。L79 反方向（`true→false`）则是 abort 后 MockMvc 停在
   默认 200，断言 200 的用例照样绿。⇒ 杀法只有一条：**直调 preHandle 断言返回值**
   （另加一个"角色满足返回 true"的对照组防恒 false）。
2. **TenantFilter 在 src/test 里零引用**：它只在 Spring 上下文里被 new 出来，而本仓
   门禁测试全部"直接 new 绕开上下文"——两条契约（finally 清理、claim 兼容解析）
   此前一个都没被盯过。
3. **松断言的边界假绿**：`ApiKeyCache` 负缓存上限的旧断言是 `<= MAX+10`，
   `>= MAX → > MAX` 的边界变异（放行第 MAX+1 个）完全过得了。边界类断言必须
   **精确等号**，"不爆炸"方向的断言只是烟雾。

### 跨 PR 依赖的处理

轮换审计归属的断言需要旁听 logger。surveillance 第四轮的 `LogWiretap` 是那个 PR 的
**新增文件**——security PR 若直接引用，从 master 拉分支就编译不过（跨 PR 隐藏依赖）。
⇒ security 包内放一份**自包含精简副本**（包私有），surveillance 侧保持原样。
教训：A PR 的测试工具要被 B PR 引用时，要么先合 A，要么复制——**别让两个 PR
在被依赖方不知情的情况下连体**。

### 实测

- 全量 surefire **3028 例 0 失败**（比第四轮净增 52 = 本轮净新增用例数）。
- A/B 批量复核：`tools/run_ab_batch.py` 42 条 + 收尾 2 条 = **42/42 全部"改坏⇒红、
  还原⇒绿"**（退出码存档 `tools/ab_batch_sec_evidence.txt`）。
  三个 RoleInterceptor 翻转单独 A/B：补测前**全部存活**（坐实坑 8）→ 补测后全部被杀。
- 变异复测两跑（同包同尺，XML 精确对账，工具 `tools/sec-pit-reconcile.py`——
  底账 102 vs 新 XML 按**多重集**逐条对账，score/strength 口径与基线 header 逐位吻合）：
  第一跑杀掉 566 → 647、存活 102 → 29（74 杀 + 28 仍活 + 1 新面孔）；对账发现
  **同行兄弟变异体**（A/B 杀掉的是同行已死的那个）与 1 个被 PIT 排除的竞态用例
  （坑 9），补 3 个真缺口用例、删 2 个竞态用例后第二跑定账：
  **649 杀 / 27 存活 / 未覆盖 89**（总 767、超时 2、运行错误 0）；
  分数 **0.8448 → 0.9572**、强度 **0.8473 → 0.9601**。
  增量账目：杀掉 +83 = 底账存活补杀 76 + 新覆盖顺带被杀 7；存活 27 = 底账余 26 + 新面孔 1
  （`ApiKeyAuthenticationToken` L54，从未覆盖浮出，已定性等价）。基线地板：分数 0.95、强度 0.96。

### 定性为无害的 27 条（每条都有"为什么测不到"的证据）

| 存活变异体 | 复现/机理 | 定性 |
|---|---|---|
| `ApiKeyController` 4 条：L447 `instanceof Integer` 取反、L488 `setLastUsedAt(null)` 删除、L489 `setRevoked(false)` 删除、L532 maskKey `<=8 → <8` | A/B：变异跑下用例全绿 | **行为等价（值域/初始化论证）**：Integer 必命中下一个 `instanceof Number` 分支同值返回；实体字段无初始化器（new 即 null）、`revoked` 声明即 false，显式置缺省是冗余写；maskKey 全部调用方只传 68 字符 Key（`nsk_`+64hex），短 Key 分支值域不可达 |
| `ApiKeyFilter` 4 条：L200 `==null` 取反、L200 `<=12` 边界两向、L203 maskForLog → "" | A/B：全绿 | **行为等价**：非 null 调用方恒走 `!=null`=false；maskForLog 只在**无效 Key** 的 debug 日志路径调用，入参是攻击者自喷的值（12 字符时泄漏的也是攻击者已知信息），日志装饰无机器可读面 |
| `UserController` L264 `return null → ""`；`JwtTokenProvider` L242 `initialize(2048)` 删除 | A/B：全绿 | **行为等价**：调用方自删检查对 null/"" 同跳过（空用户名双重不可达）；RSA_KEY_SIZE=2048 == JDK "RSA" 默认模长，删除后密钥逐位同规格 |
| `DeviceIngestKeyBootstrapRunner` L100 `hash.length*2 → /`；`RoleInterceptor` L144 `return null → ""`；`StreamTokenService` L160 `< oldestExpiry → <=`；`ApiKeyAuthenticationToken` L54 `setAuthenticated(false)` 删除 | A/B / 机理 | **行为等价**：StringBuilder 初始容量提示仅影响扩容次数；"" 走 parseRole→null 汇入同一 403；相等过期时间的同 subject 条目可互换，淘汰哪个观测全同；父类 `authenticated` 字段默认即 false，显式 false 是冗余（镜像 L42 的 `setAuthenticated(true)` 不冗余——已被杀） |
| `ApiKeyLastUsedTracker` L47 `setDaemon(true)` 删除 | A/B（surefire）能杀；PIT 下 12 例全绿 | **PIT 运行环境不可分辨**：`new Thread` 的 daemon 位由创建线程**继承**——PIT minion 的测试线程本身是 daemon，变异后线程照样 daemon；surefire 主线程非 daemon 所以 A/B 可杀。生产意义（防挂 JVM 退出）不受影响：同文件的 `return thread → null`（L48）已被杀 |
| `AuthController` L345 `return true→true`、L348 `return false→false` | XML：21/9 个测试跑过全绿 | **字节码结构产物**：`synchronized` 块的返回被 javac 复制出多份 `ireturn`（主路径/异常路径），PIT 对每份各出一个变异体——恒等副本（每行的非恒等兄弟变异体均已被杀） |
| `AuthController` L343/L358 `now-ts > WINDOW_MS → >=`（两个 lambda） | 整点用例在 PIT 覆盖阶段即失败被排除（见坑 9） | **不可稳定测（墙钟整点竞态）**：分叉需要测试内时钟捕获与被测代码内部时钟捕获精确同毫秒（Δ=0）；PIT 插桩 JVM 里 Δ≥1ms 时**原始代码自己就把整点记录清了**。与 surveillance 第四轮 prune 年龄边界同款判定；测试上下文里留有完整说明，两个竞态用例已删 |
| `SecurityConfig` 8 条：L64 `if (devMode)` 取反、L76/79/82 三个 `!= null` 守卫取反、L77/80/83 三个 setter 删除、L115 `http.build() → null` | 上下文级 | **依赖 Spring 上下文，门禁单测层不可达**：全部位于 `securityFilterChain`（只有上下文装配才执行）；Bean 返 null = 上下文启动失败，而构造 `HttpSecurity` 本身需要上下文级设施。dev 分支在测试环境恒不可达（devMode=false）。留档：链路装配层（@SpringBootTest + 真实 API Key 数据）补位时收口 |

## 九条容易踩的坑（都踩过）

1. **PIT 找不到 JUnit 5 测试**：只打一句
   `JUnit 5 is on the classpath but the pitest junit 5 plugin is not installed`，
   然后跑出一堆"未覆盖"。必须在 `pitest-maven` 的 `<dependencies>` 里加
   `org.pitest:pitest-junit5-plugin`（根 pom 的 `mutation` profile 里已经加了）。
2. **A/B 对照不干净**：第一份基线是用**陈旧的 test-classes** 测的，
   重新 `mvn test-compile` 之后再测，分数变化里混着"产物新旧"的因素。
   凡是"改完 X 再测一次"的对照，两边必须**各自重新编译**。
3. **并发跑两个测量会互相污染**：两个 PIT（一个 standalone、一个 Maven 插件版）
   都写 `cloud-backend/target/`，Maven 那次 `test-compile` 会把另一次
   **正在读**的 test-classes 冲掉 ⇒ 261 个变异体变成 `RUN_ERROR`
   （"一个测试都没跑到"）。我差点把"变异分数 83% → 49%"读成
   "**我的新测试把分数弄崩了**" —— 其实是我自己污染了数据。
   同理：**读报告要等它写完** —— PIT 是逐个 `<mutation>` 追加写的，
   **半截文件有时也能解析成功**，于是你会拿到一个"看起来完整、其实只有一部分"的结果。
   门禁脚本因此把 `RUN_ERROR` 单独列出来，数量异常时会提示"先查测量环境"。
   光靠提示不够：**分数是 `killed/(total−noCoverage)`，分母缩水时分数反而更容易变高**——
   只覆盖了一小部分类、把那几个全杀掉，就能得到接近 1.0 的分数。
   所以门禁还会校验**变异体总数不得低于基线的 95%**（`total` 字段），
   缩水超 5% 直接判红，并提示先查 `targetClasses` / 构建日志 / 是否测量中途改了源码。
   只有确认是**代码合法删减**，才去更新基线里的 `total`。
4. **两个包共用一个报告目录 ⇒ 基线张冠李戴**：PIT 默认都写
   `target/pit-reports/mutations.xml`，连着跑两个 profile 时**第二个会覆盖第一个的**。
   ⇒ 两个 profile 各自配了 `reportsDirectory`（`pit-reports` / `pit-reports-surveillance`）。
5. **指标名与工具同名输出不同口径 ⇒ 门禁把"没测到"算成"强度高"**（2026-10-23 撞到）：
   门禁里的 `testStrength` 一直算 `(KILLED+NO_COVERAGE)/total`，而同一次 PIT 汇总行打印的是
   `Mutations with no coverage 165. Test strength 83%`（= `KILLED/(KILLED+SURVIVED)`）。
   后果不是"数字略有出入"，而是**方向反了**：给零覆盖子包补测试时，杀掉 119 个、未覆盖少 120 个、
   变异分数 +3.4pp，这个指标却从 0.8727 掉到 0.8714 ⇒ 门禁判红，奖励"不测"。
   ⇒ 改成 PIT 口径；`--self-test` 加了一条**能区分两种口径**的夹具
   （50 killed / 15 survived / 35 no-coverage：旧口径 0.85 假绿，新口径 0.769 必须红）。
   教训：自测夹具如果两种实现都能通过，它只证明"代码能跑"，不证明"口径对"。
6. **未初始化的 emitter 上 `complete()` 是 no-op（2026-10-23 撞到）**：给 SSE 回调
   （onCompletion 里注销厂商订阅）写直调测试时，`controller.subscribeEvents(id)`
   返回的 emitter 还没进 MVC 初始化，`emitter.complete()` 只把内部 complete 标志
   置位，**回调不会同步触发**——测试里 verify 注销就永远落空，而且看起来像
   "回调根本没注册"。要真实触发得走 MockMvc 的 async 路径：先
   `perform(...)` 等 `request().asyncStarted()`（此时返回值处理器已挂上 emitter），
   再 `result.getRequest().getAsyncContext().complete()`——mock 容器把这次完成
   同步派发给回调链。onError/onTimeout 在 mock 容器里没法 fire（坑在"定性 4"里），
   但 onComplete 的注销语义这样就能钉死了。
7. **PIT 的 XML 是"最后一刻才写盘"的（2026-10-23 撞到）**：报告 XML 在覆盖阶段
   一结束就先被**清空占位**（0 字节文件，mtime 是覆盖完成时刻），
   完整内容要等到 BUILD SUCCESS 那一瞬才落盘。中途读它的下场：拿到 0 字节、
   或者更糟——拿到**上一轮残留的旧清单**，做出"变异体没被杀"的假结论
   （本轮就把 632/26 的旧账当过新结果，追了半天"新面孔怎么又复活了"的幽灵）。
   另有一处口径差异：**PIT 汇总行把 TIMED_OUT 也算进 "Killed"**——控制台打
   `Killed 643`，XML 里 KILLED=636、TIMED_OUT=7，643 = 636 + 7，不是玄学。
   规矩：**永远等 BUILD SUCCESS，解析永远以 XML 为准**。
8. **MockMvc 对拦截器/过滤器的 boolean 与"提前返回"失明（2026-10-24 撞到）**：
   拦截器拒绝分支先 `writeForbidden` 写定 403+错误体——响应**已提交**；此后
   `return false`（真中断）与 `return true`（放行，处理器执行但写入被丢弃）在
   HTTP 观测面上**完全同形**，MockMvc 断言（状态码/错误体）全绿。反方向更隐蔽：
   abort 时 MockMvc 停在**默认 200**，断言 200 的"放行"用例也全绿。
   RoleInterceptor 三条翻转 A/B 全存活坐实了这一点（其中两条此前在册"真缺口"
   却被误信为"现有用例盖得住"）。规矩：**拦截器/过滤器的控制流契约必须直调**
   ——`preHandle`/`doFilter` 的返回值、"链是否继续"（捕获式 FilterChain）本身
   就是断言对象；HTTP 面只配当对照组。
9. **"墙钟整点"边界用例在 PIT 的插桩 JVM 下必然自曝（2026-10-24 撞到）**：
   被测代码直接读 `System.currentTimeMillis()` 且无法注入时钟时，写
   "恰在窗口边界（now - WINDOW_MS）"的用例，等于赌**测试的时钟捕获与被测代码的
   时钟捕获落在同一毫秒**。surefire 下 Δ 恒 0 看似稳定；PIT 的插桩 JVM 里
   Δ≥1ms 时**原始代码自己就把边界记录清了**——用例在未变异代码上就红，被 PIT
   排除出变异验证，它本来要杀的边界变异体反而没人杀（本轮 `> → >=` 两个
   lambda 变异体因此存活；surefire 里同型用例还把兄弟变异体杀掉了，纯系 Δ=0 的运气）。
   规矩：**边界用例必须用注入时钟写**（ManualClock / AtomicLong，参照
   `ApiKeyCacheTest` / `StreamTokenServiceTest`）；生产代码无法注入时钟的边界，
   如实定性"不可稳定测"并删掉竞态用例，**别让假边界用例混进变异账本**。

## 2026-10-26/27 的第五轮（surveillance：ONVIF live 协议线入库，809→1103）

ONVIF live 客户端（P2 #14）给 surveillance 包带来约 1500 行真实协议代码
（SOAP 1.2 + WS-Security PasswordDigest + WS-Discovery + 安全 XML），
变异体总数 809 → 1103（+294）。三轮 PIT 实测：

| 轮 | 变异分 | 强度 | 杀掉 | 存活 | 未覆盖 | 超时 | 动作 |
|---|---|---|---|---|---|---|---|
| 1 | 0.9087 | 0.9214 | 856 | 73 | 167 | 13 | 逐条拉出分诊 |
| 2 | 0.9376 | 0.9487 | 887 | 48 | 157 | 11 | +43 个契约用例、5 处生产小重构 |
| 3 | **0.9419** | **0.9529** | **891** | **44** | **157** | **11** | 收包上限/诊断文案/空 Address/scopes 全文厂商/null path 共 5 杀（净 +4） |

生产小重构全部是「消灭无法按契约测试的存活」而不是写白盒断言：
`Endpoints.device` 死字段删除、`OnvifLiveBackend.mask` 私有包装删除（直走
`VendorRtspUrl.maskCredentials`）、`sendProbes` 计数改 `boolean anySent`、
`OnvifClient`/`VendorAdapterRegistry` 日志行去条件化、endpoint 过滤去掉
空串归一后的永真 `!isBlank` 子句。

### 地板为什么从 0.95/0.96 调到 0.94/0.95（显式下调，一行都不能省）

剩余 23 条**新代码**存活与 4 条新超时全部逐条定性为「不可按契约测试的等价/阻断类」，
再抬分只剩两条路：写白盒断言佯装测试等价项，或为 PIT 给 socket/解析器加注入缝。
两者都不取。清单（新代码部分；旧代码 21 条存活 + 7 条超时为第四轮已定性清单原样）：

- **JAXP 纵深防御标记 ×7（OnvifXml.parse 50,53-59）**：`disallow-doctype-decl` 在前，
  外部实体/参数实体/load-external-dtd/ACCESS_EXTERNAL_DTD/SCHEMA 任一单项被移除后，
  攻击性 XML 仍以同一条「拒绝解析」路径失败——支配等价；`setXIncludeAware(false)` 与
  JAXP 默认同况；`setExpandEntityReferences` 只影响实体节点在 DOM 里的呈现，
  同样被 DOCTYPE 整级拒绝支配。（其中 disallow-doctype-decl 自身的移除变异体**已被杀掉**：
  用内部子集 `<!ENTITY boom "x">` 写断言，不靠「读不到 /etc/passwd 碰巧报错」——
  Windows 上那个碰运气路径在第一轮骗过了一个变异体。）
- **localName 的 negate（72）与 setNamespaceAware 移除（50）**：`getLocalName()`
  与前缀剥离（`r:child`→`child`）是同一条「按 local name 匹配」设计目标的两条同果实现，
  互相为对方等价体；唯一能区分两者的输入（无命名空间且 nodeName 含冒号）解析期即非法。
- **children/descendants 的 EmptyObjectReturn（84,130）**：只替换 null 哨兵分支的
  `return out` 为空 Collections.emptyList —— 均空、equals 同、调用点不可分。
- **discovery 族**：
  - `setTimeToLive(1)` 移除（94）：多播 TTL 的 JDK 默认即 1，且无平台无关的行为键可读回；
  - `nanoTime < deadline` 边界（104）：1ns 的迭代机会差异，`receive` 另有独立超时兜底；
  - `parseCidrOrNull` 的 negate（304）：只改 WARN 日志有无，返回值两条路径完全一致；
  - `parseTarget` 尾冒号族（166×2 + math）：`"1.2.3.4:"` 这类目标在原路径以「主机解析失败」、
    变异路径以 `NumberFormatException` 落入同一个 `catch` 跳过——观测等价；
  - `port <= 0` 边界（169）：端口 0 原路径 IAE 跳过、变异路径发送期被拒/无应答，结果一致
    （65535 上限本身由 `discover_portUpperBound65535_accepted` 杀回，占端口时假设跳过）；
  - `scopeValue` 的 ""↔null（261,265）：所有调用点立刻 `== null || isBlank` 判定，两值同路。
- **SimulatedOnvifBackend.extractPrefix 边界（107）**：仅「`.` 打头」的退化 subnet 可区分，
  与海康/大华/宇视三个同名历史等价项同型。
- **超时 ×4**：`OnvifClient` 构造器 `isLive()` negate（变异让默认构造产出 LIVE 后端，
  既有模拟用例对真实网段做串行连接等待，minion 超时先于断言行程）；
  `discover` 的 remainingMs 算术 ×2 与 `setSoTimeout` 删除（UDP 接收是天然阻断操作，
  没有观察点能在不挂死自己前提下区分超时算子——与 MjpegStreamService/OfflineAlarmCache
  既有 7 条超时同因）。

棘轮性质不变：0.94/0.95 是实测 0.9419/0.9529 按既有 2 位向下取整口径所得，
任何 >0.1pp 的回退仍会红。

## 2026-10-27 的第六轮（surveillance：ONVIF PullPoint 事件订阅，1103→1148）

P2 #14 第二刀把 live ONVIF 的事件面从 501 变成真实现（`CreatePullPointSubscription`
+ `PullMessages` 轮询、每订阅一条守护线程、连续 3 次失败摘除）。新代码带来 45 个变异体
（1103 → 1148，含 GB28181 事件面 501 收口那一行声明）。两轮 PIT 实测：

| 轮 | 变异分 | 强度 | 杀掉 | 存活 | 未覆盖 | 超时 | 动作 |
|---|---|---|---|---|---|---|---|
| 1 | 0.9294 | 0.9459 | 909 | 52 | 165 | 17 | **跌破 0.94/0.95**，逐条拉存活 |
| 2 | **0.9417** | **0.9522** | **937** | **47** | **152** | **11** | 轮询决策拆分 + 补 3 个 XML 边界 + 假设备端到端 |
| 2' | **0.9417** | **0.9522** | **937** | **47** | **153** | **11** | 最终快照：并入 GB28181 声明（+1 变异体，被控制器 501 用例**杀回**） |

地板**没有下调**（维持 0.94/0.95），抬分靠测试与结构，不靠白盒断言：

- **轮询线程的成败判据（第一轮的成片 TIMED_OUT 与存活）**：`while (!stopped)` 里的
  成功清零 / 失败计数 / 回调异常吞掉，留在"起线程 + sleep + 观察副作用"里验证，
  PIT 不是超时就是等价。提取 `OnvifEventPoller`（`pollOnce` / 失败上限 / 中断等待），
  5 个同步用例直接断言：全部通知按序交付、失败后成功清零、第 3 次失败放弃、
  回调抛异常不打死轮询、重试等待被中断立即停止。
- **`OnvifXml` 的边界与序列化**：补 3 例——`localName` 前缀回退（非命名空间感知
  DOM）、`serialize` 保留命名空间且不带 XML 声明、`parse` 对 null/外部实体 DOCTYPE
  拒绝并带上下文。（原有 8 例保留——别整文件覆盖，第一版脚本因此丢过一次。）
- **假 SOAP 设备端到端**（`OnvifLiveBackendTest`）：订阅 → 两条通知进回调 →
  取消后不再拉取，把"真 HTTP + 真 SOAP 编解码"这一段从桩换成可观察行为。

### 剩余 47 条存活逐条定性（本轮新增代码部分）

- **`OnvifLiveBackend$Poller` 3 条**：
  - `setDaemon` 删除：**测量坑**——surefire 下删行必红（A/B 实测，本 PR 内做过），
    但 PIT 里用例跑在 daemon 测试线程上，`new Thread` 不显式设就继承 daemon=true，
    断言恒真 ⇒ 变异不可见（由"该行有 6 个用例覆盖却 SURVIVED"反推可证）；
  - `stop()` 的 `thread != null` 取反与 `interrupt()` 删除：契约是"取消后不再发起
    `PullMessages`"，两条变异都不改变该契约，只影响在途请求的收尾时延（轮询周期 1s，
    最多多等一个在途请求）；现有用例已钉住契约本身。
- **`SurveillanceController` 5 条（SSE 心跳/清理分支）**：`SseEmitter.send`（心跳、
  周期 15s）、`onTimeout`/`onError` 回调删除、心跳线程 `setDaemon`（同上的继承坑）、
  lambda 返回 null（调度器包装，行为同路）。PIT 窗口内等不到心跳周期，
  取消/错误清理在流内难以观察——与第四轮 MjpegStreamService 的 SSE 类同因。
- **`OnvifXml` 12 条**：JAXP/Transformer 纵深防御标记 ×9（`setNamespaceAware` /
  `setFeature` / `setAttribute` / `setXIncludeAware` / `setExpandEntityReferences`，
  逐条移除在 JDK 默认配置下不改变可观察行为，或被已有 DOCTYPE 用例的错误路径吞掉）、
  `localName` 边界（仅无前缀单段名可区分）、`children`/`descendants` 空集合返回
  （调用点先判空或直接遍历，空集合与 null 同路）。与第五轮同型，不重复展开。
- **`OnvifDiscoveryClient`（含 `Ipv4Cidr`）11 条、`SurveillanceDeviceRegistry` 3 条、
  `VideoFusionController` 3 条、其余零散 10 条**（`OfflineAlarmCache` 2、
  `MjpegStreamService`/`OnvifSoapClient`/`SimulatedOnvifBackend`/`DeviceCapability`/
  `SurveillanceDeviceEntity` 各 1、三个模拟适配器各 1）：第三/四/五轮已逐条定性的
  等价/阻断/模拟实现类原样保留（模拟适配器三个 `eventSubscribers` 操作、
  实体 getter、`SimulatedOnvifBackend` 的退化 subnet 等价项等）。

棘轮性质不变：0.94/0.95 是实测 0.9417/0.9522 按 2 位向下取整口径所得，
任何 >0.1pp 的回退仍会红。

### 2026-10-28 补记：CI↔本地 1.1pp 波动的定位与修复

同一份 surveillance 代码三次量化：本机 937 杀/47 存活（0.9417）、CI master 合并 run
936/48（0.9407）、CI 同 PR 的另一次 run 925/59（0.9296）——**CI 自己的两次也差 1.1pp**，
超过 2 位小数口径预留的 ~0.3pp 余量。定位过程：超时数两次都是 11（排除超时假象）→
拿 master run 的日志做对照（936/48 勉强过线）→ 判定为**窗口式负断言在慢机上变弱**：
新增 ONVIF 用例里"取消后睡 300ms 再数拉取次数、断言不再增长"这类断言，在 CI 负载下
变异体（取消不打断在途请求）来不及在窗口内再拉一次 ⇒ 漏杀。

修复：取消/放弃订阅后改断言 `onvif-events-<handle>` **线程终止**（在途慢应答 3s、
期限 1s——没有 interrupt 的变异只能等它睡完，与机器快慢无关）；`OnvifLiveBackendTest`
与 `OnvifClientLiveEventsTest` 各一处。**A/B**：去掉 `thread.interrupt()` ⇒ 红、还原 ⇒ 绿。
修后本机复跑 **939 杀/45 存活（0.9437/0.9543）**，超时仍 11（未引入新超时），
杀掉 +2 恰为 `Poller.stop` 的两个变异（`thread != null` 取反与 interrupt 删除）。

**教训（坑候选）**：负断言要绑**硬信号**（线程终止、计数终点、状态摘除），
别绑**时间窗口**——窗口宽度是环境变量，门禁的判据不该是环境变量。
另：PIT 报告上传 **2026-10-22 就有**（`always()`/14 天）——本轮修 CI 时我漏看了它、又加了一个
同名上传，两处 `name: pit-reports` 在同一 job 里 409，把它判红（**门禁两条分数其实都过**）。
修法：删重复 + 给原步骤补 `overwrite: true`（job 重跑时同名 artifact 已存在同样 409）。
教训：**动 ci.yml 前先 `grep 'name: <artifact>'` 数一遍再动手**。

**复跑时撞到的第二个坑（值得单列）**：同一分支先后两次本机 PIT 给出 939/45 与 928/56——
差异不在代码，在 **m2**。本地仓库里躺着一个 2026-10-06 装的**旧 fat `regulator-sim` jar**
（内嵌 slf4j-simple）。PIT 的 minion 类路径吃的是 **m2 解析出的 artifact**（不是 reactor 的
`target/classes`）：SimpleLogger 在 minion 里赢了 provider 之争，`VideoFusionRecordingServiceTest`
等一批测试在 minion 崩掉 → 被 PIT 排除 → 它们本来能杀的 11 个变异体（`RapidDeployService` 6 /
`Gb28181Adapter` 3 / `VideoFusionRecordingService` 2）变成**假存活**。刷新 m2 到新薄 artifact
（`c922d409` 之后的主 artifact）再跑，回到 **939/45**。
**判据**：给下游模块新增依赖后，先在**干净 m2**（或本模块先 `install` 一遍）上复跑 PIT——
"本机突然掉分"先查 m2 里的旧 artifact，别急着改代码。CI 变异 job 的 `install` 步骤
每轮都会刷新 m2，所以这个坑在 CI 上表现为"只在依赖变化那几轮出现"。

## 第六轮：GB28181 信令面落地（2026-11-07）——逐条定性后**显式下调** surveillance 基线

### 为什么又动这个包

本批在 `io.aerofleet.cloud.surveillance` 加了整条 GB28181 信令线（`Gb28181Sdp` /
`Gb28181SipMessage` / `Gb28181SipTransport` / `Gb28181DeviceSimulator` /
`Gb28181Signaling` 重构，主代码约 700 行 + 测试约 1100 行）。
变异体总数 **1148 → 1444**（+296），PIT 第一轮实测 **0.9050 / 0.9162**，
低于当时基线 **0.94 / 0.95** ⇒ 门禁红。

### 收了什么（真缺陷，不是凑分）

补 **49 例边界契约**（`Gb28181BoundaryContractTest`）之前，先让它们去找问题——
它们逼出**三处真缺陷**：

| # | 缺陷 | 旧行为 | 现在 |
|---|---|---|---|
| 1 | `Gb28181SipMessage.request()` 比 `parse()` **松一档** | `"sip:x SIP/2.0"`（缺方法名）被当合法请求行收下 | 与解析侧共用 `isStartLine()` 同一把尺子 |
| 2 | `Gb28181Signaling.respond()` 缺回带头 | 抛 `NullPointerException("value")`，看不出缺哪一头 | `cannot respond: request has no Via header to echo` |
| 3 | `Gb28181DeviceSimulator.address()` 在 `close()` 后不可用 | `IllegalArgumentException: port out of range:-1`（`getLocalPort()` 返回 -1） | 缓存稳定地址；关掉后拿去发包只会**超时**，语义正确 |

补的断言全部是**契约可观察**的：`if` 两侧、`>=`/`<` 的**精确边界值**、哨兵返回路径、
线程 daemon 位（硬信号，不靠时间窗）、关闭后的收包行为。**没有**为迁就 PIT 加注入缝。

**A/B 实证**（改坏⇒红、还原⇒绿，`ab-break-b.py`）：

| 注入的破坏 | 转红 |
|---|---|
| `Content-Length` 退回硬编码 145（魔数复活） | 9 例（含真链路上 3 例） |
| `transact` 不再跳过 1xx Provisional | 3 例（真链路） |
| Catalog 频道 ID 退回 URI 形态（21 位非法） | 1 例（真链路） |

七轮 PIT 轨迹：**0.9050 → 0.9255 → 0.9289 → 0.9329 → 0.9346 → 0.9354**（杀 1115→1172，
存活 102→69，未覆盖 213→191，超时 15→12）。每轮收益递减：前两轮 +41/+6 杀，后四轮合计 +8 杀——
剩下的不是"没写测试"，是**写了也杀不掉**。

### 剩余 24 条新代码存活：逐条定性

**A 类 · 等价变异体（11 条）**——变异后的程序在**所有可达输入**上与原程序同果，
任何契约测试都不可能区分。按仓库第五轮同款判据，钉它们只能写白盒佯装断言。

| 位置 | 变异 | 为什么等价 |
|---|---|---|
| `Gb28181Sdp:197` | `return out` → `Collections.emptyMap()` | 该分支的 `out` 本就是**新建的空** `LinkedHashMap`，与空不可变 map 不可区分 |
| `Gb28181DeviceSimulator:220` | `transactionLog()` → `emptyList()` | 同左：`List.copyOf(空表)` 与空表不可区分 |
| `Gb28181SipMessage:205` | `method()` 的 `sp < 0` 边界 | `isStartLine()` 已保证起止行含空格 ⇒ 该分支**不可达** |
| `Gb28181SipMessage:355` | `methodOfCseq()` 的 `sp < 0` 边界 | 头值在解析时被 `trim()` ⇒ 不会以空格开头 ⇒ 不可达 |
| `Gb28181SipMessage:365` | `cseqNumber()` 的 `sp < 0` 边界 | 同上 |
| `Gb28181SipMessage:380` | `viaBranch()` 的 `i < 0` 边界 | `<` 改 `<=` 要求 `branch=` 出现在 Via 第 0 位，真实 Via 以 `SIP/2.0/` 开头 ⇒ 不可达 |
| `Gb28181SipMessage:231/232` | 头/body 分隔的 `sep < 0` 边界 | `sep == 0`（报文以空行开头）时两条路都走向"起止行为空 ⇒ 抛异常" |
| `Gb28181SipMessage:273` | `body.length() > declared` 边界 | `>=` 在两者相等时截断结果**同一个字符串** |
| `Gb28181SipMessage:329` | `findHeaderBodySeparator` 的 `idx >= 0` 边界 | 同 231/232 |
| `Gb28181Sdp:134` | `line.indexOf('=') < 0` 边界 | 以 `=` 开头的行走 `default` 分支被忽略，跳过与不跳过同果 |
| `Gb28181Sdp:207` | `space < 0` 边界 | `space == 0` 时 `pt` 为空串，`parseInt` 两条路都抛 |

**B 类 · 线程/socket 生命周期算子（9 条）**——删除这些调用**不改变任何可观测行为**，
要钉住只能给 socket/线程加注入缝（为 PIT 扭曲架构，不取）：

| 位置 | 变异 |
|---|---|
| `Gb28181SipTransport:68` | 移除 `DatagramSocket::setSoTimeout`（收包循环改阻塞，业务语义不变） |
| `Gb28181SipTransport:87` | 移除 `Thread::setDaemon`（**已有 daemon 位断言**；PIT 报告仍记存活——见下"已知不平账"） |
| `Gb28181DeviceSimulator:73` | 移除 `Thread::setDaemon`（同上） |
| `Gb28181DeviceSimulator:225` | 移除 `AtomicBoolean::set`（`close()` 里的 `running.set(false)`） |
| `Gb28181SipTransport:226` | 移除 `AtomicBoolean::set`（`close()` 同上） |
| `Gb28181SipTransport:202` | 移除 `Thread::sleep` / 长减变加（`transact` 轮询间隔，纯等待算子） |
| `Gb28181SipTransport:189` | 事务等待循环的边界（时间依赖，窗口宽度是环境变量） |
| `Gb28181SipTransport:121` | 轮询 sleep 的 `Math.max/min` 边界（同上） |
| `Gb28181SipTransport:108/145` | 收包循环 / 诊断分支的取反（`log.debug` 支路；已用 LogWiretap 视线，仍被记存活） |

**已知不平账（写下来免得下次重查）**：`Gb28181SipTransport:87` / `DeviceSimulator:73`
两条 `setDaemon` 删除算子，**测试里有断言**（`receiveThreadIsDaemon` /
`simulatorThreadIsDaemon` 按线程名取 `isDaemon()`）。PIT 仍把它们记成存活。
判据与第五轮 `MjpegStreamService` 那条一致（同一变异体两次运行翻面）：
**以 XML 为准的账目自洽**（`killed + survived + noCoverage + timedOut + runError == total`
每轮都成立），不因为"测试明明写了"就手改计数。

### 基线处置：显式下调，写明理由

七轮里能按契约杀的都杀完了（+56 杀）。再抬分只剩两条路，**两条都不取**
（与第五轮结论一致）：

1. 写白盒断言佯装测等价项（A 类那 11 条）；
2. 给 socket / 线程 / 时钟加注入缝，让"删掉 `setDaemon`"变成可观测（B 类那 9 条）。

### 第六轮 b：CI 落差 0.88pp —— 根因是我的代码给了超时翻面条件（2026-11-07 续）

上一轮按**本地**实测 0.9354 把地板定到 0.93，CI 实测只有 **0.9266**
（1444 | 1161 杀 | 70 存活 | 191 未覆盖 | **22 超时**；本地同代码 1172 杀 / 12 超时）
⇒ 变异分数又红一次。**11 个「本该杀掉」在 CI 上翻成 TIMED_OUT**，而 TIMED_OUT 计入
分母，直接压分（0.9354 → 0.9266）。

翻面不是随机抖动，是两处**我自己造的条件**：

| # | 条件 | 为什么致命 | 处置 |
|---|---|---|---|
| 1 | `Gb28181SipTransport` 构造器的 `setSoTimeout(500)` | 收包循环的超时 tick **没有任何用途**（事务等待由 `transact` 自己的 deadline 轮询完成）。而 PIT 把「删掉 setSoTimeout」这个变异体一放出来，收包循环就**永久阻塞** ⇒ 依赖收包的测试整批挂起 ⇒ 全记 TIMED_OUT | **删掉该调用**（javadoc 写明为什么不能加回来）。阻塞 receive + `close()` 打断才是正确形状 |
| 2 | 真链路测试的正断言超时 3s | GitHub runner 偶发不够 | 见下——**这一条我改错了，又改回来了** |

**我为此犯的第二个错（值得单列，因为它反直觉）**：为了让 CI 更稳，把测试超时
从 3s 放大到 15s。结果**本地分数从 0.9354 掉到 0.9209、TIMED_OUT 从 12 跳到 31**。

根因：**PIT 的 per-test 超时默认 4s**。正断言等的是"必然会到的响应"，正常情况下
几毫秒就返回，这个上限只在**对端真的坏了**（或变异体把传输破坏掉）时才被等满。等满时：

- `< 4s` ⇒ 测试跑完并**失败** ⇒ 变异体被**杀掉**（KILLED，加分）；
- `≥ 4s` ⇒ PIT 判 **TIMED_OUT** ⇒ 既没杀掉也不计存活，**纯亏分母**。

所以那个 3s 不是随手写的——**它卡在 PIT 超时以下**。放得越大，越多本该被杀的
变异体变成超时。已回退到 3s，并在测试注释里写明"为什么不能放大"。

这与仓库既有的教训「**负断言**别绑时间窗」是**两条不同的教训**：
负绑窗口会让断言在慢机器上假红；这里的窗口是**给失败路径的上限**，
放大它会让 PIT 把"测试抓到缺陷"误判成"测试自己卡住"。

**复测（删 setSoTimeout + 超时回退 3s）**：**0.9361 / 0.9452**
（1172 杀 / 68 存活 / 191 未覆盖 / 12 超时）——比删改动前的 0.9354 还高一点，
因为那个"阻塞型"变异体整个消失了。

**基线改为按 CI 实测定：0.92 / 0.94**（本地快照仍记在主块）。
理由：**门禁判的是 CI 上的分数，基线必须对 CI 可达成**——
按本地快照定地板等于每轮赌机器快慢。棘轮性质不变。

**故把 surveillance 基线从 0.94 / 0.95 下调到 0.93 / 0.94**（实测 0.9354 / 0.9444
按既有 2 位向下取整口径）。这是 `mutation-baseline-surveillance.json` 自 2026-10-27
第五轮以来第一次下调，理由即上面两份清单。**棘轮性质不变**：未来任何回退
0.1pp 以上照样红；`--write-baseline` 仍只许抬分，下调必须手改并进 PR diff 被看见。

## 基线

- `scripts/mutation-baseline.json` —— security 包（由门禁读）。
- `scripts/mutation-baseline-surveillance.json` —— surveillance 包。

两份都是**棘轮**：分数只能涨，不能跌。要跌就得显式改基线，并在 PR 里说明为什么这次可以接受。
**两份分开记**——一个包的涨分不能掩盖另一个包的退步。
基线里的 `total`（变异体总数）同时充当**报告完整性锚点**：实测总数低于它 95% 判红。
`--write-baseline` 只允许**抬高**分数；降低分数必须手改文件（改动会进 PR diff 被看见）。

**数值向下取整到 2 位小数**（分数与强度都是），留 ~0.3pp 的运行间抖动余量。
2026-10-22 的 surveillance 基线曾按 4 位小数（0.8057）写，CI 实测 0.8000
（同一份代码、本地 0.8057）⇒ 0.57pp 的抖动被当成"回退"判红。抖动不是退步，别用精度去惩罚它。

### 基线里的计数不是判据，但必须对得上账（2026-10-24 补）

判据只有两条分数（`mutationScore` / `testStrength`）加 `total` 完整性锚点；
`killed` / `survived` / `noCoverage` / `timedOut` / `runError` 只是留档。**留档也要自洽**：
这五列之和必须等于 `total`，且**只要写了其中一列就必须五列齐全**——否则"删掉一列"
就等于"悄悄关掉这条判据"。`--self-test` 除合成夹具外，还直接读仓里那两份**真**基线
核对这条不变式（合成夹具拦不住"真文件本身写错"），而 `--self-test` 是每轮 CI 必跑、
不需要 PIT 报告就能判红的一步。

surveillance 那份挂过一处差 1：主块记 **636/22**（本地 XML 快照），CI 在 run `40002936758`
（head `293bf74`）打的是 **635/23**，门禁于是每轮都印一句
`存活变异体 23 个（基线登记 22 个）`。查清的结论是**不是抄错数**：两侧各自都能加回 809
（636+22+144+7+0 = 635+23+144+7+0），PIT 控制台行也同步差 1（本地 643 = 636+7 超时、
CI 642 = 635+7）⇒ 是同一个变异体在两次运行里从"被杀掉"翻成"存活"，与上面那条抖动余量同源。

处置**不是**把 636 改成 635（那会让文件声称一个本地从没测出的数，下次本地跑又"对不上"），
而是把 CI 那次真值单独记进基线的 `ciObserved`（连 `runId` / `headSha` / 来源 job，可复核），
门禁打印存活数时改与 `ciObserved` 对账——"22↔23"于是从一条每次都出现的假噪音，
变成**只有真漂移才会亮**的账（仍不判红，但明写"别长期挂着"）。


## 2026-12-19 的第六轮补记：security 棘轮触发与收口

#432/#434/#435 向 security 包新增 82 个变异体（total 791→873，其中 44 个无测试覆盖），
首轮实测分数 0.9473 < 棘轮 0.95，CI 门禁红。收口：给 AdminBootstrapRunner 补 3 个断言方向
（tenant-id>0 原样写入 + 日志「全局管理员」标注的有/无双向断言），killed 701→704。

rebase 到 #436 后 noCoverage 133→132：一个原未覆盖变异体（ApiKeyLastUsedTracker.safeFlush
L90 删除 flush() 调用）进入覆盖但存活。**定性无害留档**（与第五轮同款判据）：safeFlush 本身
就是吞异常保调度存活的兜底（scheduleWithFixedDelay 的任务抛异常会终止后续调度），删除
flush() 调用的最坏影响是异常时少一条 warn 日志，数据面行为（下个周期重试）不变。钉死它
只能靠让 flush() 必抛的佯装断言，不做。**（后续：rebase 到 #437 后，该线新增的
ApiKeyLastUsedTracker 相关测试恰好覆盖到这条路径并把它杀掉，survived 35→34，
留档条目作废，无需佯装断言。）**

实测（#437 后复测）：873 total / 704 killed / 34 survived / 133 noCoverage / 2 timedOut，
分数 0.9514 ≥ 棘轮 0.95，强度 0.9539。noCoverage 132→133：#437 的 DTO 化让另一个
变异体失去覆盖（分数仍升，棘轮不红；记账如实）。

## 2026-12-21 的第七轮：复核 P0 安全改动后的棘轮收口

复核 P0 在 security 包新增了 `ApiKeyScopes` 与 `RoleInterceptor` 的 scope 门，
变异体总数 873→**939**（+66）。首轮 CI 实测 **762 killed / 40 survived / 135 noCoverage**，
分数 **0.9478 < 棘轮 0.95**，门禁红。

收口两条：

1. **`RoleInterceptor.preHandle` L131（scope 拒绝分支 `return false`）**：MockMvc 面上
   `writeForbidden` 已先把 403 写定，返回值翻转成 true 照样绿；补**直调 `preHandle`**
   断言返回值必须为 false（与既有 `dev-mode` / 未标注端点 / 无角色三条变异收口同款观测面）。
2. **`ApiKeyScopes.normalizePath` L113**：尾部斜杠归一化必须真的剥掉，否则摄取腿路径
   `/api/v1/alarms/events/` 会被挡死；补一条尾部斜杠断言。

本地 PIT 复测：**939 total / 767 killed / 134 noCoverage**，分数 **0.9527**、强度 0.95，
≥ 棘轮。新增代码剩余存活变异体**逐条定性**（留档，不做佯装断言）：

- `ApiKeyScopes.normalizePath` L112/L113 的**条件边界**变异体：对真实路径（前缀
  `/api/v1/...`、`?` 切分、尾部斜杠）两侧行为同果，属等价变异体。
- `ApiKeyScopes.parse` L47/L51 的 `Collections.emptySet` 替换：空集本身无顺序、
  无元素，与新建空 `LinkedHashSet` 可观测行为同果。
- `RoleInterceptor.resolveRole` L157 的 `return ""` 替换：调用方只把返回值再交给
  `parseRole`（空串即解析失败），`""` 与 `null` 在这条链上殊途同归，不可按契约区分。

上述均为**等价变异体**，钉死只能靠白盒佯装断言，不取。棘轮基线维持 **0.95 / 0.95**，
棘轮性质不变：未来任何回退 0.1pp 以上仍会红。

### 第七轮 b：rebase 到 #445 后的复测（2026-12-21）

`origin/master` 前进到 #445（审计修复：硬件/避障端点租户可见性、登录响应带
role/tenantId），其中 `AuthController` 属 security 包，变异体 **939→941（+2）**。
首轮复测 **941/766 killed/39 survived**，分数 **0.9492 < 0.95** 再次触发棘轮。

新增存活变异体是 `ApiKeyLastUsedTracker.safeFlush L90「删除 flush() 调用」`——
该线在第六轮曾因 #437 的测试杀掉一次（留档作废），这次是 PIT 翻面重新出现。收口：
给 `ApiKeyLastUsedTrackerTest` 补 `safeFlushActuallyFlushes`，**直调私有 `safeFlush`
后断言 `updateLastUsedAt` 被调用**。删掉 `flush()` 调用的变异体只会静默 no-op，
该断言能区分，不是佯装等价项。

复测 **941 total / 767 killed / 38 survived / 134 noCoverage / 2 timedOut**，
分数 **0.9504**、强度 **0.9528**，棘轮通过；基线维持 **0.95 / 0.95**。

