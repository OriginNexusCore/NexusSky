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

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.persistence.EntityManager;
import jakarta.persistence.TypedQuery;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 条件触发器管理器，负责监听事件并评估触发条件、执行触发动作。
 * <p>
 * 核心职责：
 * <ul>
 *   <li>监听应急启动事件，自动暂停资源池有交集的运行中计划（限同租户域，口径-7）</li>
 *   <li>监听应急结束事件，恢复同租户域内因应急暂停的计划（限同租户域，口径-7）</li>
 *   <li>监听步骤完成事件，检查 on-complete 触发器</li>
 *   <li>定时检查 TIMER 类型触发器</li>
 * </ul>
 * <p>
 * 作用域口径（2026-12-27 二轮 H8）：这里所有的联动都是「一个租户的计划引发、作用于另一批计划」，
 * 所以只作用于<b>同租户域</b>的计划——引发方归属为 null（全局）才覆盖全部；他租户的计划、
 * 以及未归属计划（口径-3），都不因别人发起的应急或触发器而改变状态。
 * <p>
 * 线程安全：事件监听方法由 Spring 的事件分发器调度，定时任务由 Spring 的调度器调度。
 * 使用 {@link ConcurrentHashMap} 缓存定时触发器的上次触发时间，避免并发重复触发。
 *
 * @see TriggerType
 * @see TriggerAction
 * @see ConditionTriggerEntity
 */
@Component
public class TriggerManager {

    private static final Logger log = LoggerFactory.getLogger(TriggerManager.class);

    private static final String TIMER_CONDITION_KEY = "triggerTime";

    private final EntityManager entityManager;
    private final ApplicationEventPublisher eventPublisher;
    private final ObjectMapper objectMapper;

    /** 定时触发器上次触发时间缓存：triggerId → 上次触发的毫秒时间戳 */
    private final ConcurrentHashMap<String, Long> timerLastFired = new ConcurrentHashMap<>();

    /**
     * 在途应急登记：planId → 应急归属租户（null=全局应急）。
     * <p>2026-12-29 决策 1B：应急结束时要判断「该计划归属的租户域是否仍有另一场在途应急覆盖」，
     * 有则不得恢复——否则重叠应急中先结束的一场会把另一场仍占用的计划错误恢复。
     * 进程内状态（单副本部署；重启后清空，退化为旧行为）。</p>
     */
    private final ConcurrentHashMap<Long, ActiveEmergency> activeEmergencies = new ConcurrentHashMap<>();

    /** 在途应急条目（planId + 归属租户；tenantId=null 表示全局应急）。 */
    private record ActiveEmergency(long planId, Integer tenantId) {}

    public TriggerManager(EntityManager entityManager,
                          ApplicationEventPublisher eventPublisher,
                          ObjectMapper objectMapper) {
        this.entityManager = entityManager;
        this.eventPublisher = eventPublisher;
        this.objectMapper = objectMapper;
    }

    /**
     * 监听应急启动事件，暂停与应急无人机资源有交集的运行中编排计划。
     * <p>
     * 遍历 RUNNING 状态的计划，检查其资源池与应急 droneIds 是否有交集。
     * 有交集的计划通过发布 {@link PausePlanEvent} 自动暂停。
     * <p>
     * 限同租户域（口径-7）：{@code droneIds} 来自应急启动请求，2026-12-27 之前任何租户提交
     * 别家飞机的编号就能把别家正在运行的计划全部暂停；预设场景默认填的 {@code 1..N} 号机
     * 更是会让「按预设启动」误伤恰好拥有这些机号的租户。
     *
     * @param event 应急启动事件
     */
    @EventListener
    @Transactional
    public void onEmergencyStart(EmergencyStartEvent event) {
        log.info("onEmergencyStart: planId={}, droneIds={}, tenantId={}",
                event.getPlanId(), event.getDroneIds(), event.getTenantId());

        // 2026-12-29 决策 1B：先登记在途应急，供 onEmergencyEnd 判断是否仍有重叠应急覆盖目标租户域
        if (event.getPlanId() != null) {
            activeEmergencies.put(event.getPlanId(),
                    new ActiveEmergency(event.getPlanId(), event.getTenantId()));
        }

        Set<Integer> emergencyDroneIds = new HashSet<>(event.getDroneIds());
        if (emergencyDroneIds.isEmpty()) {
            log.warn("onEmergencyStart: empty droneIds, skipping");
            return;
        }

        List<OrchestrationPlanEntity> runningPlans = findPlansByStatus(PlanStatus.RUNNING);
        for (OrchestrationPlanEntity plan : runningPlans) {
            if (!inScope(event.getTenantId(), plan.getTenantId())) {
                continue; // 他租户 / 未归属的计划不因这场应急而暂停
            }
            Set<Integer> planDrones = parseResourcePool(plan.getResourcePool());
            Set<Integer> intersection = new HashSet<>(planDrones);
            intersection.retainAll(emergencyDroneIds);

            if (!intersection.isEmpty()) {
                log.info("onEmergencyStart: pausing plan {} due to resource overlap {} with emergency",
                        plan.getPlanId(), intersection);
                eventPublisher.publishEvent(
                        new PausePlanEvent(this, plan.getPlanId(),
                                "Emergency start: resource overlap with emergency plan " + event.getPlanId(),
                                PauseReason.EMERGENCY));
            }
        }
    }

