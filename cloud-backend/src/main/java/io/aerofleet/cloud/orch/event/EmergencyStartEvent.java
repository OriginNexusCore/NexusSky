package io.aerofleet.cloud.orch.event;

import org.springframework.context.ApplicationEvent;

import java.util.List;

/**
 * 应急启动事件，当应急场景触发时发布。
 * <p>
 * 监听方据此暂停与应急资源有交集的运行中编排计划——<b>仅限同租户域的计划</b>
 * （2026-12-27 二轮 H8 口径-7）：{@link #tenantId} 非 null 时只作用于归属该租户的计划；
 * 为 null（全局管理员 / 无请求上下文的内部调用）时覆盖全部。发布方必须显式给出归属，
 * 不在构造函数里偷读线程上下文——「没说」不等于「全局」。
 */
public class EmergencyStartEvent extends ApplicationEvent {

    private final Long planId;
    private final List<Integer> droneIds;
    /** 应急计划的归属租户；null = 全域。 */
    private final Integer tenantId;

    public EmergencyStartEvent(Object source, Long planId, List<Integer> droneIds, Integer tenantId) {
        super(source);
        this.planId = planId;
        this.droneIds = droneIds;
        this.tenantId = tenantId;
    }

    public Long getPlanId() {
        return planId;
    }

    public List<Integer> getDroneIds() {
        return droneIds;
    }

    public Integer getTenantId() {
        return tenantId;
    }

    @Override
    public String toString() {
        return "EmergencyStartEvent{planId=" + planId
                + ", droneIds=" + droneIds + ", tenantId=" + tenantId + '}';
    }
}
