package io.aerofleet.cloud.api.pusher;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.aerofleet.cloud.api.service.SatLinkMonitorService;
import io.aerofleet.cloud.api.ws.TelemetryWebSocketHandler;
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
 * 2Hz @Scheduled 检测链路状态变化，{@link TelemetryWebSocketHandler#broadcastByTenantScope}：
 * 卫星链路/策略属公共基础设施，路由决策按租户域过滤 reporter 与 pathNodes 后逐域渲染。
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
    private volatile long lastPushedVersion = 0;

    public SatLinkPusher(TelemetryWebSocketHandler handler,
                         SatLinkMonitorService monitorService,
                         ObjectMapper mapper) {
        this.handler = handler;
        this.monitorService = monitorService;
        this.mapper = mapper;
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
            List<Map<String, Object>> satLinks = new ArrayList<>();
            for (SatLinkMonitorService.SatLinkSnapshot s : monitorService.getAllLinkStatuses().values()) {
                Map<String, Object> v = new LinkedHashMap<>();
                v.put("satId", s.satId());
                v.put("visible", s.visible() != 0);
                v.put("elevationDeg", s.elevationDeg());
                v.put("delayMs", s.delayMs());
                v.put("bandwidthMbps", s.bandwidthMbps());
                v.put("simulated", s.simulated());
                satLinks.add(v);
            }
            String strategy = monitorService.getCurrentStrategy();
            handler.broadcastByTenantScope(scope -> renderFrame(scope, currentVersion, satLinks, strategy));
        } catch (Exception e) {
            log.warn("sat-link push failed: {}", e.getMessage());
        }
    }

    /** 渲染指定租户域的路由决策帧；satLinks/strategy 公共，routeDecisions 两端均按该域过滤。 */
    private String renderFrame(Integer scope, long version, List<Map<String, Object>> satLinks,
                               String strategy) {
        try {
            Map<String, Object> frame = new LinkedHashMap<>();
            frame.put("type", "sat-link");
            frame.put("version", version);
            frame.put("satLinks", satLinks);

            List<Map<String, Object>> routeDecisions = new ArrayList<>();
            for (SatLinkMonitorService.RouteDecisionSnapshot d : monitorService.getRouteDecisionsForScope(scope)) {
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
            log.warn("sat-link frame render failed (scope={}): {}", scope, e.getMessage());
            return null;
        }
    }
}
