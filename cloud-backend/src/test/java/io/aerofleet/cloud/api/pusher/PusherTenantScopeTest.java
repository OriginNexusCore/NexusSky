package io.aerofleet.cloud.api.pusher;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.aerofleet.cloud.api.dto.CellTowerSnapshot;
import io.aerofleet.cloud.api.dto.MeshNodeSnapshot;
import io.aerofleet.cloud.api.service.CellTowerTopologyService;
import io.aerofleet.cloud.api.service.MeshTopologyService;
import io.aerofleet.cloud.api.service.SatLinkMonitorService;
import io.aerofleet.cloud.api.ws.TelemetryWebSocketHandler;
import io.aerofleet.cloud.gateway.DeviceRegistry;
import io.aerofleet.cloud.security.TenantContext;
import io.aerofleet.cloud.security.JwtTokenProvider;
import io.aerofleet.cloud.security.Role;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpHeaders;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.awaitility.Awaitility.await;

/**
 * 拓扑推送按租户域逐份渲染（口径-6，2026-12-29 PR-E）。
 * <p>
 * 修复背景：{@code MeshTopologyPusher} / {@code CellTowerPusher} 的帧是嵌套 snapshot + from/to 事件，
 * {@code tryBroadcastByDeviceOwner} 的分区器只认顶层 list 的 {@code sysid} 字段 → 恒返回 false →
 * 退回 {@code broadcastPublicInfra} 全员广播含全租户 sysid 的帧；{@code DisasterCommPusher} 的分簇 / QoS
 * 帧同样整帧公共通道。现三个 pusher 都改走 {@code broadcastByTenantScope}：按域过滤后再渲染。
 * <p>
 * 测试姿势：mock 掉 handler，用 ArgumentCaptor 抓出 renderer 直接对各域取值验证（不经 socket）。
 */
