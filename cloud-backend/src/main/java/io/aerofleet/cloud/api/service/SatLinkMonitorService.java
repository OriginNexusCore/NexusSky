package io.aerofleet.cloud.api.service;

import io.aerofleet.cloud.gateway.BoundedHistory;
import io.aerofleet.cloud.gateway.DeviceRegistry;
import io.aerofleet.cloud.gateway.MavlinkMessageEvent;
import io.aerofleet.cloud.security.TenantVisibilityGuard;
import io.aerofleet.mavlink.messages.HierarchicalRouteDecisionMsg;
import io.aerofleet.mavlink.messages.SatLinkStatusMsg;
import io.aerofleet.mavlink.messages.SatPassScheduleMsg;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 卫星链路监控服务（M7 星-空-地多层级中继，FR-5.4/5.3）。
 * <p>
 * 接收各节点上报的 SatLinkStatus(30039) / SatPassSchedule(30040) / HierarchicalRouteDecision(30041)，
 * 维护全局链路状态快照、过境计划与路由决策历史，提供只读查询。
 * <p>
 * 内部 ConcurrentHashMap，线程安全。version 递增标记状态变化。
 */
@Service
public class SatLinkMonitorService {

    private static final Logger log = LoggerFactory.getLogger(SatLinkMonitorService.class);

    /** 卫星链路状态快照：satId → snapshot。 */
    private final ConcurrentHashMap<Integer, SatLinkSnapshot> linkSnapshots = new ConcurrentHashMap<>();
    /** 过境计划：satId → schedule 列表。 */
    private final ConcurrentHashMap<Integer, List<SatPassSnapshot>> passSchedules = new ConcurrentHashMap<>();
    /** 路由决策历史（有界环形缓冲，最近 100 条）。 */
    private final BoundedHistory<RouteDecisionSnapshot> routeDecisions = new BoundedHistory<>(100);
    /** 状态版本号（每次变化递增）。 */
    private final AtomicLong version = new AtomicLong(0);
    /** 当前切换策略。 */
    private volatile String currentStrategy = "NEAR_FIRST";

    /**
     * 设备注册表：路由决策读面按调用者可见性过滤（口径-6，2026-12-28 PR-D）。
     * 卫星链路状态/过境计划以 satId 为键、无设备归属，属公共基础设施态势，不参与过滤；
     * 但路由决策的 pathNodes 与上报节点含无人机 sysid，必须走可见性判定。
     */
    private final DeviceRegistry registry;

    /** 无注册表构造（仅全局域可见全量；租户域路由决策 fail-closed 为空）。 */
    public SatLinkMonitorService() {
        this(null);
    }

    @Autowired
    public SatLinkMonitorService(DeviceRegistry registry) {
        this.registry = registry;
    }

    /** 卫星链路状态快照。 */
    public record SatLinkSnapshot(int satId, int visible, int elevationDeg, int azimuthDeg,
                                  int delayMs, int bandwidthMbps, long windowEndMs,
                                  int sharedUsers, long timestamp, boolean simulated) {}

    /** 过境计划快照。 */
    public record SatPassSnapshot(int satId, long passStartMs, long passEndMs,
                                  int maxElevationDeg, int groundPointId, long timestamp) {}

    /** 路由决策快照。 */
    public record RouteDecisionSnapshot(int sourceLayer, int targetLayer, int chosenLayer,
                                        int estimatedDelayMs, List<Integer> pathNodes,
                                        int strategy, String decisionReason, long timestamp,
                                        int reporterSysid) {}

    /**
     * 接收卫星链路状态上报（由 TelemetryIngestService 调用）。
     */
    public void onSatLinkStatus(int sysid, SatLinkStatusMsg msg) {
        SatLinkSnapshot snapshot = new SatLinkSnapshot(
                msg.satId, msg.visible, msg.elevationDeg, msg.azimuthDeg,
                msg.delayMs, msg.bandwidthMbps, msg.windowEndMs,
                msg.sharedUsers, msg.timestamp, msg.isSimulated());
        linkSnapshots.put(msg.satId, snapshot);
        version.incrementAndGet();
        log.debug("sat-link status updated: satId={} visible={} delay={}ms bw={}Mbps",
                msg.satId, msg.visible, msg.delayMs, msg.bandwidthMbps);
    }

