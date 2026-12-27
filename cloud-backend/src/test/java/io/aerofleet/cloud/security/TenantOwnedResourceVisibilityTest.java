package io.aerofleet.cloud.security;

import io.aerofleet.cloud.api.exception.ApiExceptionHandler.NotFoundException;
import io.aerofleet.cloud.gateway.DeviceRegistry;
import io.aerofleet.cloud.mission.common.DroneCommandService;
import io.aerofleet.cloud.mission.spray.SprayTask;
import io.aerofleet.cloud.mission.spray.SprayTaskEntity;
import io.aerofleet.cloud.mission.spray.SprayTaskRepository;
import io.aerofleet.cloud.mission.spray.SprayTaskRequest;
import io.aerofleet.cloud.mission.spray.SprayTaskService;
import io.aerofleet.cloud.show.FormationService;
import io.aerofleet.cloud.show.FormationType;
import io.aerofleet.cloud.show.ShowStatus;
import io.aerofleet.cloud.show.ShowTask;
import io.aerofleet.cloud.show.ShowTaskRepository;
import io.aerofleet.cloud.show.ShowTaskService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 二轮 H6「按 id 的资源」在服务层的归属契约（口径-3，2026-12-27）：
 * 未归属（全局管理员建的）资源仅全局可见；租户只能看到 / 操作自己建的。
 * <p>
 * {@code TenantSurfaceChainTest} 覆盖了 HTTP 层「他租户 404」那一侧；这里补「未归属」那一侧——
 * 全局管理员的会话不归属任何租户，它的资源从 HTTP 层造不出来，只能在服务层摆出来。
 * 两处都是此前「按 id 直取」的入口：表演任务的 tenant_id 列早就有但从未写过、从未按它过滤；
 * 喷洒任务按 id 读没有任何租户校验。
 */
@DisplayName("按 id 的资源：未归属仅全局可见（表演 / 喷洒）")
class TenantOwnedResourceVisibilityTest {

    @AfterEach
    void clearTenant() {
        TenantContext.clear();
    }

    // ---------------------------------------------------------------- 表演任务

    /** 仓库桩：save 落内存表，findById / findByTenantId / 分页 findAll 从内存表作答。 */
    private final Map<String, ShowTask> showStore = new HashMap<>();
    private String formationId;

    private ShowTaskService showService() {
        FormationService formations = new FormationService();
        formationId = formations.createFormation("f", FormationType.LINE, 2, 10.0, Map.of()).getId();
        ShowTaskRepository repository = mock(ShowTaskRepository.class);
        when(repository.save(any(ShowTask.class))).thenAnswer(inv -> {
            ShowTask task = inv.getArgument(0);
            showStore.put(task.getId(), task);
            return task;
        });
        when(repository.findById(anyString()))
                .thenAnswer(inv -> Optional.ofNullable(showStore.get(inv.<String>getArgument(0))));
        when(repository.findByTenantId(any())).thenAnswer(inv -> showStore.values().stream()
                .filter(t -> Objects.equals(t.getTenantId(), inv.getArgument(0))).toList());
        when(repository.findAll(any(Pageable.class)))
                .thenAnswer(inv -> new PageImpl<>(new ArrayList<>(showStore.values())));
        return new ShowTaskService(repository, formations);
    }

    private ShowTask createShowTask(ShowTaskService service) {
        return service.createTask("t", formationId, List.of(1, 2), 60, 50, 39.9, 116.3);
    }

    @Test
    @DisplayName("表演任务：未归属（全局管理员建）仅全局可见；租户读 / 启动 / 中止按不存在")
    void unownedShowTaskIsGlobalOnly() {
        ShowTaskService service = showService();
        String id = createShowTask(service).getId();

        TenantContext.setTenantId(7);
        assertThat(service.listTasks(null)).isEmpty();
        assertThatThrownBy(() -> service.getTask(id)).isInstanceOf(NotFoundException.class);
        assertThatThrownBy(() -> service.startTask(id)).isInstanceOf(NotFoundException.class);
        assertThatThrownBy(() -> service.abortTask(id)).isInstanceOf(NotFoundException.class);

        TenantContext.clear();
        assertThat(service.listTasks(null)).extracting(ShowTask::getId).containsExactly(id);
        assertThat(service.getTask(id)).isNotNull();
    }