    /**
     * 监听应急结束事件，恢复因应急暂停的计划（{@code pauseReason=EMERGENCY}；手动暂停 / 条件触发暂停的不受影响）。
     * <p>
     * 限同租户域（口径-7）。2026-12-27 之前这里遍历<b>全部租户</b>的 PAUSED 计划：A 租户结束
     * 一场应急，B 租户因自己仍在进行的应急而暂停的计划会被一并恢复运行。
     * <p>
     * 2026-12-29 决策 1B：同域重叠应急——若该计划归属的租户域仍有<b>另一场在途应急</b>覆盖
     * （同租户的另一场，或全局应急），本场结束不恢复该计划；等最后一场同域应急结束才恢复。
     * 在途登记的边界：进程内（单副本部署），重启后清空，退化为旧行为（有结束事件即尝试恢复）。
     * <p>
     * 注意 {@link ResumePlanEvent} 的监听方 {@code OrchestrationPlanService.onResumePlan} 会把计划
     * 置回 RUNNING 并推进步骤——这里是<b>自动恢复</b>。
     *
     * @param event 应急结束事件
     */
    @EventListener
    @Transactional
    public void onEmergencyEnd(EmergencyEndEvent event) {
        log.info("onEmergencyEnd: planId={}, tenantId={}", event.getPlanId(), event.getTenantId());

        // 本场应急已结束：先注销在途登记，再判断还有没有别的在途应急覆盖目标计划
        if (event.getPlanId() != null) {
            activeEmergencies.remove(event.getPlanId());
        }

        // 只恢复因应急暂停的计划（pauseReason=EMERGENCY），手动 / 条件触发暂停的计划不受影响
        List<OrchestrationPlanEntity> pausedPlans = findPlansByStatus(PlanStatus.PAUSED);
        for (OrchestrationPlanEntity plan : pausedPlans) {
            if (plan.getPauseReason() != PauseReason.EMERGENCY
                    || !inScope(event.getTenantId(), plan.getTenantId())) {
                continue; // 非应急暂停，或他租户 / 未归属的计划——不因这场应急结束而恢复
            }
            if (hasActiveEmergencyCovering(plan.getTenantId())) {
                log.info("onEmergencyEnd: plan {} 仍被在途应急覆盖（active={}），暂不恢复",
                        plan.getPlanId(), activeEmergencies.size());
                continue;
            }
            log.info("onEmergencyEnd: resuming emergency-paused plan {}", plan.getPlanId());
            eventPublisher.publishEvent(new ResumePlanEvent(this, plan.getPlanId()));
        }
    }

    /**
     * 该计划归属的租户域是否仍被某场在途应急覆盖：全局应急（tenantId=null）覆盖所有租户；
     * 租户应急只覆盖同租户；未归属计划（planTenant=null）只被全局应急覆盖。
     */
    private boolean hasActiveEmergencyCovering(Integer planTenant) {
        for (ActiveEmergency active : activeEmergencies.values()) {
            if (active.tenantId() == null
                    || (planTenant != null && planTenant.equals(active.tenantId()))) {
                return true;
            }
        }
        return false;
    }

    /**
     * 口径-7：引发方的归属为 null（全局管理员 / 无请求上下文的内部调用）⇒ 覆盖全部计划；
     * 否则只覆盖归属相同的计划。未归属计划（tenant_id 为空的历史数据、后台线程创建的）
     * 因此只受全局联动影响，与口径-3「未归属资源仅全局可见」同源。
     */
    private static boolean inScope(Integer ownerTenant, Integer planTenant) {
        return ownerTenant == null || ownerTenant.equals(planTenant);
    }

