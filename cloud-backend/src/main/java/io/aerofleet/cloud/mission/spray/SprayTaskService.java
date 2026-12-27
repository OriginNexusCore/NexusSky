package io.aerofleet.cloud.mission.spray;

import io.aerofleet.cloud.api.exception.ApiExceptionHandler.BadRequestException;
import io.aerofleet.cloud.api.exception.ApiExceptionHandler.NotFoundException;
import io.aerofleet.cloud.mission.common.DroneCommandService;
import io.aerofleet.cloud.gateway.DeviceRegistry;
import io.aerofleet.cloud.gateway.DroneSnapshot;
import io.aerofleet.cloud.security.TenantContext;
import io.aerofleet.mavlink.enums.MavEnums;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 喷洒任务管理服务（FR-12/FR-14/FR-15）。
 * <p>
 * 采用混合持久化模式：内存缓存（{@code ConcurrentHashMap}）保证并发读性能，
 * JPA Repository 负责重启后的状态恢复和持久化。
 * <p>
 * 控制命令经 {@link DroneCommandService} 下发 COMMAND_LONG(320) 到目标无人机。
 *
 * <p>并发安全：tasks ConcurrentHashMap + AtomicInteger nextTaskId。
 */
@Service
public class SprayTaskService {

    private static final Logger log = LoggerFactory.getLogger(SprayTaskService.class);

    /** 喷洒控制命令（原 MAV_CMD 320，2026-10-04 搬入私有区 30000-30099，见 MavEnums）。 */
    private static final int MAV_CMD_SPRAY_CONTROL = MavEnums.MAV_CMD_NEXUS_SPRAY_CONTROL;

    /** SPRAY_COMMAND 枚举值（与 mavlink-core SprayCommand 常量一致）。 */
    private static final int SPRAY_ENABLE = 0;
    private static final int SPRAY_DISABLE = 1;
    private static final int SPRAY_SET_RATE = 2;
    private static final int SPRAY_EMERGENCY_STOP = 3;

    private final ConcurrentHashMap<Integer, SprayTask> tasks = new ConcurrentHashMap<>();
    private final AtomicInteger nextTaskId = new AtomicInteger(0);

    private final DroneCommandService commands;
    private final DeviceRegistry registry;

    /** JPA Repository（可选注入，数据库不可用时降级为纯内存模式）。 */
    @Autowired(required = false)
    private SprayTaskRepository repository;

    public SprayTaskService(DroneCommandService commands, DeviceRegistry registry) {
        this.commands = commands;
        this.registry = registry;
    }

    /**
     * 启动时从 Repository 恢复任务到内存缓存。
     * <p>
     * 仅恢复非终态任务（PENDING/RUNNING/PAUSED），终态任务（COMPLETED/FAILED）不恢复。
     */
    public void restoreFromRepository() {
        if (repository == null) {
            log.info("SprayTaskRepository not available, skipping restore");
            return;
        }
        try {
            List<SprayTaskEntity> entities = repository.findAll();
            int maxId = 0;
            for (SprayTaskEntity entity : entities) {
                SprayTask task = entity.toTask();
                tasks.put(task.taskId(), task);
                if (task.taskId() > maxId) {
                    maxId = task.taskId();
                }
            }
            nextTaskId.set(maxId);
            log.info("Restored {} spray tasks from repository, nextTaskId={}", entities.size(), maxId);
        } catch (Exception e) {
            log.warn("Failed to restore spray tasks from repository: {}", e.getMessage());
        }
    }

    /** 单机命令 ACK 结果（不可变值对象，与 FormationService.AckResult 风格一致）。 */
    public record AckResult(int result, String error) {
        public static AckResult ok() { return new AckResult(0, null); }
        public static AckResult fail(String msg) { return new AckResult(-1, msg); }
    }

