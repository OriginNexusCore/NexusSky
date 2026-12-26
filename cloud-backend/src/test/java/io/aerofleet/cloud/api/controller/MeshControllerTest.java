package io.aerofleet.cloud.api.controller;

import io.aerofleet.cloud.api.service.MeshPayloadService;
import io.aerofleet.cloud.api.service.MeshTopologyService;
import io.aerofleet.mavlink.messages.MeshNeighborTableMsg;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * MeshController REST 端点单测（M5 应急 mesh，FR-28）。
 * <p>
 * 直接实例化 Controller + Service（无 MockMvc / Spring 上下文），验证端点逻辑与状态码。
 */
@DisplayName("MeshController REST 端点 (FR-28)")
class MeshControllerTest {

    private MeshTopologyService service;
    private MeshController controller;
    private final List<Integer> sentSysids = new ArrayList<>();

    @BeforeEach
    void setUp() {
        service = new MeshTopologyService();
        sentSysids.clear();
        MeshPayloadService payloadService =
                MeshPayloadService.withSink((sysid, frame) -> sentSysids.add(sysid));
        controller = new MeshController(service, payloadService);
    }

    private static MeshController.PayloadRequest payloadRequest(List<Integer> targets,
                                                               int type, byte[] payload, int ttl) {
        MeshController.PayloadRequest req = new MeshController.PayloadRequest();
        req.targetSysids = targets;
        req.payloadType = type;
        req.payloadBase64 = Base64.getEncoder().encodeToString(payload);
        req.ttl = ttl;
        return req;
    }

    private static MeshNeighborTableMsg reportOf(int sysid, int... neighborSysids) {
        List<MeshNeighborTableMsg.NeighborInfo> infos = new java.util.ArrayList<>();
        for (int n : neighborSysids) {
            infos.add(new MeshNeighborTableMsg.NeighborInfo(n, -65, 1));
        }
        return new MeshNeighborTableMsg(sysid, 0L, infos);
    }

    @Test
    @DisplayName("GET /topology 返回所有节点及 nodeCount")
    void getTopologyReturnsAllNodes() {
        service.onNeighborTable(1, reportOf(1, 2));
        service.onNeighborTable(2, reportOf(2, 1));

        ResponseEntity<Map<String, Object>> resp = controller.getTopology();
        assertThat(resp.getStatusCode().value()).isEqualTo(200);
        Map<String, Object> body = resp.getBody();
        assertThat(body).isNotNull();
        assertThat(body.get("nodeCount")).isEqualTo(2);
        assertThat((List<?>) body.get("nodes")).hasSize(2);
    }

    @Test
    @DisplayName("GET /topology 空拓扑返回 nodeCount=0")
    void getTopologyEmpty() {
        ResponseEntity<Map<String, Object>> resp = controller.getTopology();
        assertThat(resp.getStatusCode().value()).isEqualTo(200);
        assertThat(resp.getBody().get("nodeCount")).isEqualTo(0);
    }

    @Test
    @DisplayName("GET /topology/{sysid} 存在时返回 200 与节点视图")
    void getNodeTopologyReturns200() {
        service.onNeighborTable(5, reportOf(5, 6, 7));

        ResponseEntity<Map<String, Object>> resp = controller.getNodeTopology(5);
        assertThat(resp.getStatusCode().value()).isEqualTo(200);
        assertThat(resp.getBody().get("sysid")).isEqualTo(5);
        assertThat(resp.getBody().get("neighborCount")).isEqualTo(2);
    }

    @Test
    @DisplayName("GET /topology/{sysid} 不存在时返回 404")
    void getNodeTopologyReturns404ForUnknown() {
        ResponseEntity<Map<String, Object>> resp = controller.getNodeTopology(99);
        assertThat(resp.getStatusCode().value()).isEqualTo(404);
        assertThat(resp.getBody().get("error").toString()).contains("99");
    }

    @Test
    @DisplayName("GET /routes/{sysid} 返回云端派生路由（非空）")
    void getRoutesReturnsDerivedRoutes() {
        service.onNeighborTable(1, reportOf(1, 2));
        service.onNeighborTable(2, reportOf(2, 1));

        ResponseEntity<Map<String, Object>> resp = controller.getRoutes(1);
        assertThat(resp.getStatusCode().value()).isEqualTo(200);
        assertThat(resp.getBody().get("sysid")).isEqualTo(1);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> routes = (List<Map<String, Object>>) resp.getBody().get("routes");
        assertThat(routes).hasSize(1);
        assertThat(routes.get(0).get("targetSysId")).isEqualTo(2);
        assertThat(routes.get(0).get("nextHop")).isEqualTo(2);
        assertThat(routes.get(0).get("hopCount")).isEqualTo(1);
        assertThat(routes.get(0).get("isPrimary")).isEqualTo(true);
    }

    @Test
    @DisplayName("GET /routes/{sysid} 返回 routeCount 与字段")
    void getRoutesReturnsRouteCountAndFields() {
        service.onNeighborTable(1, reportOf(1, 2, 3));
        service.onNeighborTable(2, reportOf(2, 1));
        service.onNeighborTable(3, reportOf(3, 1));

        ResponseEntity<Map<String, Object>> resp = controller.getRoutes(1);
        assertThat(resp.getStatusCode().value()).isEqualTo(200);
        assertThat(resp.getBody().get("routeCount")).isEqualTo(2);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> routes = (List<Map<String, Object>>) resp.getBody().get("routes");
        assertThat(routes).extracting("targetSysId").containsExactly(2, 3);
        assertThat(routes.get(0).get("expireAtMs")).isInstanceOf(Long.class);
    }