    /**
     * 监听步骤完成事件，检查并执行 on-complete 触发器。
     * <p>
     * 查询当前计划中 type=STEP_COMPLETE 的触发器，评估条件是否满足，
     * 满足则执行对应的触发动作。
     *
     * @param event 步骤完成事件
     */
    @EventListener
    @Transactional
    public void onStepComplete(StepCompleteEvent event) {
        log.info("onStepComplete: planId={}, stepId={}", event.getPlanId(), event.getStepId());

        List<ConditionTriggerEntity> triggers = findTriggersByPlanAndType(
                event.getPlanId(), TriggerType.STEP_COMPLETE);

        Map<String, Object> context = new ConcurrentHashMap<>();
        context.put("planId", event.getPlanId());
        context.put("stepId", event.getStepId());
        context.put("moduleTaskId", event.getModuleTaskId());

        for (ConditionTriggerEntity trigger : triggers) {
            if (evaluateCondition(trigger, context)) {
                log.info("onStepComplete: trigger {} condition met for plan {}",
                        trigger.getTriggerId(), event.getPlanId());
                executeAction(trigger);
            }
        }
    }

    /**
     * 定时检查 TIMER 类型触发器，每分钟执行一次。
     * <p>
     * 查询所有 type=TIMER 的触发器，检查是否到达触发时间。
     * 到达则执行触发动作，并记录上次触发时间避免重复触发。
     */
    @Scheduled(fixedRate = 60000)
    @Transactional
    public void checkTimerTriggers() {
        List<ConditionTriggerEntity> timerTriggers = findAllTriggersByType(TriggerType.TIMER);
        long now = System.currentTimeMillis();

        for (ConditionTriggerEntity trigger : timerTriggers) {
            Long triggerTime = extractTriggerTime(trigger);
            if (triggerTime == null) {
                continue;
            }

            Long lastFired = timerLastFired.get(trigger.getTriggerId());
            if (lastFired != null && lastFired >= triggerTime) {
                continue;
            }

            if (now >= triggerTime) {
                log.info("checkTimerTriggers: timer trigger {} fired at {}", trigger.getTriggerId(), now);
                executeAction(trigger);
                timerLastFired.put(trigger.getTriggerId(), now);
            }
        }
    }

    /**
     * 评估触发条件是否满足。
     * <p>
     * 条件以 JSON 格式存储，支持：
     * <ul>
     *   <li>简单键值匹配：{"key": "value"} → context 中 key 的值须等于 value</li>
     *   <li>比较运算符：{"key": {"$lt": value}} → context 中 key 的值须小于 value</li>
     * </ul>
     * 支持的运算符：$lt (&lt;), $gt (&gt;), $lte (&lt;=), $gte (&gt;=), $ne (!=)
     * <p>
     * 若条件为空或解析失败，默认返回 true（无条件触发）。
     *
     * @param trigger 触发器实体
     * @param context 上下文变量
     * @return true 表示条件满足
     */
    private boolean evaluateCondition(ConditionTriggerEntity trigger, Map<String, Object> context) {
        String condition = trigger.getCondition();
        if (condition == null || condition.isBlank()) {
            return true;
        }

        try {
            Map<String, Object> conditionMap = objectMapper.readValue(condition,
                    new TypeReference<Map<String, Object>>() {});

            for (Map.Entry<String, Object> entry : conditionMap.entrySet()) {
                String key = entry.getKey();
                Object conditionValue = entry.getValue();
                Object contextValue = context.get(key);

                if (conditionValue instanceof Map) {
                    // 比较运算符模式：{"key": {"$lt": value, "$gte": value2}}
                    if (!evaluateOperatorCondition(contextValue, (Map<String, Object>) conditionValue)) {
                        return false;
                    }
                } else {
                    // 简单等值匹配模式：{"key": "value"}
                    if (contextValue == null || !contextValue.toString().equals(conditionValue.toString())) {
                        return false;
                    }
                }
            }
            return true;
        } catch (Exception e) {
            log.warn("evaluateCondition: failed to parse condition for trigger {}: {}",
                    trigger.getTriggerId(), e.getMessage());
            return true;
        }
    }

