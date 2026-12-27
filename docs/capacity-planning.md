# 低空经济场景容量规划与写入设计（含实测数字）

> 更新：2026-11-23 ｜ 口径：所有「实测」均在本机 PG 15.19 + Docker 容器 `opsmesh-p0a3-pg` 上跑出，
> 造数器 `scripts/synthesize-show-traffic.py`；「估算」按实测值线性外推并明确标注。
> 不把合成数据当生产 RTO。

## 1. 实测环境与口径

- 表结构与生产同构（`flight_log`，含 V42 新增 `task_id/formation_id/seq` 及 3 个二级索引：
  去重 `(tenant_id,sysid,seq)`、租户时间窗 `(tenant_id,timestamp)`（V51 起）、单机 `(sysid,timestamp)`）。
- 轨迹模型：每机 `10 Hz × 900 s = 9000` 行，24 组 × 50 架 = 1200 架，共 **10,800,000 行**。
- 写入方式：`COPY ... FROM STDIN` 流式灌入（自动化程序实际应走 JDBC batch，见 §5）。

## 2. 场景盘点（每类 ≥5，含分组与通讯）

| 场景 | ≥5 个子场景 | 典型机数 | 分组方式 | 通讯要点 |
|---|---|---|---|---|
| 无人机表演 | 灯光编队、图案变换、字幕墙、尾迹秀、焰火配合 | 200 / 400 / 600 / 1200 | 编队单元（每 50 架一组，`formation_id`） | 轨迹预生成 + 时间触发；地面站只收每组 1 路汇聚状态；PTP/GPS 授时 |
| 应急救援 | 地震、泥石流、火灾、洪涝、危化品 | 8–15（仓库 3 种预设） | 主控 1–2 / 通讯 2–4 / 中继 3–8 / 执行 5–15 | 指令小包高优先级 ACK <300ms；mesh ≤3 跳；断链 store-and-forward |
| 物流（交通不便） | 血液医药、快递、外卖、山区补给、危化样件 | 5–20 | 按航线/枢纽 | BVLOS，4G/5G + 卫星兜底 |
| 物流（高楼阳台） | 分层航路、垂直走廊预约、RTK 落点、末端投放、楼层高度带 | 5–30 | 按楼宇群/楼层 | `airspace_reservations(alt,start_ms,end_ms,radius_m)` 预约时空窗 |
| 农业 | 正射遥感、倾斜摄影、多光谱长势、病虫害识别、播种、撒药、撒肥 | 5–30 | 按地块/作业区 | 遥测低频率；`waypoints`/影像是大字段 |
| 电力/管线巡检 | 输电、配电、光伏、风电、油气管线 | 5–20 | 按线路段 | 边缘识别 + 回传摘要 |
| 安防监控 | 园区、边界、大型活动、交通、景区 | 5–30 | 按防区/巡逻路线 | GB28181 视频 + 告警帧 |

## 3. 数据量：实测 + 外推

| 规模 | 行数/场 | 灌入耗时 | 实测吞吐 | 含索引表体积 |
|---|---|---|---|---|
| 200 架 | 1,800,000 | 10.83 s | 166,205 行/s | 377 MB |
| 1200 架（干净表） | 10,800,000 | 78.10 s | 138,284 行/s | **2250 MB**（heap 1623 + 索引 627） |
| 1200 架（DELETE 后带膨胀的表） | 10,800,000 | 187 s | 57,754 行/s | 2250 MB |

**外推（按 1200 架一场 2.25 GB 线性）**：400 架 ≈ 0.75 GB/场，600 架 ≈ 1.13 GB/场；
每天 2 场 × 30 天 ≈ **135 GB/月**。这是含索引的实测体积，比此前纸面估算（6.5 GB/场）低约 3 倍——
以实测为准。

**查询实测**（`ANALYZE` 后，10.8 M 行）：按 `(tenant_id, task_id)` 计数 1.07 s；
按 `formation_id` 聚合 1.33 s；每机最后一条 1.11 s。`ANALYZE` 前同一聚合曾耗时 8.2 s——
**大批量灌入后必须 ANALYZE**，否则统计信息陈旧导致全表扫描。

## 3.1 存储成本与冷热分层（500 GB/年预算，2026-12-15 复测）