    @Test
    @DisplayName("GET /routes/{sysid} 不存在时返回 404")
    void getRoutesReturns404ForUnknown() {
        ResponseEntity<Map<String, Object>> resp = controller.getRoutes(88);
        assertThat(resp.getStatusCode().value()).isEqualTo(404);
    }

    @Test
    @DisplayName("GET /neighbors/{sysid} 返回邻居列表与 neighborCount")
    void getNeighborsReturnsList() {
        service.onNeighborTable(1, reportOf(1, 2, 3, 4));

        ResponseEntity<Map<String, Object>> resp = controller.getNeighbors(1);
        assertThat(resp.getStatusCode().value()).isEqualTo(200);
        assertThat(resp.getBody().get("neighborCount")).isEqualTo(3);
        List<?> neighbors = (List<?>) resp.getBody().get("neighbors");
        assertThat(neighbors).hasSize(3);
    }

    @Test
    @DisplayName("GET /neighbors/{sysid} 不存在时返回 404")
    void getNeighborsReturns404ForUnknown() {
        ResponseEntity<Map<String, Object>> resp = controller.getNeighbors(77);
        assertThat(resp.getStatusCode().value()).isEqualTo(404);
    }

    @Test
    @DisplayName("GET /links 返回合并后的无向链路列表")
    void getLinksReturnsMergedLinks() {
        service.onNeighborTable(1, reportOf(1, 2));
        service.onNeighborTable(2, reportOf(2, 1));

        ResponseEntity<Map<String, Object>> resp = controller.getLinks();
        assertThat(resp.getStatusCode().value()).isEqualTo(200);
        assertThat(resp.getBody().get("linkCount")).isEqualTo(1);
    }

    @Test
    @DisplayName("GET /links 空拓扑返回 linkCount=0")
    void getLinksEmpty() {
        ResponseEntity<Map<String, Object>> resp = controller.getLinks();
        assertThat(resp.getStatusCode().value()).isEqualTo(200);
        assertThat(resp.getBody().get("linkCount")).isEqualTo(0);
    }

    @Test
    @DisplayName("POST /payload 逐目标发送并返回 sent/failed 计数")
    void postPayloadSendsPerTarget() {
        ResponseEntity<Map<String, Object>> resp = controller.sendPayload(
                payloadRequest(List.of(3, 4), 1, new byte[]{0x10, 0x20}, 3));
        assertThat(resp.getStatusCode().value()).isEqualTo(200);
        assertThat(resp.getBody().get("requested")).isEqualTo(2);
        assertThat(resp.getBody().get("sent")).isEqualTo(2);
        assertThat(resp.getBody().get("failed")).isEqualTo(0);
        assertThat(sentSysids).containsExactly(3, 4);
    }

    @Test
    @DisplayName("POST /payload 空目标列表 → 400")
    void postPayloadEmptyTargetsRejected() {
        ResponseEntity<Map<String, Object>> resp = controller.sendPayload(
                payloadRequest(List.of(), 0, new byte[]{1}, 3));
        assertThat(resp.getStatusCode().value()).isEqualTo(400);
        assertThat(sentSysids).isEmpty();
    }

    @Test
    @DisplayName("POST /payload 重复目标 → 400（避免同帧发两次）")
    void postPayloadDuplicateTargetsRejected() {
        ResponseEntity<Map<String, Object>> resp = controller.sendPayload(
                payloadRequest(List.of(3, 3), 0, new byte[]{1}, 3));
        assertThat(resp.getStatusCode().value()).isEqualTo(400);
        assertThat(sentSysids).isEmpty();
    }

    @Test
    @DisplayName("POST /payload sysid 越界 → 400")
    void postPayloadInvalidSysidRejected() {
        assertThat(controller.sendPayload(payloadRequest(List.of(0), 0, new byte[]{1}, 3))
                .getStatusCode().value()).isEqualTo(400);
        assertThat(controller.sendPayload(payloadRequest(List.of(256), 0, new byte[]{1}, 3))
                .getStatusCode().value()).isEqualTo(400);
        assertThat(sentSysids).isEmpty();
    }

    @Test
    @DisplayName("POST /payload 非法 base64 → 400")
    void postPayloadBadBase64Rejected() {
        MeshController.PayloadRequest req = new MeshController.PayloadRequest();
        req.targetSysids = List.of(1);
        req.payloadType = 0;
        req.payloadBase64 = "!!!not-base64!!!";
        req.ttl = 3;
        ResponseEntity<Map<String, Object>> resp = controller.sendPayload(req);
        assertThat(resp.getStatusCode().value()).isEqualTo(400);
        assertThat(sentSysids).isEmpty();
    }

    @Test
    @DisplayName("POST /payload 载荷超过 64 字节 → 400")
    void postPayloadOversizeRejected() {
        ResponseEntity<Map<String, Object>> resp = controller.sendPayload(
                payloadRequest(List.of(1), 0, new byte[65], 3));
        assertThat(resp.getStatusCode().value()).isEqualTo(400);
        assertThat(sentSysids).isEmpty();
    }
}