    /**
     * 评估比较运算符条件。
     * <p>
     * 支持的运算符：$lt (&lt;), $gt (&gt;), $lte (&lt;=), $gte (&gt;=), $ne (!=)
     * 多个运算符之间为 AND 关系，全部满足才返回 true。
     *
     * @param contextValue 上下文中的值
     * @param operators    运算符映射
     * @return true 表示所有运算符条件都满足
     */
    @SuppressWarnings("unchecked")
    private boolean evaluateOperatorCondition(Object contextValue, Map<String, Object> operators) {
        if (contextValue == null) {
            return false;
        }

        double contextNum = toDouble(contextValue);

        for (Map.Entry<String, Object> op : operators.entrySet()) {
            String operator = op.getKey();
            double targetNum = toDouble(op.getValue());

            switch (operator) {
                case "$lt":
                    if (!(contextNum < targetNum)) return false;
                    break;
                case "$gt":
                    if (!(contextNum > targetNum)) return false;
                    break;
                case "$lte":
                    if (!(contextNum <= targetNum)) return false;
                    break;
                case "$gte":
                    if (!(contextNum >= targetNum)) return false;
                    break;
                case "$ne":
                    if (!contextValue.toString().equals(op.getValue().toString())) return false;
                    break;
                default:
                    log.warn("evaluateOperatorCondition: unknown operator {}", operator);
                    return false;
            }
        }
        return true;
    }

    /**
     * 将值转换为 double 用于数值比较。
     *
     * @param value 待转换的值
     * @return double 值
     */
    private double toDouble(Object value) {
        if (value instanceof Number) {
            return ((Number) value).doubleValue();
        }
        return Double.parseDouble(value.toString());
    }

    /**
     * 执行触发动作。
     * <p>
     * 根据触发器的 action 类型执行对应操作：
     * <ul>
     *   <li>PAUSE_PLAN → 发布 PausePlanEvent</li>
     *   <li>RESUME_PLAN → 发布 ResumePlanEvent</li>
     *   <li>START_PLAN → 记录日志（启动逻辑由计划管理服务处理）</li>
     *   <li>NOTIFY → 记录日志（通知推送由推送服务处理）</li>
     * </ul>
     *
     * @param trigger 触发器实体
     */
    private void executeAction(ConditionTriggerEntity trigger) {
        TriggerAction action = trigger.getAction();
        Long targetPlanId = trigger.getTargetPlanId() != null ? trigger.getTargetPlanId() : trigger.getPlanId();

        // 口径-7：暂停 / 恢复会改变目标计划的状态，只能作用于触发器自己租户域内的计划。
        // 触发器在后台线程执行，没有请求上下文可比，只能拿「触发器归属 vs 目标计划归属」判；
        // 创建入口（OrchestrationPlanService.createPlan）已对 targetPlanId 校验过一次，
        // 这里兜的是校验上线前写入的存量触发器。
        if ((action == TriggerAction.PAUSE_PLAN || action == TriggerAction.RESUME_PLAN)
                && !canActOn(trigger, targetPlanId)) {
            log.warn("executeAction: {} on plan {} skipped - target plan is outside the trigger's "
                    + "tenant scope (trigger {})", action, targetPlanId, trigger.getTriggerId());
            return;
        }

        switch (action) {
            case PAUSE_PLAN:
                log.info("executeAction: PAUSE_PLAN for plan {}", targetPlanId);
                // 决策 1B：条件触发器暂停落 CONDITION，不再是 EMERGENCY——否则会被应急结束误恢复
                eventPublisher.publishEvent(
                        new PausePlanEvent(this, targetPlanId, "Trigger " + trigger.getTriggerId(),
                                PauseReason.CONDITION));
                break;
            case RESUME_PLAN:
                log.info("executeAction: RESUME_PLAN for plan {}", targetPlanId);
                eventPublisher.publishEvent(new ResumePlanEvent(this, targetPlanId));
                break;
            case START_PLAN:
                log.info("executeAction: START_PLAN for plan {}", targetPlanId);
                break;
            case NOTIFY:
                log.info("executeAction: NOTIFY for plan {}", targetPlanId);
                break;
            default:
                log.warn("executeAction: unknown action {} for trigger {}", action, trigger.getTriggerId());
        }
    }

