package io.aerofleet.cloud.api.controller;

import io.aerofleet.cloud.api.exception.ClientErrorBodies;
import io.aerofleet.cloud.security.RequireRole;
import io.aerofleet.cloud.security.Role;
import io.aerofleet.cloud.security.TenantVisibilityGuard;
import io.aerofleet.cloud.vision.MultispectralTaskService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 多光谱 REST 端点（M3 感知成像增强，FR-27）。
 * <p>
 * 独立路径前缀 /api/v1/multispectral/*，既有端点不受影响（DFX 4.5）。
 * <pre>
 * POST /api/v1/multispectral/tasks          创建任务（FR-27）
 * GET  /api/v1/multispectral/tasks/{taskId} 查询任务状态 + NDVI 结果（FR-27）
 * </pre>
 */
@RestController
@RequestMapping("/api/v1/multispectral")
@RequireRole(Role.OBSERVER)
public class MultispectralController {

    private static final Logger log = LoggerFactory.getLogger(MultispectralController.class);

    private final MultispectralTaskService service;
    private final TenantVisibilityGuard visibilityGuard;

    /** 兼容旧单测构造（无 registry 的守卫：全局域恒可见，租户域恒不可见）。 */
    public MultispectralController(MultispectralTaskService service) {
        this(service, new TenantVisibilityGuard(null));
    }

    @Autowired
    public MultispectralController(MultispectralTaskService service,
                                   TenantVisibilityGuard visibilityGuard) {
        this.service = service;
        this.visibilityGuard = visibilityGuard;
    }

    /** FR-27 创建多光谱任务。 */
    @PostMapping("/tasks")
    @RequireRole(Role.OPERATOR)
    public ResponseEntity<Map<String, Object>> createTask(@RequestBody Map<String, Object> body) {
        try {
            // P3-fix(Minor): sysid 缺失时返回友好错误消息而非 NPE 的 "null"
            Object sysidRaw = body.get("sysid");
            if (!(sysidRaw instanceof Number)) {
                return ResponseEntity.badRequest().body(
                        Map.of("error", "field 'sysid' is required and must be a number"));
            }
            int sysid = ((Number) sysidRaw).intValue();
            @SuppressWarnings("unchecked")
            List<String> bands = (List<String>) body.getOrDefault("bands", List.of("NIR", "RED"));
            @SuppressWarnings("unchecked")
            Map<String, Object> region = (Map<String, Object>) body.get("region");
            MultispectralTaskService.MultispectralTask task = service.create(sysid, bands, region);
            return ResponseEntity.ok(task.toView());
        } catch (IllegalArgumentException e) {
            // 请求侧字段问题（服务端自建消息）
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        } catch (Exception e) {
            // 宽捕：内部异常一律通用文案（细节进服务端日志），不再回显
            log.error("multispectral createTask failed (ignored detail)", e);
            return ResponseEntity.internalServerError().body(ClientErrorBodies.internal());
        }
    }

    /** FR-27 查询任务状态 + NDVI 结果。 */
    @GetMapping("/tasks/{taskId}")
    public ResponseEntity<Map<String, Object>> getTask(@PathVariable("taskId") String taskId) {
        MultispectralTaskService.MultispectralTask task = service.get(taskId);
        // 2026-12-27 立项 H2：任务按目标设备的租户可见性判定；不可见与不存在同一响应（404）
        if (task == null || !visibilityGuard.isVisible(task.sysid)) {
            return ResponseEntity.status(404).body(
                    Map.of("error", "task " + taskId + " not found"));
        }
        return ResponseEntity.ok(task.toView());
    }
}