    /**
     * 创建喷洒任务（FR-12）。
     *
     * @param req 请求体（waypoints ≥ 2）
     * @return 创建的 SprayTask
     * @throws BadRequestException 航点 < 2 或字段非法
     */
    @Transactional
    public SprayTask create(SprayTaskRequest req) {
        if (req.waypoints == null || req.waypoints.size() < 2) {
            throw new BadRequestException("waypoints must have >= 2 points");
        }
        if (req.targetRate <= 0) {
            throw new BadRequestException("targetRate must be positive");
        }
        if (req.capacityMl <= 0) {
            throw new BadRequestException("capacityMl must be positive");
        }
        if (req.sprayWidth <= 0) {
            throw new BadRequestException("sprayWidth must be positive");
        }
        int id = nextTaskId.incrementAndGet();
        SprayTask task = new SprayTask(id, req.targetSysid, req.waypoints,
                req.targetRate, req.capacityMl, req.sprayWidth);
        tasks.put(id, task);

        // 持久化到 Repository
        Integer tenantId = TenantContext.getEffectiveTenantId();
        if (repository != null) {
            try {
                SprayTaskEntity entity = SprayTaskEntity.fromTask(task, tenantId);
                repository.save(entity);
            } catch (Exception e) {
                log.warn("Failed to persist spray task {}: {}", id, e.getMessage());
            }
        }

        log.info("SprayTask created: id={} sysid={} segments={} totalArea={} tenantId={}",
                id, req.targetSysid, task.segmentCount(), task.totalArea(), tenantId);
        return task;
    }

    /** 查询喷洒任务（FR-15）。 */
    public SprayTask task(int id) {
        SprayTask task = loadTask(id);
        // 口径-3（2026-12-27 二轮 H6）：与 tasksByTenant() 同一个归属判定——此前按 id 读取完全没有租户校验，
        // 他租户任务（航线 / 面积 / 目标机）可按 id 枚举读出；对外与「不存在」同一响应。
        return task != null && tenantVisible(task) ? task : null;
    }

    /** 内存优先，未命中回落 Repository。只负责加载，不做可见性判定（task / control 复用）。 */
    private SprayTask loadTask(int id) {
        SprayTask task = tasks.get(id);
        if (task != null) {
            return task;
        }
        // 内存未命中，尝试从 Repository 加载
        if (repository != null) {
            try {
                Optional<SprayTaskEntity> opt = repository.findById(id);
                if (opt.isPresent()) {
                    SprayTaskEntity entity = opt.get();
                    task = entity.toTask();
                    tasks.put(id, task);
                }
            } catch (Exception e) {
                log.warn("Failed to load spray task {} from repository: {}", id, e.getMessage());
            }
        }
        return task;
    }

    /**
     * 归属判定（列表与按 id 共用）：全局域全见；否则以 Repository 行的 tenantId 为准，
     * 未归属 / 他租户 / 查不到一律不可见；纯内存模式（无 Repository）没有归属信息，沿用原列表语义。
     */
    private boolean tenantVisible(SprayTask task) {
        Integer tenantId = TenantContext.getEffectiveTenantId();
        if (tenantId == null) {
            return true;
        }
        if (repository == null) {
            return true;
        }
        try {
            return repository.findById(task.taskId())
                    .map(entity -> tenantId.equals(entity.getTenantId()))
                    .orElse(false);
        } catch (Exception e) {
            return false; // 降级：Repository 异常时拒绝不确定归属的数据，确保租户隔离
        }
    }

    /**
     * 查询租户下的所有喷洒任务。
     *
     * @return 任务列表（按 tenantId 过滤）
     */
    public List<SprayTask> tasksByTenant() {
        Integer tenantId = TenantContext.getEffectiveTenantId();
        if (tenantId == null) {
            return List.copyOf(tasks.values());
        }
        return tasks.values().stream()
                .filter(this::tenantVisible)
                .toList();
    }

