package io.aerofleet.cloud.surveillance.offline;

import io.aerofleet.cloud.alarm.AlarmEvent;
import io.aerofleet.cloud.alarm.AlarmEventStore;
import io.aerofleet.cloud.security.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * 本地报警缓存组件。
 * <p>
 * 灾害断网场景下，安防设备与云端失联时在本地缓存报警事件；
 * 网络恢复后通过 {@link #flushToStore(AlarmEventStore)} 批量上传到
 * {@link AlarmEventStore}。
 * <p>
 * <b>不丢的保证是有边界的，别读成"无条件不丢"</b>：缓存是进程内的，
 * ① 断网期间累计超过上限时最旧的被驱逐（{@link #evictedCount()} 可事后核对数量），
 * ② 尚未 flush 就重启，队列里的全部丢。这两条是设计取舍（宁可用内存换断网期间的
 * 基本可用），但话术必须与之一致——原来这里写的是"确保报警事件不丢失"。
 * <p>
 * 线程安全：使用 {@link ConcurrentLinkedQueue} 存储离线报警事件，
 * 适用于多线程并发写入场景（如多个传感器同时触发报警）。
 * <p>
 * 容量限制：默认上限 {@value #DEFAULT_MAX_CACHE_SIZE} 条，
 * 超限时自动驱逐最旧事件（FIFO 策略），防止内存溢出。
 */
@Component
public class OfflineAlarmCache {

    private static final Logger log = LoggerFactory.getLogger(OfflineAlarmCache.class);

    /** 默认最大缓存容量。 */
    public static final int DEFAULT_MAX_CACHE_SIZE = 500;

    private final ConcurrentLinkedQueue<OfflineAlarmEvent> queue = new ConcurrentLinkedQueue<>();
    private final int maxCacheSize;

    /**
     * 被容量驱逐掉的报警事件累计数（进程生命周期内单调递增）。
     * <p>
     * 为什么要有它：驱逐本来就打了 WARN 日志，但日志条数不能回答
     * "这次断网到底丢了几条报警"——运维要的是一个可被采集、可比对的数，
     * 不是"去翻日志数行数"。没有这个计数，"不丢失"这类话术连被证伪的入口都没有。
     */
    private final java.util.concurrent.atomic.AtomicLong evictedCount =
            new java.util.concurrent.atomic.AtomicLong(0L);

    /**
     * 被容量驱逐掉的报警事件累计数（按被驱逐事件的租户归属分桶）。
     * <p>为什么按租户分桶：{@link #evictedCount()} 是全局累计账，直接发给租户会话就成了一条
     * 全局聚合侧信道（能从别人的驱逐波动反推其他租户的断网报警量）。租户域只应看到
     * 归属本租户的驱逐数；未归属事件与总账只对全局域可见。</p>
     */
    private final java.util.concurrent.ConcurrentHashMap<Integer, java.util.concurrent.atomic.AtomicLong>
            evictedByScope = new java.util.concurrent.ConcurrentHashMap<>();

    /** 未归属事件（tenantId == null）的回收桶 key（与 EdgeAiTrigger 同口径，避开 NO_ACCESS 哨兵）。 */
    private static final Integer UNASSIGNED_SCOPE = Integer.MIN_VALUE + 1;

    /** 报警事件存储（可为 null，降级模式）。 */
    @Autowired(required = false)
    private AlarmEventStore alarmEventStore;

    public OfflineAlarmCache() {
        this(DEFAULT_MAX_CACHE_SIZE);
    }

    public OfflineAlarmCache(int maxCacheSize) {
        if (maxCacheSize <= 0) {
            throw new IllegalArgumentException("maxCacheSize must be positive: " + maxCacheSize);
        }
        this.maxCacheSize = maxCacheSize;
    }

    /**
     * 缓存一条离线报警事件。
     * <p>
     * 当缓存数量超过 {@link #maxCacheSize} 时，驱逐最旧的事件（队首元素）。
     *
     * @param event 离线报警事件
     */
    public void cacheAlarm(OfflineAlarmEvent event) {
        if (event == null) {
            return;
        }
        queue.offer(event);
        // 超容量时驱逐最旧事件
        while (queue.size() > maxCacheSize) {
            OfflineAlarmEvent evicted = queue.poll();
            if (evicted != null) {
                evictedCount.incrementAndGet();
                evictedByScope.computeIfAbsent(scopeKey(evicted.tenantId),
                        k -> new java.util.concurrent.atomic.AtomicLong(0L)).incrementAndGet();
                log.warn("离线报警缓存超容量，驱逐最旧事件: deviceId={} timestampMs={} evictedTotal={}",
                        evicted.deviceId, evicted.timestampMs, evictedCount.get());
            }
        }
        log.debug("离线报警已缓存: deviceId={} eventType={} severity={} pendingCount={}",
                event.deviceId, event.eventType, event.severity, queue.size());
    }

    /**
     * 获取当前调用者可见的待上传离线报警事件列表（已按当前租户域过滤；队列快照，不修改原队列）。
     *
     * @return 待上传报警事件列表
     */
    public List<OfflineAlarmEvent> getPendingAlarms() {
        return getPendingAlarms(TenantContext.getEffectiveTenantId());
    }

    /**
     * 获取指定租户域可见的待上传离线报警事件列表。
     * <p>口径（2026-12-28 决策 7B）：{@code tenantScope == null}（全局域）全可见；
     * 否则只返回归属该租户的事件（未归属事件仅全局域可见）。</p>
     *
     * @param tenantScope 调用者租户域（{@link TenantContext#getEffectiveTenantId()} 的捕获值）
     * @return 该域可见的待上传报警事件列表
     */
    public List<OfflineAlarmEvent> getPendingAlarms(Integer tenantScope) {
        List<OfflineAlarmEvent> out = new ArrayList<>();
        for (OfflineAlarmEvent e : queue) {
            if (visibleTo(tenantScope, e)) {
                out.add(e);
            }
        }
        return out;
    }

    /**
     * 网络恢复后批量上传缓存事件到 AlarmEventStore（当前租户域可见的事件）。
     * <p>
     * 将每条离线报警事件转换为标准 {@link AlarmEvent} 格式并存储。
     * 上传成功后清空缓存。
     * <p>
     * 降级模式：若传入的 store 为 null，则尝试使用注入的 alarmEventStore；
     * 若两者均为 null，则返回 0。
     *
     * @param store 报警事件存储（可为 null，则使用注入的依赖）
     * @return 上传成功的事件数量
     */
    public int flushToStore(AlarmEventStore store) {
        return flushToStore(store, TenantContext.getEffectiveTenantId());
    }

    /**
     * 网络恢复后批量上传指定租户域可见的缓存事件。
     * <p>口径（2026-12-28 决策 7B）：租户域只上传归属自己的事件（其余留在队列等各自 flush）；
     * 全局域（{@code tenantScope == null}）上传全部。事件归属随 {@link AlarmEvent#setTenantId}
     * 一并落到 {@link AlarmEventStore}，全局管理员代刷时也不会把他人事件记到自己名下。</p>
     */
    public int flushToStore(AlarmEventStore store, Integer tenantScope) {
        AlarmEventStore target = store != null ? store : alarmEventStore;
        if (target == null) {
            log.warn("AlarmEventStore 不可用，无法上传离线报警缓存");
            return 0;
        }
        if (queue.isEmpty()) {
            return 0;
        }

        int successCount = 0;
        int consecutiveFailures = 0;
        int maxConsecutiveFailures = 10;
        for (OfflineAlarmEvent event : getPendingAlarms(tenantScope)) {
            // 只取当前租户域可见的事件；remove 失败说明并发下已被别的 flush 取走
            if (!queue.remove(event)) {
                continue;
            }
            try {
                AlarmEvent alarmEvent = convertToAlarmEvent(event);
                target.store(alarmEvent);
                successCount++;
                consecutiveFailures = 0;
            } catch (Exception e) {
                log.error("离线报警上传失败: deviceId={} eventType={}",
                        event.deviceId, event.eventType, e);
                // 上传失败的事件重新放回队列，等待下次重试
                queue.offer(event);
                consecutiveFailures++;
                if (consecutiveFailures >= maxConsecutiveFailures) {
                    log.warn("连续上传失败 {} 次，停止本次批量上传，剩余 {} 条事件未上传",
                            consecutiveFailures, queue.size());
                    break;
                }
            }
        }
        log.info("离线报警批量上传完成: 成功 {} 条，剩余未上传 {} 条", successCount, queue.size());
        return successCount;
    }

    /**
     * 清空缓存。
     */
    public void clear() {
        queue.clear();
        log.info("离线报警缓存已清空");
    }

    /**
     * 当前租户域可见的待上传报警事件数量。
     *
     * @return 当前缓存中的事件数量
     */
    public int pendingCount() {
        return pendingCount(TenantContext.getEffectiveTenantId());
    }

    /** 指定租户域可见的待上传事件数量（{@code tenantScope == null} 全局域计全部）。 */
    public int pendingCount(Integer tenantScope) {
        int count = 0;
        for (OfflineAlarmEvent e : queue) {
            if (visibleTo(tenantScope, e)) {
                count++;
            }
        }
        return count;
    }

    /** 租户可见性（与 AlarmEventStore.isVisibleTo 同口径）：全局域全可见，其余只同租户。 */
    private static boolean visibleTo(Integer tenantScope, OfflineAlarmEvent event) {
        return tenantScope == null || tenantScope.equals(event.tenantId);
    }

    /**
     * 累计被容量驱逐掉的报警事件数（进程生命周期内单调递增，重启归零）。
     * <p>
     * 归零口径要跟着重启这条线走：本类不落盘，所以这个数只在当前进程内有意义
     * （{@code docs/persistence-and-dead-surface-audit.md} §3.3 记的就是这条边界）。
     */
    public long evictedCount() {
        return evictedCount(null);
    }

    /**
     * 指定租户域可见的累计驱逐数。
     * <p>口径与 {@link #getCacheStats(Integer)} 一致：全局域（null）=进程总账（含未归属事件）；
     * {@link TenantContext#NO_ACCESS} = 0；具体租户 = 被驱逐事件中归属该租户的条数
     * （未归属事件仅全局域可见）。</p>
     */
    public long evictedCount(Integer tenantScope) {
        if (tenantScope == null) {
            return evictedCount.get();
        }
        if (TenantContext.NO_ACCESS.equals(tenantScope)) {
            return 0L;
        }
        java.util.concurrent.atomic.AtomicLong scoped = evictedByScope.get(scopeKey(tenantScope));
        return scoped == null ? 0L : scoped.get();
    }

    /** 租户 ID → 驱逐计数桶 key（null=未归属走内部哨兵，避免 ConcurrentHashMap 拒绝 null key）。 */
    private static Integer scopeKey(Integer tenantId) {
        return tenantId == null ? UNASSIGNED_SCOPE : tenantId;
    }

    /**
     * 获取当前租户域可见的缓存统计信息。
     *
     * @return 统计 map（含 totalCount/maxCacheSize/evictedCount/oldestTimestampMs/newestTimestampMs）
     */
    public Map<String, Object> getCacheStats() {
        return getCacheStats(TenantContext.getEffectiveTenantId());
    }

    /**
     * 获取指定租户域可见的缓存统计信息。
     * <p>totalCount/oldestTimestampMs/newestTimestampMs 按该域可见事件计算；
     * maxCacheSize 是缓存整体静态容量参数，不随租户变化；evictedCount 按被驱逐事件的
     * 租户归属分桶（{@link #evictedCount(Integer)}，租户域只看到自己的驱逐数，不再暴露全局账）。</p>
     */
    public Map<String, Object> getCacheStats(Integer tenantScope) {
        List<OfflineAlarmEvent> visible = getPendingAlarms(tenantScope);
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("totalCount", visible.size());
        stats.put("maxCacheSize", maxCacheSize);
        stats.put("evictedCount", evictedCount(tenantScope));

        long oldest = Long.MAX_VALUE;
        long newest = Long.MIN_VALUE;
        for (OfflineAlarmEvent e : visible) {
            if (e.timestampMs < oldest) {
                oldest = e.timestampMs;
            }
            if (e.timestampMs > newest) {
                newest = e.timestampMs;
            }
        }
        stats.put("oldestTimestampMs", visible.isEmpty() ? 0L : oldest);
        stats.put("newestTimestampMs", visible.isEmpty() ? 0L : newest);
        return stats;
    }

    /**
     * 将离线报警事件转换为标准 AlarmEvent（租户归属随事件带入，未归属为 null）。
     */
    private static AlarmEvent convertToAlarmEvent(OfflineAlarmEvent event) {
        String eventId = UUID.randomUUID().toString();
        AlarmEvent.EventType eventType = AlarmEvent.parseEventType(event.eventType);
        AlarmEvent.Severity severity = AlarmEvent.Severity.fromString(event.severity);

        AlarmEvent alarmEvent = new AlarmEvent(
                eventId,
                event.deviceId,
                event.deviceName,
                eventType,
                severity,
                event.description,
                event.lat,
                event.lon,
                event.alt,
                event.timestampMs,
                false);
        alarmEvent.setTenantId(event.tenantId);
        return alarmEvent;
    }

    /**
     * 离线报警事件数据类。
     * <p>
     * 包含安防设备在断网期间产生的报警信息，网络恢复后批量上传。
     */
    public static class OfflineAlarmEvent {
        /** 设备 ID。 */
        private final String deviceId;
        /** 设备名称。 */
        private final String deviceName;
        /** 事件类型（MOTION/INTRUSION/FIRE/DOOR/CUSTOM）。 */
        private final String eventType;
        /** 严重程度（INFO/WARN/CRITICAL）。 */
        private final String severity;
        /** 事件描述。 */
        private final String description;
        /** 纬度（WGS84，度）。 */
        private final double lat;
        /** 经度（WGS84，度）。 */
        private final double lon;
        /** 海拔（米）。 */
        private final double alt;
        /** 触发时间戳（毫秒）。 */
        private final long timestampMs;
        /** 缓存时间戳（毫秒）。 */
        private final long cachedAtMs;
        /** 归属租户（2026-12-28 决策 7B：上传调用者租户；null 表示未归属，仅全局域可见）。 */
        private final Integer tenantId;

        public OfflineAlarmEvent(String deviceId, String deviceName, String eventType,
                                 String severity, String description,
                                 double lat, double lon, double alt,
                                 long timestampMs, long cachedAtMs) {
            this(deviceId, deviceName, eventType, severity, description,
                    lat, lon, alt, timestampMs, cachedAtMs, null);
        }

        public OfflineAlarmEvent(String deviceId, String deviceName, String eventType,
                                 String severity, String description,
                                 double lat, double lon, double alt,
                                 long timestampMs, long cachedAtMs, Integer tenantId) {
            this.deviceId = deviceId;
            this.deviceName = deviceName;
            this.eventType = eventType;
            this.severity = severity;
            this.description = description;
            this.lat = lat;
            this.lon = lon;
            this.alt = alt;
            this.timestampMs = timestampMs;
            this.cachedAtMs = cachedAtMs;
            this.tenantId = tenantId;
        }

        public String getDeviceId() {
            return deviceId;
        }

        public String getDeviceName() {
            return deviceName;
        }

        public String getEventType() {
            return eventType;
        }

        public String getSeverity() {
            return severity;
        }

        public String getDescription() {
            return description;
        }

        public double getLat() {
            return lat;
        }

        public double getLon() {
            return lon;
        }

        public double getAlt() {
            return alt;
        }

        public long getTimestampMs() {
            return timestampMs;
        }

        public long getCachedAtMs() {
            return cachedAtMs;
        }

        public Integer getTenantId() {
            return tenantId;
        }

        @Override
        public String toString() {
            return "OfflineAlarmEvent{deviceId=" + deviceId
                    + ", eventType=" + eventType
                    + ", severity=" + severity
                    + ", timestampMs=" + timestampMs + '}';
        }
    }
}