    /**
     * 触发器能否作用于目标计划（口径-7）：双方归属都可知且不相等 ⇒ 不能。
     * <ul>
     *   <li>目标计划取不到（不存在 / 被删除）⇒ 放行：监听方 {@code onPausePlan / onResumePlan}
     *       找不到计划本身就是空操作，与改动前行为一致；</li>
     *   <li>触发器归属取自身 {@code tenant_id}（创建时落库），没有则回落到所属计划；
     *       都取不到 = 未归属，按全局域处理，不受限。</li>
     * </ul>
     */
    private boolean canActOn(ConditionTriggerEntity trigger, Long targetPlanId) {
        OrchestrationPlanEntity target = targetPlanId == null ? null
                : entityManager.find(OrchestrationPlanEntity.class, targetPlanId);
        if (target == null) {
            return true;
        }
        return inScope(triggerOwnerTenant(trigger), target.getTenantId());
    }

    private Integer triggerOwnerTenant(ConditionTriggerEntity trigger) {
        if (trigger.getTenantId() != null) {
            return trigger.getTenantId();
        }
        OrchestrationPlanEntity ownerPlan = trigger.getPlanId() == null ? null
                : entityManager.find(OrchestrationPlanEntity.class, trigger.getPlanId());
        return ownerPlan == null ? null : ownerPlan.getTenantId();
    }

    /**
     * 从 TIMER 触发器的条件 JSON 中提取触发时间（毫秒时间戳）。
     *
     * @param trigger 定时触发器
     * @return 触发时间戳；解析失败时返回 null
     */
    private Long extractTriggerTime(ConditionTriggerEntity trigger) {
        String condition = trigger.getCondition();
        if (condition == null || condition.isBlank()) {
            return null;
        }

        try {
            Map<String, Object> conditionMap = objectMapper.readValue(condition,
                    new TypeReference<Map<String, Object>>() {});
            Object value = conditionMap.get(TIMER_CONDITION_KEY);
            if (value instanceof Number) {
                return ((Number) value).longValue();
            }
            if (value instanceof String) {
                return Long.parseLong((String) value);
            }
        } catch (Exception e) {
            log.warn("extractTriggerTime: failed to parse condition for trigger {}: {}",
                    trigger.getTriggerId(), e.getMessage());
        }
        return null;
    }

    /**
     * 解析资源池 JSON 字符串为无人机 ID 集合。
     *
     * @param resourcePool JSON 格式的资源池字符串
     * @return 无人机 ID 集合；解析失败时返回空集合
     */
    private Set<Integer> parseResourcePool(String resourcePool) {
        if (resourcePool == null || resourcePool.isBlank()) {
            return Collections.emptySet();
        }

        try {
            List<Integer> drones = objectMapper.readValue(resourcePool,
                    new TypeReference<List<Integer>>() {});
            return new HashSet<>(drones);
        } catch (Exception e) {
            log.warn("parseResourcePool: failed to parse resourcePool: {}", e.getMessage());
            return Collections.emptySet();
        }
    }

    /**
     * 查询指定状态的编排计划列表。
     *
     * @param status 计划状态
     * @return 匹配状态的计划列表
     */
    private List<OrchestrationPlanEntity> findPlansByStatus(PlanStatus status) {
        TypedQuery<OrchestrationPlanEntity> query = entityManager.createQuery(
                "SELECT p FROM OrchestrationPlanEntity p WHERE p.status = :status",
                OrchestrationPlanEntity.class);
        query.setParameter("status", status);
        return query.getResultList();
    }

    /**
     * 查询指定计划和类型的触发器列表。
     *
     * @param planId 计划 ID
     * @param type   触发器类型
     * @return 匹配的触发器列表
     */
    private List<ConditionTriggerEntity> findTriggersByPlanAndType(Long planId, TriggerType type) {
        TypedQuery<ConditionTriggerEntity> query = entityManager.createQuery(
                "SELECT t FROM ConditionTriggerEntity t WHERE t.planId = :planId AND t.type = :type",
                ConditionTriggerEntity.class);
        query.setParameter("planId", planId);
        query.setParameter("type", type);
        return query.getResultList();
    }

    /**
     * 查询指定类型的所有触发器列表。
     *
     * @param type 触发器类型
     * @return 匹配的触发器列表
     */
    private List<ConditionTriggerEntity> findAllTriggersByType(TriggerType type) {
        TypedQuery<ConditionTriggerEntity> query = entityManager.createQuery(
                "SELECT t FROM ConditionTriggerEntity t WHERE t.type = :type",
                ConditionTriggerEntity.class);
        query.setParameter("type", type);
        return query.getResultList();
    }
}