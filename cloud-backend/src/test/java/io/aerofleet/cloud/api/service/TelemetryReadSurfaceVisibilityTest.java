package io.aerofleet.cloud.api.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.aerofleet.cloud.api.controller.CellTowerController;
import io.aerofleet.cloud.api.dto.CellTowerSnapshot;
import io.aerofleet.cloud.api.dto.MeshNodeSnapshot;
import io.aerofleet.cloud.api.pusher.SatLinkPusher;
import io.aerofleet.cloud.api.ws.TelemetryWebSocketHandler;
import io.aerofleet.cloud.gateway.DeviceRegistry;
import io.aerofleet.cloud.gateway.MavlinkMessageEvent;
import io.aerofleet.cloud.gateway.UdpGateway;
import io.aerofleet.cloud.security.TenantContext;
import io.aerofleet.mavlink.messages.CellHandoverMsg;
import io.aerofleet.mavlink.messages.CellTowerStatusMsg;
import io.aerofleet.mavlink.messages.ClusterFormationMsg;
import io.aerofleet.mavlink.messages.GroundTerminalRegisterMsg;
import io.aerofleet.mavlink.messages.HierarchicalRouteDecisionMsg;
import io.aerofleet.mavlink.messages.MeshNeighborTableMsg;
import io.aerofleet.mavlink.messages.QoSRouteDecisionMsg;
import io.aerofleet.mavlink.messages.SatLinkStatusMsg;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 遥测派生读面租户可见性单测（口径-6，2026-12-28 PR-D）。
 * <p>
 * 四个遥测派生存储（Mesh 拓扑 / 基站拓扑 / 灾害通信 / 卫星链路）在机队级读面上按
 * {@code TenantVisibilityGuard.isVisible} 过滤：租户只见自己可见的设备，跨租户的
 * 链路/路径/切换记录两端任一不可见即整条隐藏；全局域（无租户上下文）行为不变。
 * 无注册表构造在租户域 fail-closed。
 */
@DisplayName("遥测派生读面租户可见性（口径-6，PR-D）")
class TelemetryReadSurfaceVisibilityTest {

    @AfterEach
    void clearTenant() {
        TenantContext.clear();
    }

    /** 租户 7：设备 1、3；租户 8：设备 2。 */
    private static DeviceRegistry registryWithTwoTenants() {
        DeviceRegistry registry = new DeviceRegistry();
        registry.registerIfAbsent(1);
        registry.assignTenant(1, 7);
        registry.registerIfAbsent(2);
        registry.assignTenant(2, 8);
        registry.registerIfAbsent(3);
        registry.assignTenant(3, 7);
        return registry;
    }

    private static MeshNeighborTableMsg meshReport(int sysid, int... neighbors) {
        List<MeshNeighborTableMsg.NeighborInfo> infos = new ArrayList<>();
        for (int n : neighbors) {
            infos.add(new MeshNeighborTableMsg.NeighborInfo(n, -60, 1));
        }
        return new MeshNeighborTableMsg(sysid, 0L, infos);
    }

    // =====================================================================
    // Mesh 拓扑
    // =====================================================================