**口径**：320 万行单表（租户 5 个、单机 200 架、30 天、20% 行有 task_id），专用 PG 15.19 容器，
同一份数据三态对比；查询用会话内 `\timing` 中位数（不含 psql/docker 启动开销）。
`flight_log` 一行 19 列；索引指主键之外的 3 个二级索引（去重 `(tenant_id,sysid,seq)`、
租户 `(tenant_id,timestamp)`、单机 `(sysid,timestamp)`）。

| 形态 | heap | 索引 | 总计 | B/行 | 500 GB 可存 |
|---|---|---|---|---|---|
| 现状（全索引，热窗口） | 455 MB | 261 MB | 716 MB | **235** | 22.8 亿行 |
| 冷分区默认降级（留租户索引） | 454 MB | 117 MB | 571 MB | **187** | 28.7 亿行 |
| 冷分区只留主键（纯归档） | 454 MB | 69 MB | 523 MB | **171** | 31.4 亿行 |
| 窄列 + 默认降级（①+②，按 −21% 估算） | ~359 MB | 117 MB | ~476 MB | **~149** | ~36 亿行 |

- **租户索引改列顺序（V51）**：原来的 `(tenant_id, task_id, timestamp)` 在 `FlightLogRepository`
  里没有任何读取路径（task_id 只写不读）。1000 万行实测，租户「最新 500 条」：
  `(tenant_id,task_id,timestamp)` 1h **43 ms** / 24h **62 ms** / 7d **515 ms**；
  `(tenant_id,timestamp)` 三者都 **1 ms**（Index Scan Backward + LIMIT 提前终止）。
  管理台全租户 1d（不带 tenant）与单机点查两者相同（分别走 seq scan / sysid 索引）。
  若将来实现任务回放，加部分索引 `(task_id, timestamp) WHERE task_id IS NOT NULL`，
  不要把 task_id 塞回全量索引。
- **索引占约 36% 体积**（261 / 716 MB）：不需要改表结构、不需要停机，靠删/建索引就能压缩。
- **冷热分层的实现**：分区索引建在分区自己身上（PG15 父表索引的子索引无法 detach / 单 drop，
  实测报 `cannot drop index ... because index <父索引> requires it`），
  `demote_flight_log_partition()` 逐分区删索引，`promote_flight_log_partition()` 回补。
  详见 `deploy/postgres/flight_log_partitioning.sql` §3b。
- **代价（实测）**：冷分区按 sysid 点查 0.9 ms → 120 ms（顺序扫描）；整月汇总类查询（本就走
  顺序扫描）不变；默认保留 `(tenant_id,timestamp)`，所以租户时间窗「最新 500 条」仍是
  0.4–0.8 ms，只有 `keep_tenant_time=false` 时才变成 132–185 ms。
- **窄列（定点化）收益**：lat/lon/relative_alt 转 int4（×1e7 / ×100）、groundspeed/battery/voltage
  转 smallint，同数据集 heap 148.5 → 116.8 B/行（**-21%**）。但 `ALTER COLUMN TYPE` 会重写整表
  并持 ACCESS EXCLUSIVE 锁，500 GB 上要小时级停机——只能搭分区切换的顺风车，不能做成自动迁移。

**冷数据外置（已实现，2026-12-15 实测）**：`FlightLogArchiveService` 在保留任务删除前，把
`timestamp < cutoff` 的行流式导出成 CSV.gz + 清单（sha256、行数、时间范围、列名、maxId）；
`FlightLogRetentionJob` 只有在校验通过且同范围行数核对一致（`countArchivedRange`：
`id <= maxId AND timestamp < cutoff` == 归档行数，单轮有 `archive.max-rows` 上限时只核对该范围）
时才在同一 REPEATABLE READ 事务内按 `id <= maxId AND timestamp < cutoff` 删除——归档失败、
行数不符、删除异常一律**不删**（fail-closed），不再有"删完才发现没备份"的窗口。

归档文件保留 `archive.retention-days`（默认 365 天）后由同一任务清理；JSONL 兜底文件在删除前
也先 gzip 进归档目录并写清单（失败则保留原文件）。归档文件/目录权限收紧为 0600/0700（仅属主可读，
非 POSIX 平台忽略）。归档为**全租户单一 CSV**（清单 `columns` 固定 19 列、sha256 自校验）：
访问控制依赖目录权限与存储卷 ACL，按租户分片 / 静态加密会改变清单与回灌契约，尚未实现。

