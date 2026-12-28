package io.aerofleet.cloud.orch;

import io.aerofleet.cloud.orch.entity.ConditionTriggerEntity;
import io.aerofleet.cloud.orch.entity.OrchestrationPlanEntity;
import io.aerofleet.cloud.orch.enums.PauseReason;
import io.aerofleet.cloud.orch.enums.PlanStatus;
import io.aerofleet.cloud.orch.enums.TriggerAction;
import io.aerofleet.cloud.orch.enums.TriggerType;
import io.aerofleet.cloud.orch.event.EmergencyEndEvent;
import io.aerofleet.cloud.orch.event.EmergencyStartEvent;
import io.aerofleet.cloud.orch.event.PausePlanEvent;
import io.aerofleet.cloud.orch.event.ResumePlanEvent;
import io.aerofleet.cloud.orch.event.StepCompleteEvent;

import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.persistence.EntityManager;
import jakarta.persistence.TypedQuery;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * 条件触发器管理器单测。
 * <p>
 * 覆盖 onEmergencyStart / onEmergencyEnd / onStepComplete /
 * checkTimerTriggers / evaluateCondition 等核心逻辑。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("TriggerManager 条件触发器管理器")
class TriggerManagerTest {

    @Mock
    private EntityManager entityManager;

    @Mock
    private ApplicationEventPublisher eventPublisher;

    @Spy
    private ObjectMapper objectMapper = new ObjectMapper();

    private TriggerManager triggerManager;

    @BeforeEach
    void setUp() {
        triggerManager = new TriggerManager(entityManager, eventPublisher, objectMapper);
    }

    // ==================== onEmergencyStart ====================

    @Test
    @DisplayName("onEmergencyStart 暂停与应急资源有交集的 RUNNING 计划")
    void onEmergencyStartPausesOverlappingPlans() {
        // Arrange
        OrchestrationPlanEntity plan1 = buildPlan(1L, PlanStatus.RUNNING, "[1,2,3]");
        OrchestrationPlanEntity plan2 = buildPlan(2L, PlanStatus.RUNNING, "[4,5,6]");
        List<OrchestrationPlanEntity> runningPlans = Arrays.asList(plan1, plan2);

        TypedQuery<OrchestrationPlanEntity> mockQuery = mock(TypedQuery.class);
        when(entityManager.createQuery(anyString(), eq(OrchestrationPlanEntity.class)))
                .thenReturn(mockQuery);
        when(mockQuery.setParameter("status", PlanStatus.RUNNING)).thenReturn(mockQuery);
        when(mockQuery.getResultList()).thenReturn(runningPlans);

        // Act: 应急使用 drone 1，与 plan1 有交集
        triggerManager.onEmergencyStart(new EmergencyStartEvent(this, 100L, Arrays.asList(1), null));

        // Assert: plan1 被暂停，plan2 不受影响
        ArgumentCaptor<PausePlanEvent> captor = ArgumentCaptor.forClass(PausePlanEvent.class);
        verify(eventPublisher).publishEvent(captor.capture());
        PausePlanEvent event = captor.getValue();
        assertEquals(1L, event.getPlanId());
        assertNotNull(event.getReason());
    }

    @Test
    @DisplayName("onEmergencyStart 无交集的 RUNNING 计划不受影响")
    void onEmergencyStartNoOverlapDoesNotPause() {
        // Arrange
        OrchestrationPlanEntity plan1 = buildPlan(1L, PlanStatus.RUNNING, "[4,5,6]");

        TypedQuery<OrchestrationPlanEntity> mockQuery = mock(TypedQuery.class);
        when(entityManager.createQuery(anyString(), eq(OrchestrationPlanEntity.class)))
                .thenReturn(mockQuery);
        when(mockQuery.setParameter("status", PlanStatus.RUNNING)).thenReturn(mockQuery);
        when(mockQuery.getResultList()).thenReturn(Collections.singletonList(plan1));

        // Act: 应急使用 drone 1，与 plan1 无交集
        triggerManager.onEmergencyStart(new EmergencyStartEvent(this, 100L, Arrays.asList(1), null));

        // Assert
        verify(eventPublisher, never()).publishEvent(any(PausePlanEvent.class));
    }