    /**
     * 接收过境计划上报（由 TelemetryIngestService 调用）。
     */
    public void onSatPassSchedule(int sysid, SatPassScheduleMsg msg) {
        SatPassSnapshot snapshot = new SatPassSnapshot(
                msg.satId, msg.passStartMs, msg.passEndMs,
                msg.maxElevationDeg, msg.groundPointId, msg.timestamp);
        passSchedules.compute(msg.satId, (k, existing) -> {
            List<SatPassSnapshot> list = existing != null
                    ? new ArrayList<>(existing) : new ArrayList<>();
            list.add(snapshot);
            // 保留最近 20 条过境计划
            if (list.size() > 20) {
                list = list.subList(list.size() - 20, list.size());
            }
            return Collections.unmodifiableList(list);
        });
        version.incrementAndGet();
        log.debug("sat-link pass schedule updated: satId={} pass=[{}-{}]",
                msg.satId, msg.passStartMs, msg.passEndMs);
    }

    /**
     * 接收路由决策上报（由 TelemetryIngestService 调用）。
     */
    public void onHierarchicalRouteDecision(int sysid, HierarchicalRouteDecisionMsg msg) {
        RouteDecisionSnapshot snapshot = new RouteDecisionSnapshot(
                msg.sourceLayer, msg.targetLayer, msg.chosenLayer,
                msg.estimatedDelayMs, msg.pathNodes,
                msg.strategy, msg.decisionReason, msg.timestamp, sysid);
        routeDecisions.add(snapshot);
        version.incrementAndGet();
        log.debug("sat-link route decision: chosenLayer={} delay={}ms reason={}",
                msg.chosenLayer, msg.estimatedDelayMs, msg.decisionReason);
    }

    /** 获取单星链路状态；不存在返回 null。 */
    public SatLinkSnapshot getLinkStatus(int satId) {
        return linkSnapshots.get(satId);
    }

    /** 获取所有卫星链路状态（按 satId 排序）。 */
    public Map<Integer, SatLinkSnapshot> getAllLinkStatuses() {
        return new TreeMap<>(linkSnapshots);
    }

    /** 获取单星过境计划；不存在返回空列表。 */
    public List<SatPassSnapshot> getPassSchedules(int satId) {
        return passSchedules.getOrDefault(satId, Collections.emptyList());
    }

    /** 获取所有过境计划（按 satId 排序）。 */
    public Map<Integer, List<SatPassSnapshot>> getAllPassSchedules() {
        return new TreeMap<>(passSchedules);
    }

    /**
     * 获取调用者可见的路由决策历史（最近 100 条）。
     * <p>口径-6（2026-12-28 PR-D）：上报节点或 pathNodes 里任一<b>已登记设备</b>对调用者不可见即整条隐藏；
     * 非设备节点（HAPS / 卫星等基础设施编号）无租户归属、属公共态势，不参与过滤。
     * 无注册表时租户域 fail-closed（返回空），全局域不变。</p>
     */
    public List<RouteDecisionSnapshot> getRouteDecisions() {
        List<RouteDecisionSnapshot> all = routeDecisions.toList();
        List<RouteDecisionSnapshot> visible = new ArrayList<>();
        for (RouteDecisionSnapshot d : all) {
            if (isDecisionVisible(d)) {
                visible.add(d);
            }
        }
        return visible;
    }

    /**
     * 获取指定租户域可见的路由决策历史（供后台 WS 逐域渲染；{@code null}=全局域全量）。
     * <p>与 {@link #getRouteDecisions()} 同口径：上报节点或 pathNodes 里任一已登记设备对该域不可见
     * 即整条隐藏；非设备节点属公共基础设施。租户域无注册表 fail-closed。不读取 ThreadLocal 或设备 Key 绑定，
     * 因为推送在调度线程运行，调用方必须显式传入会话租户域。</p>
     */
    public List<RouteDecisionSnapshot> getRouteDecisionsForScope(Integer tenantScope) {
        List<RouteDecisionSnapshot> all = routeDecisions.toList();
        List<RouteDecisionSnapshot> visible = new ArrayList<>();
        for (RouteDecisionSnapshot d : all) {
            if (isDecisionVisibleForScope(d, tenantScope)) {
                visible.add(d);
            }
        }
        return visible;
    }

