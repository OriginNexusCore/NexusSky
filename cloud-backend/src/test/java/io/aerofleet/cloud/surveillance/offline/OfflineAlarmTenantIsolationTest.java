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
}