    @Test
    @DisplayName("onEmergencyStart 空 droneIds 不操作")
    void onEmergencyStartEmptyDroneIdsDoesNothing() {
        // Act
        triggerManager.onEmergencyStart(new EmergencyStartEvent(this, 100L, Collections.emptyList(), null));

        // Assert
        verify(entityManager, never()).createQuery(anyString(), any(Class.class));
        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    @DisplayName("onEmergencyStart 多个计划有交集时全部暂停")
    void onEmergencyStartMultipleOverlappingPlans() {
        // Arrange
        OrchestrationPlanEntity plan1 = buildPlan(1L, PlanStatus.RUNNING, "[1,2]");
        OrchestrationPlanEntity plan2 = buildPlan(2L, PlanStatus.RUNNING, "[3,4]");
        OrchestrationPlanEntity plan3 = buildPlan(3L, PlanStatus.RUNNING, "[1,5]");

        TypedQuery<OrchestrationPlanEntity> mockQuery = mock(TypedQuery.class);
        when(entityManager.createQuery(anyString(), eq(OrchestrationPlanEntity.class)))
                .thenReturn(mockQuery);
        when(mockQuery.setParameter("status", PlanStatus.RUNNING)).thenReturn(mockQuery);
        when(mockQuery.getResultList()).thenReturn(Arrays.asList(plan1, plan2, plan3));

        // Act: 应急使用 drone 1 和 3，与 plan1(1) 和 plan2(3) 和 plan3(1) 都有交集
        triggerManager.onEmergencyStart(new EmergencyStartEvent(this, 100L, Arrays.asList(1, 3), null));

        // Assert: plan1、plan2、plan3 都被暂停（3 个 PausePlanEvent）
        verify(eventPublisher, times(3)).publishEvent(any(PausePlanEvent.class));
    }

    // ==================== onEmergencyEnd ====================

    @Test
    @DisplayName("onEmergencyEnd 向所有 PAUSED 计划推送恢复通知")
    void onEmergencyEndPushesResumeNotifications() {
        // Arrange
        OrchestrationPlanEntity pausedPlan1 = buildPlan(1L, PlanStatus.PAUSED, "[1]");
        pausedPlan1.setPauseReason(PauseReason.EMERGENCY);
        OrchestrationPlanEntity pausedPlan2 = buildPlan(2L, PlanStatus.PAUSED, "[2]");
        pausedPlan2.setPauseReason(PauseReason.EMERGENCY);

        TypedQuery<OrchestrationPlanEntity> mockQuery = mock(TypedQuery.class);
        when(entityManager.createQuery(anyString(), eq(OrchestrationPlanEntity.class)))
                .thenReturn(mockQuery);
        when(mockQuery.setParameter("status", PlanStatus.PAUSED)).thenReturn(mockQuery);
        when(mockQuery.getResultList()).thenReturn(Arrays.asList(pausedPlan1, pausedPlan2));

        // Act
        triggerManager.onEmergencyEnd(new EmergencyEndEvent(this, 100L, null));

        // Assert
        verify(eventPublisher, times(2)).publishEvent(any(ResumePlanEvent.class));
    }

    @Test
    @DisplayName("onEmergencyEnd 无 PAUSED 计划时不发布事件")
    void onEmergencyEndNoPausedPlans() {
        // Arrange
        TypedQuery<OrchestrationPlanEntity> mockQuery = mock(TypedQuery.class);
        when(entityManager.createQuery(anyString(), eq(OrchestrationPlanEntity.class)))
                .thenReturn(mockQuery);
        when(mockQuery.setParameter("status", PlanStatus.PAUSED)).thenReturn(mockQuery);
        when(mockQuery.getResultList()).thenReturn(Collections.emptyList());

        // Act
        triggerManager.onEmergencyEnd(new EmergencyEndEvent(this, 100L, null));

        // Assert
        verify(eventPublisher, never()).publishEvent(any(ResumePlanEvent.class));
    }

    // ==================== 联动作用域（口径-7，2026-12-27 二轮 H8） ====================

    @Test
    @DisplayName("租户 7 的应急只暂停租户 7 的计划——他租户与未归属计划即使资源相交也不动")
    void emergencyStartIsScopedToItsOwnTenant() {
        OrchestrationPlanEntity own = tenantPlan(1L, PlanStatus.RUNNING, "[1,2]", 7, null);
        OrchestrationPlanEntity foreign = tenantPlan(2L, PlanStatus.RUNNING, "[1,3]", 8, null);
        OrchestrationPlanEntity unowned = tenantPlan(3L, PlanStatus.RUNNING, "[1]", null, null);
        stubPlansByStatus(PlanStatus.RUNNING, Arrays.asList(own, foreign, unowned));

        // 租户 7 提交了 1 号机（也可以是他提交了别家的机号——入口已拦，这里是第二道）
        triggerManager.onEmergencyStart(new EmergencyStartEvent(this, 100L, Arrays.asList(1), 7));

        ArgumentCaptor<PausePlanEvent> captor = ArgumentCaptor.forClass(PausePlanEvent.class);
        verify(eventPublisher).publishEvent(captor.capture());
        assertEquals(1L, captor.getValue().getPlanId());
        assertEquals(PauseReason.EMERGENCY, captor.getValue().getPauseReason());
    }

    @Test
    @DisplayName("全局应急（归属 null）覆盖全部——含他租户与未归属计划，与改动前行为一致")
    void globalEmergencyStartCoversAllPlans() {
        stubPlansByStatus(PlanStatus.RUNNING, Arrays.asList(
                tenantPlan(1L, PlanStatus.RUNNING, "[1,2]", 7, null),
                tenantPlan(2L, PlanStatus.RUNNING, "[1,3]", 8, null),
                tenantPlan(3L, PlanStatus.RUNNING, "[1]", null, null)));

        triggerManager.onEmergencyStart(new EmergencyStartEvent(this, 100L, Arrays.asList(1), null));

        verify(eventPublisher, times(3)).publishEvent(any(PausePlanEvent.class));
    }

    @Test
    @DisplayName("租户 7 的应急结束只恢复租户 7 的应急暂停计划——他租户因自己应急暂停的不被顺带恢复")
    void emergencyEndIsScopedToItsOwnTenant() {
        stubPlansByStatus(PlanStatus.PAUSED, Arrays.asList(
                tenantPlan(1L, PlanStatus.PAUSED, "[1]", 7, PauseReason.EMERGENCY),
                tenantPlan(2L, PlanStatus.PAUSED, "[1]", 8, PauseReason.EMERGENCY),
                tenantPlan(3L, PlanStatus.PAUSED, "[1]", null, PauseReason.EMERGENCY),
                tenantPlan(4L, PlanStatus.PAUSED, "[1]", 7, PauseReason.MANUAL)));

        triggerManager.onEmergencyEnd(new EmergencyEndEvent(this, 100L, 7));

        ArgumentCaptor<ResumePlanEvent> captor = ArgumentCaptor.forClass(ResumePlanEvent.class);
        verify(eventPublisher).publishEvent(captor.capture());
        assertEquals(1L, captor.getValue().getPlanId());
    }

    @Test
    @DisplayName("全局应急结束恢复全部租户的应急暂停计划（手动暂停的仍不动）")
    void globalEmergencyEndCoversAllPlans() {
        stubPlansByStatus(PlanStatus.PAUSED, Arrays.asList(
                tenantPlan(1L, PlanStatus.PAUSED, "[1]", 7, PauseReason.EMERGENCY),
                tenantPlan(2L, PlanStatus.PAUSED, "[1]", 8, PauseReason.EMERGENCY),
                tenantPlan(3L, PlanStatus.PAUSED, "[1]", null, PauseReason.EMERGENCY),
                tenantPlan(4L, PlanStatus.PAUSED, "[1]", 7, PauseReason.MANUAL)));

        triggerManager.onEmergencyEnd(new EmergencyEndEvent(this, 100L, null));

        verify(eventPublisher, times(3)).publishEvent(any(ResumePlanEvent.class));
    }

    @Test
    @DisplayName("租户 7 的触发器对租户 8 的目标计划不发暂停事件")
    void triggerCannotPauseForeignPlan() {
        ConditionTriggerEntity trigger = buildTrigger("trig-1", TriggerType.STEP_COMPLETE,
                TriggerAction.PAUSE_PLAN, null);
        trigger.setTenantId(7);
        trigger.setTargetPlanId(99L);
        stubStepCompleteTriggers(trigger);
        when(entityManager.find(OrchestrationPlanEntity.class, 99L))
                .thenReturn(tenantPlan(99L, PlanStatus.RUNNING, "[]", 8, null));

        triggerManager.onStepComplete(new StepCompleteEvent(this, 1L, "step-1", "task-001"));

        verify(eventPublisher, never()).publishEvent(any(PausePlanEvent.class));
    }

    @Test
    @DisplayName("租户 7 的触发器对租户 8 的目标计划不发恢复事件")
    void triggerCannotResumeForeignPlan() {
        ConditionTriggerEntity trigger = buildTrigger("trig-1", TriggerType.STEP_COMPLETE,
                TriggerAction.RESUME_PLAN, null);
        trigger.setTenantId(7);
        trigger.setTargetPlanId(99L);
        stubStepCompleteTriggers(trigger);
        when(entityManager.find(OrchestrationPlanEntity.class, 99L))
                .thenReturn(tenantPlan(99L, PlanStatus.PAUSED, "[]", 8, PauseReason.MANUAL));

        triggerManager.onStepComplete(new StepCompleteEvent(this, 1L, "step-1", "task-001"));

        verify(eventPublisher, never()).publishEvent(any(ResumePlanEvent.class));
    }

    @Test
    @DisplayName("校验上线前写入的触发器（自身无归属）回落到所属计划的归属：跨租户目标照样拦")
    void legacyTriggerFallsBackToOwningPlanTenant() {
        ConditionTriggerEntity trigger = buildTrigger("trig-1", TriggerType.STEP_COMPLETE,
                TriggerAction.PAUSE_PLAN, null); // planId = 1，tenantId 未落库
        trigger.setTargetPlanId(99L);
        stubStepCompleteTriggers(trigger);
        when(entityManager.find(OrchestrationPlanEntity.class, 99L))
                .thenReturn(tenantPlan(99L, PlanStatus.RUNNING, "[]", 8, null));
        when(entityManager.find(OrchestrationPlanEntity.class, 1L))
                .thenReturn(tenantPlan(1L, PlanStatus.RUNNING, "[]", 7, null));

        triggerManager.onStepComplete(new StepCompleteEvent(this, 1L, "step-1", "task-001"));

        verify(eventPublisher, never()).publishEvent(any(PausePlanEvent.class));
    }

    @Test
    @DisplayName("同租户目标照常动作：触发器归属与目标归属一致时发事件")
    void triggerActsOnSameTenantPlan() {
        ConditionTriggerEntity trigger = buildTrigger("trig-1", TriggerType.STEP_COMPLETE,
                TriggerAction.PAUSE_PLAN, null);
        trigger.setTenantId(7);
        trigger.setTargetPlanId(99L);
        stubStepCompleteTriggers(trigger);
        when(entityManager.find(OrchestrationPlanEntity.class, 99L))
                .thenReturn(tenantPlan(99L, PlanStatus.RUNNING, "[]", 7, null));

        triggerManager.onStepComplete(new StepCompleteEvent(this, 1L, "step-1", "task-001"));

        ArgumentCaptor<PausePlanEvent> captor = ArgumentCaptor.forClass(PausePlanEvent.class);
        verify(eventPublisher).publishEvent(captor.capture());
        assertEquals(99L, captor.getValue().getPlanId());
    }

    @Test
    @DisplayName("全局域的触发器（归属取不到）不受限：可作用于任意租户的计划，与全局应急同口径")
    void globalTriggerCanActOnAnyPlan() {
        ConditionTriggerEntity trigger = buildTrigger("trig-1", TriggerType.STEP_COMPLETE,
                TriggerAction.PAUSE_PLAN, null);
        trigger.setTargetPlanId(99L);
        stubStepCompleteTriggers(trigger);
        when(entityManager.find(OrchestrationPlanEntity.class, 99L))
                .thenReturn(tenantPlan(99L, PlanStatus.RUNNING, "[]", 8, null));
        when(entityManager.find(OrchestrationPlanEntity.class, 1L))
                .thenReturn(tenantPlan(1L, PlanStatus.RUNNING, "[]", null, null)); // 未归属计划

        triggerManager.onStepComplete(new StepCompleteEvent(this, 1L, "step-1", "task-001"));

        verify(eventPublisher).publishEvent(any(PausePlanEvent.class));
    }

    // ==================== onStepComplete ====================

    @Test
    @DisplayName("onStepComplete 条件满足时执行触发动作")
    void onStepCompleteConditionMetExecutesAction() {
        // Arrange
        ConditionTriggerEntity trigger = buildTrigger("trig-1", TriggerType.STEP_COMPLETE,
                TriggerAction.PAUSE_PLAN, "{\"stepId\":\"step-1\"}");

        TypedQuery<ConditionTriggerEntity> mockQuery = mock(TypedQuery.class);
        when(entityManager.createQuery(anyString(), eq(ConditionTriggerEntity.class)))
                .thenReturn(mockQuery);
        when(mockQuery.setParameter(eq("planId"), eq(1L))).thenReturn(mockQuery);
        when(mockQuery.setParameter(eq("type"), eq(TriggerType.STEP_COMPLETE))).thenReturn(mockQuery);
        when(mockQuery.getResultList()).thenReturn(Collections.singletonList(trigger));

        // Act
        triggerManager.onStepComplete(new StepCompleteEvent(this, 1L, "step-1", "task-001"));

        // Assert: PAUSE_PLAN 动作发布 PausePlanEvent
        verify(eventPublisher).publishEvent(any(PausePlanEvent.class));
    }

    @Test
    @DisplayName("onStepComplete 条件不满足时不执行触发动作")
    void onStepCompleteConditionNotMetDoesNotExecute() {
        // Arrange
        ConditionTriggerEntity trigger = buildTrigger("trig-1", TriggerType.STEP_COMPLETE,
                TriggerAction.PAUSE_PLAN, "{\"stepId\":\"step-2\"}");

        TypedQuery<ConditionTriggerEntity> mockQuery = mock(TypedQuery.class);
        when(entityManager.createQuery(anyString(), eq(ConditionTriggerEntity.class)))
                .thenReturn(mockQuery);
        when(mockQuery.setParameter(eq("planId"), eq(1L))).thenReturn(mockQuery);
        when(mockQuery.setParameter(eq("type"), eq(TriggerType.STEP_COMPLETE))).thenReturn(mockQuery);
        when(mockQuery.getResultList()).thenReturn(Collections.singletonList(trigger));

        // Act: 事件中 stepId=step-1，但条件要求 stepId=step-2
        triggerManager.onStepComplete(new StepCompleteEvent(this, 1L, "step-1", "task-001"));

        // Assert
        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    @DisplayName("onStepComplete 无触发器时不执行动作")
    void onStepCompleteNoTriggers() {
        // Arrange
        TypedQuery<ConditionTriggerEntity> mockQuery = mock(TypedQuery.class);
        when(entityManager.createQuery(anyString(), eq(ConditionTriggerEntity.class)))
                .thenReturn(mockQuery);
        when(mockQuery.setParameter(eq("planId"), eq(1L))).thenReturn(mockQuery);
        when(mockQuery.setParameter(eq("type"), eq(TriggerType.STEP_COMPLETE))).thenReturn(mockQuery);
        when(mockQuery.getResultList()).thenReturn(Collections.emptyList());

        // Act
        triggerManager.onStepComplete(new StepCompleteEvent(this, 1L, "step-1", "task-001"));

        // Assert
        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    @DisplayName("onStepComplete RESUME_PLAN 动作发布 ResumePlanEvent")
    void onStepCompleteResumePlanAction() {
        // Arrange
        ConditionTriggerEntity trigger = buildTrigger("trig-1", TriggerType.STEP_COMPLETE,
                TriggerAction.RESUME_PLAN, null);

        TypedQuery<ConditionTriggerEntity> mockQuery = mock(TypedQuery.class);
        when(entityManager.createQuery(anyString(), eq(ConditionTriggerEntity.class)))
                .thenReturn(mockQuery);
        when(mockQuery.setParameter(eq("planId"), eq(1L))).thenReturn(mockQuery);
        when(mockQuery.setParameter(eq("type"), eq(TriggerType.STEP_COMPLETE))).thenReturn(mockQuery);
        when(mockQuery.getResultList()).thenReturn(Collections.singletonList(trigger));

        // Act
        triggerManager.onStepComplete(new StepCompleteEvent(this, 1L, "step-1", "task-001"));

        // Assert
        verify(eventPublisher).publishEvent(any(ResumePlanEvent.class));
    }

    @Test
    @DisplayName("onStepComplete 空条件触发器无条件执行")
    void onStepCompleteEmptyConditionAlwaysTriggers() {
        // Arrange
        ConditionTriggerEntity trigger = buildTrigger("trig-1", TriggerType.STEP_COMPLETE,
                TriggerAction.NOTIFY, "");

        TypedQuery<ConditionTriggerEntity> mockQuery = mock(TypedQuery.class);
        when(entityManager.createQuery(anyString(), eq(ConditionTriggerEntity.class)))
                .thenReturn(mockQuery);
        when(mockQuery.setParameter(eq("planId"), eq(1L))).thenReturn(mockQuery);
        when(mockQuery.setParameter(eq("type"), eq(TriggerType.STEP_COMPLETE))).thenReturn(mockQuery);
        when(mockQuery.getResultList()).thenReturn(Collections.singletonList(trigger));

        // Act
        triggerManager.onStepComplete(new StepCompleteEvent(this, 1L, "step-1", "task-001"));

        // Assert: 空条件默认满足，NOTIFY 动作不发布事件但执行了日志
        verify(eventPublisher, never()).publishEvent(any());
    }

    // ==================== checkTimerTriggers ====================

    @Test
    @DisplayName("checkTimerTriggers 到达触发时间时执行动作")
    void checkTimerTriggersFiresWhenTimeReached() {
        // Arrange
        long pastTime = System.currentTimeMillis() - 1000;
        ConditionTriggerEntity timerTrigger = buildTrigger("timer-1", TriggerType.TIMER,
                TriggerAction.PAUSE_PLAN, "{\"triggerTime\":" + pastTime + "}");

        TypedQuery<ConditionTriggerEntity> mockQuery = mock(TypedQuery.class);
        when(entityManager.createQuery(anyString(), eq(ConditionTriggerEntity.class)))
                .thenReturn(mockQuery);
        when(mockQuery.setParameter(eq("type"), eq(TriggerType.TIMER))).thenReturn(mockQuery);
        when(mockQuery.getResultList()).thenReturn(Collections.singletonList(timerTrigger));

        // Act
        triggerManager.checkTimerTriggers();

        // Assert
        verify(eventPublisher).publishEvent(any(PausePlanEvent.class));
    }

    @Test
    @DisplayName("checkTimerTriggers 未到达触发时间时不执行")
    void checkTimerTriggersDoesNotFireBeforeTime() {
        // Arrange
        long futureTime = System.currentTimeMillis() + 60000;
        ConditionTriggerEntity timerTrigger = buildTrigger("timer-1", TriggerType.TIMER,
                TriggerAction.PAUSE_PLAN, "{\"triggerTime\":" + futureTime + "}");

        TypedQuery<ConditionTriggerEntity> mockQuery = mock(TypedQuery.class);
        when(entityManager.createQuery(anyString(), eq(ConditionTriggerEntity.class)))
                .thenReturn(mockQuery);
        when(mockQuery.setParameter(eq("type"), eq(TriggerType.TIMER))).thenReturn(mockQuery);
        when(mockQuery.getResultList()).thenReturn(Collections.singletonList(timerTrigger));

        // Act
        triggerManager.checkTimerTriggers();

        // Assert
        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    @DisplayName("checkTimerTriggers 无定时触发器时不操作")
    void checkTimerTriggersNoTimerTriggers() {
        // Arrange
        TypedQuery<ConditionTriggerEntity> mockQuery = mock(TypedQuery.class);
        when(entityManager.createQuery(anyString(), eq(ConditionTriggerEntity.class)))
                .thenReturn(mockQuery);
        when(mockQuery.setParameter(eq("type"), eq(TriggerType.TIMER))).thenReturn(mockQuery);
        when(mockQuery.getResultList()).thenReturn(Collections.emptyList());

        // Act
        triggerManager.checkTimerTriggers();

        // Assert
        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    @DisplayName("checkTimerTriggers 已触发过的不再重复触发")
    void checkTimerTriggersDoesNotRepeatFire() {
        // Arrange
        long pastTime = System.currentTimeMillis() - 1000;
        ConditionTriggerEntity timerTrigger = buildTrigger("timer-1", TriggerType.TIMER,
                TriggerAction.PAUSE_PLAN, "{\"triggerTime\":" + pastTime + "}");

        TypedQuery<ConditionTriggerEntity> mockQuery = mock(TypedQuery.class);
        when(entityManager.createQuery(anyString(), eq(ConditionTriggerEntity.class)))
                .thenReturn(mockQuery);
        when(mockQuery.setParameter(eq("type"), eq(TriggerType.TIMER))).thenReturn(mockQuery);
        when(mockQuery.getResultList()).thenReturn(Collections.singletonList(timerTrigger));

        // Act: 第一次触发
        triggerManager.checkTimerTriggers();
        // 第二次调用不应重复触发
        triggerManager.checkTimerTriggers();

        // Assert: 只触发一次
        verify(eventPublisher, times(1)).publishEvent(any(PausePlanEvent.class));
    }

    @Test
    @DisplayName("checkTimerTriggers 无 triggerTime 条件时跳过")
    void checkTimerTriggersNoTriggerTimeSkips() {
        // Arrange
        ConditionTriggerEntity timerTrigger = buildTrigger("timer-1", TriggerType.TIMER,
                TriggerAction.PAUSE_PLAN, "{}");

        TypedQuery<ConditionTriggerEntity> mockQuery = mock(TypedQuery.class);
        when(entityManager.createQuery(anyString(), eq(ConditionTriggerEntity.class)))
                .thenReturn(mockQuery);
        when(mockQuery.setParameter(eq("type"), eq(TriggerType.TIMER))).thenReturn(mockQuery);
        when(mockQuery.getResultList()).thenReturn(Collections.singletonList(timerTrigger));

        // Act
        triggerManager.checkTimerTriggers();

        // Assert
        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    @DisplayName("checkTimerTriggers triggerTime 为字符串格式也能解析")
    void checkTimerTriggersStringTriggerTime() {
        // Arrange
        long pastTime = System.currentTimeMillis() - 1000;
        ConditionTriggerEntity timerTrigger = buildTrigger("timer-1", TriggerType.TIMER,
                TriggerAction.PAUSE_PLAN, "{\"triggerTime\":\"" + pastTime + "\"}");

        TypedQuery<ConditionTriggerEntity> mockQuery = mock(TypedQuery.class);
        when(entityManager.createQuery(anyString(), eq(ConditionTriggerEntity.class)))
                .thenReturn(mockQuery);
        when(mockQuery.setParameter(eq("type"), eq(TriggerType.TIMER))).thenReturn(mockQuery);
        when(mockQuery.getResultList()).thenReturn(Collections.singletonList(timerTrigger));

        // Act
        triggerManager.checkTimerTriggers();

        // Assert
        verify(eventPublisher).publishEvent(any(PausePlanEvent.class));
    }

    // ==================== evaluateCondition (通过 onStepComplete 间接测试) ====================

    @Test
    @DisplayName("evaluateCondition 条件 JSON 解析失败时默认满足")
    void evaluateConditionParseFailureDefaultsTrue() {
        // Arrange
        ConditionTriggerEntity trigger = buildTrigger("trig-1", TriggerType.STEP_COMPLETE,
                TriggerAction.PAUSE_PLAN, "invalid-json");

        TypedQuery<ConditionTriggerEntity> mockQuery = mock(TypedQuery.class);
        when(entityManager.createQuery(anyString(), eq(ConditionTriggerEntity.class)))
                .thenReturn(mockQuery);
        when(mockQuery.setParameter(eq("planId"), eq(1L))).thenReturn(mockQuery);
        when(mockQuery.setParameter(eq("type"), eq(TriggerType.STEP_COMPLETE))).thenReturn(mockQuery);
        when(mockQuery.getResultList()).thenReturn(Collections.singletonList(trigger));

        // Act: 无效 JSON 条件应默认满足
        triggerManager.onStepComplete(new StepCompleteEvent(this, 1L, "step-1", "task-001"));

        // Assert: 条件解析失败默认 true，应执行 PAUSE_PLAN
        verify(eventPublisher).publishEvent(any(PausePlanEvent.class));
    }

    @Test
    @DisplayName("evaluateCondition 多键条件全部匹配时满足")
    void evaluateConditionMultipleKeysAllMatch() {
        // Arrange
        ConditionTriggerEntity trigger = buildTrigger("trig-1", TriggerType.STEP_COMPLETE,
                TriggerAction.PAUSE_PLAN, "{\"stepId\":\"step-1\",\"planId\":1}");

        TypedQuery<ConditionTriggerEntity> mockQuery = mock(TypedQuery.class);
        when(entityManager.createQuery(anyString(), eq(ConditionTriggerEntity.class)))
                .thenReturn(mockQuery);
        when(mockQuery.setParameter(eq("planId"), eq(1L))).thenReturn(mockQuery);
        when(mockQuery.setParameter(eq("type"), eq(TriggerType.STEP_COMPLETE))).thenReturn(mockQuery);
        when(mockQuery.getResultList()).thenReturn(Collections.singletonList(trigger));

        // Act: stepId=step-1 且 planId=1 都匹配
        triggerManager.onStepComplete(new StepCompleteEvent(this, 1L, "step-1", "task-001"));

        // Assert
        verify(eventPublisher).publishEvent(any(PausePlanEvent.class));
    }

    @Test
    @DisplayName("evaluateCondition 多键条件部分匹配时不满足")
    void evaluateConditionMultipleKeysPartialMatch() {
        // Arrange
        ConditionTriggerEntity trigger = buildTrigger("trig-1", TriggerType.STEP_COMPLETE,
                TriggerAction.PAUSE_PLAN, "{\"stepId\":\"step-1\",\"planId\":2}");

        TypedQuery<ConditionTriggerEntity> mockQuery = mock(TypedQuery.class);
        when(entityManager.createQuery(anyString(), eq(ConditionTriggerEntity.class)))
                .thenReturn(mockQuery);
        when(mockQuery.setParameter(eq("planId"), eq(1L))).thenReturn(mockQuery);
        when(mockQuery.setParameter(eq("type"), eq(TriggerType.STEP_COMPLETE))).thenReturn(mockQuery);
        when(mockQuery.getResultList()).thenReturn(Collections.singletonList(trigger));

        // Act: stepId 匹配但 planId 不匹配（事件 planId=1，条件要求 planId=2）
        triggerManager.onStepComplete(new StepCompleteEvent(this, 1L, "step-1", "task-001"));

        // Assert
        verify(eventPublisher, never()).publishEvent(any());
    }

    // ==================== executeAction - targetPlanId ====================

    @Test
    @DisplayName("onStepComplete 使用 targetPlanId 而非 planId")
    void onStepCompleteUsesTargetPlanId() {
        // Arrange
        ConditionTriggerEntity trigger = buildTrigger("trig-1", TriggerType.STEP_COMPLETE,
                TriggerAction.PAUSE_PLAN, null);
        trigger.setTargetPlanId(99L);

        TypedQuery<ConditionTriggerEntity> mockQuery = mock(TypedQuery.class);
        when(entityManager.createQuery(anyString(), eq(ConditionTriggerEntity.class)))
                .thenReturn(mockQuery);
        when(mockQuery.setParameter(eq("planId"), eq(1L))).thenReturn(mockQuery);
        when(mockQuery.setParameter(eq("type"), eq(TriggerType.STEP_COMPLETE))).thenReturn(mockQuery);
        when(mockQuery.getResultList()).thenReturn(Collections.singletonList(trigger));

        // Act
        triggerManager.onStepComplete(new StepCompleteEvent(this, 1L, "step-1", "task-001"));

        // Assert: PausePlanEvent 应使用 targetPlanId=99，且暂停原因是 CONDITION（决策 1B）
        ArgumentCaptor<PausePlanEvent> captor = ArgumentCaptor.forClass(PausePlanEvent.class);
        verify(eventPublisher).publishEvent(captor.capture());
        assertEquals(99L, captor.getValue().getPlanId());
        assertEquals(PauseReason.CONDITION, captor.getValue().getPauseReason());
    }

    // ==================== 决策 1B：暂停原因按事件 + 重叠应急不误恢复 ====================

    @Test
    @DisplayName("条件触发器暂停（CONDITION）的计划不因应急结束而恢复")
    void conditionPausedPlanIsNotResumedByEmergencyEnd() {
        stubPlansByStatus(PlanStatus.PAUSED, Arrays.asList(
                tenantPlan(1L, PlanStatus.PAUSED, "[1]", 7, PauseReason.CONDITION),
                tenantPlan(2L, PlanStatus.PAUSED, "[1]", 7, PauseReason.EMERGENCY)));

        triggerManager.onEmergencyEnd(new EmergencyEndEvent(this, 100L, 7));

        ArgumentCaptor<ResumePlanEvent> captor = ArgumentCaptor.forClass(ResumePlanEvent.class);
        verify(eventPublisher).publishEvent(captor.capture());
        assertEquals(2L, captor.getValue().getPlanId());
    }

    @Test
    @DisplayName("重叠应急：同租户还有在途应急时先结束的那场不恢复计划，最后一场结束才恢复")
    void overlappingEmergencyEndDoesNotResumeUntilLastEnds() {
        OrchestrationPlanEntity paused = tenantPlan(1L, PlanStatus.PAUSED, "[1]", 7, PauseReason.EMERGENCY);
        TypedQuery<OrchestrationPlanEntity> runQuery = mock(TypedQuery.class);
        when(runQuery.setParameter("status", PlanStatus.RUNNING)).thenReturn(runQuery);
        when(runQuery.getResultList()).thenReturn(Collections.emptyList());
        TypedQuery<OrchestrationPlanEntity> pausedQuery = mock(TypedQuery.class);
        when(pausedQuery.setParameter("status", PlanStatus.PAUSED)).thenReturn(pausedQuery);
        when(pausedQuery.getResultList()).thenReturn(Collections.singletonList(paused));
        when(entityManager.createQuery(anyString(), eq(OrchestrationPlanEntity.class)))
                .thenReturn(runQuery, runQuery, pausedQuery, pausedQuery);

        // 租户 7 先后启动两场应急（100、101）
        triggerManager.onEmergencyStart(new EmergencyStartEvent(this, 100L, Arrays.asList(1), 7));
        triggerManager.onEmergencyStart(new EmergencyStartEvent(this, 101L, Arrays.asList(2), 7));

        // 100 结束：101 仍覆盖租户 7 → 不恢复
        triggerManager.onEmergencyEnd(new EmergencyEndEvent(this, 100L, 7));
        verify(eventPublisher, never()).publishEvent(any(ResumePlanEvent.class));

        // 101 结束：同域再无在途应急 → 恢复
        triggerManager.onEmergencyEnd(new EmergencyEndEvent(this, 101L, 7));
        verify(eventPublisher, times(1)).publishEvent(any(ResumePlanEvent.class));
    }

    @Test
    @DisplayName("他租户的在途应急不阻塞本租户应急结束后的恢复")
    void otherTenantActiveEmergencyDoesNotBlockResume() {
        OrchestrationPlanEntity paused = tenantPlan(1L, PlanStatus.PAUSED, "[1]", 7, PauseReason.EMERGENCY);
        TypedQuery<OrchestrationPlanEntity> runQuery = mock(TypedQuery.class);
        when(runQuery.setParameter("status", PlanStatus.RUNNING)).thenReturn(runQuery);
        when(runQuery.getResultList()).thenReturn(Collections.emptyList());
        TypedQuery<OrchestrationPlanEntity> pausedQuery = mock(TypedQuery.class);
        when(pausedQuery.setParameter("status", PlanStatus.PAUSED)).thenReturn(pausedQuery);
        when(pausedQuery.getResultList()).thenReturn(Collections.singletonList(paused));
        when(entityManager.createQuery(anyString(), eq(OrchestrationPlanEntity.class)))
                .thenReturn(runQuery, pausedQuery);

        triggerManager.onEmergencyStart(new EmergencyStartEvent(this, 200L, Arrays.asList(1), 8));
        triggerManager.onEmergencyEnd(new EmergencyEndEvent(this, 100L, 7));

        verify(eventPublisher, times(1)).publishEvent(any(ResumePlanEvent.class));
    }

    @Test
    @DisplayName("全局应急仍在途时，租户应急结束不恢复该租户计划；全局应急结束后才恢复")
    void globalActiveEmergencyBlocksTenantEndResume() {
        OrchestrationPlanEntity paused = tenantPlan(1L, PlanStatus.PAUSED, "[1]", 7, PauseReason.EMERGENCY);
        TypedQuery<OrchestrationPlanEntity> runQuery = mock(TypedQuery.class);
        when(runQuery.setParameter("status", PlanStatus.RUNNING)).thenReturn(runQuery);
        when(runQuery.getResultList()).thenReturn(Collections.emptyList());
        TypedQuery<OrchestrationPlanEntity> pausedQuery = mock(TypedQuery.class);
        when(pausedQuery.setParameter("status", PlanStatus.PAUSED)).thenReturn(pausedQuery);
        when(pausedQuery.getResultList()).thenReturn(Collections.singletonList(paused));
        when(entityManager.createQuery(anyString(), eq(OrchestrationPlanEntity.class)))
                .thenReturn(runQuery, pausedQuery, pausedQuery);

        triggerManager.onEmergencyStart(new EmergencyStartEvent(this, 300L, Arrays.asList(1), null));

        // 租户 7 的应急（100）结束：全局应急 300 仍覆盖租户 7 → 不恢复
        triggerManager.onEmergencyEnd(new EmergencyEndEvent(this, 100L, 7));
        verify(eventPublisher, never()).publishEvent(any(ResumePlanEvent.class));

        // 全局应急 300 结束 → 恢复
        triggerManager.onEmergencyEnd(new EmergencyEndEvent(this, 300L, null));
        verify(eventPublisher, times(1)).publishEvent(any(ResumePlanEvent.class));
    }

    // ==================== 辅助方法 ====================

    private OrchestrationPlanEntity buildPlan(Long planId, PlanStatus status, String resourcePool) {
        OrchestrationPlanEntity plan = new OrchestrationPlanEntity();
        plan.setPlanId(planId);
        plan.setName("test-plan-" + planId);
        plan.setStatus(status);
        plan.setResourcePool(resourcePool);
        plan.setCreateTime(System.currentTimeMillis());
        return plan;
    }

    /** 带归属与暂停原因的计划（作用域用例用）。 */
    private OrchestrationPlanEntity tenantPlan(Long planId, PlanStatus status, String resourcePool,
                                               Integer tenantId, PauseReason reason) {
        OrchestrationPlanEntity plan = buildPlan(planId, status, resourcePool);
        plan.setTenantId(tenantId);
        plan.setPauseReason(reason);
        return plan;
    }

    private void stubPlansByStatus(PlanStatus status, List<OrchestrationPlanEntity> plans) {
        TypedQuery<OrchestrationPlanEntity> mockQuery = mock(TypedQuery.class);
        when(entityManager.createQuery(anyString(), eq(OrchestrationPlanEntity.class)))
                .thenReturn(mockQuery);
        when(mockQuery.setParameter("status", status)).thenReturn(mockQuery);
        when(mockQuery.getResultList()).thenReturn(plans);
    }

    private void stubStepCompleteTriggers(ConditionTriggerEntity... triggers) {
        TypedQuery<ConditionTriggerEntity> mockQuery = mock(TypedQuery.class);
        when(entityManager.createQuery(anyString(), eq(ConditionTriggerEntity.class)))
                .thenReturn(mockQuery);
        when(mockQuery.setParameter(eq("planId"), eq(1L))).thenReturn(mockQuery);
        when(mockQuery.setParameter(eq("type"), eq(TriggerType.STEP_COMPLETE))).thenReturn(mockQuery);
        when(mockQuery.getResultList()).thenReturn(Arrays.asList(triggers));
    }

    private ConditionTriggerEntity buildTrigger(String triggerId, TriggerType type,
                                                 TriggerAction action, String condition) {
        ConditionTriggerEntity trigger = new ConditionTriggerEntity();
        trigger.setTriggerId(triggerId);
        trigger.setType(type);
        trigger.setAction(action);
        trigger.setCondition(condition);
        trigger.setPlanId(1L);
        return trigger;
    }
}