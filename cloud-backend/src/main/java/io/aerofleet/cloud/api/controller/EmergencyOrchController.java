package io.aerofleet.cloud.api.controller;

import io.aerofleet.cloud.api.service.EmergencyOrchService;
import io.aerofleet.cloud.security.RequireRole;
import io.aerofleet.cloud.security.Role;
import io.aerofleet.cloud.security.TenantVisibilityGuard;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 应急任务编排 REST 端点（M9 应急任务编排，FR-30）。
 * <p>
 * 独立路径前缀 /api/v1/emergency/*，既有端点不受影响（DFX 4.5）。
 * <p>
 * 端点清单：
 * <pre>
 * POST /api/v1/emergency/orch/start                 启动编排计划（自定义参数）
 * POST /api/v1/emergency/orch/{planId}/abort        中止编排计划
 * GET  /api/v1/emergency/orch/{planId}              查询计划状态
 * GET  /api/v1/emergency/orch/{planId}/progress     查询阶段进度
 * GET  /api/v1/emergency/orch/{planId}/coverage     查询覆盖信息
 * POST /api/v1/emergency/orch/{planId}/replan       重规划
 * POST /api/v1/emergency/orch/{planId}/priority     调整任务优先级
 * GET  /api/v1/emergency/orch/{planId}/priority/queue  查询优先级队列
 * GET  /api/v1/emergency/scenarios                  查询场景预设列表
 * POST /api/v1/emergency/scenarios/{type}/start     加载预设并启动（用预设默认值填充缺失参数）
 * </pre>
 */
@RestController
@RequestMapping("/api/v1/emergency")
@RequireRole(Role.OBSERVER)
public class EmergencyOrchController {

    private final EmergencyOrchService service;
    private final TenantVisibilityGuard visibilityGuard;

    public EmergencyOrchController(EmergencyOrchService service, TenantVisibilityGuard visibilityGuard) {
        this.service = service;
        this.visibilityGuard = visibilityGuard;
    }

    /**
     * 请求体里调用方<b>显式给出</b>的机号必须对调用者可见（口径-4，2026-12-27 二轮 H8）：
     * 不可见 / 不存在一律 404，文案与 SysidVisibilityInterceptor 一致。
     * <p>
     * 放在 Web 入口而不是 {@code EmergencyOrchService.start()}：服务层的 start 另有报警桥
     * （{@code AlarmToOrchBridge}）、{@code EmergencyAdapter}、replan 三个内部调用方，给的是
     * 系统占位号或创建时已过检的机号；预设场景默认填的 {@code 1..N} 同理不在此校验。
     * 这些路径影响他人的面由事件作用域兜住（口径-7，{@code TriggerManager}）。
     */
    private List<Integer> visibleDroneIds(List<Integer> droneIds) {
        if (droneIds == null) {
            return new ArrayList<>();
        }
        for (Integer sysid : droneIds) {
            if (sysid != null) {
                visibilityGuard.requireVisible(sysid);
            }
        }
        return droneIds;
    }

    /**
     * 启动编排计划（自定义参数模式）。
     * <p>
     * 调用方需提供全部参数（scenarioType/centerLat/centerLon/radius/droneIds），
     * 适用于非预设场景的自定义编排。若需基于预设场景启动，请使用
     * {@link #startScenario(int, EmergencyOrchRequests.Start)}（自动填充预设默认值）。
     */
    @PostMapping("/orch/start")
    @RequireRole(Role.OPERATOR)
    public ResponseEntity<Map<String, Object>> start(
            @Valid @RequestBody EmergencyOrchRequests.Start req) {
        int scenarioType = req.scenarioType() == null ? 3 : req.scenarioType();
        int centerLat = req.centerLat() == null ? 0 : req.centerLat();
        int centerLon = req.centerLon() == null ? 0 : req.centerLon();
        int radius = req.radius() == null ? 1000 : req.radius();
        List<Integer> droneIds = visibleDroneIds(req.droneIds());
        long planId = service.start(scenarioType, centerLat, centerLon, radius, droneIds);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("planId", planId);
        result.put("status", "RUNNING");
        result.put("timestamp", System.currentTimeMillis());
        return ResponseEntity.ok(result);
    }

