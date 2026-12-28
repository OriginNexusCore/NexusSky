package io.aerofleet.cloud.api.pusher;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.aerofleet.cloud.api.dto.MeshNodeSnapshot;
import io.aerofleet.cloud.api.dto.MeshNodeSnapshot.NeighborDto;
import io.aerofleet.cloud.api.service.MeshTopologyService;
import io.aerofleet.cloud.api.ws.TelemetryWebSocketHandler;
import io.aerofleet.cloud.gateway.DeviceRegistry;
import io.aerofleet.cloud.security.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Mesh 拓扑变化 WebSocket 推送（M5 应急 mesh，FR-29）。
 * <p>
 * 2Hz @Scheduled 检测拓扑变化，1 秒 debounce 抑制事件风暴；帧按租户域逐份渲染投递
 * （{@link TelemetryWebSocketHandler#broadcastByTenantScope}）：嵌套 snapshot 与 from/to 事件
 * 不能用单 ownerKey 分区，改为按「该域可见的设备」为每个在线租户域各渲一份——
 * 节点只含本域可见设备、事件两端都可见才出现、neighborCount 只数可见邻居（口径-6）。
 * <p>
 * 推送格式：
 * <pre>
 * {"type":"mesh-topology","version":N,"events":[...],"snapshot":{...}}
 * </pre>
 * 事件类型：NODE_JOINED / NODE_LEFT / LINK_UP / LINK_DOWN / ROUTE_CHANGED。
 * <p>
 * 节点离线判定：6s 未上报视为离线 → 生成 NODE_LEFT 事件。
 */
@Component
public class MeshTopologyPusher {

    private static final Logger log = LoggerFactory.getLogger(MeshTopologyPusher.class);

    private final TelemetryWebSocketHandler handler;
    private final MeshTopologyService topologyService;
    private final ObjectMapper mapper;
    /** 设备归属解析（逐租户域出帧用；null=单测姿势——租户域 fail-closed、全局域照常）。 */
    private final DeviceRegistry registry;

    /** debounce 阈值（ms）。 */
    private static final long DEBOUNCE_MS = 1000;
    /** debounce 窗口：事件 key → 最近一次时间戳，窗口外 key 由 prune 丢弃。 */
    private final DebounceWindow debounce = new DebounceWindow(DEBOUNCE_MS);

    @Autowired
    public MeshTopologyPusher(TelemetryWebSocketHandler handler,
                              MeshTopologyService topologyService,
                              ObjectMapper mapper,
                              DeviceRegistry registry) {
        this.handler = handler;
        this.topologyService = topologyService;
        this.mapper = mapper;
        this.registry = registry;
    }

    /** 兼容构造（单测）：无注册表 ⇒ 租户域无可见设备（fail-closed），全局域照常。 */
    public MeshTopologyPusher(TelemetryWebSocketHandler handler,
                              MeshTopologyService topologyService,
                              ObjectMapper mapper) {
        this(handler, topologyService, mapper, null);
    }

    /**
     * 2Hz 推送检测（FR-29）：调用 detectChanges()，若有变化则逐租户域渲染事件帧投递。
     * 连接数为 0 时跳过（仿 HardwarePusher 范式）。
     */
    @Scheduled(fixedDelay = 500)
    public void pushOnce() {
        if (handler.connectionCount() == 0) {
            return;
        }
        try {
            List<MeshTopologyService.MeshTopologyEvent> events = topologyService.detectChanges();
            if (events.isEmpty()) {
                return;
            }
            // debounce：同一事件 1 秒内只推送最后一次；先裁掉窗口外 key，避免 O(N²) 事件组合无限累积
            long now = System.currentTimeMillis();
            debounce.prune(now);
            List<MeshTopologyService.MeshTopologyEvent> filtered = new ArrayList<>();
            for (MeshTopologyService.MeshTopologyEvent e : events) {
                if (debounce.allow(eventKey(e), now)) {
                    filtered.add(e);
                }
            }
            if (filtered.isEmpty()) {
                return;
            }
            handler.broadcastByTenantScope(scope -> renderFrame(scope, filtered));
        } catch (Exception e) {
            log.warn("mesh topology push failed: {}", e.getMessage());
        }
    }

    /** 渲染某租户域（null=全局域）可见的整帧 JSON；序列化失败返回 null（不阻塞其它域）。 */
    private String renderFrame(Integer scope, List<MeshTopologyService.MeshTopologyEvent> events) {
        try {
            return mapper.writeValueAsString(buildFrame(scope, events));
        } catch (Exception e) {
            log.warn("mesh topology frame serialize failed (scope={}): {}", scope, e.getMessage());
            return null;
        }
    }

    /** 构建某租户域可见的推送帧（口径-6：节点 / 邻居计数 / 事件均按域可见性过滤）。 */
    Map<String, Object> buildFrame(Integer scope, List<MeshTopologyService.MeshTopologyEvent> events) {
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("type", "mesh-topology");
        frame.put("version", topologyService.currentVersion());
        List<Map<String, Object>> eventList = new ArrayList<>();
        for (MeshTopologyService.MeshTopologyEvent e : events) {
            // 事件两端都可见才出现（任一端不可见即整条隐藏）
            if (!visible(scope, e.fromSysid()) || !visible(scope, e.toSysid())) {
                continue;
            }
            Map<String, Object> ev = new LinkedHashMap<>();
            ev.put("type", e.type().name());
            ev.put("from", e.fromSysid());
            ev.put("to", e.toSysid());
            ev.put("timestamp", e.timestamp());
            eventList.add(ev);
        }
        frame.put("events", eventList);
        Map<String, Object> snapshot = new LinkedHashMap<>();
        Map<Integer, MeshNodeSnapshot> all = topologyService.getAllSnapshots();
        List<Map<String, Object>> nodes = new ArrayList<>();
        for (MeshNodeSnapshot s : all.values()) {
            if (!visible(scope, s.sysid)) {
                continue;
            }
            int neighborCount = 0;
            for (NeighborDto n : s.neighbors) {
                if (visible(scope, n.sysid())) {
                    neighborCount++;
                }
            }
            Map<String, Object> nv = new LinkedHashMap<>();
            nv.put("sysid", s.sysid);
            nv.put("lastUpdateMs", s.lastUpdateMs);
            nv.put("neighborCount", neighborCount);
            nodes.add(nv);
        }
        snapshot.put("nodeCount", nodes.size());
        snapshot.put("nodes", nodes);
        frame.put("snapshot", snapshot);
        return frame;
    }

    /**
     * 设备在该租户域是否可见（null=全局域全可见；租户域取 DeviceRegistry 归属；无注册表 fail-closed）。
     * <p>{@code sysid == 0} 是单端事件（NODE_JOINED / TOWER_ONLINE 等）的「无目标」哨兵，不是设备；
     * NO_ACCESS 哨兵域恒不可见。</p>
     */
    private boolean visible(Integer scope, int sysid) {
        if (scope == null) {
            return true;
        }
        if (TenantContext.NO_ACCESS.equals(scope)) {
            return false;
        }
        if (sysid == 0) {
            return true;
        }
        return registry != null && registry.isVisibleToScope(scope, sysid);
    }

    /** 事件去重 key。 */
    private static String eventKey(MeshTopologyService.MeshTopologyEvent e) {
        return e.type().name() + ":" + e.fromSysid() + ":" + e.toSysid();
    }

    /** 当前 debounce 窗口内 key 数（测试用：断言缓存有界，不随历史事件增长）。 */
    int debounceCacheSize() {
        return debounce.size();
    }
}
