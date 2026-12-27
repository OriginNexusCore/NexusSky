package io.aerofleet.cloud.api.service;

import io.aerofleet.cloud.orch.event.EmergencyEndEvent;
import io.aerofleet.cloud.orch.event.EmergencyStartEvent;
import io.aerofleet.cloud.security.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link EmergencyOrchService} 的两个租户契约（2026-12-27 二轮 H8）。
 *
 * <h2>1. 应急事件带归属（口径-7 的前提）</h2>
 *
 * {@code TriggerManager} 靠事件上的租户把「暂停 / 恢复联动」收在同租户域内。事件以前不带归属，
 * 监听方只能遍历全部租户的计划——A 租户结束一场应急，B 租户因自己仍在进行的应急而暂停的
 * 计划会被一并恢复运行。本类钉住：归属由发布方显式给出、跟<b>计划</b>走而不是跟调用者走、
 * 后台线程（MAVLink 回调）没有请求上下文时也拿得到。
 *
 * <h2>2. 未归属计划仅全局可见（口径-3）</h2>
 *
 * {@code checkTenantAccess} 的最后一道以前是「无租户记录 → 放行」：全局管理员建的计划、
 * MAVLink 回调隐式创建的计划、历史行，任何租户都能读、能中止、能重规划。本类钉住新语义，
 * 以及「内存映射被淘汰后回查 V37 快照」仍然成立（原 {@code EmergencyOrchCacheBoundTest}
 * 那条用 Spring 上下文 + 真 H2，这里用 mock 仓库把三种快照形态都摆出来）。
 */
@DisplayName("EmergencyOrchService 应急事件的归属与未归属计划的可见性")
class EmergencyOrchTenantScopeTest {

    /** 收集发布的事件，断言时按类型取。 */
    private final List<Object> published = new ArrayList<>();
    private EmergencyOrchService svc;

