package io.aerofleet.cloud.orch.event;

import org.springframework.context.ApplicationEvent;

/**
 * 应急结束事件，当应急场景解除时发布。
 * <p>
 * 监听方据此恢复因应急暂停的编排计划——<b>仅限同租户域的计划</b>
 * （2026-12-27 二轮 H8 口径-7）：{@link #tenantId} 非 null 时只恢复归属该租户的计划；
 * 为 null 时覆盖全部。归属由发布方显式给出，不在构造函数里偷读线程上下文。
 */
public class EmergencyEndEvent extends ApplicationEvent {

    private final Long planId;
    /** 应急计划的归属租户；null = 全域。 */
    private final Integer tenantId;

    public EmergencyEndEvent(Object source, Long planId, Integer tenantId) {
        super(source);
        this.planId = planId;
        this.tenantId = tenantId;
    }

    public Long getPlanId() {
        return planId;
    }

    public Integer getTenantId() {
        return tenantId;
    }

    @Override
    public String toString() {
        return "EmergencyEndEvent{planId=" + planId + ", tenantId=" + tenantId + '}';
    }
}