**分区形态的 `(timestamp)` 索引**：`ensure_flight_log_partition` / `promote_flight_log_partition`
在每个分区上另建 `(timestamp)` 索引（`<分区>_timestamp`），供归档 `WHERE timestamp < ?` 与保留
计数在"跨 cutoff 的边界月分区"上做范围扫描，避免每晚重扫该分区整月新数据；冷分区（整分区都
早于 cutoff）由 `demote_flight_log_partition` 随其它二级索引一并删除——全分区导出本来就要顺序
扫描。上表 235 B/行 是**非分区单表**（3 个二级索引）实测值，未含该索引；分区形态加它后索引
体积预计上升个位数百分比（未实测，待补）。

PG 15.19 实测 986,953 行（19 列，`ORDER BY id` 流式游标，fetch 1000）：

| 步骤 | 实测 |
|---|---|
| 导出 CSV.gz（含 sha256 自校验） | **6.88 s**，**143,374 行/s** |
| 体积 | gz **11.2 MB**（纯 CSV 115.7 MB，**10.4×**）；同批数据在表里占 202 MB，gz 约为 **1/18** |
| 回灌 `COPY FROM STDIN (FORMAT csv, HEADER true)` | **4.03 s** |
| 回灌正确性 | 与源表逐行 `EXCEPT` 双向比对 **0 / 0** 差异；行数与清单一致 |

注意：这份合成数据 text 列为空，10.4× 比 2026-12-15 早先 3.9× 的 baseline 偏乐观，
真实数据（含 text/告警描述）应按 4–6× 估算。前面的压缩比与分区 `DROP` 并不冲突：
对象存储冷层可作为分区 `DROP` 前的最后一步，CSV.gz 归档则覆盖"保留期到了但还想能查"的场景。
回灌工具：`scripts/flight-log-archive-restore.py`（校验摘要 → COPY → 行数核对 → 推进 id 序列，
默认灌 `flight_log`，排查历史航迹建议 `--table flight_log_archive_import --create-table` 先灌临时表）。

## 4. 分库分表设计

1. **先分区，再分片**：`flight_log` 按 `timestamp` RANGE 月分区（蓝图见
   `deploy/postgres/flight_log_partitioning.sql`）。保留期到点 `DROP TABLE` 分区：
   实测 **0.176 s**；对非分区表 `DELETE` 同量 1 个月数据 **11.9 s**，且留下膨胀。
2. **分区裁剪实测生效**：`EXPLAIN` 查询 12 月窗口只扫 `flight_log_p_2026_12`，不碰 11 月分区。
3. **分片键按场景选**：表演 `(tenant_id, task_id, timestamp)`；物流 `(tenant_id, 航线, time)`；
   农业 `(tenant_id, plot_id, time)`；字典表（devices/docks/license/formation）每库全量复制。
4. **分库**：按 `tenant_id` 做故障域隔离；业务库 / 日志库 / 统计库物理分开。
5. **ID**：`FlightLogEntity.id` 用 IDENTITY；PG 15.19 实测在分区表上可用（含 attach partition）。
6. **去重**：V42 唯一索引 `(tenant_id, sysid, seq)` 实测拦住了重复灌入
   （`duplicate key ... (1,1,0) already exists`）——即 at-least-once + 去重可用。
   SQL 标准下 NULL 互不相等，历史行 `seq IS NULL` 不受约束，所以不需要部分索引；
   H2 2.2.224 不支持 `WHERE ...` 部分索引，写成部分索引会让 Flyway 启动失败（CI 实测踩过）。

## 5. 自动化实时写入链路

```
UDP/TCP 接收 → 解析/校验/签名 → 有界内存队列(RingBuffer)
  → 按 sysid hash 分片的多线程批写器 → PostgreSQL batch
  → 队列满/DB 故障 → 本地 JSONL/WAL 兜底 → FlightLogReplayJob 每分钟幂等补写回库
```

仓库已具备：`BatchedWriteQueue`（队列 20000、批 50、flush 200 ms；队列满写 JSONL）、
接收线程外写库、`scripts/capacity-baseline.sh --drones N --hz H --clients C --duration D` 压测入口。

