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
import io.aerofleet.mavlink.messages.HierarchicalRouteDecisionMsg;
import io.aerofleet.mavlink.messages.SatLinkStatusMsg;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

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
        MeshTopologyService topology = meshTopology();
        MeshTopologyPusher pusher = new MeshTopologyPusher(handler, topology, MAPPER, registry);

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
        // 租户域版本：不是全局计数器 9，而是本域独立的 1
        assertThat(((Number) frame7.get("version")).longValue()).isEqualTo(1L);

        // 租户 8：事件全隐藏（都涉及 1）⇒ 本域可见态势未变，不发空帧（返回 null）
        assertThat(renderer.apply(8)).isNull();

        // 全局域：全量（2 节点、3 事件）
        Map<String, Object> global = parse(renderer.apply(null));
        Map<String, Object> snapGlobal = (Map<String, Object>) global.get("snapshot");
        assertThat(snapGlobal.get("nodeCount")).isEqualTo(2);
        assertThat((List<?>) global.get("events")).hasSize(3);
        assertThat(((Number) global.get("version")).longValue()).isEqualTo(9L);

        // 全局版本继续变化（模拟他租户活动）不影响租户域已发出的版本号
        when(topology.currentVersion()).thenReturn(42L);
        Map<String, Object> frame7Again = parse(renderer.apply(7));
        assertThat(((Number) frame7Again.get("version")).longValue()).isEqualTo(1L);
        assertThat(((Number) parse(renderer.apply(null)).get("version")).longValue()).isEqualTo(42L);
    }

    @Test
    @DisplayName("Mesh：无注册表（单测兼容构造）时租户域 fail-closed、全局域照常")
    void meshPusherWithoutRegistryFailsClosedForTenants() throws Exception {
        TelemetryWebSocketHandler handler = mockHandler();
        MeshTopologyPusher pusher = new MeshTopologyPusher(handler, meshTopology(), MAPPER);

        pusher.pushOnce();
        Function<Integer, String> renderer = captureRenderer(handler);

        // 无注册表 ⇒ 租户域看不到任何事件（fail-closed）⇒ 不渲染、不发空帧
        assertThat(renderer.apply(7)).isNull();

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
        CellTowerTopologyService topology = cellTowerTopology();
        CellTowerPusher pusher = new CellTowerPusher(
                handler, topology, MAPPER, registry());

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
        // 租户域版本：不是全局计数器 3，而是本域独立的 1
        assertThat(((Number) frame7.get("version")).longValue()).isEqualTo(1L);

        // 租户 8：事件全隐藏（TOWER_ONLINE(1,0) / HANDOVER(1,2) 均涉 1）⇒ 本域可见态势未变，不发空帧
        assertThat(renderer.apply(8)).isNull();

        // 全局域：全量
        Map<String, Object> global = parse(renderer.apply(null));
        Map<String, Object> snapGlobal = (Map<String, Object>) global.get("snapshot");
        assertThat(snapGlobal.get("towerCount")).isEqualTo(2);
        assertThat(snapGlobal.get("terminalCount")).isEqualTo(2);
        assertThat((List<?>) global.get("events")).hasSize(2);
        assertThat(((Number) global.get("version")).longValue()).isEqualTo(3L);

        // 全局版本继续变化（模拟他租户活动）不影响租户域已发出的版本号
        when(topology.currentVersion()).thenReturn(55L);
        Map<String, Object> frame7Again = parse(renderer.apply(7));
        assertThat(((Number) frame7Again.get("version")).longValue()).isEqualTo(1L);
        assertThat(((Number) parse(renderer.apply(null)).get("version")).longValue()).isEqualTo(55L);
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

        // 租户 9 没有任何可见簇 ⇒ 不发空帧
        assertThat(renderer.apply(9)).isNull();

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

        // 租户 8：q1/q3 的 source=1、q2 的 target=1 均不可见 → 无可见队列 ⇒ 不发空帧
        assertThat(renderer.apply(8)).isNull();

        Map<String, Object> qosG = (Map<String, Object>) parse(renderer.apply(null)).get("qos");
        assertThat(qosG.get("queueCount")).isEqualTo(3);
    }

    // =====================================================================
    // SatLinkPusher
    // =====================================================================

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("卫星链路：租户域版本独立于全局计数器；他租户的路由决策变化不向本域重复发帧")
    void satLinkPusherUsesScopedVersionAndSkipsUnchangedScopes() throws Exception {
        TelemetryWebSocketHandler handler = mockHandler();
        SatLinkMonitorService monitor = new SatLinkMonitorService(registry());
        monitor.onSatLinkStatus(1, SatLinkStatusMsg.simulated(1, 1, 45, 120, 60, 10, 0L, 1, 1L));
        monitor.onHierarchicalRouteDecision(1,
                new HierarchicalRouteDecisionMsg(0, 3, 3, 60, List.of(1), 0, "via sat", 10L));
        monitor.onHierarchicalRouteDecision(2,
                new HierarchicalRouteDecisionMsg(0, 3, 3, 80, List.of(2), 0, "via sat", 20L));
        SatLinkPusher pusher = new SatLinkPusher(handler, monitor, MAPPER);

        long globalVersion1 = monitor.currentVersion();
        pusher.pushOnce();
        Function<Integer, String> renderer = captureRenderer(handler);

        // 租户 7：只看得到 reporter=1 的路由决策；版本是本域独立的 1，不暴露全局计数器
        Map<String, Object> frame7 = parse(renderer.apply(7));
        assertThat((List<?>) frame7.get("routeDecisions")).hasSize(1);
        assertThat((List<?>) frame7.get("satLinks")).hasSize(1);
        assertThat(((Number) frame7.get("version")).longValue()).isEqualTo(1L)
                .isNotEqualTo(globalVersion1);
        // 租户 8：只看得到 reporter=2 的路由决策，同样从 1 起
        Map<String, Object> frame8 = parse(renderer.apply(8));
        assertThat((List<?>) frame8.get("routeDecisions")).hasSize(1);
        assertThat(((Number) frame8.get("version")).longValue()).isEqualTo(1L);
        // 全局域：全量 + 原全局版本号
        Map<String, Object> global = parse(renderer.apply(null));
        assertThat((List<?>) global.get("routeDecisions")).hasSize(2);
        assertThat(((Number) global.get("version")).longValue()).isEqualTo(globalVersion1);

        // 只有租户 8 的路由决策变化：全局 version 递增，但租户 7 的可见内容没变 ⇒ 不向租户 7 发帧
        monitor.onHierarchicalRouteDecision(2,
                new HierarchicalRouteDecisionMsg(0, 3, 3, 90, List.of(2), 0, "via sat-2", 30L));
        long globalVersion2 = monitor.currentVersion();
        assertThat(globalVersion2).isGreaterThan(globalVersion1);
        clearInvocations(handler);
        pusher.pushOnce();
        Function<Integer, String> renderer2 = captureRenderer(handler);
        assertThat(renderer2.apply(7)).isNull();
        Map<String, Object> frame8b = parse(renderer2.apply(8));
        assertThat((List<?>) frame8b.get("routeDecisions")).hasSize(2);
        assertThat(((Number) frame8b.get("version")).longValue()).isEqualTo(2L);
        Map<String, Object> global2 = parse(renderer2.apply(null));
        assertThat(((Number) global2.get("version")).longValue()).isEqualTo(globalVersion2);
        assertThat((List<?>) global2.get("routeDecisions")).hasSize(3);
        // 同一域内容重复渲染（指纹不变）：不再发帧（返回 null，版本号也不推进）
        assertThat(renderer2.apply(8)).isNull();

        // 公共基础设施（卫星链路状态）变化：各租户域都可见 ⇒ 各域版本 +1 且都收到帧
        monitor.onSatLinkStatus(1, SatLinkStatusMsg.simulated(1, 1, 50, 120, 70, 10, 0L, 1, 2L));
        clearInvocations(handler);
        pusher.pushOnce();
        Function<Integer, String> renderer3 = captureRenderer(handler);
        Map<String, Object> frame7c = parse(renderer3.apply(7));
        assertThat(((Number) frame7c.get("version")).longValue()).isEqualTo(2L);
        Map<String, Object> frame8c = parse(renderer3.apply(8));
        assertThat(((Number) frame8c.get("version")).longValue()).isEqualTo(3L);
        assertThat(((Number) parse(renderer3.apply(null)).get("version")).longValue())
                .isEqualTo(monitor.currentVersion());
    }

    @Test
    @DisplayName("灾害状态帧（无 sysid 标量）仍走公共基础设施通道")
    void disasterStatusStaysPublicInfra() {
        TelemetryWebSocketHandler handler = mockHandler();
        DisasterCommPusher pusher = new DisasterCommPusher(handler, MAPPER, registry());

        pusher.pushDisasterStatus(Map.of("mode", "active"));

        verify(handler).broadcastPublicInfra(anyString());
    }
}