    @Test
    @DisplayName("表演任务：创建时落租户；本租户可见可启动，他租户按不存在")
    void ownedShowTaskIsTenantScoped() {
        ShowTaskService service = showService();
        TenantContext.setTenantId(7);
        ShowTask created = createShowTask(service);
        assertThat(created.getTenantId()).isEqualTo(7);

        TenantContext.setTenantId(8);
        assertThat(service.listTasks(null)).isEmpty();
        assertThatThrownBy(() -> service.startTask(created.getId())).isInstanceOf(NotFoundException.class);

        TenantContext.setTenantId(7);
        assertThat(service.listTasks(null)).extracting(ShowTask::getId).containsExactly(created.getId());
        assertThat(service.startTask(created.getId()).getStatus()).isEqualTo(ShowStatus.PERFORMING);
    }

    // ---------------------------------------------------------------- 喷洒任务

    /** 仓库桩：save 落内存表（行上的 tenantId 即归属），findById 从内存表作答。 */
    private final Map<Integer, SprayTaskEntity> sprayStore = new HashMap<>();

    private SprayTaskService sprayService() {
        SprayTaskService service =
                new SprayTaskService(mock(DroneCommandService.class), new DeviceRegistry());
        SprayTaskRepository repository = mock(SprayTaskRepository.class);
        when(repository.save(any(SprayTaskEntity.class))).thenAnswer(inv -> {
            SprayTaskEntity entity = inv.getArgument(0);
            sprayStore.put(entity.getId(), entity);
            return entity;
        });
        when(repository.findById(anyInt()))
                .thenAnswer(inv -> Optional.ofNullable(sprayStore.get(inv.<Integer>getArgument(0))));
        ReflectionTestUtils.setField(service, "repository", repository);
        return service;
    }

    private static SprayTaskRequest sprayRequest(int sysid) {
        SprayTaskRequest request = new SprayTaskRequest();
        request.targetSysid = sysid;
        request.waypoints = List.of(new double[]{39.9, 116.3}, new double[]{39.91, 116.31});
        request.targetRate = 1;
        request.capacityMl = 100;
        request.sprayWidth = 2;
        return request;
    }

    @Test
    @DisplayName("喷洒任务：未归属（全局管理员建）仅全局可见；租户按 id 读 / 控制按不存在，列表不含")
    void unownedSprayTaskIsGlobalOnly() {
        SprayTaskService service = sprayService();
        int id = service.create(sprayRequest(5)).taskId();

        TenantContext.setTenantId(7);
        assertThat(service.task(id)).isNull();
        assertThat(service.tasksByTenant()).isEmpty();
        assertThatThrownBy(() -> service.control(id, "PAUSE")).isInstanceOf(NotFoundException.class);

        TenantContext.clear();
        assertThat(service.task(id)).isNotNull();
        assertThat(service.tasksByTenant()).extracting(SprayTask::taskId).containsExactly(id);
    }

    @Test
    @DisplayName("喷洒任务：本租户可见，他租户按不存在，列表不含")
    void ownedSprayTaskIsTenantScoped() {
        SprayTaskService service = sprayService();
        TenantContext.setTenantId(7);
        int id = service.create(sprayRequest(5)).taskId();

        TenantContext.setTenantId(8);
        assertThat(service.task(id)).isNull();
        assertThat(service.tasksByTenant()).isEmpty();
        assertThatThrownBy(() -> service.control(id, "PAUSE")).isInstanceOf(NotFoundException.class);

        TenantContext.setTenantId(7);
        assertThat(service.task(id)).isNotNull();
        assertThat(service.tasksByTenant()).extracting(SprayTask::taskId).containsExactly(id);
    }

    @Test
    @DisplayName("边界：无仓库（纯内存模式）没有归属信息，按 id 读不过滤——只在单测 / 无 JPA 时成立")
    void sprayWithoutRepositoryDoesNotFilter() {
        SprayTaskService service =
                new SprayTaskService(mock(DroneCommandService.class), new DeviceRegistry());
        int id = service.create(sprayRequest(5)).taskId();

        TenantContext.setTenantId(7);
        assertThat(service.task(id)).as("纯内存模式：归属信息不存在，沿用原列表语义").isNotNull();
    }
}