    @Test
    @DisplayName("Mesh：快照/邻居/链路/派生路由都按调用者可见性过滤")
    void meshReadSurfacesFilterByTenant() {
        DeviceRegistry registry = registryWithTwoTenants();
        MeshTopologyService svc = new MeshTopologyService(registry);
        svc.onNeighborTable(1, meshReport(1, 2, 3));
        svc.onNeighborTable(2, meshReport(2, 1));
        svc.onNeighborTable(3, meshReport(3, 1));

        TenantContext.setTenantId(7);
        Map<Integer, MeshNodeSnapshot> snapshots7 = svc.getAllSnapshots();
        assertThat(snapshots7).containsOnlyKeys(1, 3);
        // 邻居列表只留可见节点：2（他租户）被隐藏
        assertThat(svc.getSnapshot(1).neighbors).extracting(MeshNodeSnapshot.NeighborDto::sysid)
                .containsExactly(3);
        assertThat(snapshots7.get(1).neighbors).extracting(MeshNodeSnapshot.NeighborDto::sysid)
                .containsExactly(3);
        assertThat(snapshots7.get(3).neighbors).extracting(MeshNodeSnapshot.NeighborDto::sysid)
                .containsExactly(1);
        assertThat(svc.getSnapshot(2)).isNull();
        // 链路两端都可见才保留：1-2 隐藏，1-3 保留（双向合并为一条）
        assertThat(svc.getAllLinks())
                .extracting(MeshNodeSnapshot.LinkDto::from, MeshNodeSnapshot.LinkDto::to)
                .containsExactly(tuple(1, 3));
        // 派生路由只见同租户目标 3，不从 2 过路
        assertThat(svc.deriveRoutes(1)).extracting(MeshNodeSnapshot.RouteEntryDto::targetSysId)
                .containsExactly(3);

        TenantContext.setTenantId(8);
        Map<Integer, MeshNodeSnapshot> snapshots8 = svc.getAllSnapshots();
        assertThat(snapshots8).containsOnlyKeys(2);
        assertThat(snapshots8.get(2).neighbors).isEmpty();
        assertThat(svc.getSnapshot(2).neighbors).isEmpty();
        assertThat(svc.getAllLinks()).isEmpty();
        assertThat(svc.deriveRoutes(2)).isEmpty();

        TenantContext.clear();
        assertThat(svc.getAllSnapshots()).containsOnlyKeys(1, 2, 3);
        assertThat(svc.getAllSnapshots().get(1).neighbors).hasSize(2);
        assertThat(svc.deriveRoutes(1)).extracting(MeshNodeSnapshot.RouteEntryDto::targetSysId)
                .containsExactly(2, 3);
    }

    @Test
    @DisplayName("Mesh：无注册表时租户域 fail-closed（读面为空），全局域照常")
    void meshWithoutRegistryFailClosedForTenants() {
        MeshTopologyService svc = new MeshTopologyService();
        svc.onNeighborTable(1, meshReport(1, 2));

        TenantContext.setTenantId(7);
        assertThat(svc.getAllSnapshots()).isEmpty();
        assertThat(svc.getSnapshot(1)).isNull();
        assertThat(svc.getAllLinks()).isEmpty();
        assertThat(svc.deriveRoutes(1)).isEmpty();

        TenantContext.clear();
        assertThat(svc.getAllSnapshots()).containsOnlyKeys(1);
        assertThat(svc.getSnapshot(1)).isNotNull();
    }

    // =====================================================================
    // 基站拓扑
    // =====================================================================

    private static CellTowerStatusMsg towerStatus(int sysid) {
        return new CellTowerStatusMsg(sysid, 0, 399000000, 1163000000, 2000, 50, 25);
    }

