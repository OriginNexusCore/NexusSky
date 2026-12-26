package io.aerofleet.cloud.scheduling;

import io.aerofleet.cloud.security.RequireRole;
import io.aerofleet.cloud.security.Role;
import io.aerofleet.cloud.security.TenantVisibilityGuard;
import jakarta.validation.Valid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** M10 集群调度 REST API */
@RestController
@RequestMapping("/api/v1/scheduling")
@RequireRole(Role.OBSERVER)
public class SchedulingController {
    private static final Logger log = LoggerFactory.getLogger(SchedulingController.class);

    private final TaskAssignmentService assignmentService;
    private final ConflictAvoidanceService conflictService;
    private final ConflictScanService conflictScanService;
    private final TenantVisibilityGuard visibilityGuard;

    public SchedulingController(TaskAssignmentService assignmentService,
                                ConflictAvoidanceService conflictService,
                                ConflictScanService conflictScanService,
                                TenantVisibilityGuard visibilityGuard) {
        this.assignmentService = assignmentService;
        this.conflictService = conflictService;
        this.conflictScanService = conflictScanService;
        this.visibilityGuard = visibilityGuard;
    }

    @PostMapping("/tasks")
    @RequireRole(Role.OPERATOR)
    public AssignmentResult createTask(@RequestBody @Valid TaskRequest req) {
        log.info("Create task: {} type={} pri={}", req.getTaskId(), req.getTaskType(), req.getPriority());
        return assignmentService.assignTask(req);
    }

    @GetMapping("/tasks")
    public Map<String, AssignmentResult> listTasks() {
        return assignmentService.getAllAssignments();
    }

    @DeleteMapping("/tasks/{id}")
    @RequireRole(Role.OPERATOR)
    public Map<String, Object> cancelTask(@PathVariable String id) {
        boolean ok = assignmentService.cancelTask(id);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("taskId", id);
        resp.put("cancelled", ok);
        return resp;
    }

    /**
     * 显式启动任务（生命周期沿）：标记执行中并发布 TaskStatus(30050) IN_PROGRESS 帧。
     */
    @PostMapping("/tasks/{id}/start")
    @RequireRole(Role.OPERATOR)
    public Map<String, Object> startTask(@PathVariable String id) {
        boolean ok = assignmentService.startTask(id);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("taskId", id);
        resp.put("started", ok);
        return resp;
    }

    /**
     * 标记任务完成：解除无人机负载映射并发布 TaskStatus(30050) COMPLETED 帧。
     */
    @PostMapping("/tasks/{id}/complete")
    @RequireRole(Role.OPERATOR)
    public Map<String, Object> completeTask(@PathVariable String id) {
        boolean ok = assignmentService.completeTask(id);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("taskId", id);
        resp.put("completed", ok);
        return resp;
    }

    /**
     * 标记任务执行失败：解除无人机负载映射并发布 TaskStatus(30050) FAILED 帧（B4）。
     * <p>
     * 与取消（DELETE /tasks/{id}，ABORTED）的区分：本端点是「执行尝试后失败」，
     * 任务记录保留可查；主动取消移除记录。
     */
    @PostMapping("/tasks/{id}/fail")
    @RequireRole(Role.OPERATOR)
    public Map<String, Object> failTask(@PathVariable String id) {
        boolean ok = assignmentService.failTask(id);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("taskId", id);
        resp.put("failed", ok);
        return resp;
    }

    /**
     * 失败重试：对已失败任务用原请求重新分配（可能换机）。
     * <p>
     * 与 failTask 的区分：fail 标记执行失败（记录保留）；retry 以原请求重新评分
     * 分配。上限默认 1 次（可配）——真正的重试/放弃策略属后续。
     */
    @PostMapping("/tasks/{id}/retry")
    @RequireRole(Role.OPERATOR)
    public Map<String, Object> retryTask(@PathVariable("id") String id) {
        boolean ok = assignmentService.retryTask(id);
        AssignmentResult r = assignmentService.getAssignment(id);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("taskId", id);
        resp.put("retried", ok);
        if (ok && r != null) {
            resp.put("sysid", r.getAssignedSysid());
        }
        return resp;
    }

    @PostMapping("/conflicts/check")
    @RequireRole(Role.OPERATOR)
    public ConflictAvoidanceService.ConflictResult checkConflict(
            @Valid @RequestBody SchedulingRequests.ConflictCheck req) {
        return conflictService.checkConflict(
                req.lat1(), req.lon1(), req.alt1(), req.v1(), req.h1(),
                req.lat2(), req.lon2(), req.alt2(), req.v2(), req.h2());
    }

