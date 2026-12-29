package io.aerofleet.cloud.api.pusher;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.aerofleet.cloud.api.service.SatLinkMonitorService;
import io.aerofleet.cloud.api.ws.TelemetryWebSocketHandler;
import io.aerofleet.cloud.gateway.DeviceRegistry;
import io.aerofleet.cloud.security.TenantContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 卫星链路 WebSocket 推送（M7 星-空-地多层级中继）。
 * <p>
 * 2Hz @Scheduled 检测链路状态变化，按租户域逐份渲染后经
 * {@link TelemetryWebSocketHandler#broadcastByTenantScope} 投递：卫星链路状态/过境计划（satId 非机队设备）
 * 属公共基础设施域可见，路由决策仅保留 reporter 与 pathNodes 中已登记设备对当前域全部可见的条目。
 * 连接数为 0 时跳过（仿 MeshTopologyPusher 范式）。
 * <p>
 * 推送格式：
 * <pre>
 * {"type":"sat-link","version":N,"satLinks":[...],"passes":[...],"routeDecisions":[...]}
 * </pre>
 */
@Component
public class SatLinkPusher {

    private static final Logger log = LoggerFactory.getLogger(SatLinkPusher.class);

    private final TelemetryWebSocketHandler handler;
    private final SatLinkMonitorService monitorService;
    private final ObjectMapper mapper;
    /** 设备归属解析（逐租户域过滤路由决策 pathNodes 用；null=兼容单测，租户域 fail-closed）。 */
    private final DeviceRegistry registry;
    private volatile long lastPushedVersion = 0;

    @Autowired
    public SatLinkPusher(TelemetryWebSocketHandler handler,
                         SatLinkMonitorService monitorService,
                         ObjectMapper mapper,
                         DeviceRegistry registry) {
        this.handler = handler;
        this.monitorService = monitorService;
        this.mapper = mapper;
        this.registry = registry;
    }

    /** 兼容构造（单测/旧装配）：无注册表 ⇒ 租户域看不到任何路由决策，全局域照常。 */
    public SatLinkPusher(TelemetryWebSocketHandler handler,
                         SatLinkMonitorService monitorService,
                         ObjectMapper mapper) {
        this(handler, monitorService, mapper, null);
    }

    /**
     * 2Hz 推送检测：版本号变化时组装帧广播。
     * 连接数为 0 时跳过。
     */
    @Scheduled(fixedDelay = 500)
    public void pushOnce() {
        if (handler.connectionCount() == 0) {
            return;
        }
        long currentVersion = monitorService.currentVersion();
        if (currentVersion == lastPushedVersion) {
            return;
        }
        lastPushedVersion = currentVersion;
        try {
            // 调度线程没有请求上下文，先把全量快照取出，再由 renderFrame 按域逐份裁剪。
            Map<Integer, SatLinkMonitorService.SatLinkSnapshot> allLinks =
                    monitorService.getAllLinkStatuses();
            List<SatLinkMonitorService.RouteDecisionSnapshot> allDecisions =
                    monitorService.getRouteDecisions();
            String strategy = monitorService.getCurrentStrategy();
            // satLinks/passes/strategy 属公共基础设施：每个在线域（含租户 / 全局）都渲染同一份；
            // 路由决策含 reporter 与 pathNodes 两端 sysid，必须逐域判定「任一端不可见即整条隐藏」。
            handler.broadcastByTenantScope(scope -> renderFrame(scope, currentVersion, allLinks, allDecisions, strategy));
        } catch (Exception e) {
            log.warn("sat-link push failed: {}", e.getMessage());
        }
    }

    /**
     * 渲染某租户域（null=全局域）可见的整帧 JSON。
     * <p>
     * 路由决策口径与 {@link SatLinkMonitorService#getRouteDecisions()} 一致：上报节点及 pathNodes 中
     * 每个已登记设备都必须对该域可见（未登记的基础设施编号不参与过滤）。无注册表时租户域
     * fail-closed（不含任何决策），全局域照常。
     */
    private String renderFrame(Integer scope, long version,
                               Map<Integer, SatLinkMonitorService.SatLinkSnapshot> allLinks,
                               List<SatLinkMonitorService.RouteDecisionSnapshot> allDecisions,
                               String strategy) {
        try {
            Map<String, Object> frame = new LinkedHashMap<>();
            frame.put("type", "sat-link");
            frame.put("version", version);

            List<Map<String, Object>> satLinks = new ArrayList<>();
            for (SatLinkMonitorService.SatLinkSnapshot s : allLinks.values()) {
                Map<String, Object> v = new LinkedHashMap<>();
                v.put("satId", s.satId());
                v.put("visible", s.visible() != 0);
                v.put("elevationDeg", s.elevationDeg());
                v.put("delayMs", s.delayMs());
                v.put("bandwidthMbps", s.bandwidthMbps());
                v.put("simulated", s.simulated());
                satLinks.add(v);
            }
            frame.put("satLinks", satLinks);

            List<Map<String, Object>> routeDecisions = new ArrayList<>();
            for (SatLinkMonitorService.RouteDecisionSnapshot d : allDecisions) {
                if (!decisionVisible(scope, d)) {
                    continue;
                }
                Map<String, Object> v = new LinkedHashMap<>();
                v.put("sysid", d.reporterSysid());
                v.put("chosenLayer", d.chosenLayer() == 255 ? null : d.chosenLayer());
                v.put("estimatedDelayMs", d.estimatedDelayMs() == 65535 ? -1 : d.estimatedDelayMs());
                v.put("pathNodes", d.pathNodes());
                v.put("decisionReason", d.decisionReason());
                v.put("timestamp", d.timestamp());
                routeDecisions.add(v);
            }
            frame.put("routeDecisions", routeDecisions);
            frame.put("strategy", strategy);
            return mapper.writeValueAsString(frame);
        } catch (Exception e) {
            log.warn("sat-link render failed (scope={}): {}", scope, e.getMessage());
            return null;
        }
    }

    /** 路由决策是否可发给该域：上报节点与 pathNodes 中所有已登记设备都必须可见。 */
    private boolean decisionVisible(Integer scope, SatLinkMonitorService.RouteDecisionSnapshot d) {
        if (scope == null) {
            return true;
        }
        if (TenantContext.NO_ACCESS.equals(scope)) {
            return false;
        }
        if (!visible(scope, d.reporterSysid())) {
            return false;
        }
        for (int node : d.pathNodes()) {
            if (!visible(scope, node)) {
                return false;
            }
        }
        return true;
    }

    /**
     * 节点在该租户域是否可见：未登记的基础设施编号（HAPS/卫星等）按公共态势恒可见，
     * 已登记设备必须归属该租户（无注册表时租户 fail-closed，全局域前面已放行）。
     */
    private boolean visible(Integer scope, int node) {
        if (registry == null) {
            return false;
        }
        if (!registry.isKnownDevice(node)) {
            return true;
        }
        return registry.isVisibleToScope(scope, node);
    }
}