    /** 中止编排计划。 */
    @PostMapping("/orch/{planId}/abort")
    @RequireRole(Role.OPERATOR)
    public ResponseEntity<Map<String, Object>> abort(@PathVariable("planId") long planId) {
        boolean ok = service.abort(planId);
        if (!ok) {
            return ResponseEntity.status(404).body(
                    Map.of("error", "planId " + planId + " not found"));
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("planId", planId);
        result.put("status", "ABORTED");
        result.put("timestamp", System.currentTimeMillis());
        return ResponseEntity.ok(result);
    }

    /** 查询计划状态。 */
    @GetMapping("/orch/{planId}")
    public ResponseEntity<Map<String, Object>> getPlan(@PathVariable("planId") long planId) {
        Map<String, Object> plan = service.getPlan(planId);
        if (plan == null) {
            return ResponseEntity.status(404).body(
                    Map.of("error", "planId " + planId + " not found"));
        }
        return ResponseEntity.ok(plan);
    }

    /** 查询阶段进度。 */
    @GetMapping("/orch/{planId}/progress")
    public ResponseEntity<Map<String, Object>> getProgress(@PathVariable("planId") long planId) {
        Map<String, Object> progress = service.getProgress(planId);
        if (progress == null) {
            return ResponseEntity.status(404).body(
                    Map.of("error", "planId " + planId + " not found"));
        }
        return ResponseEntity.ok(progress);
    }

    /** 查询覆盖信息。 */
    @GetMapping("/orch/{planId}/coverage")
    public ResponseEntity<Map<String, Object>> getCoverage(@PathVariable("planId") long planId) {
        Map<String, Object> coverage = service.getCoverage(planId);
        if (coverage == null) {
            return ResponseEntity.status(404).body(
                    Map.of("error", "planId " + planId + " not found"));
        }
        return ResponseEntity.ok(coverage);
    }

    /** 重规划。 */
    @PostMapping("/orch/{planId}/replan")
    @RequireRole(Role.OPERATOR)
    public ResponseEntity<Map<String, Object>> replan(@PathVariable("planId") long planId,
                                                      @Valid @RequestBody EmergencyOrchRequests.Replan req) {
        String reason = req.reason() == null ? "" : req.reason();
        long newPlanId = service.replan(planId, reason);
        if (newPlanId < 0) {
            return ResponseEntity.status(404).body(
                    Map.of("error", "planId " + planId + " not found"));
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("newPlanId", newPlanId);
        result.put("status", "RUNNING");
        return ResponseEntity.ok(result);
    }

    /** 调整任务优先级。 */
    @PostMapping("/orch/{planId}/priority")
    @RequireRole(Role.OPERATOR)
    public ResponseEntity<Map<String, Object>> adjustPriority(@PathVariable("planId") long planId,
                                                              @Valid @RequestBody EmergencyOrchRequests.AdjustPriority req) {
        long taskId = req.taskId() == null ? 0 : req.taskId();
        int priority = req.priority() == null ? 4 : req.priority();
        String reason = req.reason() == null ? "" : req.reason();
        Map<String, Object> result = service.adjustPriority(planId, taskId, priority, reason);
        if (result == null) {
            return ResponseEntity.status(404).body(
                    Map.of("error", "planId " + planId + " not found"));
        }
        return ResponseEntity.ok(result);
    }

    /** 查询优先级队列。 */
    @GetMapping("/orch/{planId}/priority/queue")
    public ResponseEntity<Map<String, Object>> getPriorityQueue(@PathVariable("planId") long planId) {
        Map<String, Object> queue = service.getPriorityQueue(planId);
        if (queue == null) {
            return ResponseEntity.status(404).body(
                    Map.of("error", "planId " + planId + " not found"));
        }
        return ResponseEntity.ok(queue);
    }

    /** 查询场景预设列表。 */
    @GetMapping("/scenarios")
    public ResponseEntity<Map<String, Object>> getScenarios() {
        List<Map<String, Object>> scenarios = service.getScenarios();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("scenarios", scenarios);
        return ResponseEntity.ok(result);
    }

    /**
     * 加载预设场景并启动（预设参数模式）。
     * <p>
     * 根据 type 查找预设场景，用预设默认值填充缺失的 radius/droneIds 参数，
     * 然后委托 {@link #start(EmergencyOrchRequests.Start)} 启动。与 start 的区别：start 要求调用方
     * 提供全部参数，startScenario 自动填充预设默认值，简化常见场景的调用。
     */
    @PostMapping("/scenarios/{type}/start")
    @RequireRole(Role.OPERATOR)
    public ResponseEntity<Map<String, Object>> startScenario(@PathVariable("type") int type,
                                                             @Valid @RequestBody EmergencyOrchRequests.Start req) {
        int centerLat = req.centerLat() == null ? 0 : req.centerLat();
        int centerLon = req.centerLon() == null ? 0 : req.centerLon();
        int radius = req.radius() == null ? 0 : req.radius();
        List<Integer> droneIds = visibleDroneIds(req.droneIds());
        long planId = service.startScenario(type, centerLat, centerLon, radius, droneIds);
        if (planId < 0) {
            return ResponseEntity.status(404).body(
                    Map.of("error", "scenario type " + type + " not found"));
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("planId", planId);
        result.put("status", "RUNNING");
        return ResponseEntity.ok(result);
    }

}