**JSONL 自动回补（已实现）**：`FlightLogService.replayPendingJsonl()` 由
`FlightLogReplayJob` 每分钟调用，扫描 `aerofleet.flightlog.dir` 下的
`flight-YYYY-MM-DD.jsonl`，逐行还原成 `FlightLogEntity` 补写进 `flight_log`。
幂等靠两层：① V42 的 `(tenant_id, sysid, seq)` 唯一索引，重复行按
`DuplicateKeyException` 跳过；② 逐文件检查点 `.replay-state.json`（记录已处理行数），
让 `seq` 为空的历史行也不会重复写入。数据库仍不可用时停在当前行之前、下一轮续写，不丢不重。
配置：`aerofleet.flightlog.replay-enabled`（默认 true）、`replay-interval-ms`（60000）、
`replay-checkpoint-rows`（200）、`replay-max-rows-per-run`（20000）；`persist-to-db=false` 时自动跳过。
注意它只在 `FlightLogRetentionJob` 的 30 天保留窗口内补写，出故障后应在一个保留周期内恢复；
多副本部署需配合 leader lock（与其余 `@Scheduled` 同一运维项），否则 `seq` 为空的历史行理论上可能重复。

必须处理的 10 个问题：
1. 批提交（50–500 行/批，100–200 ms flush，JDBC batch + 预编译 + 关 autocommit）；
2. 有界队列 + 背压，满时不阻塞收包线程，落盘兜底并告警；
3. 同 `sysid` 单线程保序，不同 `sysid` 并行；
4. `(sysid, seq, timestamp_ms)` 去重（V42 索引）；
5. 索引克制——写入密集表索引越少越好（本次 3 个索引已占 627 MB / 28%）；
6. 服务端时间做分区键，客户端时间仅业务字段；NTP/PTP 对齐；
7. 指数退避 + 抖动重试、熔断、死信队列；
8. Micrometer 指标：入库速率、批大小、队列深度、丢弃数、补写延迟；不要逐行打日志；
9. 批量导入后 `ANALYZE`，否则查询退化（实测 8.2 s → 1.33 s）；
10. 合规留存：按租户配置归档，审计表只增不改。

## 6. 备份恢复容量（合成库实测：2.25 GB 与 21.6 GiB 两档）

### 6.1 小样本（2.25 GB / 10.8M 行，2 个二级索引）

| 操作 | 实测 | 产物 |
|---|---|---|
| `pg_dump -Fc` | 46.2 s | 355 MB（1.1 GB 重复 md5 场景为 25.3 MB，压缩率取决于数据） |
| `pg_restore` | 83.3 s | 10,800,000 行 / 2253 MB，行数与体积一致 |

### 6.2 大样本（21.6 GiB / 97.2M 行，生产完整索引集，2026-12-27）

专用 PG 15.20 容器（`postgres:15-alpine`，`--shm-size=1g`，**未调优**默认配置），
按生产当前索引集（V18 + V42 + V51：PK + 4 个普通索引 + 1 个唯一索引）建表，
灌 9 场 × 1080 万行（1200 架 × 10Hz × 900s，`show-01…09`，`seq` 跨场递增），
`pg_dump -Fc -Z6`（与 `scripts/backup/pg-backup.sh` 同一命令）→ 恢复到新库 → 校验。

| 操作 | 实测 | 产物 |
|---|---|---|
| 灌入 9 场 | 103.5–197.5 s/场（54.7k–104.3k 行/s），累计约 20.9 min | 97,200,000 行 / 21.58 GiB（heap 14 GiB + 索引 ~7.6 GiB） |
| `ANALYZE` | 4.4 s | — |
| `pg_dump -Fc -Z6` | 429.2 s（7.2 min） | 1.57 GiB（约为表体积的 7%） |
| `pg_restore` | 2315.5 s（38.6 min） | 恢复后库 22 GiB |
| 校验 | 两库 `count(*)=97,200,000`、`min/max(timestamp)=2026-12-01 00:00:00+00 / 02:14:59+00`、`sum(id)=4723920048600000` 完全一致 | — |

**每 GiB 系数与非线性警告**：

| 指标 | 2.25 GB 档（3 索引） | 21.6 GiB 档（6 索引） |
|---|---|---|
| dump | 20.5 s/GiB | **19.9 s/GiB**（线性） |
| restore | 37 s/GiB | **107 s/GiB**（约 2.9× 恶化） |

