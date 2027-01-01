package io.aerofleet.cloud.surveillance.offline;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.aerofleet.cloud.alarm.AlarmEvent;
import io.aerofleet.cloud.alarm.AlarmEventStore;
import io.aerofleet.cloud.security.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * 离线报警缓存租户归属与读面隔离单测（2026-12-28 决策 7B / PR-D）。
 * <p>
 * 口径：{@code batch-upload} / 边缘 AI 触发的缓存事件按调用者可写租户归属；
 * {@code /pending}、{@code /cache-stats}、{@code /flush} 只看/只刷当前租户域可见事件，
 * 其他租户的事件留在队列；flush 写进 {@link AlarmEventStore} 的 AlarmEvent 带原事件租户；
 * 全局域（无租户上下文）行为不变。
 */
@DisplayName("离线报警租户归属与隔离（7B / PR-D）")
class OfflineAlarmTenantIsolationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private OfflineAlarmCache cache;
    private OfflineAlarmController controller;

    @AfterEach
    void clearTenant() {
        TenantContext.clear();
    }

    private void newCache() {
        cache = new OfflineAlarmCache(16);
        controller = new OfflineAlarmController(cache, null);
    }

    private static OfflineAlarmCache.OfflineAlarmEvent event(String deviceId, Integer tenantId) {
        return new OfflineAlarmCache.OfflineAlarmEvent(
                deviceId, "设备" + deviceId, "FIRE", "CRITICAL", "冒烟",
                30.1, 120.2, 5.0, 100L, 200L, tenantId);
    }

    @Test
    @DisplayName("batch-upload 按调用者租户归属；pending / pendingCount / cache-stats 只看本租户")
    void batchUploadStampsTenantAndReadsAreScoped() throws Exception {
        newCache();
        TenantContext.setTenantId(7);
        controller.batchUpload(MAPPER.readTree("""
                [{"deviceId":"cam-1","eventType":"INTRUSION","severity":"WARN"}]
                """));

        assertThat(cache.getPendingAlarms(7)).hasSize(1);
        assertThat(cache.getPendingAlarms(7).get(0).getTenantId()).isEqualTo(7);
        assertThat(cache.getPendingAlarms(8)).isEmpty();
        assertThat(cache.pendingCount(7)).isEqualTo(1);
        assertThat(cache.pendingCount(8)).isEqualTo(0);

        // 控制器读面按当前请求租户过滤
        assertThat(controller.getPending().getBody()).containsEntry("count", 1);
        assertThat(controller.getCacheStats().getBody()).containsEntry("totalCount", 1);

        TenantContext.setTenantId(8);
        assertThat(controller.getPending().getBody()).containsEntry("count", 0);
        assertThat(controller.getCacheStats().getBody()).containsEntry("totalCount", 0);

        TenantContext.clear();
        assertThat(controller.getPending().getBody()).containsEntry("count", 1);
        assertThat(controller.getCacheStats().getBody()).containsEntry("totalCount", 1);
    }

    @Test
    @DisplayName("flush 只上传当前租户事件并带租户落库；他租户事件留在队列")
    void flushUploadsOnlyOwnTenantEvents() {
        newCache();
        cache.cacheAlarm(event("cam-7", 7));
        cache.cacheAlarm(event("cam-8", 8));
        AlarmEventStore store = mock(AlarmEventStore.class);

        TenantContext.setTenantId(7);
        assertThat(cache.flushToStore(store)).isEqualTo(1);

        ArgumentCaptor<AlarmEvent> captor = ArgumentCaptor.forClass(AlarmEvent.class);
        verify(store, times(1)).store(captor.capture());
        assertThat(captor.getValue().getSourceDeviceId()).isEqualTo("cam-7");
        assertThat(captor.getValue().getTenantId()).isEqualTo(7);
        assertThat(cache.pendingCount(7)).isZero();
        assertThat(cache.pendingCount(8)).isEqualTo(1);

        // 租户 8 随后自刷：写库事件租户为 8
        TenantContext.setTenantId(8);
        assertThat(cache.flushToStore(store)).isEqualTo(1);
        ArgumentCaptor<AlarmEvent> captor8 = ArgumentCaptor.forClass(AlarmEvent.class);
        verify(store, times(2)).store(captor8.capture());
        assertThat(captor8.getValue().getSourceDeviceId()).isEqualTo("cam-8");
        assertThat(captor8.getValue().getTenantId()).isEqualTo(8);
        assertThat(cache.pendingCount(8)).isZero();
    }

    @Test
    @DisplayName("全局域 flush 上传全部事件，且每条仍按原事件租户落库")
    void globalFlushKeepsEventTenant() {
        newCache();
        cache.cacheAlarm(event("cam-7", 7));
        cache.cacheAlarm(event("cam-8", 8));
        cache.cacheAlarm(event("cam-legacy", null));
        AlarmEventStore store = mock(AlarmEventStore.class);

        assertThat(cache.flushToStore(store)).isEqualTo(3);
        ArgumentCaptor<AlarmEvent> captor = ArgumentCaptor.forClass(AlarmEvent.class);
        verify(store, times(3)).store(captor.capture());
        assertThat(captor.getAllValues()).extracting(AlarmEvent::getSourceDeviceId)
                .containsExactlyInAnyOrder("cam-7", "cam-8", "cam-legacy");
        assertThat(captor.getAllValues())
                .filteredOn(e -> e.getSourceDeviceId().equals("cam-7"))
                .extracting(AlarmEvent::getTenantId).containsExactly(7);
        assertThat(captor.getAllValues())
                .filteredOn(e -> e.getSourceDeviceId().equals("cam-legacy"))
                .extracting(AlarmEvent::getTenantId).containsExactly((Integer) null);
        assertThat(cache.pendingCount(null)).isZero();
    }

    @Test
    @DisplayName("cache-stats 的 totalCount / 时间窗按租户域计算")
    void cacheStatsAreScoped() {
        newCache();
        cache.cacheAlarm(event("cam-7", 7));
        cache.cacheAlarm(event("cam-8", 8));

        Map<String, Object> stats7 = cache.getCacheStats(7);
        assertThat(stats7).containsEntry("totalCount", 1)
                .containsEntry("oldestTimestampMs", 100L)
                .containsEntry("newestTimestampMs", 100L);
        Map<String, Object> stats8 = cache.getCacheStats(8);
        assertThat(stats8).containsEntry("totalCount", 1);
        Map<String, Object> global = cache.getCacheStats(null);
        assertThat(global).containsEntry("totalCount", 2);
    }

    @Test
    @DisplayName("边缘 AI 触发缓存的事件同样按触发请求租户归属")
    void edgeAiTriggerStampsTenant() {
        newCache();
        EdgeAiTrigger trigger = new EdgeAiTrigger();
        ReflectionTestUtils.setField(trigger, "offlineAlarmCache", cache);

        TenantContext.setTenantId(7);
        assertThat(trigger.triggerDetection("cam-1", "东门", EdgeAiTrigger.AiDetectType.PERSON,
                30.1, 120.2, "有人")).isTrue();

        assertThat(cache.getPendingAlarms(7)).hasSize(1);
        assertThat(cache.getPendingAlarms(7).get(0).getTenantId()).isEqualTo(7);
        assertThat(cache.getPendingAlarms(8)).isEmpty();
    }

    // ===== 2027-01-02 收口：独立复核 Low 遗留（全局聚合统计侧信道） =====

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("边缘 AI 统计按租户域分桶：租户只看本租户、全局聚合全部、NO_ACCESS 全零、未归属仅全局可见")
    void edgeAiStatsAreScopedByTenant() {
        newCache();
        EdgeAiTrigger trigger = new EdgeAiTrigger();
        ReflectionTestUtils.setField(trigger, "offlineAlarmCache", cache);

        TenantContext.setTenantId(7);
        assertThat(trigger.triggerDetection("cam-71", "东门", EdgeAiTrigger.AiDetectType.PERSON,
                0, 0, null)).isTrue();
        assertThat(trigger.triggerDetection("cam-72", "南门", EdgeAiTrigger.AiDetectType.PERSON,
                0, 0, null)).isTrue();
        assertThat(trigger.triggerDetection("cam-73", "仓库", EdgeAiTrigger.AiDetectType.FIRE,
                0, 0, null)).isTrue();
        TenantContext.setTenantId(8);
        assertThat(trigger.triggerDetection("cam-81", "西门", EdgeAiTrigger.AiDetectType.PERSON,
                0, 0, null)).isTrue();

        // 租户 7 只看到自己的 3 次（PERSON 2 + FIRE 1），看不到租户 8 的 PERSON
        Map<String, Object> stats7 = trigger.getDetectionStats(7);
        assertThat((Long) stats7.get("totalDetections")).isEqualTo(3L);
        assertThat((Map<String, Long>) stats7.get("detectionCounts"))
                .containsEntry("PERSON", 2L)
                .containsEntry("FIRE", 1L)
                .containsEntry("VEHICLE", 0L)
                .containsEntry("ANIMAL", 0L);
        assertThat((Map<String, Long>) stats7.get("lastDetectionTimestamps"))
                .containsEntry("VEHICLE", 0L)
                .containsEntry("ANIMAL", 0L);
        assertThat(((Map<String, Long>) stats7.get("lastDetectionTimestamps")).get("PERSON"))
                .isPositive();

        // 租户 8 只看到自己的 1 次
        Map<String, Object> stats8 = trigger.getDetectionStats(8);
        assertThat((Long) stats8.get("totalDetections")).isEqualTo(1L);
        assertThat((Map<String, Long>) stats8.get("detectionCounts"))
                .containsEntry("PERSON", 1L)
                .containsEntry("FIRE", 0L);

        // 无租户归属（全局管理员写入 → 未归属）只进入全局域，不污染任何租户
        TenantContext.setTenantId(null);
        assertThat(trigger.triggerDetection("cam-global", "全局", EdgeAiTrigger.AiDetectType.FIRE,
                0, 0, null)).isTrue();
        assertThat((Long) trigger.getDetectionStats(7).get("totalDetections")).isEqualTo(3L);
        assertThat((Long) trigger.getDetectionStats(8).get("totalDetections")).isEqualTo(1L);

        // 全局域聚合全部（3 + 1 + 1 = 5）；NO_ACCESS 全零且时间戳为 0
        Map<String, Object> global = trigger.getDetectionStats(null);
        assertThat((Long) global.get("totalDetections")).isEqualTo(5L);
        assertThat((Map<String, Long>) global.get("detectionCounts"))
                .containsEntry("PERSON", 3L)
                .containsEntry("FIRE", 2L);
        Map<String, Object> noAccess = trigger.getDetectionStats(TenantContext.NO_ACCESS);
        assertThat((Long) noAccess.get("totalDetections")).isZero();
        assertThat((Map<String, Long>) noAccess.get("detectionCounts")).allSatisfy(
                (k, v) -> assertThat(v).as(k).isZero());
        assertThat((Map<String, Long>) noAccess.get("lastDetectionTimestamps")).allSatisfy(
                (k, v) -> assertThat(v).as(k).isZero());

        // 无参重载跟随当前调用者上下文（控制器走这条）
        TenantContext.setTenantId(7);
        assertThat((Long) trigger.getDetectionStats().get("totalDetections")).isEqualTo(3L);
        TenantContext.setTenantId(8);
        assertThat((Long) trigger.getDetectionStats().get("totalDetections")).isEqualTo(1L);
        TenantContext.setTenantId(TenantContext.NO_ACCESS);
        assertThat((Long) trigger.getDetectionStats().get("totalDetections")).isZero();
        TenantContext.clear();
        assertThat((Long) trigger.getDetectionStats().get("totalDetections")).isEqualTo(5L);
    }

    @Test
    @DisplayName("驱逐计数按被驱逐事件归属分桶：租户只看到自己的驱逐数，全局仍是总账，未归属仅全局可见")
    void evictedCountIsScopedByEvictedEventTenant() {
        OfflineAlarmCache small = new OfflineAlarmCache(2);
        small.cacheAlarm(event("t7-a", 7));
        small.cacheAlarm(event("t7-b", 7));
        small.cacheAlarm(event("t8-c", 8)); // 驱逐 t7-a

        assertThat(small.evictedCount()).isEqualTo(1L);
        assertThat(small.evictedCount(7)).isEqualTo(1L);
        assertThat(small.evictedCount(8)).isZero();
        assertThat(small.evictedCount(TenantContext.NO_ACCESS)).isZero();

        small.cacheAlarm(event("t7-d", 7)); // 驱逐 t7-b
        small.cacheAlarm(event("t8-e", 8)); // 驱逐 t8-c
        assertThat(small.evictedCount()).isEqualTo(3L);
        assertThat(small.evictedCount(7)).isEqualTo(2L);
        assertThat(small.evictedCount(8)).isEqualTo(1L);

        assertThat(small.getCacheStats(7)).containsEntry("evictedCount", 2L)
                .containsEntry("totalCount", 1)
                .containsEntry("maxCacheSize", 2);
        assertThat(small.getCacheStats(8)).containsEntry("evictedCount", 1L)
                .containsEntry("totalCount", 1);
        assertThat(small.getCacheStats(null)).containsEntry("evictedCount", 3L)
                .containsEntry("totalCount", 2);
        assertThat(small.getCacheStats(TenantContext.NO_ACCESS))
                .containsEntry("evictedCount", 0L)
                .containsEntry("totalCount", 0);

        // 未归属事件被驱逐：只有全局总账增长，任何租户都看不到
        OfflineAlarmCache legacy = new OfflineAlarmCache(2);
        legacy.cacheAlarm(event("legacy", null));
        legacy.cacheAlarm(event("t7-a", 7));
        assertThat(legacy.evictedCount()).isZero();
        legacy.cacheAlarm(event("t8-b", 8)); // 驱逐 legacy（未归属）
        assertThat(legacy.evictedCount()).isEqualTo(1L);
        assertThat(legacy.evictedCount(7)).isZero();
        assertThat(legacy.evictedCount(8)).isZero();
        assertThat(legacy.getCacheStats(7)).containsEntry("evictedCount", 0L);
        legacy.cacheAlarm(event("t7-c", 7)); // 驱逐 t7-a
        assertThat(legacy.evictedCount(7)).isEqualTo(1L);
        assertThat(legacy.evictedCount()).isEqualTo(2L);
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("控制器统计端点按请求租户域返回（/edge-ai/stats 与 /cache-stats 不再泄露全局聚合）")
    void controllerStatsEndpointsRespectTenantScope() {
        OfflineAlarmCache small = new OfflineAlarmCache(2);
        EdgeAiTrigger trigger = new EdgeAiTrigger();
        ReflectionTestUtils.setField(trigger, "offlineAlarmCache", small);
        OfflineAlarmController scopedController = new OfflineAlarmController(small, trigger);

        TenantContext.setTenantId(7);
        assertThat(trigger.triggerDetection("cam-71", "东门", EdgeAiTrigger.AiDetectType.PERSON,
                0, 0, null)).isTrue();
        small.cacheAlarm(event("extra", 7)); // 队列 2 条（容量 2）
        TenantContext.setTenantId(8);
        assertThat(trigger.triggerDetection("cam-81", "西门", EdgeAiTrigger.AiDetectType.PERSON,
                0, 0, null)).isTrue(); // 驱逐 cam-71（租户 7 的缓存事件）

        TenantContext.setTenantId(7);
        Map<String, Object> body7 = scopedController.getEdgeAiStats().getBody();
        assertThat((Long) body7.get("totalDetections")).isEqualTo(1L);
        assertThat(scopedController.getCacheStats().getBody()).containsEntry("evictedCount", 1L);
        TenantContext.setTenantId(8);
        assertThat((Long) scopedController.getEdgeAiStats().getBody().get("totalDetections"))
                .isEqualTo(1L);
        assertThat(scopedController.getCacheStats().getBody()).containsEntry("evictedCount", 0L);
        TenantContext.clear();
        assertThat((Long) scopedController.getEdgeAiStats().getBody().get("totalDetections"))
                .isEqualTo(2L);
        assertThat(scopedController.getCacheStats().getBody()).containsEntry("evictedCount", 1L);
    }
}
