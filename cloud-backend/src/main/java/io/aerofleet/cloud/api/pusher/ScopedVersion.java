package io.aerofleet.cloud.api.pusher;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/**
 * 租户域帧版本号追踪（2027-01-02：收口独立复核 Low 遗留「全局版本侧信道」）。
 * <p>
 * 背景：{@code MeshTopologyPusher} / {@code CellTowerPusher} / {@code SatLinkPusher} 曾把服务的
 * 全局 {@code version} 计数器直接写进每个租户域的推送帧。全局计数器在<b>任何</b>租户的设备变化、
 * 路由决策变化时都会递增，于是租户会话只要盯着别人帧里的 {@code version} 就能观测到其他租户的
 * 活动节奏（以及发生了多少次变化）。租户域帧的版本号必须只由<b>本域可见内容</b>决定。
 * <p>
 * 口径：每个租户域独立维护「可见内容指纹 → 域内版本号」：内容指纹变化才 +1，指纹不变返回原版本号；
 * 需要「内容未变就不发包」的调用方用 {@link #versionIfChanged(int, long)}（返回 null 表示跳过本帧）。
 * 全局域（scope == null）不经过本类，仍用服务自身的全局版本号（全局会话本来就可见全量）。
 * <p>
 * 线程安全：synchronized 方法；推送虽通常跑在单调度线程，但渲染器由
 * {@code TelemetryWebSocketHandler#broadcastByTenantScope} 在调用线程执行，保留互斥更稳妥。
 */
final class ScopedVersion {

    /** 租户域 → 当前域内版本号（从 1 起，仅本域可见变化时递增）。 */
    private final Map<Integer, Long> versions = new HashMap<>();

    /** 租户域 → 上次记录的可见内容指纹。 */
    private final Map<Integer, Long> fingerprints = new HashMap<>();

    /**
     * 记录某租户域的可见内容指纹并返回域内版本号。
     * <p>指纹变化 → 版本号 +1；指纹未变 → 返回上次版本号（不推进）。</p>
     */
    synchronized long versionFor(int tenantScope, long fingerprint) {
        Long last = fingerprints.get(tenantScope);
        if (last != null && last.longValue() == fingerprint) {
            return versions.get(tenantScope);
        }
        long next = versions.getOrDefault(tenantScope, 0L) + 1L;
        fingerprints.put(tenantScope, fingerprint);
        versions.put(tenantScope, next);
        return next;
    }

    /**
     * 同 {@link #versionFor(int, long)}，但指纹未变时返回 {@code null}
     * （调用方据此不发帧：可见内容没变，就没有理由让本域会话收到一帧）。
     */
    synchronized Long versionIfChanged(int tenantScope, long fingerprint) {
        Long last = fingerprints.get(tenantScope);
        if (last != null && last.longValue() == fingerprint) {
            return null;
        }
        long next = versions.getOrDefault(tenantScope, 0L) + 1L;
        fingerprints.put(tenantScope, fingerprint);
        versions.put(tenantScope, next);
        return next;
    }

    /**
     * 内容指纹：对规范化后的 JSON 文本做 FNV-1a 64bit 哈希。
     * <p>为什么不用 {@link String#hashCode()}：32 位哈希在高频帧上碰撞概率不可忽略，
     * 一旦碰撞就会把「可见内容变了」误判为「没变」而漏发帧。</p>
     */
    static long fingerprint(String canonicalJson) {
        long hash = 0xcbf29ce484222325L;
        for (byte b : canonicalJson.getBytes(StandardCharsets.UTF_8)) {
            hash ^= (b & 0xff);
            hash *= 0x100000001b3L;
        }
        return hash;
    }
}