`pg_restore` 不是线性的：单线程恢复 + 索引重建（默认 `maintenance_work_mem=64 MB` 会外部排序）随体积变差。
**不要用 2.25 GB 的 37 s/GiB 外推生产**；保守估算用 21.6 GiB 档的 ~107 s/GiB（未调优默认配置）并留 3× 余量。
可优化方向（**未实测**）：`pg_restore -j N` 并行恢复、调大 `maintenance_work_mem`、
恢复完成后再建索引（`CREATE INDEX CONCURRENTLY`）。

资源建议：灌 21.6 GiB 表 + dump + 恢复副本 + WAL 峰值约占 Docker 磁盘 ~46 GB（约 2–3× 库大小）；
内存够 PG `shared_buffers`/`maintenance_work_mem` 工作集即可。
Docker 默认 `/dev/shm` 64 MB 会让并行 VACUUM 失败
（`could not resize shared memory segment ... No space left on device`）——生产容器需加大 `shm_size`。
演练容器/镜像已清理；Docker 的 `docker_data.vhdx` 文件不会自动缩小（需在 Docker Desktop 里压缩虚拟盘或重启 WSL 回收）。
以上为合成库机制值，**不是生产 RTO 承诺**；生产需按真实库规模、硬件与备份策略复测。

## 7. 写入侧闭环与已知缺口（诚实标注）

**已闭环（V42 + 后续改造）**：`TaskAssignmentService` 分配/取消/完成/失败时把
`sysid → taskId` 登记到 `FlightLogTaskContext`，`FlightLogService` 组装每条事件时写入
`task_id` 和 `seq`；`seq` 用 `max(上次+1, 当前毫秒)` 保证进程重启后不撞 V42 唯一索引。
无上下文时（单测/未接调度）行为与改造前完全一致，不新增键。

**V43 新增三张场景表**（建表 + 索引 + 服务层 + REST API；无 UI）：

| 表 | 用途 | 关键列 |
|---|---|---|
| `balcony_drop_point` | 高楼阳台落点注册 | `building_id/floor/lat/lon/alt_m/max_payload_kg/allowed_from_ms/allowed_to_ms` |
| `agri_supply_ledger` | 农资领用/使用/回收/损耗流水 | `supply_type/action/quantity/balance_after/task_id/sysid` |
| `emergency_node_role` | 应急四类节点角色登记 | `role(CONTROL/COMMS/RELAY/EXECUTOR)/link_budget_ms/plan_id/sysid` |

**仍未做**：

- `formation_id` 已接入：`FlightLogService` 对遥测行调用
  `FormationService.formationIdFor(sysid)`（按租户过滤的成员关系，唯一真相源）写入；
  非遥测行仍为 NULL，历史行不回填。
- 三张新表已有服务层与 REST API（见 `docs/api-reference.md` §场景注册表）及 GCS Web 管理面板
  （「运营 → 场景注册表」）：POST 新增 / GET 查询 / PUT 部分更新 / DELETE 删除。
  农资流水正常路径仍应 append-only，PUT/DELETE 只用于纠错。
- 分区表蓝图未自动套用到生产表（需维护窗口），仓库门禁也会拦截含 DROP/RENAME 的自动迁移。
  已在 **Flyway V1–V51 建出的真实 schema** 上重跑切换/回滚演练（2026-12-15，1M 行跨 11 个月）：
  回填 12.44 s、切换 0.28 s、回滚 0.26 s，两表 count/min/max/sum/md5 完全一致，
  `tenant+月份` 查询只扫命中分区。演练同时发现蓝图索引集与迁移链不一致（多了迁移链里
  从未存在的 `(sysid, timestamp)`、漏了 `(type, sysid)` 与 `(tenant_id)`），已修正为逐一对齐；
  详见 `docs/rollback-runbook.md` §10.6。
  切换后分区维护已补齐（2026-12-15 实测）：`flight_log_partition_parent()` 自动识别父表名
  （切换前 `flight_log_p` / 切换后 `flight_log`），`ensure_flight_log_partitions(3)` 幂等补建
  缺失月份（advisory lock 串行化），Helm `CronJob` 每天 01:15 执行（`database.partitioning.enabled`）。
  **漏建分区不是变慢而是写入失败**：`ERROR: no partition of relation "flight_log" found for row`，
  应用整批降级写 JSONL 兜底（接口仍 200），因此同时新增
  `aerofleet_flightlog_write_errors_total{reason}` 指标与 `FlightLogWriteFailing` 告警。
- 生产 RTO 仍缺真实库规模输入；合成数据不能当生产数字。