    /**
     * 机队冲突扫描（边界清零新增）：对在线无人机构建 4D 预测航迹两两检测，
     * 每个冲突对发布 ConflictAlertMsg(30049) WS 帧。
     */
    @PostMapping("/conflicts/scan")
    @RequireRole(Role.OPERATOR)
    public Map<String, Object> scanConflicts() {
        List<ConflictAvoidanceService.ConflictPair> pairs = conflictScanService.scanOnce();
        List<Map<String, Object>> views = new java.util.ArrayList<>();
        for (ConflictAvoidanceService.ConflictPair p : pairs) {
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("sysid1", p.sysid1);
            v.put("sysid2", p.sysid2);
            v.put("minDistanceM", p.result.horizontalDistance);
            v.put("timeToConflictSec", p.result.timeToConflict);
            v.put("type", p.result.type);
            views.add(v);
        }
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("conflictCount", pairs.size());
        resp.put("conflicts", views);
        return resp;
    }

    /**
     * 提交 4D 空域预约（时间-空间区块）。
     * <p>
     * 冲突（409）时同时发布 ConflictAlertMsg(30049) 的 AIRSPACE 类型帧——
     * 空域预约冲突是协议枚举 {@code ConflictType.AIRSPACE} 的唯一生产者
     * （机对几何扫描只产 COLLISION/PATH）。
     */
    @PostMapping("/reservations")
    @RequireRole(Role.OPERATOR)
    public ResponseEntity<Map<String, Object>> reserveAirspace(
            @Valid @RequestBody SchedulingRequests.Reservation req) {
        int sysid = req.sysid();
        double startTime = req.startTime();
        ConflictAvoidanceService.ReservationAttempt attempt = conflictService.tryReserve(sysid,
                req.lat(), req.lon(), req.alt(), startTime,
                req.endTime(), req.radius());
        if (!attempt.accepted()) {
            conflictScanService.publishAirspaceConflict(sysid, attempt.conflictSysid(),
                    attempt.conflictHorizontalDistanceM(),
                    Math.max(0.0, attempt.conflictStartSec() - startTime));
            Map<String, Object> conflict = new LinkedHashMap<>();
            conflict.put("status", "rejected");
            conflict.put("conflictType", "AIRSPACE");
            conflict.put("conflictSysid", attempt.conflictSysid());
            conflict.put("conflictDistanceM", attempt.conflictHorizontalDistanceM());
            return ResponseEntity.status(409).body(conflict);
        }
        Map<String, Object> ok = new LinkedHashMap<>();
        ok.put("status", "reserved");
        ok.put("sysid", sysid);
        return ResponseEntity.ok(ok);
    }

    /**
     * 当前 4D 空域预约快照（只读视图，含每区块的时空参数）。
     * <p>
     * 2026-12-27 立项 H2：租户域下只返回本租户可见设备的预约（与设备寻址同口径），全局管理员全量不变。
     */
    @GetMapping("/reservations")
    public Map<String, Object> reservations() {
        List<Map<String, Object>> items = new java.util.ArrayList<>();
        for (Map.Entry<Integer, List<ConflictAvoidanceService.Reservation4D>> e
                : conflictService.reservationSnapshot().entrySet()) {
            if (!visibilityGuard.isVisible(e.getKey())) {
                continue;
            }
            for (ConflictAvoidanceService.Reservation4D r : e.getValue()) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("sysid", e.getKey());
                item.put("lat", r.lat);
                item.put("lon", r.lon);
                item.put("alt", r.alt);
                item.put("startTime", r.startTime);
                item.put("endTime", r.endTime);
                item.put("radius", r.radius);
                items.add(item);
            }
        }
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("count", items.size());
        resp.put("reservations", items);
        return resp;
    }

    /**
     * 释放某无人机的全部空域预约（运营语义：任务提前完成/撤防，让出时空块）。
     */
    @DeleteMapping("/reservations/{sysid}")
    @RequireRole(Role.OPERATOR)
    public Map<String, Object> releaseReservations(@PathVariable("sysid") int sysid) {
        int released = conflictService.releaseReservations(sysid);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("sysid", sysid);
        resp.put("released", released);
        return resp;
    }

    @GetMapping("/status")
    public Map<String, Object> status() {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("totalTasks", assignmentService.getAllAssignments().size());
        s.put("status", "ACTIVE");
        return s;
    }
}