    @Test
    @DisplayName("基站：快照与漫游切换历史按可见性过滤（切换两端都可见才保留）")
    void cellTowerReadSurfacesFilterByTenant() {
        DeviceRegistry registry = registryWithTwoTenants();
        CellTowerTopologyService svc = new CellTowerTopologyService(registry);
        svc.onTerminalRegister(1, new GroundTerminalRegisterMsg(4001, 0, 0, 0, 1));
        svc.onTerminalRegister(2, new GroundTerminalRegisterMsg(4002, 0, 0, 0, 2));
        svc.onTerminalRegister(3, new GroundTerminalRegisterMsg(4003, 0, 0, 0, 3));
        svc.onCellTowerStatus(1, towerStatus(1));
        svc.onCellTowerStatus(2, towerStatus(2));
        svc.onCellTowerStatus(3, towerStatus(3));
        // 1→2 跨租户（任一端不可见 → 整条隐藏）；1→3 同租户 7
        svc.onHandover(1, new CellHandoverMsg(1001, 1, 2, 0));
        svc.onHandover(1, new CellHandoverMsg(1002, 1, 3, 0));

        CellTowerController controller = new CellTowerController(svc, mock(UdpGateway.class));

        TenantContext.setTenantId(7);
        assertThat(svc.getAllSnapshots()).containsOnlyKeys(1, 3);
        Map<String, Object> body7 = controller.getAllTowers().getBody();
        assertThat(body7.get("towerCount")).isEqualTo(2);
        // 终端 4002 接在租户 8 的基站 2 上，不计入租户 7 的 terminalCount（仅 4001/4003）
        assertThat(body7.get("terminalCount")).isEqualTo(2);
        assertThat(svc.getHandoverHistory())
                .extracting(CellTowerTopologyService.HandoverEvent::terminalId)
                .containsExactly(1002);

        TenantContext.setTenantId(8);
        assertThat(svc.getAllSnapshots()).containsOnlyKeys(2);
        Map<String, Object> body8 = controller.getAllTowers().getBody();
        assertThat(body8.get("towerCount")).isEqualTo(1);
        assertThat(body8.get("terminalCount")).isEqualTo(1);
        assertThat(svc.getHandoverHistory()).isEmpty();

        TenantContext.clear();
        assertThat(svc.getAllSnapshots()).containsOnlyKeys(1, 2, 3);
        Map<String, Object> bodyGlobal = controller.getAllTowers().getBody();
        assertThat(bodyGlobal.get("towerCount")).isEqualTo(3);
        assertThat(bodyGlobal.get("terminalCount")).isEqualTo(3);
        assertThat(svc.getHandoverHistory()).hasSize(2);
    }

    @Test
    @DisplayName("基站：无注册表时租户域 fail-closed")
    void cellTowerWithoutRegistryFailClosedForTenants() {
        CellTowerTopologyService svc = new CellTowerTopologyService();
        svc.onCellTowerStatus(1, towerStatus(1));

        TenantContext.setTenantId(7);
        assertThat(svc.getAllSnapshots()).isEmpty();
        assertThat(svc.getHandoverHistory()).isEmpty();

        TenantContext.clear();
        assertThat(svc.getAllSnapshots()).containsOnlyKeys(1);
    }

    // =====================================================================
    // 灾害通信
    // =====================================================================

