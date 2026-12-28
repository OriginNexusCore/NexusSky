package io.aerofleet.cloud.alarm;

import io.aerofleet.cloud.alarm.AlarmLinkageEngine.LinkageLog;
import io.aerofleet.cloud.api.exception.ApiExceptionHandler.ForbiddenException;
import io.aerofleet.cloud.api.exception.ApiExceptionHandler.NotFoundException;
import io.aerofleet.cloud.api.service.EmergencyOrchService;
import io.aerofleet.cloud.security.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link AlarmLinkageEngine} 单元测试（M10 报警联动编排，FR-31）。
 * <p>
 * 覆盖规则添加/移除、事件处理、匹配触发/不匹配不触发、并发安全、禁用规则等。
 */
@DisplayName("AlarmLinkageEngine 联动引擎 (FR-31)")
class AlarmLinkageEngineTest {

    private AlarmEventStore store;
    private AlarmToOrchBridge bridge;
    private AlarmLinkageEngine engine;
    private final ApplicationEventPublisher noopPublisher = event -> { };

    @BeforeEach
    void setUp() {
        // EmergencyOrchService pusher 传 null：测试不验证 WebSocket 推送
        EmergencyOrchService orchService = new EmergencyOrchService(null, noopPublisher);
        store = new AlarmEventStore();

        // 创建 mock AlarmEventRepository 并注入，模拟内存存储行为
        AlarmEventRepository mockRepo = Mockito.mock(AlarmEventRepository.class);
        Map<String, AlarmEvent> eventMap = new ConcurrentHashMap<>();
        Mockito.when(mockRepo.save(Mockito.any(AlarmEvent.class))).thenAnswer(inv -> {
            AlarmEvent e = inv.getArgument(0);
            eventMap.put(e.getId(), e);
            return e;
        });
        Mockito.when(mockRepo.findById(Mockito.anyString()))
                .thenAnswer(inv -> Optional.ofNullable(eventMap.get(inv.getArgument(0))));
        Mockito.when(mockRepo.findAll())
                .thenAnswer(inv -> new ArrayList<>(eventMap.values()));
        // 配置 findAll(Pageable)：按排序方向返回分页结果
        Mockito.when(mockRepo.findAll(Mockito.any(Pageable.class))).thenAnswer(inv -> {
            Pageable pageable = inv.getArgument(0);
            List<AlarmEvent> all = new ArrayList<>(eventMap.values());
            Sort sort = pageable.getSort();
            if (sort != null && sort.isSorted()) {
                for (Sort.Order order : sort) {
                    if ("timestampMs".equals(order.getProperty())) {
                        Comparator<AlarmEvent> cmp = Comparator.comparingLong(AlarmEvent::getTimestampMs);
                        if (order.isDescending()) {
                            cmp = cmp.reversed();
                        }
                        all.sort(cmp);
                    }
                }
            }
            int start = (int) pageable.getOffset();
            int end = Math.min(start + pageable.getPageSize(), all.size());
            List<AlarmEvent> subList = start < all.size() ? new ArrayList<>(all.subList(start, end)) : new ArrayList<>();
            return new PageImpl<>(subList, pageable, all.size());
        });
        Mockito.when(mockRepo.count()).thenAnswer(inv -> (long) eventMap.size());
        Mockito.doAnswer(inv -> {
            AlarmEvent e = inv.getArgument(0);
            eventMap.remove(e.getId());
            return null;
        }).when(mockRepo).delete(Mockito.any(AlarmEvent.class));
        try {
            java.lang.reflect.Field f = AlarmEventStore.class.getDeclaredField("repository");
            f.setAccessible(true);
            f.set(store, mockRepo);
        } catch (NoSuchFieldException | IllegalAccessException e) {
            throw new RuntimeException("注入 mock repository 失败", e);
        }

        bridge = new AlarmToOrchBridge(orchService);
        engine = new AlarmLinkageEngine(store, bridge);
    }

    /** 租户作用域用例会设租户上下文，不能漏给后面的用例。 */
    @AfterEach
    void clearTenant() {
        TenantContext.clear();
    }

    private static AlarmEvent fireEvent(String deviceId) {
        return new AlarmEvent("e-" + deviceId, deviceId, "dev",
                AlarmEvent.EventType.FIRE, AlarmEvent.Severity.CRITICAL,
                "fire alarm", 39.9, 116.3, 0, System.currentTimeMillis(), false);
    }