    /** 决策是否对当前调用者可见（口径-6）。 */
    private boolean isDecisionVisible(RouteDecisionSnapshot d) {
        if (isHiddenNode(d.reporterSysid())) {
            return false;
        }
        for (int node : d.pathNodes()) {
            if (isHiddenNode(node)) {
                return false;
            }
        }
        return true;
    }

    /** 显式租户域的决策可见性（口径-6，供无 ThreadLocal 的 WS 推送线程使用）。 */
    private boolean isDecisionVisibleForScope(RouteDecisionSnapshot d, Integer tenantScope) {
        if (isHiddenNodeForScope(d.reporterSysid(), tenantScope)) {
            return false;
        }
        for (int node : d.pathNodes()) {
            if (isHiddenNodeForScope(node, tenantScope)) {
                return false;
            }
        }
        return true;
    }

    /** 节点对调用者不可见：非机队节点（基础设施）永不算隐藏；其余走统一 visibility 口径。 */
    private boolean isHiddenNode(int node) {
        if (registry != null && !registry.isKnownDevice(node)) {
            return false;
        }
        return !TenantVisibilityGuard.isVisible(registry, node);
    }

    /** 节点对显式租户域不可见：非机队节点仍按公共基础设施放行；未知/未归属/无注册表按 fail-closed。 */
    private boolean isHiddenNodeForScope(int node, Integer tenantScope) {
        if (tenantScope == null) {
            return false;
        }
        if (registry != null && !registry.isKnownDevice(node)) {
            return false;
        }
        return registry == null || !registry.isVisibleToScope(tenantScope, node);
    }

    /** 当前状态版本号。 */
    public long currentVersion() {
        return version.get();
    }

    /** 获取当前切换策略。 */
    public String getCurrentStrategy() {
        return currentStrategy;
    }

    /**
     * 设置切换策略（运行时热更新，FR-4.4.2）。
     *
     * @param strategy 策略名称（NEAR_FIRST/DELAY_OPTIMAL/BANDWIDTH_OPTIMAL/RELIABILITY_OPTIMAL）
     * @return 是否设置成功
     */
    public boolean setStrategy(String strategy) {
        if (strategy == null || strategy.isBlank()) {
            return false;
        }
        String upper = strategy.toUpperCase();
        if (!upper.equals("NEAR_FIRST") && !upper.equals("DELAY_OPTIMAL")
                && !upper.equals("BANDWIDTH_OPTIMAL") && !upper.equals("RELIABILITY_OPTIMAL")) {
            return false;
        }
        this.currentStrategy = upper;
        version.incrementAndGet();
        log.info("sat-link strategy set to: {}", upper);
        return true;
    }

    // =====================================================================
    // @EventListener：监听 MavlinkMessageEvent 自行处理卫星链路消息
    // =====================================================================

    @EventListener(condition = "#event.msgId == T(io.aerofleet.mavlink.messages.SatLinkStatusMsg).ID")
    public void onSatLinkStatusEvent(MavlinkMessageEvent event) {
        onSatLinkStatus(event.getSysid(), (SatLinkStatusMsg) event.getMessage());
    }

    @EventListener(condition = "#event.msgId == T(io.aerofleet.mavlink.messages.SatPassScheduleMsg).ID")
    public void onSatPassScheduleEvent(MavlinkMessageEvent event) {
        onSatPassSchedule(event.getSysid(), (SatPassScheduleMsg) event.getMessage());
    }

    @EventListener(condition = "#event.msgId == T(io.aerofleet.mavlink.messages.HierarchicalRouteDecisionMsg).ID")
    public void onHierarchicalRouteDecisionEvent(MavlinkMessageEvent event) {
        onHierarchicalRouteDecision(event.getSysid(), (HierarchicalRouteDecisionMsg) event.getMessage());
    }
}