@DisplayName("拓扑推送按租户域逐份渲染（口径-6，PR-E）")
class PusherTenantScopeTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 租户 7：设备 1、3；租户 8：设备 2。 */
    private static DeviceRegistry registry() {
        DeviceRegistry r = new DeviceRegistry();
        r.registerIfAbsent(1);
        r.assignTenant(1, 7);
        r.registerIfAbsent(2);
        r.assignTenant(2, 8);
        r.registerIfAbsent(3);
        r.assignTenant(3, 7);
        return r;
    }

    private static TelemetryWebSocketHandler mockHandler() {
        TelemetryWebSocketHandler handler = mock(TelemetryWebSocketHandler.class);
        when(handler.connectionCount()).thenReturn(1);
        return handler;
    }

    @SuppressWarnings("unchecked")
    private static Function<Integer, String> captureRenderer(TelemetryWebSocketHandler handler) {
        ArgumentCaptor<Function<Integer, String>> captor =
                ArgumentCaptor.forClass(Function.class);
        verify(handler).broadcastByTenantScope(captor.capture());
        return captor.getValue();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parse(String json) throws Exception {
        return MAPPER.readValue(json, Map.class);
    }

    // =====================================================================
    // MeshTopologyPusher
    // =====================================================================

    private static MeshTopologyService meshTopology() {
        MeshTopologyService topology = mock(MeshTopologyService.class);
        when(topology.currentVersion()).thenReturn(9L);
        when(topology.getAllSnapshots()).thenReturn(Map.of(
                1, new MeshNodeSnapshot(1, 100L, List.of(
                        new MeshNodeSnapshot.NeighborDto(2, -60, "GOOD"),
                        new MeshNodeSnapshot.NeighborDto(3, -55, "EXCELLENT"))),
                2, new MeshNodeSnapshot(2, 200L, List.of(
                        new MeshNodeSnapshot.NeighborDto(1, -60, "GOOD")))));
        when(topology.detectChanges()).thenReturn(List.of(
                new MeshTopologyService.MeshTopologyEvent(
                        MeshTopologyService.EventType.NODE_JOINED, 1, 0, 1L),
                new MeshTopologyService.MeshTopologyEvent(
                        MeshTopologyService.EventType.LINK_UP, 1, 3, 2L),
                new MeshTopologyService.MeshTopologyEvent(
                        MeshTopologyService.EventType.LINK_UP, 1, 2, 3L)));
        return topology;
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("Mesh：节点/邻居计数/事件按域过滤（事件两端都可见；单端哨兵 to=0 不算设备）")
    void meshPusherRendersPerTenantScope() throws Exception {
        TelemetryWebSocketHandler handler = mockHandler();
        DeviceRegistry registry = registry();
        // NO_ACCESS 哨兵即使被误写入设备归属，也不能通过显式域可见性拿到设备。
        registry.registerIfAbsent(9);
        registry.assignTenant(9, TenantContext.NO_ACCESS);
        assertThat(registry.isVisibleToScope(TenantContext.NO_ACCESS, 9)).isFalse();
        MeshTopologyPusher pusher = new MeshTopologyPusher(handler, meshTopology(), MAPPER, registry);

        pusher.pushOnce();
        Function<Integer, String> renderer = captureRenderer(handler);

        // 租户 7：节点 1（邻居 2 隐藏、3 可见 → neighborCount=1）；事件 NODE_JOINED(1,0) 与 LINK_UP(1,3) 可见，LINK_UP(1,2) 隐藏
        Map<String, Object> frame7 = parse(renderer.apply(7));
        Map<String, Object> snap7 = (Map<String, Object>) frame7.get("snapshot");
        assertThat(snap7.get("nodeCount")).isEqualTo(1);
        List<Map<String, Object>> nodes7 = (List<Map<String, Object>>) snap7.get("nodes");
        assertThat(nodes7).extracting(n -> n.get("sysid")).containsExactly(1);
        assertThat(nodes7.get(0).get("neighborCount")).isEqualTo(1);
        List<Map<String, Object>> events7 = (List<Map<String, Object>>) frame7.get("events");
        assertThat(events7).hasSize(2);
        assertThat(events7).anySatisfy(e -> {
            assertThat(e).containsEntry("from", 1).containsEntry("to", 3);
        });

        // 租户 8：只有节点 2；事件全隐藏（都涉及 1）
        Map<String, Object> frame8 = parse(renderer.apply(8));
        Map<String, Object> snap8 = (Map<String, Object>) frame8.get("snapshot");
        assertThat(snap8.get("nodeCount")).isEqualTo(1);
        assertThat((List<Map<String, Object>>) snap8.get("nodes"))
                .extracting(n -> n.get("sysid")).containsExactly(2);
        assertThat((List<?>) frame8.get("events")).isEmpty();

        // 全局域：全量（2 节点、3 事件）
        Map<String, Object> global = parse(renderer.apply(null));
        Map<String, Object> snapGlobal = (Map<String, Object>) global.get("snapshot");
        assertThat(snapGlobal.get("nodeCount")).isEqualTo(2);
        assertThat((List<?>) global.get("events")).hasSize(3);
    }

    @Test
    @DisplayName("Mesh：无注册表（单测兼容构造）时租户域 fail-closed、全局域照常")
    void meshPusherWithoutRegistryFailsClosedForTenants() throws Exception {
        TelemetryWebSocketHandler handler = mockHandler();
        MeshTopologyPusher pusher = new MeshTopologyPusher(handler, meshTopology(), MAPPER);

        pusher.pushOnce();
        Function<Integer, String> renderer = captureRenderer(handler);

        Map<String, Object> frame7 = parse(renderer.apply(7));
        Map<String, Object> snap7 = (Map<String, Object>) frame7.get("snapshot");
        assertThat(snap7.get("nodeCount")).isEqualTo(0);
        assertThat((List<?>) frame7.get("events")).isEmpty();

        Map<String, Object> global = parse(renderer.apply(null));
        Map<String, Object> snapGlobal = (Map<String, Object>) global.get("snapshot");
        assertThat(snapGlobal.get("nodeCount")).isEqualTo(2);
    }

    // =====================================================================
    // CellTowerPusher
    // =====================================================================

    private static CellTowerTopologyService cellTowerTopology() {
        CellTowerTopologyService topology = mock(CellTowerTopologyService.class);
        when(topology.currentVersion()).thenReturn(3L);
        when(topology.getAllSnapshots()).thenReturn(Map.of(
                1, new CellTowerSnapshot(1, 0, 399000000, 1163000000, 2000, 10, 50, 100L, List.of()),
                2, new CellTowerSnapshot(2, 1, 399000000, 1163000000, 1500, 20, 60, 200L, List.of())));
        when(topology.getAllTerminals()).thenReturn(Map.of(
                1001, new CellTowerSnapshot.TerminalInfo(1001, 0, 1),
                1002, new CellTowerSnapshot.TerminalInfo(1002, 0, 2)));
        when(topology.detectChanges()).thenReturn(List.of(
                new CellTowerTopologyService.CellTowerEvent(
                        CellTowerTopologyService.EventType.TOWER_ONLINE, 1, 0, 1L),
                new CellTowerTopologyService.CellTowerEvent(
                        CellTowerTopologyService.EventType.HANDOVER, 1, 2, 2L)));
        return topology;
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("基站：基站/终端计数/事件按域过滤")
    void cellTowerPusherRendersPerTenantScope() throws Exception {
        TelemetryWebSocketHandler handler = mockHandler();
        CellTowerPusher pusher = new CellTowerPusher(
                handler, cellTowerTopology(), MAPPER, registry());

        pusher.pushOnce();
        Function<Integer, String> renderer = captureRenderer(handler);

        // 租户 7：基站 1；terminalCount=1（接在基站 1 的终端）；事件 TOWER_ONLINE(1,0) 可见、HANDOVER(1,2) 两端不全可见 → 隐藏
        Map<String, Object> frame7 = parse(renderer.apply(7));
        Map<String, Object> snap7 = (Map<String, Object>) frame7.get("snapshot");
        assertThat(snap7.get("towerCount")).isEqualTo(1);
        assertThat(snap7.get("terminalCount")).isEqualTo(1);
        assertThat((List<Map<String, Object>>) snap7.get("towers"))
                .extracting(t -> t.get("sysid")).containsExactly(1);
        assertThat((List<?>) frame7.get("events")).hasSize(1);

        // 租户 8：基站 2、terminalCount=1、事件全隐藏
        Map<String, Object> frame8 = parse(renderer.apply(8));
        Map<String, Object> snap8 = (Map<String, Object>) frame8.get("snapshot");
        assertThat(snap8.get("towerCount")).isEqualTo(1);
        assertThat(snap8.get("terminalCount")).isEqualTo(1);
        assertThat((List<?>) frame8.get("events")).isEmpty();

        // 全局域：全量
        Map<String, Object> global = parse(renderer.apply(null));
        Map<String, Object> snapGlobal = (Map<String, Object>) global.get("snapshot");
        assertThat(snapGlobal.get("towerCount")).isEqualTo(2);
        assertThat(snapGlobal.get("terminalCount")).isEqualTo(2);
        assertThat((List<?>) global.get("events")).hasSize(2);
    }

    // =====================================================================
    // DisasterCommPusher
    // =====================================================================

    private static Map<String, Object> clusterTopology() {
        Map<String, Object> c1 = new LinkedHashMap<>();
        c1.put("clusterId", 1);
        c1.put("clusterHead", 1);
        c1.put("members", List.of(1, 2, 3));
        c1.put("memberCount", 3);
        Map<String, Object> c2 = new LinkedHashMap<>();
        c2.put("clusterId", 2);
        c2.put("clusterHead", 2);
        c2.put("members", List.of(2));
        c2.put("memberCount", 1);
        Map<String, Object> topology = new LinkedHashMap<>();
        topology.put("clusterCount", 2);
        topology.put("clusters", List.of(c1, c2));
        return topology;
    }

    private static Map<String, Object> qosStatus() {
        Map<String, Object> q1 = new LinkedHashMap<>();
        q1.put("routeId", 1);
        q1.put("sourceSysid", 1);
        q1.put("targetSysid", 3);
        Map<String, Object> q2 = new LinkedHashMap<>();
        q2.put("routeId", 2);
        q2.put("sourceSysid", 2);
        q2.put("targetSysid", 1);
        Map<String, Object> q3 = new LinkedHashMap<>();
        q3.put("routeId", 3);
        q3.put("sourceSysid", 1);
        q3.put("targetSysid", 0); // 广播哨兵
        Map<String, Object> qos = new LinkedHashMap<>();
        qos.put("queueCount", 3);
        qos.put("queues", List.of(q1, q2, q3));
        return qos;
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("灾害分簇：簇头不可见整簇隐藏 + 成员逐个过滤 + 计数同步")
    void disasterClusterFiltersByTenant() throws Exception {
        TelemetryWebSocketHandler handler = mockHandler();
        DisasterCommPusher pusher = new DisasterCommPusher(handler, MAPPER, registry());

        pusher.pushClusterTopology(clusterTopology());
        Function<Integer, String> renderer = captureRenderer(handler);

        Map<String, Object> frame7 = parse(renderer.apply(7));
        Map<String, Object> topo7 = (Map<String, Object>) frame7.get("topology");
        assertThat(topo7.get("clusterCount")).isEqualTo(1);
        List<Map<String, Object>> clusters7 = (List<Map<String, Object>>) topo7.get("clusters");
        assertThat(clusters7).hasSize(1);
        assertThat(clusters7.get(0).get("clusterId")).isEqualTo(1);
        assertThat((List<Integer>) clusters7.get(0).get("members")).containsExactly(1, 3);
        assertThat(clusters7.get(0).get("memberCount")).isEqualTo(2);

        // 租户 8：簇 2（头 2）可见但成员 2 在租户 8 → 保留；簇 1 头 1 不可见 → 整簇隐藏
        Map<String, Object> frame8 = parse(renderer.apply(8));
        Map<String, Object> topo8 = (Map<String, Object>) frame8.get("topology");
        assertThat(topo8.get("clusterCount")).isEqualTo(1);
        Map<String, Object> c8 = ((List<Map<String, Object>>) topo8.get("clusters")).get(0);
        assertThat(c8.get("clusterId")).isEqualTo(2);
        assertThat((List<Integer>) c8.get("members")).containsExactly(2);

        Map<String, Object> global = parse(renderer.apply(null));
        Map<String, Object> topoG = (Map<String, Object>) global.get("topology");
        assertThat(topoG.get("clusterCount")).isEqualTo(2);
        Map<String, Object> cG = ((List<Map<String, Object>>) topoG.get("clusters")).get(0);
        assertThat((List<Integer>) cG.get("members")).containsExactly(1, 2, 3);
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("灾害 QoS：两端都可见才保留（targetSysid=0 广播哨兵不算设备）")
    void disasterQosFiltersByTenant() throws Exception {
        TelemetryWebSocketHandler handler = mockHandler();
        DisasterCommPusher pusher = new DisasterCommPusher(handler, MAPPER, registry());

        pusher.pushQoSStatus(qosStatus());
        Function<Integer, String> renderer = captureRenderer(handler);

        Map<String, Object> qos7 = (Map<String, Object>) parse(renderer.apply(7)).get("qos");
        assertThat(qos7.get("queueCount")).isEqualTo(2);
        List<Map<String, Object>> queues7 = (List<Map<String, Object>>) qos7.get("queues");
        assertThat(queues7).extracting(q -> q.get("routeId")).containsExactly(1, 3);

        // 租户 8：q2 的 target=1 不可见 → 无队列
        Map<String, Object> qos8 = (Map<String, Object>) parse(renderer.apply(8)).get("qos");
        assertThat(qos8.get("queueCount")).isEqualTo(0);

        Map<String, Object> qosG = (Map<String, Object>) parse(renderer.apply(null)).get("qos");
        assertThat(qosG.get("queueCount")).isEqualTo(3);
    }

    @Test
    @DisplayName("灾害状态帧（无 sysid 标量）仍走公共基础设施通道")
    void disasterStatusStaysPublicInfra() {
        TelemetryWebSocketHandler handler = mockHandler();
        DisasterCommPusher pusher = new DisasterCommPusher(handler, MAPPER, registry());

        pusher.pushDisasterStatus(Map.of("mode", "active"));

        verify(handler).broadcastPublicInfra(anyString());
    }

    // =====================================================================
    // SatLinkPusher
    // =====================================================================

    private static SatLinkMonitorService satLinkMonitor() {
        SatLinkMonitorService monitor = mock(SatLinkMonitorService.class);
        when(monitor.currentVersion()).thenReturn(5L);
        when(monitor.getAllLinkStatuses()).thenReturn(Map.of(
                10, new SatLinkMonitorService.SatLinkSnapshot(
                        10, 1, 45, 180, 80, 25, 100_000L, 3, 50_000L, true)));
        when(monitor.getCurrentStrategy()).thenReturn("NEAR_FIRST");
        when(monitor.getRouteDecisions()).thenReturn(List.of(
                // reporter 1（租户 7）：路径 200 是基础设施，两端与 reporter 都可见 → 租户 7 保留
                new SatLinkMonitorService.RouteDecisionSnapshot(
                        0, 4, 2, 40, List.of(1, 200, 3), 0, "near", 1000L, 1),
                // reporter 1（租户 7）：路径混入租户 8 的已登记设备 2 → 必须整条隐藏
                new SatLinkMonitorService.RouteDecisionSnapshot(
                        0, 4, 2, 40, List.of(1, 2), 0, "near", 1001L, 1),
                // reporter 2（租户 8）：路径 2 → 300（基础设施）→ 同租户，无租户 7 节点 → 租户 8 保留
                new SatLinkMonitorService.RouteDecisionSnapshot(
                        0, 4, 2, 40, List.of(2, 300), 0, "near", 1002L, 2),
                // reporter 999 未知基础设施：路径含租户 7 可见设备 1 → 基础设施 reporter 也按两端判定
                new SatLinkMonitorService.RouteDecisionSnapshot(
                        0, 4, 2, 40, List.of(999, 1), 0, "near", 1003L, 999)));
        return monitor;
    }

    private static List<Integer> decisionTimestamps(Integer scope, Function<Integer, String> renderer) {
        Map<String, Object> frame = parseUnchecked(renderer.apply(scope));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> decisions = (List<Map<String, Object>>) frame.get("routeDecisions");
        return decisions.stream().map(d -> ((Number) d.get("timestamp")).intValue()).toList();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parseUnchecked(String json) {
        try {
            return MAPPER.readValue(json, Map.class);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    @DisplayName("卫星路由决策：逐域过滤 reporter 与 pathNodes 已登记设备（任一端不可见整条隐藏），公共卫星状态仍各域可见")
    void satLinkPusherRendersPerTenantScope() throws Exception {
        TelemetryWebSocketHandler handler = mockHandler();
        SatLinkPusher pusher = new SatLinkPusher(handler, satLinkMonitor(), MAPPER, registry());

        pusher.pushOnce();
        Function<Integer, String> renderer = captureRenderer(handler);

        // 租户 7：保留 1000（两端可见 + 基础设施 200），隐藏 1001（路径含租户 8 设备 2）与 1002（reporter 2）；
        // 1003 的 reporter 999 是未登记基础设施，但路径含租户 7 的 1。
        @SuppressWarnings("unchecked")
        Map<String, Object> frame7 = parse(renderer.apply(7));
        List<Map<String, Object>> decisions7 = (List<Map<String, Object>>) frame7.get("routeDecisions");
        assertThat(decisionTimestamps(7, renderer)).containsExactly(1000, 1003);
        @SuppressWarnings("unchecked")
        List<Integer> firstPath = (List<Integer>) decisions7.get(0).get("pathNodes");
        assertThat(firstPath)
                .containsExactly(1, 200, 3);
        assertThat((List<?>) frame7.get("satLinks")).hasSize(1);
        assertThat(frame7.get("strategy")).isEqualTo("NEAR_FIRST");

        // 租户 8：1002 保留；1001 的 reporter 1 不可见，1003 的路径含租户 7 的 1 → 均隐藏
        assertThat(decisionTimestamps(8, renderer)).containsExactly(1002);

        // 全局域：不过滤，四条全在
        assertThat(decisionTimestamps(null, renderer)).containsExactly(1000, 1001, 1002, 1003);
    }

    @Test
    @DisplayName("卫星路由决策：无注册表时租户域不含任何决策（fail-closed），全局域照常")
    void satLinkPusherWithoutRegistryFailsClosedForTenants() throws Exception {
        TelemetryWebSocketHandler handler = mockHandler();
        SatLinkPusher pusher = new SatLinkPusher(handler, satLinkMonitor(), MAPPER);

        pusher.pushOnce();
        Function<Integer, String> renderer = captureRenderer(handler);

        assertThat(decisionTimestamps(7, renderer)).isEmpty();
        assertThat(decisionTimestamps(null, renderer)).containsExactly(1000, 1001, 1002, 1003);
        // 卫星链路状态不依赖设备归属，各域都保留
        @SuppressWarnings("unchecked")
        Map<String, Object> frame7 = parse(renderer.apply(7));
        assertThat((List<?>) frame7.get("satLinks")).hasSize(1);
    }

    // =====================================================================
    // 真实 handler 端到端：SatLinkPusher → broadcastByTenantScope → 会话投递
    // =====================================================================

    private static WebSocketSession connectedSession(TelemetryWebSocketHandler handler,
                                                     JwtTokenProvider tokens,
                                                     String id, Integer tenantId) throws Exception {
        return connectedSession(handler, tokens, id, tenantId, Role.OPERATOR);
    }

    private static WebSocketSession connectedSession(TelemetryWebSocketHandler handler,
                                                     JwtTokenProvider tokens,
                                                     String id, Integer tenantId, Role role) throws Exception {
        WebSocketSession session = mock(WebSocketSession.class);
        when(session.getId()).thenReturn(id);
        when(session.isOpen()).thenReturn(true);
        when(session.getAttributes()).thenReturn(new HashMap<>());
        when(session.getHandshakeHeaders()).thenReturn(new HttpHeaders());
        when(session.getRemoteAddress()).thenReturn(new InetSocketAddress("10.9.9.1", 40000));
        String jwt = tokens.generateToken("ws-user-" + id, role, tenantId,
                Duration.ofMinutes(10));
        when(session.getUri()).thenReturn(new URI("ws://gcs.local/ws/telemetry?token=" + jwt));
        handler.afterConnectionEstablished(session);
        return session;
    }

    private static List<String> payloadsOf(WebSocketSession session) {
        ArgumentCaptor<TextMessage> captor = ArgumentCaptor.forClass(TextMessage.class);
        await().atMost(Duration.ofSeconds(5)).untilAsserted(
                () -> verify(session, atLeastOnce()).sendMessage(captor.capture()));
        return captor.getAllValues().stream().map(TextMessage::getPayload).toList();
    }

    /**
     * 用真实 {@link TelemetryWebSocketHandler} + 三个模拟会话验证逐域投递：
     * 租户 7 会话看不到租户 8 设备 2 的 pathNodes；全局会话看到全量；租户 8 只看自己的决策。
     */
    @Test
    @DisplayName("卫星路由决策端到端：真实 handler 按域投递，租户 7 帧不含租户 8 的 pathNodes")
    void satLinkPusherDeliversScopedFramesThroughRealHandler() throws Exception {
        JwtTokenProvider tokens = new JwtTokenProvider(
                "ws-pusher-test-secret-0123456789abcdef-0123456789abcdef");
        DeviceRegistry registry = new DeviceRegistry();
        registry.registerIfAbsent(1); registry.assignTenant(1, 7);
        registry.registerIfAbsent(2); registry.assignTenant(2, 8);
        registry.registerIfAbsent(3); registry.assignTenant(3, 7);

        TelemetryWebSocketHandler handler = new TelemetryWebSocketHandler(
                tokens, registry, false, false, 10, 20, MAPPER);
        WebSocketSession s7 = connectedSession(handler, tokens, "T7", 7);
        WebSocketSession s8 = connectedSession(handler, tokens, "T8", 8);
        // 无租户 + ADMIN 才解析为全局管理员域（null）；OPERATOR+空租户会落到 NO_ACCESS 哨兵
        WebSocketSession global = connectedSession(handler, tokens, "G", null, Role.ADMIN);

        SatLinkPusher pusher = new SatLinkPusher(handler, satLinkMonitor(), MAPPER, registry);
        pusher.pushOnce();
        // 等扇出线程把各域帧发完；handler.drained() 是包级私有，用会话级 verify 替代
        await().atMost(Duration.ofSeconds(5)).untilAsserted(
                () -> verify(global, atLeastOnce()).sendMessage(any(TextMessage.class)));

        List<String> payloads7 = payloadsOf(s7);
        verify(s7, times(1)).sendMessage(any(TextMessage.class));
        assertThat(payloads7).hasSize(1);
        assertThat(payloads7.get(0)).contains("\"sat-link\"");
        assertThat(payloads7.get(0)).doesNotContain("\"pathNodes\":[1,2]");
        assertThat(payloads7.get(0)).doesNotContain("\"timestamp\":1001");
        assertThat(payloads7.get(0)).doesNotContain("\"timestamp\":1002");

        List<String> payloads8 = payloadsOf(s8);
        assertThat(payloads8).hasSize(1);
        assertThat(payloads8.get(0)).contains("\"timestamp\":1002");
        assertThat(payloads8.get(0)).doesNotContain("\"timestamp\":1000");

        List<String> payloadsGlobal = payloadsOf(global);
        assertThat(payloadsGlobal).hasSize(1);
        assertThat(payloadsGlobal.get(0)).contains("\"timestamp\":1000")
                .contains("\"timestamp\":1001").contains("\"timestamp\":1002")
                .contains("\"timestamp\":1003");
    }
}
