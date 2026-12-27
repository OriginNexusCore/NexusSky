package io.aerofleet.cloud.scheduling;

import io.aerofleet.cloud.gateway.DeviceRegistry;
import io.aerofleet.cloud.gateway.DroneSnapshot;
import io.aerofleet.cloud.gateway.MavlinkMessageEvent;
import io.aerofleet.cloud.security.TenantContext;
import io.aerofleet.mavlink.messages.TaskAssignmentMsg;
import io.aerofleet.mavlink.messages.TaskStatusMsg;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import io.aerofleet.cloud.api.ws.TelemetryWebSocketHandler;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * TaskAssignmentService 任务分配服务单测（M10 集群智能调度）。
 * <p>
 * 直接实例化 Service，使用可变 DeviceRegistry 桩覆盖分配/查询/取消/重分配/评分逻辑。
 */
@DisplayName("TaskAssignmentService 任务分配服务 (M10)")
class TaskAssignmentServiceTest {

    private StubRegistry registry;
    private TaskAssignmentService service;
    private ConflictAvoidanceService conflictService;
    private ConflictScanService conflictScanService;

    private final ApplicationEventPublisher eventPublisher = mock(ApplicationEventPublisher.class);

    @BeforeEach
    void setUp() {
        registry = new StubRegistry();
        conflictService = new ConflictAvoidanceService();
        io.aerofleet.cloud.api.ws.TelemetryWebSocketHandler ws = mock(io.aerofleet.cloud.api.ws.TelemetryWebSocketHandler.class);
        conflictScanService = new ConflictScanService(registry, conflictService, eventPublisher, ws);
        service = new TaskAssignmentService(registry, eventPublisher, conflictService, conflictScanService);
    }

