package io.aerofleet.cloud.api.service;

import io.aerofleet.cloud.gate.ApprovalService;
import io.aerofleet.cloud.gateway.DeviceRegistry;
import io.aerofleet.cloud.gateway.DroneSnapshot;
import io.aerofleet.cloud.security.TenantContext;
import io.aerofleet.orch.DeploymentPlan;
import io.aerofleet.orch.DroneDeployment;
import io.aerofleet.orch.DroneInfo;
import io.aerofleet.orch.FleetCommandSink;
import io.aerofleet.orch.FleetStateProvider;
import io.aerofleet.orch.OrchestrationConfig;
import io.aerofleet.orch.OrchestrationEngine;
import io.aerofleet.orch.OrchestrationPhase;
import io.aerofleet.orch.OrchestrationPlan;
import io.aerofleet.orch.OrchestrationState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * M9 编排引擎云端宿主（PR2：机队状态只读端口 + 计划状态投影；PR3b-3：机队执行端口）。
 * <p>
 * 背景：编排引擎已抽到中性模块 {@code orchestration-core}（PR1 #375）。本服务把引擎
 * 接入云端 EmergencyOrchService 的既有计划台账：
 * <ul>
 *   <li><b>只读端口</b>：{@link FleetStateProvider} 从 {@link DeviceRegistry} 取真实电量/位置
 *       注入覆盖规划（取代引擎内置的占位默认值），并按 plan 租户过滤；</li>
 *   <li><b>异步执行</b>：引擎阶段 0–2 是同步 CPU 计算（覆盖优化），不能占 HTTP 线程，
 *       统一在单线程执行器里跑；</li>
 *   <li><b>状态投影</b>：把引擎计划的五阶段状态/覆盖率写回既有 plan Map，
 *       对外 REST/WS 契约不变（{@code GET /emergency/orch/{id}/progress} 开始真实推进）。</li>
 *   <li><b>执行端口</b>：{@link FleetCommandSink} → {@link CloudFleetCommandSink}：
 *       阶段 2 的部署请求只对<b>空中机</b>逐机进入审批队列（{@code FLEET_REPOSITION}），
 *       批准后由分发器执行；cell/relay/txPower 仅记录台账，不产生飞控命令。</li>
 *   <li><b>四集成端口</b>（2026-12-26）：mesh/cell/sat/terrain 接到云端实现——
 *       {@link CloudTerrainIntegration}（地形图/限制区查询）、
 *       {@link CloudMeshIntegration}（部署台账 + 连通性派生）、
 *       {@link CloudCellTowerIntegration}（CELL_TOWER_CONFIG 真下发 + 台账）、
 *       {@link CloudSatRelayIntegration}（卫星链路状态 + 中继意图台账）。</li>
 * </ul>
 * <p>
 * 开关：{@code aerofleet.emergency.orch.engine-enabled}（默认 false）。
 * 关闭时 {@link #isEnabled()} 为 false，startForPlan 直接返回 false，既有行为零变化。
 */
@Component
public class EmergencyOrchEngineService {

    private static final Logger log = LoggerFactory.getLogger(EmergencyOrchEngineService.class);

    /** 云端台账最多跟踪的活跃计划数（防止内存无界）。 */
    private static final int MAX_TRACKED_PLANS = 200;

    /**
     * plan 租户 ThreadLocal：端口实现用它做显式租户过滤。
     * 不直接依赖 Spring 的 TenantContext/ApiKeyContext（后台线程可能有 ApiKey 残留遮蔽，
     * 见 PR2 审查 Important #6），本 ThreadLocal 由 {@link #startTracked} 唯一写入。
     */
    private static final ThreadLocal<Integer> PLAN_TENANT = new ThreadLocal<>();

    private final DeviceRegistry registry;
    private final boolean enabled;
    private final OrchestrationEngine engine;
    private final ExecutorService executor;

    /** 审批服务（可空：纯单测不注入；缺失时 abort 只中止引擎，不撤申请单）。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private volatile ApprovalService approvals;

    /** cloud planId -> 跟踪记录（含 plan Map 引用，供投影与 abort 使用）。 */
    private final ConcurrentHashMap<Long, TrackedPlan> tracked = new ConcurrentHashMap<>();

    /** 执行器在途任务计数（测试用 awaitIdle）。 */
    private final AtomicInteger inFlight = new AtomicInteger();

    public EmergencyOrchEngineService(
            DeviceRegistry registry,
            FleetCommandSink fleetCommandSink,
            @Value("${aerofleet.emergency.orch.engine-enabled:false}") boolean enabled) {
        this(registry, fleetCommandSink, enabled, null, null, null, null);
    }

    /**
     * Spring 注入用全参构造器（2026-12-26 PR：四端口接线）。
     * <p>
     * 把引擎的 mesh/cell/sat/terrain 四个集成端口接到云端真实实现
     * （{@link CloudMeshIntegration} / {@link CloudCellTowerIntegration} /
     * {@link CloudSatRelayIntegration} / {@link CloudTerrainIntegration}）；
     * 任一端口为 null 时引擎按既有语义跳过对应动作（仅记日志），测试可传 null。
     */
    @org.springframework.beans.factory.annotation.Autowired
    public EmergencyOrchEngineService(
            DeviceRegistry registry,
            FleetCommandSink fleetCommandSink,
            @Value("${aerofleet.emergency.orch.engine-enabled:false}") boolean enabled,
            CloudMeshIntegration meshIntegration,
            CloudCellTowerIntegration cellIntegration,
            CloudSatRelayIntegration satIntegration,
            CloudTerrainIntegration terrainIntegration) {
        this.registry = registry;
        this.enabled = enabled;
        if (!enabled) {
            this.engine = null;
            this.executor = null;
            return;
        }
        // 配置口径与 orchestration-core 的文档默认值一致（design.md M9 配置项取值策略）。
        // maxConcurrentPlans 与跟踪上限解耦：引擎计划在 abort/淘汰时显式 remove（见 #1 审查修复）。
        // coverageDeclineReplanThreshold 是**比例**（0~1）：0.10 = 覆盖下降 10% 触发全量重规划。
        // 2026-12-02 PR4 修正：此前误传 10.0（=1000%），自愈从未接线所以未暴露；
        // 接线 DynamicReconfigurator 后必须用真实比例，否则永远走 MESH_SELF_HEAL。
        OrchestrationConfig config = new OrchestrationConfig(
                true, MAX_TRACKED_PLANS, 50, 30000L, 30, 15, 3,
                500.0, 100.0, 3, 2000.0, 0.10);
        this.engine = new OrchestrationEngine(config,
                meshIntegration, cellIntegration, satIntegration, terrainIntegration,
                this::snapshotFleet, fleetCommandSink);
        this.executor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "m9-orch-engine");
            t.setDaemon(true);
            return t;
        });
        log.info("M9 编排引擎已启用（执行端口：仅空中机、逐机审批；四端口：mesh/cell/sat/terrain 已接线）");
    }

    /** 引擎是否启用。 */
    public boolean isEnabled() {
        return enabled;
    }

    /**
     * 为云端计划异步启动引擎（不阻塞 HTTP 线程）。
     *
     * @param plan         云端计划 Map（引擎状态会投影回该对象）
     * @param scenarioType 场景类型（0~3）
     * @param centerLat    灾区中心纬度（1E7 度）
     * @param centerLon    灾区中心经度（1E7 度）
     * @param radius       灾区半径（米）
     * @param droneIds     参与无人机 ID
     * @param tenantId     计划归属租户（null=全局；用于机队快照租户过滤）
     * @return false=引擎未启用或参数缺失（调用方保持既有行为）
     */
    public boolean startForPlan(Map<String, Object> plan, int scenarioType, int centerLat,
                                int centerLon, int radius, List<Integer> droneIds,
                                Integer tenantId) {
        if (!enabled || plan == null || droneIds == null || droneIds.isEmpty()
                || !(plan.get("planId") instanceof Number)) {
            return false;
        }
        long cloudPlanId = ((Number) plan.get("planId")).longValue();
        TrackedPlan tp = new TrackedPlan(cloudPlanId, plan, tenantId);
        tracked.put(cloudPlanId, tp);
        evictOverflow();
        inFlight.incrementAndGet();
        try {
            executor.submit(() -> {
                try {
                    startTracked(tp, scenarioType, centerLat, centerLon, radius, droneIds);
                } finally {
                    inFlight.decrementAndGet();
                }
            });
        } catch (RejectedExecutionException e) {
            inFlight.decrementAndGet();
            tracked.remove(cloudPlanId);
            log.warn("M9 引擎执行器拒绝任务 cloudPlanId={}：{}", cloudPlanId, e.getMessage());
            return false;
        }
        return true;
    }

    /**
     * 同步启动引擎并投影（测试/诊断用；生产走 {@link #startForPlan}）。
     *
     * @return 引擎 planId；未启用或启动失败返回 null
     */
    public Long startNow(Map<String, Object> plan, int scenarioType, int centerLat,
                         int centerLon, int radius, List<Integer> droneIds, Integer tenantId) {
        if (!enabled || plan == null || droneIds == null || droneIds.isEmpty()
                || !(plan.get("planId") instanceof Number)) {
            return null;
        }
        long cloudPlanId = ((Number) plan.get("planId")).longValue();
        TrackedPlan tp = new TrackedPlan(cloudPlanId, plan, tenantId);
        tracked.put(cloudPlanId, tp);
        evictOverflow();
        return startTracked(tp, scenarioType, centerLat, centerLon, radius, droneIds);
    }

    private Long startTracked(TrackedPlan tp, int scenarioType, int centerLat, int centerLon,
                              int radius, List<Integer> droneIds) {
        if (tp.aborted) {
            // abort 在启动前发生：不再创建引擎计划（竞态修复 #2）
            return null;
        }
        long enginePlanId;
        try {
            // 引擎的覆盖规划在后台线程调用端口；TenantContext 必须显式绑定 plan 租户，
            // 否则 DeviceRegistry.get() 的可见性过滤会退化为「全局」（结构分析报告 E6）。
            // PLAN_TENANT 是端口侧的独立硬过滤，不依赖 Spring 上下文链。
            Integer previous = TenantContext.getTenantId();
            TenantContext.setTenantId(tp.tenantId);
            PLAN_TENANT.set(tp.tenantId);
            try {
                enginePlanId = engine.startOrchestration(
                        scenarioType, centerLat, centerLon, radius, droneIds);
            } finally {
                TenantContext.setTenantId(previous);
                PLAN_TENANT.remove();
            }
        } catch (Exception e) {
            // 诚实降级：引擎启动失败不改变云端台账（计划按既有语义停在初始阶段）
            log.warn("M9 引擎启动失败 cloudPlanId={}：{}", tp.cloudPlanId, e.getMessage());
            return null;
        }
        tp.enginePlanId = enginePlanId;
        if (tp.aborted) {
            // start 期间收到 abort：立刻中止并回收引擎计划，不投影 RUNNING 状态
            engine.abortOrchestration(enginePlanId);
            engine.removePlan(enginePlanId);
            tracked.remove(tp.cloudPlanId);
            cancelScopedApprovals(enginePlanId);
            return null;
        }
        tp.plan.put("enginePlanId", enginePlanId);
        project(tp);
        return enginePlanId;
    }

    /**
     * 中止云端计划对应的引擎计划（若存在），并回收引擎计划表。
     *
     * @param cloudPlanId 云端计划 ID
     */
    public void abortForPlan(long cloudPlanId) {
        if (!enabled) {
            return;
        }
        TrackedPlan tp = tracked.remove(cloudPlanId);
        if (tp == null) {
            return;
        }
        tp.aborted = true;
        Long enginePlanId = tp.enginePlanId;
        if (enginePlanId == null) {
            // 启动尚未完成：由 startTracked 在创建后立即中止（竞态修复 #2）
            return;
        }
        try {
            engine.abortOrchestration(enginePlanId);
            cancelScopedApprovals(enginePlanId);
            project(tp);
        } catch (Exception e) {
            log.warn("M9 引擎中止失败 cloudPlanId={}：{}", cloudPlanId, e.getMessage());
        } finally {
            engine.removePlan(enginePlanId);
        }
    }

    /**
     * 周期驱动 + 投影（引擎 CONTINUOUS_SERVICE 阶段由 tick 的超时检查驱动）。
     */
    @Scheduled(fixedDelayString = "${aerofleet.emergency.orch.tick-ms:1000}")
    public void tick() {
        if (!enabled) {
            return;
        }
        try {
            engine.tick(System.currentTimeMillis());
            for (TrackedPlan tp : tracked.values()) {
                detectLostDrones(tp);
                project(tp);
                Object status = tp.plan.get("status");
                // 仅终态停止跟踪（PAUSED 等中间态继续投影，避免误停）
                if ("ABORTED".equals(status) || "COMPLETED".equals(status)) {
                    tracked.remove(tp.cloudPlanId);
                }
            }
        } catch (Exception e) {
            log.warn("M9 引擎 tick 失败：{}", e.getMessage());
        }
    }

    /** 测试用：等待当前在途的引擎启动任务完成。 */
    public boolean awaitIdle(long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (inFlight.get() == 0) {
                return true;
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return inFlight.get() == 0;
    }

    /** 当前跟踪的活跃计划数（测试/诊断用）。 */
    public int trackedPlanCount() {
        return tracked.size();
    }

    /** 引擎侧事件日志（测试/诊断用；计划不存在返回空列表）。 */
    public List<String> engineEvents(long cloudPlanId) {
        TrackedPlan tp = tracked.get(cloudPlanId);
        if (!enabled || tp == null || tp.enginePlanId == null) {
            return List.of();
        }
        OrchestrationPlan ep = engine.getPlan(tp.enginePlanId);
        if (ep == null) {
            return List.of();
        }
        return new ArrayList<>(ep.getEventLog());
    }

    // =====================================================================
    // 机队状态端口实现（只读）
    // =====================================================================

    /**
     * {@link FleetStateProvider} 实现：DeviceRegistry 快照 → DroneInfo。
     * <p>
     * 过滤规则：离线、位置未知（NaN）、不属于 plan 租户的无人机跳过（无法参与覆盖规划）；
     * 电量未知按 100% 处理；基站能力沿用引擎默认的 LTE+WiFi。
     */
    private List<DroneInfo> snapshotFleet(List<Integer> droneIds) {
        List<DroneInfo> out = new ArrayList<>();
        Set<Integer> cellTypes = new HashSet<>();
        cellTypes.add(1);
        cellTypes.add(2);
        Integer planTenant = PLAN_TENANT.get();
        for (Integer id : droneIds) {
            if (id == null) {
                continue;
            }
            // 显式租户硬过滤（不依赖 registry.get 的内部可见性链）
            Integer owner = registry.tenantOf(id);
            if (planTenant != null && !planTenant.equals(owner)) {
                continue;
            }
            DroneSnapshot s = registry.get(id);
            if (s == null || !s.online || Double.isNaN(s.lat) || Double.isNaN(s.lon)) {
                continue;
            }
            int battery = s.battery < 0 ? 100 : Math.min(100, s.battery);
            out.add(new DroneInfo(id, battery, s.lat, s.lon, cellTypes));
        }
        return out;
    }

    // =====================================================================
    // 计划投影
    // =====================================================================

    /**
     * 计划中止：撤回该计划作用域内仍 PENDING 的申请单（APPROVED/终态不动）。
     * 避免中止的计划在审批队列里留下「批了就会部署」的死单。
     */
    private void cancelScopedApprovals(Long enginePlanId) {
        ApprovalService svc = approvals;
        if (svc == null || enginePlanId == null) {
            return;
        }
        try {
            int n = svc.cancelPendingByScope("orch-plan:" + enginePlanId, "plan aborted");
            if (n > 0) {
                log.info("M9 计划中止：撤回 {} 张待批部署申请单 enginePlan={}", n, enginePlanId);
            }
        } catch (Exception e) {
            log.warn("M9 撤回待批申请单失败 enginePlan={}：{}", enginePlanId, e.getMessage());
        }
    }

    /**
     * 自愈触发（PR4）：持续服务阶段检测「曾经在线、现在离线」的计划成员。
     * 每个 plan+sysid 只上报一次，交给引擎 {@code onDroneLost} → phase4 重规划。
     */
    private void detectLostDrones(TrackedPlan tp) {
        OrchestrationPlan ep = engine.getPlan(tp.enginePlanId);
        if (ep == null) {
            return;
        }
        if (ep.getCurrentPhase() != OrchestrationPhase.CONTINUOUS_SERVICE
                || ep.getCurrentPhaseState().getStatus()
                != OrchestrationState.Status.RUNNING) {
            return;
        }
        for (Integer id : ep.getDroneIds()) {
            DroneSnapshot snap = registry.get(id);
            boolean online = snap != null && snap.online;
            if (online) {
                tp.seenOnline.add(id);
            } else if (tp.seenOnline.contains(id) && tp.lostNotified.add(id)) {
                log.info("M9 自愈触发：plan={} sysid={} 心跳超时离线，转 phase4 重规划",
                        tp.cloudPlanId, id);
                // 自愈在 tick 线程执行：必须显式绑定 plan 租户，否则 snapshotFleet
                // 的 PLAN_TENANT 为空会退化为全局（跨租户机队混入重规划）。
                Integer previous = PLAN_TENANT.get();
                PLAN_TENANT.set(tp.tenantId);
                try {
                    engine.onDroneLost(id);
                } finally {
                    if (previous == null) {
                        PLAN_TENANT.remove();
                    } else {
                        PLAN_TENANT.set(previous);
                    }
                }
            }
        }
    }

    /**
     * 机队在线率观测（0-100）：plan 成员中当前 online 的比例。
     * <p>
     * 这是「机队在线率」，不是 mesh 拓扑连通率；引擎内置的 connectRate=100 占位值
     * 仍不投影（PR2 审查 Important #5），本观测值在 host 侧实时计算。
     */
    private int onlineRate(OrchestrationPlan ep) {
        List<Integer> ids = ep.getDroneIds();
        if (ids.isEmpty()) {
            return 0;
        }
        int online = 0;
        for (Integer id : ids) {
            DroneSnapshot s = registry.get(id);
            if (s != null && s.online) {
                online++;
            }
        }
        return (int) Math.round(100.0 * online / ids.size());
    }

    /** 引擎部署方案投影（目标点/基站/中继；空方案返回空列表）。 */
    private List<Map<String, Object>> deploymentsView(OrchestrationPlan ep) {
        List<Map<String, Object>> out = new ArrayList<>();
        Object raw = ep.getDeploymentPlan();
        if (raw instanceof DeploymentPlan dp) {
            for (DroneDeployment d : dp.getDeployments()) {
                Map<String, Object> m = new java.util.LinkedHashMap<>();
                m.put("droneId", d.droneId);
                m.put("targetLat", d.targetLat);
                m.put("targetLon", d.targetLon);
                m.put("targetAlt", d.targetAlt);
                m.put("cellType", d.cellType);
                m.put("relayRole", d.relayRole);
                m.put("txPower", d.txPower);
                m.put("expectedCoverage", d.expectedCoverage);
                m.put("batteryBudget", d.batteryBudget);
                out.add(m);
            }
        }
        return out;
    }

    /**
     * 把引擎计划状态写回云端 plan Map（字段形状与既有台账一致）。
     * <p>
     * 投影「五阶段状态 + 当前阶段 + 覆盖率 + 机队在线率观测 + 引擎部署方案」。
     * <b>不投影引擎内置 connectRate=100 占位值</b>；{@code connectRate} 字段由 host
     * 按当前 online 比例计算（PR4）。
     */
    @SuppressWarnings("unchecked")
    private void project(TrackedPlan tp) {
        if (engine == null || tp.enginePlanId == null) {
            return;
        }
        OrchestrationPlan ep = engine.getPlan(tp.enginePlanId);
        Map<String, Object> plan = tp.plan;
        if (ep == null || plan == null) {
            return;
        }
        Object phasesObj = plan.get("phases");
        if (phasesObj instanceof List) {
            List<Map<String, Object>> phases = (List<Map<String, Object>>) phasesObj;
            for (int i = 0; i < phases.size(); i++) {
                OrchestrationState st = ep.getPhaseState(i);
                if (st == null) {
                    continue;
                }
                Map<String, Object> ph = phases.get(i);
                ph.put("status", st.getStatus().name());
                ph.put("durationMs", durationMs(st));
            }
        }
        plan.put("phase", ep.getCurrentPhaseIndex());
        plan.put("phaseStatus", ep.getCurrentPhaseState().getStatus().ordinal());
        plan.put("coverageRate", ep.getCoverageRate());
        plan.put("connectRate", onlineRate(ep));
        plan.put("engineDeployments", deploymentsView(ep));
    }

    private static long durationMs(OrchestrationState st) {
        long start = st.getStartTimeMs();
        long end = st.getEndTimeMs();
        if (start <= 0 || end <= 0) {
            return 0;
        }
        return Math.max(0, end - start);
    }

    /** 计划跟踪记录。 */
    private static final class TrackedPlan {
        final long cloudPlanId;
        final Map<String, Object> plan;
        final Integer tenantId;
        volatile Long enginePlanId;
        volatile boolean aborted;
        /** 曾经在线过的成员（用于区分「启动时就离线」与「服务中丢机」）。 */
        final Set<Integer> seenOnline = ConcurrentHashMap.newKeySet();
        /** 已上报给引擎的丢机（每 plan+sysid 只上报一次）。 */
        final Set<Integer> lostNotified = ConcurrentHashMap.newKeySet();

        TrackedPlan(long cloudPlanId, Map<String, Object> plan, Integer tenantId) {
            this.cloudPlanId = cloudPlanId;
            this.plan = plan;
            this.tenantId = tenantId;
        }
    }

    private void evictOverflow() {
        if (tracked.size() <= MAX_TRACKED_PLANS) {
            return;
        }
        // 简单上限保护：移除最早插入的记录（ConcurrentHashMap 无序，按 cloudPlanId 最小者），
        // 同时回收其引擎计划，避免引擎 plans 表只增不减（审查 #1）。
        tracked.keySet().stream().sorted().findFirst().ifPresent(cloudPlanId -> {
            TrackedPlan removed = tracked.remove(cloudPlanId);
            if (removed != null && removed.enginePlanId != null) {
                engine.removePlan(removed.enginePlanId);
            }
        });
    }
}
