package io.aerofleet.cloud.api.controller;

import io.aerofleet.cloud.api.exception.ApiExceptionHandler.NotFoundException;
import io.aerofleet.cloud.api.service.EmergencyOrchService;
import io.aerofleet.cloud.gateway.DeviceRegistry;
import io.aerofleet.cloud.security.TenantContext;
import io.aerofleet.cloud.security.TenantVisibilityGuard;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * EmergencyOrchController REST 端点单测（M9 应急任务编排，FR-30）。
 * <p>
 * 直接实例化 Controller + Service（无 MockMvc / Spring 上下文），验证端点逻辑与状态码。
 */
@DisplayName("EmergencyOrchController REST 端点 (FR-30)")
class EmergencyOrchControllerTest {

    private EmergencyOrchService service;
    private EmergencyOrchController controller;
    private DeviceRegistry registry;
    private final ApplicationEventPublisher noopPublisher = event -> { };

    @BeforeEach
    void setUp() {
        // pusher 传 null：测试不验证 WebSocket 推送
        service = new EmergencyOrchService(null, noopPublisher);
        registry = new DeviceRegistry();
        controller = new EmergencyOrchController(service, new TenantVisibilityGuard(registry));
        TenantContext.clear();
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    private static EmergencyOrchRequests.Start startBody(int scenarioType, int centerLat, int centerLon,
                                                         int radius, List<Integer> droneIds) {
        return new EmergencyOrchRequests.Start(scenarioType, centerLat, centerLon, radius, droneIds);
    }

    @Test
    @DisplayName("POST /orch/start 返回 planId 与 RUNNING 状态")
    void startReturnsPlanId() {
        ResponseEntity<Map<String, Object>> resp = controller.start(
                startBody(0, 399000000, 1163000000, 5000, List.of(1, 2, 3)));

        assertThat(resp.getStatusCode().value()).isEqualTo(200);
        Map<String, Object> body = resp.getBody();
        assertThat(body).isNotNull();
        assertThat(body.get("planId")).isInstanceOf(Long.class);
        assertThat(body.get("status")).isEqualTo("RUNNING");
        assertThat(body.get("timestamp")).isNotNull();
    }

    @Test
    @DisplayName("GET /orch/{planId} 返回 plan 状态")
    void getPlanReturnsStatus() {
        long planId = service.start(0, 399000000, 1163000000, 5000, List.of(1, 2, 3));

        ResponseEntity<Map<String, Object>> resp = controller.getPlan(planId);
        assertThat(resp.getStatusCode().value()).isEqualTo(200);
        Map<String, Object> body = resp.getBody();
        assertThat(body).isNotNull();
        assertThat(body.get("planId")).isEqualTo(planId);
        assertThat(body.get("scenarioType")).isEqualTo(0);
        assertThat(body.get("status")).isEqualTo("RUNNING");
        assertThat(body.get("radius")).isEqualTo(5000);
        assertThat(body.get("droneCount")).isEqualTo(3);
    }

    @Test
    @DisplayName("GET /orch/{planId} 不存在时返回 404")
    void getPlanReturns404ForUnknown() {
        ResponseEntity<Map<String, Object>> resp = controller.getPlan(99999);
        assertThat(resp.getStatusCode().value()).isEqualTo(404);
        assertThat(resp.getBody().get("error").toString()).contains("99999");
    }

    @Test
    @DisplayName("POST /orch/{planId}/abort 返回 ABORTED 状态")
    void abortReturnsAborted() {
        long planId = service.start(0, 399000000, 1163000000, 5000, List.of(1, 2));

        ResponseEntity<Map<String, Object>> resp = controller.abort(planId);
        assertThat(resp.getStatusCode().value()).isEqualTo(200);
        Map<String, Object> body = resp.getBody();
        assertThat(body).isNotNull();
        assertThat(body.get("planId")).isEqualTo(planId);
        assertThat(body.get("status")).isEqualTo("ABORTED");
    }

    @Test
    @DisplayName("POST /orch/{planId}/abort 不存在时返回 404")
    void abortReturns404ForUnknown() {
        ResponseEntity<Map<String, Object>> resp = controller.abort(88888);
        assertThat(resp.getStatusCode().value()).isEqualTo(404);
    }

    @Test
    @DisplayName("GET /scenarios 返回 4 种预设")
    void getScenariosReturnsFour() {
        ResponseEntity<Map<String, Object>> resp = controller.getScenarios();
        assertThat(resp.getStatusCode().value()).isEqualTo(200);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> scenarios = (List<Map<String, Object>>) resp.getBody().get("scenarios");
        assertThat(scenarios).hasSize(4);
        assertThat(scenarios.get(0).get("name")).isEqualTo("地震");
        assertThat(scenarios.get(1).get("name")).isEqualTo("泥石流");
        assertThat(scenarios.get(2).get("name")).isEqualTo("火灾");
        assertThat(scenarios.get(3).get("name")).isEqualTo("自定义");
    }

    @Test
    @DisplayName("POST /scenarios/0/start 返回 planId 与 RUNNING 状态")
    void startScenarioReturnsPlanId() {
        EmergencyOrchRequests.Start body = new EmergencyOrchRequests.Start(
                null, 399000000, 1163000000, 5000, List.of(1, 2, 3));

        ResponseEntity<Map<String, Object>> resp = controller.startScenario(0, body);
        assertThat(resp.getStatusCode().value()).isEqualTo(200);
        Map<String, Object> result = resp.getBody();
        assertThat(result).isNotNull();
        assertThat(result.get("planId")).isInstanceOf(Long.class);
        assertThat(result.get("status")).isEqualTo("RUNNING");
    }

    @Test
    @DisplayName("POST /scenarios/{type}/start 不存在的类型返回 404")
    void startScenarioReturns404ForUnknownType() {
        ResponseEntity<Map<String, Object>> resp = controller.startScenario(99,
                new EmergencyOrchRequests.Start(null, null, null, null, null));
        assertThat(resp.getStatusCode().value()).isEqualTo(404);
    }

    @Test
    @DisplayName("GET /orch/{planId}/progress 返回阶段与事件列表")
    void getProgressReturnsPhasesAndEvents() {
        long planId = service.start(0, 399000000, 1163000000, 5000, List.of(1, 2));

        ResponseEntity<Map<String, Object>> resp = controller.getProgress(planId);
        assertThat(resp.getStatusCode().value()).isEqualTo(200);
        Map<String, Object> body = resp.getBody();
        assertThat(body).isNotNull();
        @SuppressWarnings("unchecked")
        List<?> phases = (List<?>) body.get("phases");
        assertThat(phases).hasSize(5);
        @SuppressWarnings("unchecked")
        List<?> events = (List<?>) body.get("events");
        assertThat(events).isNotEmpty();
    }

    @Test
    @DisplayName("GET /orch/{planId}/coverage 返回覆盖信息")
    void getCoverageReturnsCoverage() {
        long planId = service.start(0, 399000000, 1163000000, 5000, List.of(1, 2));

        ResponseEntity<Map<String, Object>> resp = controller.getCoverage(planId);
        assertThat(resp.getStatusCode().value()).isEqualTo(200);
        Map<String, Object> body = resp.getBody();
        assertThat(body).isNotNull();
        assertThat(body.get("coverageRate")).isEqualTo(0);
        assertThat(body.get("connectRate")).isEqualTo(0);
        assertThat(body).containsKey("deployments");
        assertThat(body).containsKey("uncoveredAreas");
    }

    @Test
    @DisplayName("POST /orch/{planId}/replan 返回新 planId")
    void replanReturnsNewPlanId() {
        long planId = service.start(0, 399000000, 1163000000, 5000, List.of(1, 2));

        ResponseEntity<Map<String, Object>> resp = controller.replan(planId,
                new EmergencyOrchRequests.Replan("drone lost"));
        assertThat(resp.getStatusCode().value()).isEqualTo(200);
        Map<String, Object> result = resp.getBody();
        assertThat(result).isNotNull();
        assertThat(result.get("newPlanId")).isInstanceOf(Long.class);
        assertThat((long) result.get("newPlanId")).isGreaterThan(planId);
        assertThat(result.get("status")).isEqualTo("RUNNING");
    }

    @Test
    @DisplayName("POST /orch/{planId}/priority 调整优先级返回结果")
    void adjustPriorityReturnsResult() {
        long planId = service.start(0, 399000000, 1163000000, 5000, List.of(1, 2));

        ResponseEntity<Map<String, Object>> resp = controller.adjustPriority(planId,
                new EmergencyOrchRequests.AdjustPriority(67890L, 1, "search rescue"));
        assertThat(resp.getStatusCode().value()).isEqualTo(200);
        Map<String, Object> result = resp.getBody();
        assertThat(result).isNotNull();
        assertThat(result.get("taskId")).isEqualTo(67890L);
        assertThat(result.get("newPriority")).isEqualTo(1);
    }

    @Test
    @DisplayName("GET /orch/{planId}/priority/queue 返回 4 级队列")
    void getPriorityQueueReturnsFourQueues() {
        long planId = service.start(0, 399000000, 1163000000, 5000, List.of(1, 2));

        ResponseEntity<Map<String, Object>> resp = controller.getPriorityQueue(planId);
        assertThat(resp.getStatusCode().value()).isEqualTo(200);
        @SuppressWarnings("unchecked")
        Map<String, List<Long>> queues = (Map<String, List<Long>>) resp.getBody().get("queues");
        assertThat(queues).containsOnlyKeys("SEARCH_RESCUE", "COMMAND", "MAPPING", "ROUTINE");
    }

    // ---------------------------------------------------------------- 机号归属（口径-4，2026-12-27 二轮 H8）

    /** 1 号机归租户 8；3 号机归租户 7；2 号机不登记（不存在）。 */
    private void ownDrones() {
        registry.registerIfAbsent(1);
        registry.assignTenant(1, 8);
        registry.registerIfAbsent(3);
        registry.assignTenant(3, 7);
    }

    @Test
    @DisplayName("POST /orch/start：显式给出的机号里有他租户的飞机 ⇒ 按不存在拒绝，且不落下任何计划")
    void startRejectsForeignDrone() {
        ownDrones();
        TenantContext.setTenantId(7);

        assertThatThrownBy(() -> controller.start(
                startBody(0, 399000000, 1163000000, 5000, List.of(3, 1))))
                .isInstanceOf(NotFoundException.class)
                .hasMessageContaining("sysid 1 unknown or not visible");
        assertThat(service.getPlan(10001L))
                .as("第一个 planId 是 10001（发号器先自增）；拒绝了就不能留下半截计划")
                .isNull();
    }

    @Test
    @DisplayName("POST /orch/start：未登记的机号同样拒绝（不区分「不存在」与「不可见」）")
    void startRejectsUnknownDrone() {
        ownDrones();
        TenantContext.setTenantId(7);

        assertThatThrownBy(() -> controller.start(startBody(0, 0, 0, 1000, List.of(2))))
                .isInstanceOf(NotFoundException.class)
                .hasMessageContaining("sysid 2 unknown or not visible");
    }

    @Test
    @DisplayName("POST /orch/start：自己可见的飞机照常启动")
    void startAcceptsOwnDrones() {
        ownDrones();
        TenantContext.setTenantId(7);

        assertThat(controller.start(startBody(0, 0, 0, 1000, List.of(3))).getStatusCode().value())
                .isEqualTo(200);
    }

    @Test
    @DisplayName("POST /scenarios/{type}/start：显式给出的机号同样过归属校验")
    void startScenarioRejectsForeignDrone() {
        ownDrones();
        TenantContext.setTenantId(7);

        assertThatThrownBy(() -> controller.startScenario(0,
                new EmergencyOrchRequests.Start(null, 399000000, 1163000000, 5000, List.of(1))))
                .isInstanceOf(NotFoundException.class)
                .hasMessageContaining("sysid 1 unknown or not visible");
    }

    @Test
    @DisplayName("全局管理员不受影响：任何机号（含未登记的）都能启动")
    void globalAdminStartsAnyDrone() {
        ownDrones();

        assertThat(controller.start(startBody(0, 0, 0, 1000, List.of(1, 3, 999))).getStatusCode().value())
                .isEqualTo(200);
    }

    @Test
    @DisplayName("边界：预设场景未给机号时填的默认号 1..N 是系统占位，不在入口校验——租户照常启动")
    void startScenarioDefaultIdsAreNotValidatedHere() {
        ownDrones();
        TenantContext.setTenantId(7); // 不拥有 1 号机

        // 默认号不是调用方可控输入；影响他人的面由事件作用域兜住（口径-7，TriggerManagerTest）。
        // 这条用例把边界钉住：以后若决定「预设默认号也按租户解析」，改这里必须是有意的。
        assertThat(controller.startScenario(0,
                        new EmergencyOrchRequests.Start(null, null, null, null, null))
                .getStatusCode().value())
                .isEqualTo(200);
    }
}