    private static AlarmEvent event(AlarmEvent.EventType type, AlarmEvent.Severity severity,
                                    String deviceId) {
        return new AlarmEvent("e-" + deviceId + "-" + type, deviceId, "dev",
                type, severity, "desc", 39.9, 116.3, 0, System.currentTimeMillis(), false);
    }

    private static AlarmLinkageRule deployRule(String id, AlarmEvent.EventType matchType,
                                               AlarmEvent.Severity minSeverity) {
        return new AlarmLinkageRule(id, "rule-" + id, true,
                matchType, minSeverity, Set.of(),
                AlarmLinkageRule.ActionType.DEPLOY_DRONE,
                2, Double.NaN, Double.NaN, 500, 80, null);
    }

    @Test
    @DisplayName("addRule 添加规则后可查询")
    void addRuleAndQuery() {
        AlarmLinkageRule r = deployRule("r1", AlarmEvent.EventType.FIRE, AlarmEvent.Severity.INFO);
        engine.addRule(r);
        assertThat(engine.getRule("r1")).isSameAs(r);
        assertThat(engine.ruleCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("addRule 相同 ID 覆盖旧规则")
    void addRuleOverwritesSameId() {
        engine.addRule(deployRule("r1", AlarmEvent.EventType.FIRE, AlarmEvent.Severity.INFO));
        engine.addRule(deployRule("r1", AlarmEvent.EventType.MOTION, AlarmEvent.Severity.WARN));
        assertThat(engine.ruleCount()).isEqualTo(1);
        assertThat(engine.getRule("r1").getMatchEventType()).isEqualTo(AlarmEvent.EventType.MOTION);
    }

    @Test
    @DisplayName("removeRule 移除规则并返回被移除的规则")
    void removeRuleReturnsRemoved() {
        AlarmLinkageRule r = deployRule("r1", AlarmEvent.EventType.FIRE, AlarmEvent.Severity.INFO);
        engine.addRule(r);
        AlarmLinkageRule removed = engine.removeRule("r1");
        assertThat(removed).isSameAs(r);
        assertThat(engine.ruleCount()).isEqualTo(0);
    }

    @Test
    @DisplayName("removeRule 不存在的 ID 返回 null")
    void removeRuleNonExistentReturnsNull() {
        assertThat(engine.removeRule("nonexistent")).isNull();
    }

    @Test
    @DisplayName("processEvent 匹配规则触发联动动作")
    void processEventMatchesAndTriggers() {
        engine.addRule(deployRule("r1", AlarmEvent.EventType.FIRE, AlarmEvent.Severity.INFO));
        AlarmLinkageEngine.ProcessResult result = engine.processEvent(fireEvent("dev-1"));

        assertThat(result.getMatchedCount()).isEqualTo(1);
        assertThat(result.getExecutions()).hasSize(1);
        assertThat(result.getExecutions().get(0).getActionType()).isEqualTo("DEPLOY_DRONE");
        assertThat(result.getExecutions().get(0).getStatus()).isEqualTo("DEPLOYED");
        assertThat(result.getExecutions().get(0).getPlanId()).isGreaterThan(0);
    }

    @Test
    @DisplayName("processEvent 不匹配规则不触发联动")
    void processEventNoMatchNoTrigger() {
        engine.addRule(deployRule("r1", AlarmEvent.EventType.FIRE, AlarmEvent.Severity.INFO));
        AlarmLinkageEngine.ProcessResult result = engine.processEvent(
                event(AlarmEvent.EventType.MOTION, AlarmEvent.Severity.INFO, "dev-1"));

        assertThat(result.getMatchedCount()).isEqualTo(0);
        assertThat(result.getExecutions()).isEmpty();
    }

    @Test
    @DisplayName("processEvent 无规则时匹配数为 0")
    void processEventNoRules() {
        AlarmLinkageEngine.ProcessResult result = engine.processEvent(fireEvent("dev-1"));
        assertThat(result.getMatchedCount()).isEqualTo(0);
        assertThat(result.getExecutions()).isEmpty();
    }

    @Test
    @DisplayName("processEvent 事件被存储到 EventStore")
    void processEventStoresEvent() {
        AlarmEvent e = fireEvent("dev-1");
        engine.processEvent(e);
        assertThat(store.getById(e.getId())).isSameAs(e);
    }

    @Test
    @DisplayName("processEvent 多规则匹配全部触发")
    void processEventMultipleRulesAllMatch() {
        engine.addRule(deployRule("r1", null, AlarmEvent.Severity.INFO));
        engine.addRule(deployRule("r2", null, AlarmEvent.Severity.INFO));
        engine.addRule(deployRule("r3", null, AlarmEvent.Severity.INFO));

        AlarmLinkageEngine.ProcessResult result = engine.processEvent(fireEvent("dev-1"));
        assertThat(result.getMatchedCount()).isEqualTo(3);
        assertThat(result.getExecutions()).hasSize(3);
    }

    @Test
    @DisplayName("禁用规则不参与匹配")
    void disabledRuleNotMatched() {
        AlarmLinkageRule r = new AlarmLinkageRule("r1", "rule", false,
                AlarmEvent.EventType.FIRE, AlarmEvent.Severity.INFO, Set.of(),
                AlarmLinkageRule.ActionType.DEPLOY_DRONE,
                1, Double.NaN, Double.NaN, 100, 50, null);
        engine.addRule(r);

        AlarmLinkageEngine.ProcessResult result = engine.processEvent(fireEvent("dev-1"));
        assertThat(result.getMatchedCount()).isEqualTo(0);
    }

    @Test
    @DisplayName("getActiveRules 仅返回启用规则")
    void getActiveRulesReturnsOnlyEnabled() {
        AlarmLinkageRule r1 = deployRule("r1", null, AlarmEvent.Severity.INFO);
        AlarmLinkageRule r2 = deployRule("r2", null, AlarmEvent.Severity.INFO);
        r2.setEnabled(false);
        engine.addRule(r1);
        engine.addRule(r2);

        List<AlarmLinkageRule> active = engine.getActiveRules();
        assertThat(active).hasSize(1);
        assertThat(active.get(0).getId()).isEqualTo("r1");
    }

    @Test
    @DisplayName("NOTIFY_ONLY 动作返回 NOTIFIED 状态")
    void notifyOnlyActionReturnsNotified() {
        AlarmLinkageRule r = new AlarmLinkageRule("r1", "rule", true,
                AlarmEvent.EventType.FIRE, AlarmEvent.Severity.INFO, Set.of(),
                AlarmLinkageRule.ActionType.NOTIFY_ONLY,
                0, Double.NaN, Double.NaN, 0, 0, null);
        engine.addRule(r);

        AlarmLinkageEngine.ProcessResult result = engine.processEvent(fireEvent("dev-1"));
        assertThat(result.getExecutions().get(0).getStatus()).isEqualTo("NOTIFIED");
        assertThat(result.getExecutions().get(0).getPlanId()).isEqualTo(-1L);
    }

    @Test
    @DisplayName("RECORD_VIDEO 动作返回 RECORDING 状态")
    void recordVideoActionReturnsRecording() {
        AlarmLinkageRule r = new AlarmLinkageRule("r1", "rule", true,
                AlarmEvent.EventType.FIRE, AlarmEvent.Severity.INFO, Set.of(),
                AlarmLinkageRule.ActionType.RECORD_VIDEO,
                0, Double.NaN, Double.NaN, 0, 0, null);
        engine.addRule(r);

        AlarmLinkageEngine.ProcessResult result = engine.processEvent(fireEvent("dev-1"));
        assertThat(result.getExecutions().get(0).getStatus()).isEqualTo("RECORDING");
    }

    @Test
    @DisplayName("并发安全：多线程同时添加规则与处理事件不抛异常")
    void concurrentSafety() throws InterruptedException {
        int threads = 8;
        int perThread = 50;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch latch = new CountDownLatch(threads);
        AtomicInteger errors = new AtomicInteger(0);

        for (int t = 0; t < threads; t++) {
            final int tid = t;
            pool.submit(() -> {
                try {
                    for (int i = 0; i < perThread; i++) {
                        // 交替添加规则与处理事件
                        if (i % 2 == 0) {
                            engine.addRule(deployRule("r-" + tid + "-" + i,
                                    null, AlarmEvent.Severity.INFO));
                        } else {
                            engine.processEvent(event(AlarmEvent.EventType.MOTION,
                                    AlarmEvent.Severity.WARN, "dev-" + tid + "-" + i));
                        }
                    }
                } catch (Exception e) {
                    errors.incrementAndGet();
                } finally {
                    latch.countDown();
                }
            });
        }
        latch.await(10, TimeUnit.SECONDS);
        pool.shutdown();
        assertThat(errors.get()).isEqualTo(0);
        assertThat(engine.ruleCount()).isGreaterThan(0);
        assertThat(store.size()).isGreaterThan(0);
    }

    @Test
    @DisplayName("并发安全：多线程同时移除同一规则无竞态")
    void concurrentRemoveSameRule() throws InterruptedException {
        engine.addRule(deployRule("r-shared", null, AlarmEvent.Severity.INFO));
        int threads = 10;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch latch = new CountDownLatch(threads);
        AtomicInteger removedCount = new AtomicInteger(0);

        for (int t = 0; t < threads; t++) {
            pool.submit(() -> {
                try {
                    if (engine.removeRule("r-shared") != null) {
                        removedCount.incrementAndGet();
                    }
                } finally {
                    latch.countDown();
                }
            });
        }
        latch.await(5, TimeUnit.SECONDS);
        pool.shutdown();
        // 恰好一个线程成功移除
        assertThat(removedCount.get()).isEqualTo(1);
        assertThat(engine.ruleCount()).isEqualTo(0);
    }

    @Test
    @DisplayName("getAllRules 返回全部规则不可变快照")
    void getAllRulesReturnsSnapshot() {
        engine.addRule(deployRule("r1", null, AlarmEvent.Severity.INFO));
        engine.addRule(deployRule("r2", null, AlarmEvent.Severity.INFO));
        List<AlarmLinkageRule> all = engine.getAllRules();
        assertThat(all).hasSize(2);
        // 返回不可变快照，修改不影响引擎内部状态
        assertThatThrownBy(all::clear).isInstanceOf(UnsupportedOperationException.class);
        assertThat(engine.ruleCount()).isEqualTo(2);
    }

    // ==================== 租户作用域（口径-3 管理面 / 口径-7 执行面，2026-12-27 二轮 H6/H8） ====================

    @Test
    @DisplayName("他租户的规则不对本租户的事件生效：B 建的规则不会因 A 的报警而执行")
    void foreignRuleDoesNotFireForOwnEvents() {
        TenantContext.setTenantId(8);
        engine.addRule(deployRule("r-b", AlarmEvent.EventType.FIRE, AlarmEvent.Severity.INFO));

        TenantContext.setTenantId(7);
        AlarmEvent event = fireEvent("cam-7");
        AlarmLinkageEngine.ProcessResult result = engine.processEvent(event);

        assertThat(event.getTenantId()).as("事件归属由 store 落成报告方租户").isEqualTo(7);
        assertThat(result.getMatchedCount()).isZero();
        assertThat(engine.getLinkageLogs(0)).isEmpty();
    }

    @Test
    @DisplayName("本租户的规则照常对本租户的事件生效")
    void ownRuleFiresForOwnEvents() {
        TenantContext.setTenantId(7);
        engine.addRule(deployRule("r-7", AlarmEvent.EventType.FIRE, AlarmEvent.Severity.INFO));

        assertThat(engine.processEvent(fireEvent("cam-7")).getMatchedCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("未归属规则（全局管理员建）对全部租户的事件生效")
    void unownedRuleFiresForEveryTenant() {
        engine.addRule(deployRule("r-global", AlarmEvent.EventType.FIRE, AlarmEvent.Severity.INFO));

        TenantContext.setTenantId(7);
        assertThat(engine.processEvent(fireEvent("cam-7")).getMatchedCount()).isEqualTo(1);
        TenantContext.setTenantId(8);
        assertThat(engine.processEvent(fireEvent("cam-8")).getMatchedCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("未归属事件（无请求上下文的内部路径）只受未归属规则影响")
    void unownedEventOnlyHitsUnownedRules() {
        TenantContext.setTenantId(7);
        engine.addRule(deployRule("r-7", AlarmEvent.EventType.FIRE, AlarmEvent.Severity.INFO));
        TenantContext.clear();
        engine.addRule(deployRule("r-global", AlarmEvent.EventType.FIRE, AlarmEvent.Severity.INFO));

        AlarmEvent event = fireEvent("cam-x");
        assertThat(engine.processEvent(event).getMatchedCount()).isEqualTo(1);
        assertThat(engine.getLinkageLogs(0)).singleElement()
                .extracting(LinkageLog::getRuleId).isEqualTo("r-global");
    }

    @Test
    @DisplayName("管理面按归属隔离；拿别人的规则 id 调「创建」⇒ 按不存在拒绝，对方规则原封不动")
    void ruleManagementAndOverwriteAreTenantScoped() {
        TenantContext.setTenantId(7);
        AlarmLinkageRule owned = deployRule("r-shared", AlarmEvent.EventType.FIRE, AlarmEvent.Severity.INFO);
        engine.addRule(owned);

        TenantContext.setTenantId(8);
        assertThat(engine.getRule("r-shared")).isNull();
        assertThat(engine.getAllRules()).isEmpty();
        assertThat(engine.removeRule("r-shared")).isNull();
        assertThat(engine.ruleTenantId("r-shared")).isNull();

        AlarmLinkageRule hijack = deployRule("r-shared", AlarmEvent.EventType.INTRUSION,
                AlarmEvent.Severity.CRITICAL);
        assertThatThrownBy(() -> engine.addRule(hijack))
                .isInstanceOf(NotFoundException.class)
                .hasMessageContaining("rule not found: r-shared");

        TenantContext.setTenantId(7);
        assertThat(engine.getRule("r-shared")).as("A 的规则没有被 B 改掉").isSameAs(owned);
        assertThat(engine.ruleTenantId("r-shared")).isEqualTo(7);
    }

    @Test
    @DisplayName("未归属规则仅全局可管理：租户看不到也覆盖不了")
    void unownedRuleIsGlobalOnly() {
        AlarmLinkageRule global = deployRule("r-global", AlarmEvent.EventType.FIRE, AlarmEvent.Severity.INFO);
        engine.addRule(global);

        TenantContext.setTenantId(7);
        assertThat(engine.getRule("r-global")).isNull();
        assertThatThrownBy(() -> engine.addRule(
                        deployRule("r-global", AlarmEvent.EventType.FIRE, AlarmEvent.Severity.INFO)))
                .isInstanceOf(NotFoundException.class);

        TenantContext.clear();
        assertThat(engine.getRule("r-global")).isSameAs(global);
    }

    @Test
    @DisplayName("同 id 覆盖是更新、归属不变；全局管理员替人维护也不过户")
    void overwriteByOwnerKeepsTenant() {
        TenantContext.setTenantId(7);
        engine.addRule(deployRule("r-7", AlarmEvent.EventType.FIRE, AlarmEvent.Severity.INFO));
        AlarmLinkageRule updated = deployRule("r-7", AlarmEvent.EventType.INTRUSION,
                AlarmEvent.Severity.INFO);
        engine.addRule(updated);
        assertThat(engine.getRule("r-7")).isSameAs(updated);

        TenantContext.clear(); // 全局管理员更新租户 7 的规则
        AlarmLinkageRule byAdmin = deployRule("r-7", AlarmEvent.EventType.FIRE,
                AlarmEvent.Severity.CRITICAL);
        engine.addRule(byAdmin);
        assertThat(engine.ruleTenantId("r-7")).as("归属仍是 7").isEqualTo(7);
    }

    @Test
    @DisplayName("联动日志按归属过滤，且规则删除后日志仍归原租户可见")
    void linkageLogsFollowTheirOwnTenant() {
        TenantContext.setTenantId(7);
        engine.addRule(deployRule("r-7", AlarmEvent.EventType.FIRE, AlarmEvent.Severity.INFO));
        engine.processEvent(fireEvent("cam-7"));
        TenantContext.setTenantId(8);
        engine.addRule(deployRule("r-8", AlarmEvent.EventType.FIRE, AlarmEvent.Severity.INFO));
        engine.processEvent(fireEvent("cam-8"));

        assertThat(engine.getLinkageLogs(0)).extracting(LinkageLog::getRuleId).containsExactly("r-8");
        TenantContext.setTenantId(7);
        assertThat(engine.getLinkageLogs(0)).extracting(LinkageLog::getRuleId).containsExactly("r-7");

        engine.removeRule("r-7");
        assertThat(engine.getLinkageLogs(0))
                .as("规则删了，它留下的日志还是本租户的")
                .extracting(LinkageLog::getRuleId).containsExactly("r-7");
    }

    @Test
    @DisplayName("NO_ACCESS 的 OPERATOR 不能创建全局联动规则，其他租户事件不会命中")
    void noAccessCannotAddRuleOrAffectOtherTenants() {
        TenantContext.setTenantId(TenantContext.NO_ACCESS);
        assertThatThrownBy(() -> engine.addRule(
                deployRule("r-no-access", AlarmEvent.EventType.FIRE, AlarmEvent.Severity.INFO)))
                .isInstanceOf(ForbiddenException.class);
        assertThat(engine.ruleCount()).isZero();

        TenantContext.setTenantId(7);
        AlarmEvent event = fireEvent("cam-7");
        event.setTenantId(7);
        assertThat(engine.processEvent(event).getMatchedCount()).isZero();
    }
}