    @Test
    @DisplayName("assignTask 空设备列表返回失败结果，sysid=-1")
    void assignTaskFailsOnEmptyDrones() {
        TaskRequest req = new TaskRequest("t-1", "SURVEY", 5, 30.0, 120.0, 100.0);

        AssignmentResult result = service.assignTask(req);

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getAssignedSysid()).isEqualTo(-1);
        assertThat(result.getReason()).contains("无可用无人机");
        assertThat(service.getAllAssignments()).isEmpty();
    }

    @Test
    @DisplayName("assignTask 有设备时分配到评分最高的无人机")
    void assignTaskSelectsHighestScoreDrone() {
        DroneSnapshot d1 = new DroneSnapshot(1);
        d1.battery = 80;
        d1.online = true;
        DroneSnapshot d2 = new DroneSnapshot(2);
        d2.battery = 95; // 电量更高，得分更高
        d2.online = true;
        registry.add(d1, d2);

        TaskRequest req = new TaskRequest("t-1", "SURVEY", 5, 30.0, 120.0, 100.0);
        AssignmentResult result = service.assignTask(req);

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getAssignedSysid()).isEqualTo(2);
        assertThat(result.getScore()).isGreaterThan(0);
        assertThat(result.getReason()).contains("sysid=2");
    }

    @Test
    @DisplayName("assignTask 跳过离线无人机，即使其电量更高")
    void assignTaskSkipsOfflineDrones() {
        DroneSnapshot offline = new DroneSnapshot(1);
        offline.battery = 100;
        offline.online = false;
        DroneSnapshot online = new DroneSnapshot(2);
        online.battery = 30;
        online.online = true;
        registry.add(offline, online);

        AssignmentResult result = service.assignTask(
                new TaskRequest("t-off", "SURVEY", 5, 30.0, 120.0, 100.0));

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getAssignedSysid()).isEqualTo(2);
    }

    @Test
    @DisplayName("assignTask 全部离线：失败并返回“无在线无人机”，不产生分配记录")
    void assignTaskAllOfflineFails() {
        DroneSnapshot d1 = new DroneSnapshot(1);
        d1.battery = 100;
        DroneSnapshot d2 = new DroneSnapshot(2);
        d2.battery = 90;
        registry.add(d1, d2); // 默认 online=false

        AssignmentResult result = service.assignTask(
                new TaskRequest("t-alloff", "SURVEY", 5, 30.0, 120.0, 100.0));

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getAssignedSysid()).isEqualTo(-1);
        assertThat(result.getReason()).contains("无在线无人机");
        assertThat(service.getAllAssignments()).isEmpty();
    }

    @Test
    @DisplayName("assignTasks 全离线：逐任务失败并返回“无在线无人机”")
    void assignTasksAllOfflineFails() {
        registry.add(new DroneSnapshot(1), new DroneSnapshot(2));

        List<AssignmentResult> results = service.assignTasks(List.of(
                new TaskRequest("bo-1", "SURVEY", 5, 30.0, 120.0, 100.0),
                new TaskRequest("bo-2", "SPRAY", 3, 31.0, 121.0, 100.0)));

        assertThat(results).hasSize(2);
        assertThat(results).allSatisfy(r -> {
            assertThat(r.isSuccess()).isFalse();
            assertThat(r.getReason()).contains("无在线无人机");
        });
    }

    @Test
    @DisplayName("assignTask 能力分随任务类型与电量变化（不再恒为 50）")
    void assignTaskCapabilityScoreDependsOnTaskTypeAndBattery() {
        DroneSnapshot d = onlineDrone(1, 40); // 低于 RESCUE 门槛 60、高于 SURVEY 门槛 30
        registry.add(d);

        AssignmentResult survey = service.assignTask(
                new TaskRequest("cap-survey", "SURVEY", 5, 30.0, 120.0, 100.0));
        AssignmentResult rescue = service.assignTask(
                new TaskRequest("cap-rescue", "RESCUE", 5, 30.0, 120.0, 100.0));

        // 同一架机、同一优先级/位置：RESCUE 的能力分更低 → 综合分更低
        assertThat(rescue.getScore()).isLessThan(survey.getScore());
    }

    @Test
    @DisplayName("assignTask 同 taskId 幂等：重复请求不二次入队/发帧/预约")
    void assignTaskSameTaskIdIsIdempotent() {
        DroneSnapshot d = new DroneSnapshot(1);
        d.battery = 80;
        d.online = true;
        registry.add(d);
        TaskRequest req = new TaskRequest("t-dup", "SURVEY", 5, 30.0, 120.0, 100.0);

        AssignmentResult first = service.assignTask(req);
        AssignmentResult second = service.assignTask(req);

        assertThat(first.isSuccess()).isTrue();
        assertThat(second).isSameAs(first);
        assertThat(service.getAllAssignments()).hasSize(1);
        assertThat(conflictService.getReservations(1)).hasSize(1);

        ArgumentCaptor<MavlinkMessageEvent> captor =
                ArgumentCaptor.forClass(MavlinkMessageEvent.class);
        verify(eventPublisher, atLeastOnce()).publishEvent(captor.capture());
        long assignmentFrames = captor.getAllValues().stream()
                .filter(e -> e.getMsgId() == TaskAssignmentMsg.ID)
                .count();
        assertThat(assignmentFrames).isEqualTo(1);
    }

    @Test
    @DisplayName("assignTasks 批内重复与已分配 taskId 都跳过")
    void assignTasksSkipsDuplicateTaskIds() {
        DroneSnapshot d1 = new DroneSnapshot(1);
        d1.battery = 80;
        d1.online = true;
        DroneSnapshot d2 = new DroneSnapshot(2);
        d2.battery = 60;
        d2.online = true;
        registry.add(d1, d2);
        TaskRequest a = new TaskRequest("t-a", "SURVEY", 5, 30.0, 120.0, 100.0);
        AssignmentResult pre = service.assignTask(a);
        TaskRequest b = new TaskRequest("t-b", "SURVEY", 3, 31.0, 121.0, 100.0);

        List<AssignmentResult> results = service.assignTasks(List.of(a, b, b));

        assertThat(results).hasSize(3);
        assertThat(results.get(0)).isSameAs(pre);
        assertThat(results.get(1)).isSameAs(results.get(2));
        assertThat(service.getAllAssignments()).hasSize(2);
    }

    @Test
    @DisplayName("assignTask 评分逻辑：电量高的无人机得分高于电量低的")
    void assignTaskScoreReflectsBattery() {
        DroneSnapshot low = new DroneSnapshot(1);
        low.battery = 10;
        low.online = true;
        DroneSnapshot high = new DroneSnapshot(2);
        high.battery = 100;
        high.online = true;
        registry.add(low, high);

        TaskRequest req = new TaskRequest("t-battery", "SURVEY", 5, 30.0, 120.0, 100.0);
        AssignmentResult result = service.assignTask(req);

        assertThat(result.getAssignedSysid()).isEqualTo(2);

        // 反向：让 low 电量更高
        registry.clear();
        low.battery = 100;
        high.battery = 10;
        registry.add(low, high);

        AssignmentResult result2 = service.assignTask(
                new TaskRequest("t-battery2", "SURVEY", 5, 30.0, 120.0, 100.0));
        assertThat(result2.getAssignedSysid()).isEqualTo(1);
    }

    @Test
    @DisplayName("assignTask 优先级高的任务评分更高（priorityScore * 0.1）")
    void assignTaskScoreReflectsPriority() {
        DroneSnapshot d = new DroneSnapshot(1);
        d.battery = 50;
        d.online = true;
        registry.add(d);

        TaskRequest lowPri = new TaskRequest("t-low", "SURVEY", 0, 30.0, 120.0, 100.0);
        TaskRequest highPri = new TaskRequest("t-high", "SURVEY", 9, 30.0, 120.0, 100.0);

        AssignmentResult lowResult = service.assignTask(lowPri);
        AssignmentResult highResult = service.assignTask(highPri);

        assertThat(highResult.getScore()).isGreaterThan(lowResult.getScore());
    }

    @Test
    @DisplayName("assignTask 位置接近的无人机距离分更高")
    void assignTaskScoreReflectsDistance() {
        DroneSnapshot near = new DroneSnapshot(1);
        near.battery = 50;
        near.online = true;
        near.lat = 30.001;
        near.lon = 120.001;
        DroneSnapshot far = new DroneSnapshot(2);
        far.battery = 50;
        far.online = true;
        far.lat = 31.0;
        far.lon = 121.0;
        registry.add(near, far);

        TaskRequest req = new TaskRequest("t-dist", "SURVEY", 5, 30.0, 120.0, 100.0);
        AssignmentResult result = service.assignTask(req);

        assertThat(result.getAssignedSysid()).isEqualTo(1);
    }

    @Test
    @DisplayName("分配即自动预约：assignTask 成功后在预约表可查到（30min 窗口、坐标中心）")
    void assignTaskAutoReserves() {
        DroneSnapshot d = onlineDrone(1, 80);
        registry.add(d);
        double now = System.currentTimeMillis();
        TaskRequest req = new TaskRequest("ar-1", "SURVEY", 5, 30.5, 120.5, 100.0);

        AssignmentResult result = service.assignTask(req);

        assertThat(result.isSuccess()).isTrue();
        List<ConflictAvoidanceService.Reservation4D> reservations = conflictService.getReservations(1);
        assertThat(reservations).hasSize(1);
        assertThat(reservations.get(0).lat).isEqualTo(30.5);
        assertThat(reservations.get(0).radius).isGreaterThan(0);
    }

    @Test
    @DisplayName("自动预约被拒为软约束：分配仍成功 + AIRSPACE 冲突帧发布（不硬拦截）")
    void autoReserveRejectionIsSoft() {
        DroneSnapshot d1 = onlineDrone(1, 80);
        DroneSnapshot d2 = onlineDrone(2, 90);
        registry.add(d1, d2);

        // 机 1 先占块（任务在 30.5, 120.5）并进入执行态——
        // 否则 assignTask 不看已有分配，两个任务会落到同一架机（"自己撞自己"
        // 不冲突是预约表的设计：同机可连续占相邻块）
        TaskRequest first = new TaskRequest("ar-first", "SURVEY", 5, 30.5, 120.5, 100.0);
        assertThat(service.assignTask(first).isSuccess()).isTrue();
        service.startTask("ar-first");

        // 机 2 的新任务落点相同 → 自动预约冲突；分配不应被硬拦截
        ArgumentCaptor<MavlinkMessageEvent> captor =
                ArgumentCaptor.forClass(MavlinkMessageEvent.class);
        TaskRequest second = new TaskRequest("ar-second", "SURVEY", 5, 30.5001, 120.5001, 100.0);
        AssignmentResult result = service.assignTask(second);

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getAssignedSysid()).isEqualTo(1);
        // 先到者的预约保留（软约束不动它），后到者被拒（不硬拦截分配）
 // 先到任务分给机 2（评分高），第二个任务改落机 1——只有跨机才构成预约冲突
        // （评分选哪架机不确定——电量更高的会被先来任务选中，故只断总数）
        int totalReservations = conflictService.getReservations(1).size()
                + conflictService.getReservations(2).size();
        assertThat(totalReservations).isEqualTo(1);
        // AIRSPACE 帧已发布（30049，AIRSPACE 静态枚举 ordinal=0）
        verify(eventPublisher, atLeastOnce()).publishEvent(captor.capture());
        boolean airspacePublished = captor.getAllValues().stream()
                .anyMatch(e -> e.getMsgId() == io.aerofleet.mavlink.messages.ConflictAlertMsg.ID);
        assertThat(airspacePublished).isTrue();
    }

    @Test
    @DisplayName("无目标坐标的任务跳过自动预约（不占块、不告警）")
    void autoReserveSkippedWithoutPosition() {
        DroneSnapshot d = onlineDrone(1, 80);
        registry.add(d);
        TaskRequest req = new TaskRequest("ar-nopos", "SURVEY", 5, Double.NaN, Double.NaN, 100.0);

        assertThat(service.assignTask(req).isSuccess()).isTrue();
        assertThat(conflictService.getReservations(1)).isEmpty();
    }

    @Test
    @DisplayName("failTask 后可 retryTask 重新分配（同请求，可能换机）")
    void failThenRetryReassigns() {
        DroneSnapshot d1 = onlineDrone(1, 80);
        DroneSnapshot d2 = onlineDrone(2, 90);
        registry.add(d1, d2);

        TaskRequest req = new TaskRequest("rt-1", "SURVEY", 5, 30.5, 120.5, 100.0);
        assertThat(service.assignTask(req).isSuccess()).isTrue();
        assertThat(service.failTask("rt-1")).isTrue();

        assertThat(service.retryTask("rt-1")).isTrue();
        // 重试后分配记录被覆盖（同一 taskId 的新分配）
        assertThat(service.getAssignment("rt-1")).isNotNull();
        assertThat(service.getAssignment("rt-1").isSuccess()).isTrue();

        // 第二次 retry 超上限（默认 1 次）
        assertThat(service.retryTask("rt-1")).isFalse();
    }

    @Test
    @DisplayName("retryTask 无请求快照 → false；上限可配")
    void retryWithoutSnapshotFails() {
        assertThat(service.retryTask("never-assigned")).isFalse();
    }

    @Test
    @DisplayName("retryTask 仅在失败后重派：真正重新入队并换到新可用机")
    void retryRequeuesAndReassignsInsteadOfReturningOldAssignment() {
        registry.add(onlineDrone(1, 80));
        TaskRequest req = new TaskRequest("rt-2", "SURVEY", 5, 30.5, 120.5, 100.0);
        assertThat(service.assignTask(req).getAssignedSysid()).isEqualTo(1);

        // 未失败的任务不能重试：旧实现会命中 assignTask 的幂等分支返回 true。
        assertThat(service.retryTask("rt-2")).isFalse();

        assertThat(service.failTask("rt-2")).isTrue();
        registry.add(onlineDrone(2, 99));

        assertThat(service.retryTask("rt-2")).isTrue();
        // 真的重新分配到了新机、重新进了待执行队列，而不是只返回旧的“成功”。
        assertThat(service.getAssignment("rt-2").getAssignedSysid()).isEqualTo(2);
        assertThat(service.pollNextTask()).isSameAs(req);
        // 上限仍生效
        assertThat(service.retryTask("rt-2")).isFalse();
    }

    @Test
    @DisplayName("重试时无可用机：保留失败记录、不消耗重试次数，补机后可再次重试")
    void retryWithoutDronesRestoresFailedRecordAndDoesNotConsumeBudget() {
        registry.add(onlineDrone(1, 80));
        TaskRequest req = new TaskRequest("rt-3", "SURVEY", 5, 30.5, 120.5, 100.0);
        assertThat(service.assignTask(req).getAssignedSysid()).isEqualTo(1);
        assertThat(service.failTask("rt-3")).isTrue();
        registry.clear();

        assertThat(service.retryTask("rt-3")).isFalse();
        // 失败记录仍在可查，未被一次失败的重试抹掉。
        assertThat(service.getAssignment("rt-3").getAssignedSysid()).isEqualTo(1);

        registry.add(onlineDrone(2, 90));
        assertThat(service.retryTask("rt-3")).isTrue();
        assertThat(service.getAssignment("rt-3").getAssignedSysid()).isEqualTo(2);
    }

    @Test
    @DisplayName("getAllAssignments 初始为空，分配后包含已分配任务")
    void getAllAssignmentsTracksAssignments() {
        assertThat(service.getAllAssignments()).isEmpty();

        DroneSnapshot d = new DroneSnapshot(1);
        d.battery = 80;
        d.online = true;
        registry.add(d);

        service.assignTask(new TaskRequest("t-1", "SURVEY", 5, 30.0, 120.0, 100.0));
        service.assignTask(new TaskRequest("t-2", "SURVEY", 5, 30.0, 120.0, 100.0));

        Map<String, AssignmentResult> all = service.getAllAssignments();
        assertThat(all).hasSize(2);
        assertThat(all.keySet()).containsExactlyInAnyOrder("t-1", "t-2");
    }

    @Test
    @DisplayName("getAllAssignments 返回不可修改视图")
    void getAllAssignmentsIsUnmodifiable() {
        Map<String, AssignmentResult> all = service.getAllAssignments();
        assertThatThrownBy(() -> all.put("x", new AssignmentResult()))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    @DisplayName("cancelTask 已分配任务返回 true 并移除")
    void cancelTaskRemovesAssignment() {
        DroneSnapshot d = new DroneSnapshot(1);
        d.battery = 80;
        d.online = true;
        registry.add(d);
        service.assignTask(new TaskRequest("t-1", "SURVEY", 5, 30.0, 120.0, 100.0));

        boolean ok = service.cancelTask("t-1");
        assertThat(ok).isTrue();
        assertThat(service.getAllAssignments()).isEmpty();
    }

    @Test
    @DisplayName("cancelTask 未分配任务返回 false")
    void cancelTaskReturnsFalseForUnknown() {
        assertThat(service.cancelTask("not-exist")).isFalse();
    }

    @Test
    @DisplayName("failTask 发布 FAILED(3) 帧、清负载映射，任务记录保留（B4）")
    void failTaskPublishesFailedKeepsRecord() {
        registry.add(onlineDrone(1, 80));
        TaskRequest req = new TaskRequest("t-fail", "SURVEY", 5, 30.0, 120.0, 100.0);
        service.assignTask(req);
        service.startTask("t-fail");

        assertThat(service.failTask("t-fail")).isTrue();

        ArgumentCaptor<MavlinkMessageEvent> captor =
                ArgumentCaptor.forClass(MavlinkMessageEvent.class);
        // 事件序列：30048(分配) + 30050 ASSIGNED + 30050 IN_PROGRESS + 30050 FAILED
        verify(eventPublisher, times(4)).publishEvent(captor.capture());
        TaskStatusMsg last = (TaskStatusMsg) captor.getAllValues().get(3).getMessage();
        assertThat(last.status).isEqualTo(3); // TaskStatusEnum.FAILED.ordinal()（此前协议值不可达）

        // 记录保留（与 cancelTask 的"移除"形成区分规则）
        assertThat(service.getAllAssignments()).containsKey("t-fail");

        // 不存在 → false
        assertThat(service.failTask("not-exist")).isFalse();
    }

    @Test
    @DisplayName("reassignAll 仅重分配待执行任务并保留执行中任务")
    void reassignAllPreservesRunningAssignments() {
        DroneSnapshot d = onlineDrone(1, 80);
        registry.add(d);
        TaskRequest running = new TaskRequest("t-1", "SURVEY", 5, 30.0, 120.0, 100.0);
        AssignmentResult runningAssignment = service.assignTask(running);
        assertThat(service.pollNextTask()).isSameAs(running);
        TaskRequest pending = new TaskRequest("t-2", "SURVEY", 5, 30.0, 120.0, 100.0);
        service.assignTask(pending);

        // 原无人机离线后，只有仍在队列中的任务应转移到新无人机。
        d.online = false;
        registry.add(onlineDrone(2, 90));
        service.reassignAll();

        assertThat(service.getAllAssignments()).hasSize(2);
        assertThat(service.getAllAssignments().get("t-1")).isSameAs(runningAssignment);
        assertThat(service.getAllAssignments().get("t-1").getAssignedSysid()).isEqualTo(1);
        assertThat(service.getAllAssignments().get("t-2").getAssignedSysid()).isEqualTo(2);
        assertThat(service.pollNextTask()).isSameAs(pending);
        assertThat(service.pollNextTask()).isNull();
    }

    @Test
    @DisplayName("reassignAll 空分配集不抛异常")
    void reassignAllOnEmptyDoesNotThrow() {
        service.reassignAll();
        assertThat(service.getAllAssignments()).isEmpty();
    }

    @Test
    @DisplayName("reassignAll 无在线无人机时任务放回队列不丢失")
    void reassignAllNoOnlineDroneRequeuesTasks() {
        // 先有一台在线无人机，分配任务并消费队列
        DroneSnapshot d = onlineDrone(1, 80);
        registry.add(d);
        TaskRequest pending = new TaskRequest("t-1", "SURVEY", 5, 30.0, 120.0, 100.0);
        service.assignTask(pending);
        assertThat(service.pollNextTask()).isSameAs(pending);

        // 再添加一个待执行任务（留在队列中）
        TaskRequest pending2 = new TaskRequest("t-2", "SURVEY", 3, 31.0, 121.0, 100.0);
        service.assignTask(pending2);
        assertThat(service.getAllAssignments()).hasSize(2);

        // 所有无人机离线后触发重分配
        d.online = false;
        service.reassignAll();

        // 任务应放回队列，不丢失
        TaskRequest polled = service.pollNextTask();
        assertThat(polled).isNotNull();
        assertThat(polled.getTaskId()).isEqualTo("t-2");
        // 队列中不应还有额外任务（t-1 已被消费，不在队列中）
        assertThat(service.pollNextTask()).isNull();
    }

    // ==================== GA 批量分配测试（M10 调度算法优化）====================

    @Test
    @DisplayName("assignTasks 空设备列表对每个任务返回失败结果")
    void assignTasksFailsOnEmptyDrones() {
        List<TaskRequest> reqs = Arrays.asList(
                new TaskRequest("b-1", "SURVEY", 5, 30.0, 120.0, 100.0),
                new TaskRequest("b-2", "SPRAY", 3, 31.0, 121.0, 100.0));

        List<AssignmentResult> results = service.assignTasks(reqs);

        assertThat(results).hasSize(2);
        assertThat(results).allSatisfy(r -> {
            assertThat(r.isSuccess()).isFalse();
            assertThat(r.getAssignedSysid()).isEqualTo(-1);
            assertThat(r.getReason()).contains("无可用无人机");
        });
    }

    @Test
    @DisplayName("assignTasks 空任务列表返回空结果")
    void assignTasksEmptyRequestsReturnsEmpty() {
        DroneSnapshot d = new DroneSnapshot(1);
        d.battery = 80;
        registry.add(d);

        List<AssignmentResult> results = service.assignTasks(new ArrayList<>());

        assertThat(results).isEmpty();
    }

    @Test
    @DisplayName("assignTasks 返回与输入数量相同的结果")
    void assignTasksReturnsResultForEachTask() {
        registry.add(onlineDrone(1, 80), onlineDrone(2, 90));
        List<TaskRequest> reqs = Arrays.asList(
                new TaskRequest("b-1", "SURVEY", 5, 30.0, 120.0, 100.0),
                new TaskRequest("b-2", "SPRAY", 3, 31.0, 121.0, 100.0),
                new TaskRequest("b-3", "RELAY", 7, 30.5, 120.5, 100.0));

        List<AssignmentResult> results = service.assignTasks(reqs);

        assertThat(results).hasSize(3);
        assertThat(results).allSatisfy(r -> assertThat(r.isSuccess()).isTrue());
    }

    @Test
    @DisplayName("assignTasks 任务≥4 且无人机≥4 时启用 GA（reason 含 GA）")
    void assignTasksUsesGaWhenEnoughTasksAndDrones() {
        for (int i = 1; i <= 4; i++) {
            registry.add(onlineDrone(i, 50 + i * 10));
        }
        List<TaskRequest> reqs = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            reqs.add(new TaskRequest("ga-" + i, "SURVEY", 5, 30.0 + i * 0.1, 120.0 + i * 0.1, 100.0));
        }

        List<AssignmentResult> results = service.assignTasks(reqs);

        assertThat(results).hasSize(4);
        assertThat(results).allSatisfy(r -> {
            assertThat(r.isSuccess()).isTrue();
            assertThat(r.getReason()).startsWith("GA");
        });
    }

    @Test
    @DisplayName("assignTasks 任务<4 时回退简单评分（reason 含 SCORE）")
    void assignTasksFallsBackToScoreWhenFewTasks() {
        for (int i = 1; i <= 5; i++) {
            registry.add(onlineDrone(i, 60 + i * 5));
        }
        List<TaskRequest> reqs = Arrays.asList(
                new TaskRequest("s-1", "SURVEY", 5, 30.0, 120.0, 100.0),
                new TaskRequest("s-2", "SPRAY", 3, 31.0, 121.0, 100.0),
                new TaskRequest("s-3", "RELAY", 7, 30.5, 120.5, 100.0));

        List<AssignmentResult> results = service.assignTasks(reqs);

        assertThat(results).hasSize(3);
        assertThat(results).allSatisfy(r -> assertThat(r.getReason()).startsWith("SCORE"));
    }

    @Test
    @DisplayName("assignTasks 无人机<4 时回退简单评分（reason 含 SCORE）")
    void assignTasksFallsBackToScoreWhenFewDrones() {
        registry.add(onlineDrone(1, 80), onlineDrone(2, 90), onlineDrone(3, 70));
        List<TaskRequest> reqs = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            reqs.add(new TaskRequest("sd-" + i, "SURVEY", 5, 30.0 + i * 0.1, 120.0, 100.0));
        }

        List<AssignmentResult> results = service.assignTasks(reqs);

        assertThat(results).hasSize(6);
        assertThat(results).allSatisfy(r -> assertThat(r.getReason()).startsWith("SCORE"));
    }

    @Test
    @DisplayName("assignTasks GA 100 次迭代在 1s 内完成（性能护栏，非正确性断言）")
    void assignTasksGaCompletesWithin100ms() {
        for (int i = 1; i <= 10; i++) {
            DroneSnapshot d = onlineDrone(i, 40 + i * 5);
            d.lat = 30.0 + i * 0.01;
            d.lon = 120.0 + i * 0.01;
            registry.add(d);
        }
        List<TaskRequest> reqs = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            reqs.add(new TaskRequest("p-" + i, "SURVEY", i % 10, 30.05 + i * 0.01, 120.05, 100.0));
        }

        long start = System.nanoTime();
        List<AssignmentResult> results = service.assignTasks(reqs);
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;

        assertThat(results).hasSize(10);
        // 护栏值 1s（原 100ms）——全量并发下实测曾被压到 ~180ms，硬阈值 100ms 属 CI
        // 噪声，会把"机器忙"和"算法退化"混为一谈；1s 仍能抓住 GA 崩坏级别的回归
        // （正常量级为个位数 ms）。2026-10-10 批次 4 flaky 治理。
        assertThat(elapsedMs).isLessThan(1000);
    }

    @Test
    @DisplayName("assignTasks GA 分配的 sysid 均为有效无人机")
    void assignTasksGaAssignsValidSysids() {
        int[] sysids = {1, 2, 3, 4, 5};
        for (int s : sysids) {
            registry.add(onlineDrone(s, 50 + s * 8));
        }
        List<TaskRequest> reqs = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            reqs.add(new TaskRequest("v-" + i, "SURVEY", i, 30.0 + i * 0.2, 120.0 + i * 0.2, 100.0));
        }

        List<AssignmentResult> results = service.assignTasks(reqs);

        assertThat(results).hasSize(6);
        assertThat(results).allSatisfy(r ->
                assertThat(r.getAssignedSysid()).isIn(1, 2, 3, 4, 5));
    }

    @Test
    @DisplayName("assignTasks GA 多任务多无人机时负载分散到至少 2 台无人机")
    void assignTasksGaDistributesLoadAcrossDrones() {
        for (int i = 1; i <= 4; i++) {
            registry.add(onlineDrone(i, 80));
        }
        List<TaskRequest> reqs = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            reqs.add(new TaskRequest("d-" + i, "SURVEY", 5, 30.0, 120.0, 100.0));
        }

        List<AssignmentResult> results = service.assignTasks(reqs);

        long distinctDrones = results.stream()
                .map(AssignmentResult::getAssignedSysid)
                .distinct()
                .count();
        assertThat(distinctDrones).isGreaterThanOrEqualTo(2);
    }

    @Test
    @DisplayName("assignTasks GA 倾向将任务分配给电量充足的无人机")
    void assignTasksGaPrefersHighBatteryDrones() {
        // 2 台高电量、2 台低电量，8 个相同任务；高电量无人机应承担更多任务
        registry.add(onlineDrone(1, 20), onlineDrone(2, 25));
        registry.add(onlineDrone(3, 95), onlineDrone(4, 90));
        List<TaskRequest> reqs = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            reqs.add(new TaskRequest("bat-" + i, "SURVEY", 5, 30.0, 120.0, 100.0));
        }

        List<AssignmentResult> results = service.assignTasks(reqs);

        long highBatteryTasks = results.stream()
                .filter(r -> r.getAssignedSysid() == 3 || r.getAssignedSysid() == 4)
                .count();
        long lowBatteryTasks = results.stream()
                .filter(r -> r.getAssignedSysid() == 1 || r.getAssignedSysid() == 2)
                .count();
        assertThat(highBatteryTasks).isGreaterThan(lowBatteryTasks);
    }

    @Test
    @DisplayName("assignTasks 批量分配后 getAllAssignments 包含全部任务")
    void assignTasksTracksAllAssignments() {
        for (int i = 1; i <= 4; i++) {
            registry.add(onlineDrone(i, 70 + i * 5));
        }
        List<TaskRequest> reqs = Arrays.asList(
                new TaskRequest("t-1", "SURVEY", 5, 30.0, 120.0, 100.0),
                new TaskRequest("t-2", "SPRAY", 3, 31.0, 121.0, 100.0),
                new TaskRequest("t-3", "RESCUE", 9, 30.5, 120.5, 100.0),
                new TaskRequest("t-4", "RELAY", 1, 30.2, 120.2, 100.0));

        service.assignTasks(reqs);

        Map<String, AssignmentResult> all = service.getAllAssignments();
        assertThat(all).hasSize(4);
        assertThat(all.keySet()).containsExactlyInAnyOrder("t-1", "t-2", "t-3", "t-4");
    }

    @Test
    @DisplayName("assignTasks GA 离线无人机不被分配")
    void assignTasksGaSkipsOfflineDrones() {
        // 4 台无人机：前 2 台离线，后 2 台在线
        DroneSnapshot off1 = new DroneSnapshot(1);
        off1.battery = 90;
        off1.online = false;
        DroneSnapshot off2 = new DroneSnapshot(2);
        off2.battery = 90;
        off2.online = false;
        registry.add(off1, off2, onlineDrone(3, 80), onlineDrone(4, 85));
        List<TaskRequest> reqs = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            reqs.add(new TaskRequest("off-" + i, "SURVEY", 5, 30.0, 120.0, 100.0));
        }

        List<AssignmentResult> results = service.assignTasks(reqs);

        // 离线无人机能力匹配为 0，GA 应避免分配；断言所有任务分给在线无人机
        assertThat(results).allSatisfy(r ->
                assertThat(r.getAssignedSysid()).isIn(3, 4));
    }

    // ==================== 租户作用域（口径-3，2026-12-27 二轮 H6） ====================

    /** 租户作用域用例会设租户上下文，不能漏给后面的用例。 */
    @AfterEach
    void clearTenant() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("他租户的任务：start / complete / fail / retry / cancel 一律 false，不向他租户无人机发任何帧")
    void foreignTaskIsUntouchable() {
        registry.add(onlineDrone(1, 90), onlineDrone(2, 80));
        TenantContext.setTenantId(7);
        assertThat(service.assignTask(new TaskRequest("t-7", "SURVEY", 5, 30.0, 120.0, 100.0)).isSuccess())
                .isTrue();
        int assignedSysid = service.getAssignment("t-7").getAssignedSysid();
        clearInvocations(eventPublisher);

        TenantContext.setTenantId(8);
        assertThat(service.startTask("t-7")).isFalse();
        assertThat(service.completeTask("t-7")).isFalse();
        assertThat(service.failTask("t-7")).isFalse();
        assertThat(service.retryTask("t-7")).isFalse();
        assertThat(service.cancelTask("t-7")).isFalse();
        assertThat(service.getAllAssignments()).as("列表按租户过滤").doesNotContainKey("t-7");
        verify(eventPublisher, never()).publishEvent(any());

        TenantContext.setTenantId(7);
        assertThat(service.getAllAssignments()).containsKey("t-7");
        assertThat(service.getAssignment("t-7"))
                .as("任务原封不动，仍派给原来那架机")
                .isNotNull()
                .extracting(AssignmentResult::getAssignedSysid).isEqualTo(assignedSysid);
        assertThat(service.startTask("t-7")).as("本租户照常可启动").isTrue();
        assertThat(service.cancelTask("t-7")).as("本租户照常可取消").isTrue();
    }

    @Test
    @DisplayName("未归属任务（全局管理员所建）：租户看不到也动不了；全局域照常")
    void unownedTaskIsGlobalOnly() {
        registry.add(onlineDrone(1, 90));
        assertThat(service.assignTask(new TaskRequest("t-global", "SURVEY", 5, 30.0, 120.0, 100.0)).isSuccess())
                .isTrue();

        TenantContext.setTenantId(7);
        assertThat(service.getAllAssignments()).isEmpty();
        assertThat(service.startTask("t-global")).isFalse();
        assertThat(service.cancelTask("t-global")).isFalse();

        TenantContext.clear();
        assertThat(service.getAllAssignments()).containsKey("t-global");
        assertThat(service.startTask("t-global")).isTrue();
    }

    /** 构造在线无人机快照，电量由参数指定。 */
    private static DroneSnapshot onlineDrone(int sysid, int battery) {
        DroneSnapshot d = new DroneSnapshot(sysid);
        d.battery = battery;
        d.online = true;
        return d;
    }

    /** 可变 DeviceRegistry 桩，绕过 Spring 注入。 */
    private static class StubRegistry extends DeviceRegistry {
        private final List<DroneSnapshot> drones = new ArrayList<>();

        void add(DroneSnapshot... snapshots) {
            for (DroneSnapshot s : snapshots) {
                drones.add(s);
            }
        }

        void clear() {
            drones.clear();
        }

        @Override
        public List<DroneSnapshot> all() {
            return new ArrayList<>(drones);
        }
    }
}