    @BeforeEach
    void setUp() {
        svc = new EmergencyOrchService(null, published::add);
        TenantContext.clear();
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    private <T> List<T> events(Class<T> type) {
        return published.stream().filter(type::isInstance).map(type::cast).toList();
    }

    @SuppressWarnings("unchecked")
    private Map<Long, Integer> tenantMap() {
        return (Map<Long, Integer>) ReflectionTestUtils.getField(svc, "planTenantMap");
    }

    // ---------------------------------------------------------------- 事件带归属

    @Test
    @DisplayName("start 发布的应急启动事件带调用者租户")
    void startEventCarriesCallerTenant() {
        TenantContext.setTenantId(7);
        long planId = svc.start(0, 0, 0, 1000, List.of(1, 2));

        assertThat(events(EmergencyStartEvent.class)).singleElement()
                .satisfies(event -> {
                    assertThat(event.getPlanId()).isEqualTo(planId);
                    assertThat(event.getTenantId()).isEqualTo(7);
                });
    }

    @Test
    @DisplayName("全局管理员启动：事件归属为 null（= 全域），不是某个租户")
    void globalStartEmitsTenantlessEvent() {
        svc.start(0, 0, 0, 1000, List.of(1));

        assertThat(events(EmergencyStartEvent.class)).singleElement()
                .extracting(EmergencyStartEvent::getTenantId).isNull();
    }

    @Test
    @DisplayName("abort 发布的结束事件带计划归属——即使是全局管理员来中止")
    void endEventFollowsPlanTenantNotTheCaller() {
        TenantContext.setTenantId(7);
        long planId = svc.start(0, 0, 0, 1000, List.of(1));

        TenantContext.clear(); // 全局管理员中止租户 7 的计划
        assertThat(svc.abort(planId)).isTrue();

        assertThat(events(EmergencyEndEvent.class)).singleElement()
                .extracting(EmergencyEndEvent::getTenantId)
                .as("作用域跟计划走：恢复联动只能落在租户 7 的计划上")
                .isEqualTo(7);
    }

    @Test
    @DisplayName("无人机上报「计划完成」触发结束事件：后台线程没有租户上下文，归属仍取计划自己的")
    void completionEventCarriesPlanTenantWithoutRequestContext() {
        TenantContext.setTenantId(7);
        long planId = svc.start(0, 0, 0, 1000, List.of(1));

        TenantContext.clear(); // MAVLink 回调线程：无请求上下文
        svc.onEmergencyMissionPlan(planId, 0, 4, 3, 1, 100, 100, 4);

        assertThat(events(EmergencyEndEvent.class)).singleElement()
                .extracting(EmergencyEndEvent::getTenantId).isEqualTo(7);
    }

    // ---------------------------------------------------------------- 未归属计划仅全局可见

    @Test
    @DisplayName("未归属计划（全局管理员所建）：租户会话读不到、不能中止 / 重规划 / 调优先级；全局照常")
    void unownedPlanIsGlobalOnly() {
        long planId = svc.start(0, 0, 0, 1000, List.of(1));

        TenantContext.setTenantId(7);
        assertThat(svc.getPlan(planId)).as("未归属计划不应对租户会话可见").isNull();
        assertThat(svc.getProgress(planId)).isNull();
        assertThat(svc.getCoverage(planId)).isNull();
        assertThat(svc.getPriorityQueue(planId)).isNull();
        assertThat(svc.abort(planId)).isFalse();
        assertThat(svc.replan(planId, "x")).isEqualTo(-1L);
        assertThat(svc.adjustPriority(planId, 1L, 1, "x")).isNull();

        TenantContext.clear();
        assertThat(svc.getPlan(planId)).as("全局管理员视角照常可读").isNotNull();
    }

    @Test
    @DisplayName("归属明确的计划：本租户可读可中止，他租户按不存在")
    void ownedPlanIsIsolatedBetweenTenants() {
        TenantContext.setTenantId(7);
        long planId = svc.start(0, 0, 0, 1000, List.of(1));

        TenantContext.setTenantId(8);
        assertThat(svc.getPlan(planId)).isNull();
        assertThat(svc.abort(planId)).isFalse();

        TenantContext.setTenantId(7);
        assertThat(svc.getPlan(planId)).isNotNull();
        assertThat(svc.abort(planId)).isTrue();
    }

    @Test
    @DisplayName("内存映射被淘汰后回查 V37 快照：有归属按归属判；快照里也没有归属 ⇒ 按未归属（仅全局）")
    void tenantLookupFallsBackToSnapshotThenTreatsMissingAsUnowned() {
        EmergencyPlanRepository repository = mock(EmergencyPlanRepository.class);
        ReflectionTestUtils.setField(svc, "planRepository", repository);
        TenantContext.setTenantId(7);
        long owned = svc.start(0, 0, 0, 1000, List.of(1));
        TenantContext.clear();
        long unowned = svc.start(0, 0, 0, 1000, List.of(1));

        // 模拟淘汰 / 重启后内存映射为空（计划本体仍在内存）
        tenantMap().clear();

        EmergencyPlanEntity ownedRow = new EmergencyPlanEntity(owned);
        ownedRow.setTenantId(7);
        when(repository.findById(owned)).thenReturn(Optional.of(ownedRow));
        EmergencyPlanEntity unownedRow = new EmergencyPlanEntity(unowned); // 历史行：tenant_id 为空
        when(repository.findById(unowned)).thenReturn(Optional.of(unownedRow));

        assertThat(svc.getPlan(owned)).as("全局域可见").isNotNull();
        assertThat(svc.getPlan(unowned)).isNotNull();
        TenantContext.setTenantId(7);
        assertThat(svc.getPlan(owned)).as("回查到归属 7：本租户可见").isNotNull();
        assertThat(svc.getPlan(unowned))
                .as("快照里没有归属 = 未归属——旧语义是「无租户记录 → 放行」，现在仅全局可见")
                .isNull();
        TenantContext.setTenantId(8);
        assertThat(svc.getPlan(owned)).as("他租户按不存在").isNull();
    }
}