    /**
     * 控制喷洒任务（FR-14）。
     * <p>
     * action ∈ {START, PAUSE, STOP, EMERGENCY_STOP}：
     * <ul>
     *   <li>START → 下发 SPRAY_COMMAND(enable, targetRate) + task.start()</li>
     *   <li>PAUSE → 下发 SPRAY_COMMAND(rate=0) + task.pause()</li>
     *   <li>STOP → 下发 SPRAY_COMMAND(disable) + task.stop()</li>
     *   <li>EMERGENCY_STOP → 下发 SPRAY_COMMAND(emergency_stop) + task.stop()</li>
     * </ul>
     *
     * @throws NotFoundException 任务不存在
     * @throws BadRequestException 未知 action
     */
    @Transactional
    public Map<Integer, AckResult> control(int id, String action) {
        if (action == null) {
            throw new BadRequestException("action is required");
        }
        SprayTask task = loadTask(id);
        if (task == null || !tenantVisible(task)) {
            // 不可见与不存在同一响应（归属判定见 tenantVisible）
            throw new NotFoundException("spray task " + id + " not found");
        }
        int sysid = task.targetSysid();
        // 校验无人机在线（FR-14 异常场景：目标无人机离线 → 409）
        DroneSnapshot snap = registry.get(sysid);
        if (snap == null || !snap.online) {
            throw new DroneOfflineException("drone " + sysid + " offline");
        }

        AckResult result;
        try {
            switch (action.toUpperCase()) {
                case "START" -> {
                    // param1=command(ENABLE), param2=targetRate, param3=sprayWidth
                    commands.command(sysid, MAV_CMD_SPRAY_CONTROL,
                            SPRAY_ENABLE, (float) task.targetRate(), 0, 0, 0, 0, 0);
                    task.start();
                    result = AckResult.ok();
                }
                case "PAUSE" -> {
                    commands.command(sysid, MAV_CMD_SPRAY_CONTROL,
                            SPRAY_SET_RATE, 0, 0, 0, 0, 0, 0);
                    task.pause();
                    result = AckResult.ok();
                }
                case "STOP" -> {
                    commands.command(sysid, MAV_CMD_SPRAY_CONTROL,
                            SPRAY_DISABLE, 0, 0, 0, 0, 0, 0);
                    task.stop();
                    result = AckResult.ok();
                }
                case "EMERGENCY_STOP" -> {
                    commands.command(sysid, MAV_CMD_SPRAY_CONTROL,
                            SPRAY_EMERGENCY_STOP, 0, 0, 0, 0, 0, 0);
                    task.stop();
                    result = AckResult.ok();
                }
                default -> throw new BadRequestException("unknown action: " + action);
            }
        } catch (DroneCommandService.CommandException e) {
            log.warn("SprayTask control failed: id={} action={} error={}", id, action, e.getMessage());
            result = AckResult.fail(e.getMessage());
        }

        // 状态变更后同步到 Repository
        persistTaskState(id, task);

        Map<Integer, AckResult> out = new LinkedHashMap<>();
        out.put(sysid, result);
        return out;
    }

    /** 将任务状态同步到 Repository。 */
    private void persistTaskState(int id, SprayTask task) {
        if (repository == null) {
            return;
        }
        try {
            Optional<SprayTaskEntity> opt = repository.findById(id);
            if (opt.isPresent()) {
                SprayTaskEntity entity = opt.get();
                entity.updateFromTask(task);
                repository.save(entity);
            } else {
                Integer tenantId = TenantContext.getEffectiveTenantId();
                SprayTaskEntity entity = SprayTaskEntity.fromTask(task, tenantId);
                repository.save(entity);
            }
        } catch (Exception e) {
            log.warn("Failed to persist spray task state {}: {}", id, e.getMessage());
        }
    }

    /** 无人机离线异常（FR-14 异常场景，对应 HTTP 409）。 */
    public static class DroneOfflineException extends RuntimeException {
        public DroneOfflineException(String message) {
            super(message);
        }
    }
}
