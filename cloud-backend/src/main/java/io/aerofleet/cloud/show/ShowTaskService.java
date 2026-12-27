package io.aerofleet.cloud.show;

import io.aerofleet.cloud.api.ListLimits;
import io.aerofleet.cloud.api.exception.ApiExceptionHandler.BadRequestException;
import io.aerofleet.cloud.api.exception.ApiExceptionHandler.NotFoundException;
import io.aerofleet.cloud.security.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

/**
 * 表演任务管理服务。
 * <p>
 * 通过 {@link ShowTaskRepository} 持久化任务数据，承载任务创建 / 查询 / 启动 / 中止；
 * 队形定义委托 {@link FormationService} 查询。
 */
@Service
public class ShowTaskService {

    private static final Logger log = LoggerFactory.getLogger(ShowTaskService.class);

    private final ShowTaskRepository repository;
    private final FormationService formationService;

    @Autowired
    public ShowTaskService(ShowTaskRepository repository, FormationService formationService) {
        this.repository = repository;
        this.formationService = formationService;
    }

    /**
     * 创建表演任务。
     *
     * @param name        任务名称
     * @param formationId 队形定义 ID
     * @param droneSysids 参与表演的无人机 sysid 列表
     * @param durationSec 表演持续时间（秒）
     * @param altitudeM   表演高度（米）
     * @param centerLat   队形中心纬度
     * @param centerLon   队形中心经度
     * @return 创建的表演任务
     * @throws NotFoundException 队形不存在
     * @throws BadRequestException 参数非法
     */
    @Transactional
    public ShowTask createTask(String name, String formationId,
                               List<Integer> droneSysids, int durationSec,
                               double altitudeM, double centerLat, double centerLon) {
        if (name == null || name.isBlank()) {
            throw new BadRequestException("name is required");
        }
        if (formationId == null || formationId.isBlank()) {
            throw new BadRequestException("formationId is required");
        }
        // 校验队形存在
        FormationDefinition formation = formationService.getFormation(formationId);
        if (droneSysids == null || droneSysids.isEmpty()) {
            throw new BadRequestException("droneSysids must not be empty");
        }
        if (durationSec <= 0) {
            throw new BadRequestException("durationSec must be positive");
        }
        if (altitudeM <= 0) {
            throw new BadRequestException("altitudeM must be positive");
        }
        // 校验无人机数量与队形定义匹配
        if (droneSysids.size() != formation.getDroneCount()) {
            throw new BadRequestException(
                    "drone count mismatch: formation requires " + formation.getDroneCount()
                            + " but got " + droneSysids.size());
        }
        String taskId = UUID.randomUUID().toString();
        ShowTask task = new ShowTask(taskId, name, formationId,
                droneSysids, durationSec, altitudeM, centerLat, centerLon);
        // 口径-3（2026-12-27 二轮 H6）：创建时记租户。表里早就有 tenant_id 列，但此前从未写过、
        // 也从未按它过滤——任何租户都能按 id 读到、启动、中止别人的表演任务。
        task.setTenantId(TenantContext.getWritableTenantId());
        repository.save(task);
        log.info("Show task created: id={} name={} formation={} drones={}",
                taskId, name, formationId, droneSysids.size());
        return task;
    }

    /**
     * 列出所有表演任务（可按状态筛选）。
     * <p>
     * 状态下推 DB：此前是 {@code findAll()} 后 {@code stream().filter(...)}，
     * 而表演任务只增不减，那意味着每次列表请求都把整表拖进堆再逐行筛。
     */
    public List<ShowTask> listTasks(ShowStatus status) {
        return listTasks(status, null);
    }

    /** HTTP 列表端点：统一 limit（缺省 200、上限 2000），避免整表读堆。 */
    public List<ShowTask> listTasks(ShowStatus status, Integer limit) {
        Pageable page = PageRequest.of(0, ListLimits.clamp(limit));
        if (!TenantContext.isGlobalScope()) {
            // 租户域：按行上的 tenant_id 过滤（口径-3：未归属任务不出现；NO_ACCESS 的哨兵值查不到任何行）
            return repository.findByTenantId(TenantContext.getEffectiveTenantId()).stream()
                    .filter(t -> status == null || t.getStatus() == status)
                    .toList();
        }
        if (status == null) {
            return repository.findAll(page).getContent();
        }
        return repository.findByStatus(status, page);
    }

    /** 按 id 取任务；对调用者不可见与不存在同一响应（口径-3）。start / abort / actions / music-sync 都经这里。 */
    public ShowTask getTask(String taskId) {
        ShowTask task = repository.findById(taskId)
                .orElseThrow(() -> new NotFoundException("show task not found: " + taskId));
        if (!TenantContext.canAccess(task.getTenantId())) {
            throw new NotFoundException("show task not found: " + taskId);
        }
        return task;
    }

    /** 启动表演任务：CREATED → DEPLOYING → PERFORMING。 */
    @Transactional
    public ShowTask startTask(String taskId) {
        ShowTask task = getTask(taskId);
        task.deploy();
        task.perform();
        repository.save(task);
        log.info("Show task started: id={}", taskId);
        return task;
    }

    /** 中止表演任务。 */
    @Transactional
    public ShowTask abortTask(String taskId) {
        ShowTask task = getTask(taskId);
        task.abort();
        repository.save(task);
        log.info("Show task aborted: id={}", taskId);
        return task;
    }
}