    @Test
    @DisplayName("灾害通信：分簇按簇头可见性整簇过滤 + 成员逐个过滤；QoS/桥接两端都可见才保留")
    void disasterCommReadSurfacesFilterByTenant() {
        DeviceRegistry registry = registryWithTwoTenants();
        DisasterCommService svc = new DisasterCommService(null, registry);

        // 簇 1：簇头 1（租户 7），成员 1,2,3
        ClusterFormationMsg c1 = new ClusterFormationMsg(1000L, 300, 1, 1,
                new int[]{1, 2, 3, 0, 0, 0, 0, 0}, 3);
        svc.onClusterFormation(new MavlinkMessageEvent(this, 1, ClusterFormationMsg.ID, c1, 1000L));
        // 簇 2：簇头 2（租户 8），成员 2,1
        ClusterFormationMsg c2 = new ClusterFormationMsg(1001L, 400, 2, 2,
                new int[]{2, 1, 0, 0, 0, 0, 0, 0}, 2);
        svc.onClusterFormation(new MavlinkMessageEvent(this, 1, ClusterFormationMsg.ID, c2, 1001L));

        // QoS 队列：route 1（1→3 同租户 7）、route 2（2→1 跨租户）、route 3（2→3 跨租户）
        QoSRouteDecisionMsg q1 = new QoSRouteDecisionMsg(1000L, 500, 1, 0, 1, 3);
        QoSRouteDecisionMsg q2 = new QoSRouteDecisionMsg(1001L, 400, 2, 1, 2, 1);
        QoSRouteDecisionMsg q3 = new QoSRouteDecisionMsg(1002L, 300, 3, 2, 2, 3);
        svc.onQoSRouteDecision(new MavlinkMessageEvent(this, 1, QoSRouteDecisionMsg.ID, q1, 1000L));
        svc.onQoSRouteDecision(new MavlinkMessageEvent(this, 1, QoSRouteDecisionMsg.ID, q2, 1001L));
        svc.onQoSRouteDecision(new MavlinkMessageEvent(this, 1, QoSRouteDecisionMsg.ID, q3, 1002L));

        // 链路桥接：b1 两端同租户 7；b2 跨租户
        @SuppressWarnings("unchecked")
        ConcurrentHashMap<Integer, DisasterCommService.LinkBridgeInfo> bridges =
                (ConcurrentHashMap<Integer, DisasterCommService.LinkBridgeInfo>)
                        ReflectionTestUtils.getField(svc, "linkBridges");
        bridges.put(1, new DisasterCommService.LinkBridgeInfo(1, 1, 3, true, 1000L));
        bridges.put(2, new DisasterCommService.LinkBridgeInfo(2, 2, 1, true, 1001L));

        TenantContext.setTenantId(7);
        Map<String, Object> topo = svc.getClusterTopology();
        assertThat(topo.get("clusterCount")).isEqualTo(1);
        Map<?, ?> cluster = (Map<?, ?>) ((List<?>) topo.get("clusters")).get(0);
        assertThat(cluster.get("clusterId")).isEqualTo(1);
        assertThat(cluster.get("clusterHead")).isEqualTo(1);
        assertThat((List<Integer>) cluster.get("members")).containsExactly(1, 3);
        assertThat(cluster.get("memberCount")).isEqualTo(2);

        Map<String, Object> qos = svc.getQoSStatus();
        assertThat(qos.get("queueCount")).isEqualTo(1);
        Map<?, ?> queue = (Map<?, ?>) ((List<?>) qos.get("queues")).get(0);
        assertThat(queue.get("routeId")).isEqualTo(1);

        Map<String, Object> linkStatus = svc.getLinkBridgeStatus();
        assertThat(linkStatus.get("bridgeCount")).isEqualTo(1);
        Map<?, ?> bridge = (Map<?, ?>) ((List<?>) linkStatus.get("bridges")).get(0);
        assertThat(bridge.get("bridgeId")).isEqualTo(1);

        TenantContext.setTenantId(8);
        Map<String, Object> topo8 = svc.getClusterTopology();
        assertThat(topo8.get("clusterCount")).isEqualTo(1);
        Map<?, ?> cluster8 = (Map<?, ?>) ((List<?>) topo8.get("clusters")).get(0);
        assertThat(cluster8.get("clusterId")).isEqualTo(2);
        assertThat((List<Integer>) cluster8.get("members")).containsExactly(2);
        assertThat(cluster8.get("memberCount")).isEqualTo(1);
        assertThat(svc.getQoSStatus().get("queueCount")).isEqualTo(0);
        assertThat(svc.getLinkBridgeStatus().get("bridgeCount")).isEqualTo(0);

        TenantContext.clear();
        assertThat(svc.getClusterTopology().get("clusterCount")).isEqualTo(2);
        assertThat(svc.getQoSStatus().get("queueCount")).isEqualTo(3);
        assertThat(svc.getLinkBridgeStatus().get("bridgeCount")).isEqualTo(2);
    }

    // =====================================================================
    // 卫星链路
    // =====================================================================

