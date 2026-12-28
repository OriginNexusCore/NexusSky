package io.aerofleet.cloud.orch.event;

import io.aerofleet.cloud.orch.enums.PauseReason;
import org.springframework.context.ApplicationEvent;

/**
 * 暂停计划事件，由触发器 / 应急联动发布以请求暂停指定编排计划。
 * <p>
 * OrchestrationPlanService 监听此事件执行实际的暂停操作。
 * <p>
 * 2026-12-29 决策 1B：事件必须携带 {@link #pauseReason}——监听方据此落计划暂停原因。
 * 此前监听方一律写死 {@code EMERGENCY}，导致被条件触发器（PAUSE_PLAN）暂停的计划也标成
 * EMERGENCY，随后被任意一场应急结束误恢复。
 */
public class PausePlanEvent extends ApplicationEvent {

    private final Long planId;
    private final String reason;
    /** 暂停原因（监听方按此落库，不再硬编码 EMERGENCY）。 */
    private final PauseReason pauseReason;

    public PausePlanEvent(Object source, Long planId, String reason, PauseReason pauseReason) {
        super(source);
        this.planId = planId;
        this.reason = reason;
        this.pauseReason = pauseReason;
    }

    public Long getPlanId() {
        return planId;
    }

    public String getReason() {
        return reason;
    }

    public PauseReason getPauseReason() {
        return pauseReason;
    }

    @Override
    public String toString() {
        return "PausePlanEvent{planId=" + planId
                + ", reason='" + reason + '\''
                + ", pauseReason=" + pauseReason + '}';
    }
}