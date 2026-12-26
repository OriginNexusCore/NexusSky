package io.aerofleet.cloud.health;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import io.aerofleet.cloud.api.ListLimits;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

import static io.aerofleet.cloud.api.exception.ApiExceptionHandler.BadRequestException;
import static io.aerofleet.cloud.api.exception.ApiExceptionHandler.NotFoundException;
import io.aerofleet.cloud.security.RequireRole;
import io.aerofleet.cloud.security.Role;
import io.aerofleet.cloud.security.TenantVisibilityGuard;

/**
 * 维护管理 REST API（P1-2 维护管理）。
 * <p>
 * 端点：
 * <ul>
 *   <li>{@code GET /api/v1/maintenance/records} — 查询维护记录（支持按 sysid/status 筛选）</li>
 *   <li>{@code POST /api/v1/maintenance/records} — 创建维护记录</li>
 *   <li>{@code PUT /api/v1/maintenance/records/{id}} — 更新维护记录</li>
 *   <li>{@code GET /api/v1/maintenance/predictions} — 获取所有预测性维护建议</li>
 *   <li>{@code GET /api/v1/maintenance/predictions/{sysid}} — 获取单机预测性维护建议</li>
 *   <li>{@code GET /api/v1/maintenance/schedule} — 获取维护计划（按时间排序）</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/v1/maintenance")
@Tag(name = "Maintenance", description = "维护管理 REST API：维护记录 CRUD、预测性维护建议、维护计划")
@RequireRole(Role.OBSERVER)
public class MaintenanceController {

    private static final Logger log = LoggerFactory.getLogger(MaintenanceController.class);

    private final PredictiveMaintenanceService predictionService;
    private final TenantVisibilityGuard visibilityGuard;

    /** 维护记录存储：id -> record（repository 不可用时的内存后备）。 */
    private final Map<String, MaintenanceRecord> records = new ConcurrentHashMap<>();
    private final AtomicLong idSeq = new AtomicLong(1);

    /**
     * 维护记录持久化仓库（V30；审计 §2.1 第 3 条）。repository 缺失（纯单测构造）时
     * 自动降级为内存语义——与 {@code ConflictAvoidanceService} 同款取舍。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private MaintenanceRecordRepository repository;

    /**
     * 启动时把 id 序列对齐到库中最大 "m-N"——不做这一步，重启后 nextId 从 m-1 重来，
     * 新记录会**覆盖**同 id 的旧记录（比"丢数据"更隐蔽的坑，审计 §5 Q5 同族）。
     */
    @jakarta.annotation.PostConstruct
    void seedIdSequenceFromRepository() {
        if (repository == null) {
            return;
        }
        long max = 0;
        for (MaintenanceRecordEntity e : repository.findAll()) {
            String id = e.getId();
            if (id != null && id.startsWith("m-")) {
                try {
                    max = Math.max(max, Long.parseLong(id.substring(2)));
                } catch (NumberFormatException ignored) {
                    // 自定义 id（POST 允许显式传入），不参与序列推进
                }
            }
        }
        idSeq.set(max + 1);
    }

    /** 兼容旧单测构造（无 registry 的守卫：全局域恒可见，租户域恒不可见）。 */
    public MaintenanceController(PredictiveMaintenanceService predictionService) {
        this(predictionService, new TenantVisibilityGuard(null));
    }

    @org.springframework.beans.factory.annotation.Autowired
    public MaintenanceController(PredictiveMaintenanceService predictionService,
                                 TenantVisibilityGuard visibilityGuard) {
        this.predictionService = predictionService;
        this.visibilityGuard = visibilityGuard;
    }

    /**
     * 查询维护记录（支持按 sysid / status 筛选）。
     *
     * @param sysid  无人机 systemId 筛选（可选）
     * @param status 维护状态筛选（可选）
     * @return 维护记录列表
     */
    @Operation(summary = "查询维护记录", description = "支持按 sysid 和 status 筛选，不传参数返回全部记录。")
    @GetMapping("/records")
    public List<MaintenanceRecord> getRecords(
            @RequestParam(value = "sysid", required = false) Integer sysid,
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "limit", required = false) Integer limit) {
        int max = ListLimits.clamp(limit);
        if (repository != null) {
            MaintenanceRecord.Status parsedStatus = status == null ? null : parseStatusOrNull(status);
            if (status != null && parsedStatus == null) {
                return List.of();   // 非法枚举：无匹配（与内存路径 filter 语义一致）
            }
            List<MaintenanceRecordEntity> entities;
            if (sysid != null && status != null) {
                entities = repository.findBySysidAndStatusOrderByIdAsc(sysid, parsedStatus);
            } else if (sysid != null) {
                entities = repository.findBySysidOrderByIdAsc(sysid);
            } else if (status != null) {
                entities = repository.findByStatusOrderByIdAsc(parsedStatus);
            } else {
                entities = repository.findAllByOrderByIdAsc();
            }
            return entities.stream().map(MaintenanceRecordEntity::toRecord)
                    // 2026-12-27 立项 H2：租户域下只返回本租户可见设备的记录（全局管理员全量）
                    .filter(r -> visibilityGuard.isVisible(r.getSysid()))
                    .limit(max)
                    .collect(Collectors.toList());
        }
        return records.values().stream()
                .filter(r -> sysid == null || r.getSysid() == sysid)
                .filter(r -> status == null || r.getStatus().name().equalsIgnoreCase(status))
                .filter(r -> visibilityGuard.isVisible(r.getSysid()))
                .sorted(Comparator.comparing(MaintenanceRecord::getId))
                .limit(max)
                .collect(Collectors.toList());
    }

    /** 兼容旧直接调用（无 limit）：等价于使用默认上限。 */
    public List<MaintenanceRecord> getRecords(Integer sysid, String status) {
        return getRecords(sysid, status, null);
    }

    /** status 过滤参数解析：返回 null 表示"该参数匹配不到任何东西"（不合法枚举≠500）。 */
    private static MaintenanceRecord.Status parseStatusOrNull(String status) {
        try {
            return MaintenanceRecord.Status.valueOf(status.toUpperCase());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * 创建维护记录。
     *
     * @param body 维护记录（id 可空，自动生成）
     * @return 创建后的维护记录
     */
    @Operation(summary = "创建维护记录", description = "创建一条维护记录，id 自动生成。")
    @ApiResponses({
        @ApiResponse(responseCode = "200", description = "创建成功"),
        @ApiResponse(responseCode = "400", description = "请求体无效")
    })
    @PostMapping("/records")
    @RequireRole(Role.OPERATOR)
    public MaintenanceRecord createRecord(@RequestBody MaintenanceRecord body) {
        if (body == null) {
            throw new BadRequestException("maintenance record body is required");
        }
        if (body.getSysid() <= 0) {
            throw new BadRequestException("sysid must be positive");
        }
        // 2026-12-27 立项 H2：跨租户 sysid 按「不存在」拒绝（与请求体统一守卫同口径）
        visibilityGuard.requireVisible(body.getSysid());
        if (body.getComponentType() == null) {
            throw new BadRequestException("componentType is required");
        }
        if (body.getMaintenanceType() == null) {
            throw new BadRequestException("maintenanceType is required");
        }
        if (body.getStatus() == null) {
            body.setStatus(MaintenanceRecord.Status.SCHEDULED);
        }
        String id = body.getId() != null ? body.getId() : nextId();
        body.setId(id);
        if (body.getScheduledDate() == null) {
            body.setScheduledDate(LocalDate.now().plusDays(1));
        }
        if (repository != null) {
            repository.save(MaintenanceRecordEntity.fromRecord(body));
        } else {
            records.put(id, body);
        }
        log.info("Maintenance record created: id={} sysid={} component={} type={}",
                id, body.getSysid(), body.getComponentType(), body.getMaintenanceType());
        return body;
    }

    /**
     * 更新维护记录。
     *
     * @param id  记录 ID
     * @param body 更新内容
     * @return 更新后的维护记录
     */
    @Operation(summary = "更新维护记录", description = "更新指定 ID 的维护记录，可修改状态、技术人员、备注、费用等。")
    @ApiResponses({
        @ApiResponse(responseCode = "200", description = "更新成功"),
        @ApiResponse(responseCode = "404", description = "记录不存在")
    })
    @PutMapping("/records/{id}")
    @RequireRole(Role.OPERATOR)
    public MaintenanceRecord updateRecord(@PathVariable("id") String id,
                                           @RequestBody MaintenanceRecord body) {
        MaintenanceRecordEntity entity = repository != null ? repository.findById(id).orElse(null) : null;
        MaintenanceRecord existing = repository != null
                ? (entity != null ? entity.toRecord() : null)
                : records.get(id);
        if (existing == null) {
            throw new NotFoundException("maintenance record not found: " + id);
        }
        // 2026-12-27 立项 H2：既有记录的目标设备不可见 → 与不存在同一响应（404），防跨租户改记录
        if (!visibilityGuard.isVisible(existing.getSysid())) {
            throw new NotFoundException("maintenance record not found: " + id);
        }
        if (body == null) {
            throw new BadRequestException("update body is required");
        }
        // 部分更新：仅覆盖非空字段
        if (body.getMaintenanceType() != null) {
            existing.setMaintenanceType(body.getMaintenanceType());
        }
        if (body.getStatus() != null) {
            existing.setStatus(body.getStatus());
        }
        if (body.getScheduledDate() != null) {
            existing.setScheduledDate(body.getScheduledDate());
        }
        if (body.getCompletedDate() != null) {
            existing.setCompletedDate(body.getCompletedDate());
        }
        if (body.getTechnician() != null) {
            existing.setTechnician(body.getTechnician());
        }
        if (body.getNotes() != null) {
            existing.setNotes(body.getNotes());
        }
        if (body.isCostSet()) {
            existing.setCost(body.getCost());
        }
        if (repository != null) {
            entity.applyFrom(existing);
            repository.save(entity);
        }
        log.info("Maintenance record updated: id={} status={}", id, existing.getStatus());
        return existing;
    }

    /** 兼容旧直接调用（无 limit）：等价于使用默认上限。 */
    public List<MaintenanceRecord> getSchedule() {
        return getSchedule(null);
    }

    /**
     * 获取所有预测性维护建议（机队级）。
     */
    @Operation(summary = "获取所有预测性维护建议", description = "返回机队中所有无人机的预测性维护建议列表。")
    @GetMapping("/predictions")
    public List<MaintenancePrediction> getPredictions() {
        // 2026-12-27 立项 H2：租户域下只返回本租户可见设备的预测（全局管理员全量）
        return predictionService.predictAll().stream()
                .filter(p -> visibilityGuard.isVisible(p.getSysid()))
                .toList();
    }

    /**
     * 获取单机预测性维护建议。
     *
     * @param sysid 无人机 systemId
     * @return 维护预测建议列表（按紧迫度排序）
     */
    @Operation(summary = "获取单机预测性维护建议", description = "返回指定无人机的预测性维护建议，按紧迫度排序。")
    @GetMapping("/predictions/{sysid}")
    public List<MaintenancePrediction> getPredictions(@PathVariable("sysid") int sysid) {
        return predictionService.predict(sysid);
    }

    /**
     * 获取维护计划：SCHEDULED 与 IN_PROGRESS 状态的记录，按计划时间升序。
     */
    @Operation(summary = "获取维护计划", description = "返回 SCHEDULED 与 IN_PROGRESS 状态的维护记录，按计划时间升序排列。")
    @GetMapping("/schedule")
    public List<MaintenanceRecord> getSchedule(
            @RequestParam(value = "limit", required = false) Integer limit) {
        int max = ListLimits.clamp(limit);
        if (repository != null) {
            List<MaintenanceRecord> all = new java.util.ArrayList<>();
            all.addAll(repository.findByStatusOrderByIdAsc(MaintenanceRecord.Status.SCHEDULED)
                    .stream().map(MaintenanceRecordEntity::toRecord).toList());
            all.addAll(repository.findByStatusOrderByIdAsc(MaintenanceRecord.Status.IN_PROGRESS)
                    .stream().map(MaintenanceRecordEntity::toRecord).toList());
            all.sort(Comparator.comparing(
                    r -> r.getScheduledDate() == null ? LocalDate.MAX : r.getScheduledDate()));
            return all.stream()
                    .filter(r -> visibilityGuard.isVisible(r.getSysid()))
                    .limit(max).toList();
        }
        return records.values().stream()
                .filter(r -> r.getStatus() == MaintenanceRecord.Status.SCHEDULED
                        || r.getStatus() == MaintenanceRecord.Status.IN_PROGRESS)
                .filter(r -> visibilityGuard.isVisible(r.getSysid()))
                .sorted(Comparator.comparing(
                        r -> r.getScheduledDate() == null ? LocalDate.MAX : r.getScheduledDate()))
                .limit(max)
                .collect(Collectors.toList());
    }

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    private String nextId() {
        return "m-" + idSeq.getAndIncrement();
    }

    /** 测试用：直接注入记录（绕过 POST）。 */
    void putRecord(MaintenanceRecord record) {
        if (record.getId() == null) {
            record.setId(nextId());
        }
        records.put(record.getId(), record);
    }

    /** 测试用：获取存储 Map（不可修改视图）。 */
    Map<String, MaintenanceRecord> allRecords() {
        return new ArrayList<>(records.values()).stream()
                .collect(Collectors.toMap(MaintenanceRecord::getId, r -> r));
    }
}