    private static HierarchicalRouteDecisionMsg routeDecision(int chosenLayer, List<Integer> nodes,
                                                              long timestamp) {
        return new HierarchicalRouteDecisionMsg(0, 4, chosenLayer, 40, nodes, 0, "decision", timestamp);
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("卫星链路：路由决策按上报节点与 pathNodes 中已登记设备的可见性过滤，基础设施编号不参与")
    void satLinkRouteDecisionsFilterByTenant() throws Exception {
        DeviceRegistry registry = registryWithTwoTenants();
        SatLinkMonitorService svc = new SatLinkMonitorService(registry);

        // 租户 7 的 1 上报：路径 1 → 200（基础设施 HAPS 编号，非机队设备）→ 3（同租户）
        svc.onHierarchicalRouteDecision(1, routeDecision(2, List.of(1, 200, 3), 1000L));
        // 租户 8 的 2 上报：路径 2 → 300 → 1（他租户节点 → 整条隐藏）
        svc.onHierarchicalRouteDecision(2, routeDecision(2, List.of(2, 300, 1), 1001L));
        // 租户 8 的 2 上报：无路径（空 pathNodes，仍按上报节点归属）
        svc.onHierarchicalRouteDecision(2, routeDecision(255, List.of(), 1002L));

        TenantContext.setTenantId(7);
        List<SatLinkMonitorService.RouteDecisionSnapshot> visible7 = svc.getRouteDecisions();
        assertThat(visible7).hasSize(1);
        assertThat(visible7.get(0).reporterSysid()).isEqualTo(1);
        assertThat(visible7.get(0).pathNodes()).containsExactly(1, 200, 3);

        TenantContext.setTenantId(8);
        List<SatLinkMonitorService.RouteDecisionSnapshot> visible8 = svc.getRouteDecisions();
        assertThat(visible8).extracting(SatLinkMonitorService.RouteDecisionSnapshot::timestamp)
                .containsExactly(1002L);

        TenantContext.clear();
        assertThat(svc.getRouteDecisions()).hasSize(3);

        // WS 推送在调度线程（无 ThreadLocal 租户上下文）中逐域渲染：不能按 reporter 单字段分桶，
        // 否则 reporter 可见但 pathNodes 含他租户设备的决策会整条发给该租户。
        TelemetryWebSocketHandler handler = mock(TelemetryWebSocketHandler.class);
        when(handler.connectionCount()).thenReturn(1);
        SatLinkPusher pusher = new SatLinkPusher(handler, svc, new ObjectMapper());
        pusher.pushOnce();
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Function<Integer, String>> captor = ArgumentCaptor.forClass(Function.class);
        verify(handler).broadcastByTenantScope(captor.capture());
        Function<Integer, String> renderer = captor.getValue();
        ObjectMapper json = new ObjectMapper();

        Map<?, ?> frame7 = json.readValue(renderer.apply(7), Map.class);
        List<Map<String, Object>> decisions7 =
                (List<Map<String, Object>>) frame7.get("routeDecisions");
        assertThat(decisions7).hasSize(1);
        assertThat(decisions7.get(0).get("timestamp")).isEqualTo(1000);
        List<Integer> path7 = (List<Integer>) decisions7.get(0).get("pathNodes");
        assertThat(path7).containsExactly(1, 200, 3);

        Map<?, ?> frame8 = json.readValue(renderer.apply(8), Map.class);
        List<Map<String, Object>> decisions8 =
                (List<Map<String, Object>>) frame8.get("routeDecisions");
        assertThat(decisions8).hasSize(1);
        assertThat(decisions8.get(0).get("timestamp")).isEqualTo(1002);

        // 全局会话仍收到全量；NO_ACCESS 没有可见的已登记设备决策
        Map<?, ?> frameGlobal = json.readValue(renderer.apply(null), Map.class);
        assertThat((List<?>) frameGlobal.get("routeDecisions")).hasSize(3);
        assertThat(svc.getRouteDecisionsForScope(TenantContext.NO_ACCESS)).isEmpty();

        // 卫星链路状态（satId）属公共基础设施，不随租户过滤
        svc.onSatLinkStatus(1, new SatLinkStatusMsg(10, 1, 45, 180, 80, 25, 100_000L, 3, 50_000L, 1));
        TenantContext.setTenantId(7);
        assertThat(svc.getAllLinkStatuses()).containsOnlyKeys(10);
    }

    @Test
    @DisplayName("卫星链路：无注册表时租户域路由决策 fail-closed")
    void satLinkWithoutRegistryFailClosedForTenants() {
        SatLinkMonitorService svc = new SatLinkMonitorService();
        svc.onHierarchicalRouteDecision(1, routeDecision(2, List.of(1, 200, 2), 1L));

        TenantContext.setTenantId(7);
        assertThat(svc.getRouteDecisions()).isEmpty();

        TenantContext.clear();
        assertThat(svc.getRouteDecisions()).hasSize(1);
    }
}
