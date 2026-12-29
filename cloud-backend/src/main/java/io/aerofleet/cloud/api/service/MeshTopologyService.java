package io.aerofleet.cloud.api.service;

import io.aerofleet.cloud.api.dto.MeshNodeSnapshot;
import io.aerofleet.cloud.api.dto.MeshNodeSnapshot.NeighborDto;
import io.aerofleet.cloud.gateway.DeviceRegistry;
import io.aerofleet.cloud.gateway.MavlinkMessageEvent;
import io.aerofleet.cloud.security.TenantVisibilityGuard;
import io.aerofleet.mavlink.messages.MeshNeighborTableMsg;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.util.ArrayList;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Mesh 拓扑快照存储服务（M5 应急 mesh，FR-27/28/29）。
 * <p>
 * 接收各节点上报的 {@link MeshNeighborTableMsg}，维护全局拓扑快照，
 * 提供只读查询与变化检测（供 REST + WebSocket 推送用）。
 * <p>
 * 内部 {@link ConcurrentHashMap}，线程安全。version 递增标记拓扑变化。
 */
@Service
public class MeshTopologyService {

    private static final Logger log = LoggerFactory.getLogger(MeshTopologyService.class);

    /** 节点拓扑快照：sysid → snapshot。 */
    private final ConcurrentHashMap<Integer, MeshNodeSnapshot> nodeSnapshots = new ConcurrentHashMap<>();
    /** 上一轮快照（变化检测用）。 */
    private final ConcurrentHashMap<Integer, MeshNodeSnapshot> lastSnapshots = new ConcurrentHashMap<>();
    /** 拓扑版本号（每次变化递增）。 */
    private final AtomicLong version = new AtomicLong(0);

    /**
     * 设备注册表：机队级读面按调用者可见性过滤（口径-6，2026-12-28 PR-D）。
     * 单测/无 Spring 场景可传 null——全局域不受影响；租户域下无注册表一律不可见（fail-closed，
     * 与 {@code RidStateManager} 同口径）。
     */
    private final DeviceRegistry registry;

    /** 无注册表构造（仅全局域可见全量；租户域读面为空）。 */
    public MeshTopologyService() {
        this(null);
    }

    @Autowired
    public MeshTopologyService(DeviceRegistry registry) {
        this.registry = registry;
    }

    /**
     * 接收邻居表上报（由 TelemetryIngestService 调用）。
     *
     * @param sysid 上报节点 sysid
     * @param msg   MeshNeighborTableMsg
     */
    public void onNeighborTable(int sysid, MeshNeighborTableMsg msg) {
        List<NeighborDto> neighbors = new ArrayList<>(msg.neighbors.size());
        for (MeshNeighborTableMsg.NeighborInfo info : msg.neighbors) {
            String quality = qualityName(info.linkQualityOrdinal());
            neighbors.add(new NeighborDto(info.sysid(), info.rssiDbm(), quality));
        }
        MeshNodeSnapshot snapshot = new MeshNodeSnapshot(sysid, System.currentTimeMillis(), neighbors);
        nodeSnapshots.put(sysid, snapshot);
        version.incrementAndGet();
        log.debug("mesh snapshot updated: sysid={} neighbors={}", sysid, neighbors.size());
    }

    /** 获取单节点快照；不存在或对调用者不可见返回 null（租户域邻居列表也只保留可见节点）。 */
    public MeshNodeSnapshot getSnapshot(int sysid) {
        MeshNodeSnapshot snapshot = nodeSnapshots.get(sysid);
        if (snapshot == null || !TenantVisibilityGuard.isVisible(registry, sysid)) {
            return null;
        }
        return filterVisibleNeighbors(snapshot);
    }

    /** 邻居列表按调用者可见性过滤（getSnapshot / getAllSnapshots 共用，避免全量读面漏过滤）。 */
    private MeshNodeSnapshot filterVisibleNeighbors(MeshNodeSnapshot snapshot) {
        List<NeighborDto> visibleNeighbors = new ArrayList<>(snapshot.neighbors.size());
        for (NeighborDto n : snapshot.neighbors) {
            if (TenantVisibilityGuard.isVisible(registry, n.sysid())) {
                visibleNeighbors.add(n);
            }
        }
        return new MeshNodeSnapshot(snapshot.sysid, snapshot.lastUpdateMs, visibleNeighbors);
    }

    /** 获取调用者可见的所有节点快照（按 sysid 排序；口径-6：租户域只见自己可见设备）。 */
    public Map<Integer, MeshNodeSnapshot> getAllSnapshots() {
        Map<Integer, MeshNodeSnapshot> visible = new TreeMap<>();
        for (Map.Entry<Integer, MeshNodeSnapshot> e : nodeSnapshots.entrySet()) {
            if (TenantVisibilityGuard.isVisible(registry, e.getKey())) {
                visible.put(e.getKey(), filterVisibleNeighbors(e.getValue()));
            }
        }
        return visible;
    }

    /** 当前拓扑版本号。 */
    public long currentVersion() {
        return version.get();
    }

    // =====================================================================
    // @EventListener：监听 MavlinkMessageEvent 自行处理 mesh 消息
    // =====================================================================

    @EventListener(condition = "#event.msgId == T(io.aerofleet.mavlink.messages.MeshNeighborTableMsg).ID")
    public void onNeighborTableEvent(MavlinkMessageEvent event) {
        onNeighborTable(event.getSysid(), (MeshNeighborTableMsg) event.getMessage());
    }

    /**
     * 检测拓扑变化（供 WebSocket 推送用）。
     * <p>
     * 比较当前快照与上一轮快照，返回变化事件列表：
     * NODE_JOINED / NODE_LEFT / LINK_UP / LINK_DOWN / ROUTE_CHANGED。
     * <p>
     * P1-fix(Major 10): 使用 offlineThreshold 判定节点离线。
     * 若 {@code now - lastUpdateMs > offlineThreshold} 则生成 NODE_LEFT 事件并从 nodeSnapshots 移除。
     *
     * @return 变化事件列表（可能为空）
     */
    public List<MeshTopologyEvent> detectChanges() {
        List<MeshTopologyEvent> events = new ArrayList<>();
        long now = System.currentTimeMillis();
        // 节点离线判定：6s 未上报视为离线
        long offlineThreshold = 6_000;

        // P1-fix(Major 10): 先检测超时离线节点，生成 NODE_LEFT 并从 nodeSnapshots 移除
        List<Integer> offlineSysids = new ArrayList<>();
        for (MeshNodeSnapshot snap : nodeSnapshots.values()) {
            if (now - snap.lastUpdateMs > offlineThreshold) {
                offlineSysids.add(snap.sysid);
            }
        }
        for (int sysid : offlineSysids) {
            nodeSnapshots.remove(sysid);
            events.add(new MeshTopologyEvent(EventType.NODE_LEFT, sysid, 0, now));
            log.info("mesh node offline (timeout {}ms): sysid={}", offlineThreshold, sysid);
        }

        // 检测 NODE_JOINED / LINK_UP / LINK_DOWN / ROUTE_CHANGED
        for (MeshNodeSnapshot current : nodeSnapshots.values()) {
            MeshNodeSnapshot previous = lastSnapshots.get(current.sysid);
            if (previous == null) {
                events.add(new MeshTopologyEvent(EventType.NODE_JOINED, current.sysid, 0, now));
                for (NeighborDto n : current.neighbors) {
                    events.add(new MeshTopologyEvent(EventType.LINK_UP, current.sysid, n.sysid(), now));
                }
            } else {
                // 比较邻居变化
                for (NeighborDto n : current.neighbors) {
                    if (previous.neighbors.stream().noneMatch(p -> p.sysid() == n.sysid())) {
                        events.add(new MeshTopologyEvent(EventType.LINK_UP, current.sysid, n.sysid(), now));
                    }
                }
                for (NeighborDto p : previous.neighbors) {
                    if (current.neighbors.stream().noneMatch(c -> c.sysid() == p.sysid())) {
                        events.add(new MeshTopologyEvent(EventType.LINK_DOWN, current.sysid, p.sysid(), now));
                    }
                }
            }
        }

        // 检测 NODE_LEFT（上一轮有但当前没有的节点，含刚被超时移除的）
        for (Integer sysid : lastSnapshots.keySet()) {
            if (!nodeSnapshots.containsKey(sysid)) {
                // 避免对已因超时生成过 NODE_LEFT 的节点重复添加
                boolean alreadyOffline = events.stream()
                        .anyMatch(e -> e.type() == EventType.NODE_LEFT && e.fromSysid() == sysid);
                if (!alreadyOffline) {
                    events.add(new MeshTopologyEvent(EventType.NODE_LEFT, sysid, 0, now));
                }
            }
        }

        // 更新 lastSnapshots 为当前快照
        lastSnapshots.clear();
        lastSnapshots.putAll(nodeSnapshots);

        return events;
    }

    /**
     * 获取调用者可见的所有链路（A-B 与 B-A 合并后的无向边）。
     * <p>口径-6（2026-12-28 PR-D）：只保留两端都对调用者可见的链路——任一端不可见的链路不入结果。</p>
     */
    public List<MeshNodeSnapshot.LinkDto> getAllLinks() {
        List<MeshNodeSnapshot.LinkDto> links = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (MeshNodeSnapshot snapshot : nodeSnapshots.values()) {
            if (!TenantVisibilityGuard.isVisible(registry, snapshot.sysid)) {
                continue;
            }
            for (NeighborDto n : snapshot.neighbors) {
                if (!TenantVisibilityGuard.isVisible(registry, n.sysid())) {
                    continue;
                }
                int a = Math.min(snapshot.sysid, n.sysid());
                int b = Math.max(snapshot.sysid, n.sysid());
                String key = a + "-" + b;
                if (seen.add(key)) {
                    links.add(new MeshNodeSnapshot.LinkDto(a, b, n.rssiDbm(), n.quality()));
                }
            }
        }
        return links;
    }

    /** 派生路由读模型 TTL（ms）：云端派生路由表的有效期。 */
    private static final long DERIVED_ROUTE_TTL_MS = 60_000L;

    /**
     * 由聚合拓扑派生单节点路由表（FR-28 云端派生读模型）。
     * <p>
     * 在全网无向图（节点=已上报拓扑的 sysid，边=邻居关系）上以
     * {@code sourceSysid} 为源跑 Dijkstra，得到到各可达节点的最短路径。
     * <p>
     * <b>语义</b>：这是云端按聚合拓扑算出的最短路，是<b>派生读模型</b>，
     * 而非节点字面 AODV-lite 路由状态——drone 侧按需建路的实际路由表通过
     * 邻居表间接反映在聚合拓扑里。边权镜像 drone 侧综合度量的跳数+信号项：
     * {@code cost = 1 + (-RSSI) × 0.5}（信号越好成本越低；省略云端不可知
     * 的端到端时延项）。
     *
     * @param sourceSysid 源节点 sysid
     * @return 到各可达目标（不含源自身）的路由项，按 targetSysId 升序；
     *         源未上报拓扑或不可达任何节点时返回空列表
     */
    public List<MeshNodeSnapshot.RouteEntryDto> deriveRoutes(int sourceSysid) {
        return deriveRoutes(sourceSysid, System.currentTimeMillis());
    }

    /** 测试友好重载：显式传入派生时间戳。 */
    List<MeshNodeSnapshot.RouteEntryDto> deriveRoutes(int sourceSysid, long nowMs) {
        Map<Integer, List<LinkCost>> graph = buildGraph();
        if (!graph.containsKey(sourceSysid)) {
            return List.of();
        }
        Map<Integer, Double> dist = new HashMap<>();
        Map<Integer, Integer> prev = new HashMap<>();
        Map<Integer, Integer> hops = new HashMap<>();
        dist.put(sourceSysid, 0.0);
        hops.put(sourceSysid, 0);
        PriorityQueue<NodeDist> pq = new PriorityQueue<>(Comparator.comparingDouble(nd -> nd.dist));
        pq.offer(new NodeDist(sourceSysid, 0.0));
        while (!pq.isEmpty()) {
            NodeDist cur = pq.poll();
            int u = cur.node;
            if (cur.dist > dist.getOrDefault(u, Double.MAX_VALUE)) {
                continue;
            }
            for (LinkCost e : graph.getOrDefault(u, List.of())) {
                double nd = dist.get(u) + e.cost;
                if (nd < dist.getOrDefault(e.to, Double.MAX_VALUE)) {
                    dist.put(e.to, nd);
                    prev.put(e.to, u);
                    hops.put(e.to, hops.get(u) + 1);
                    pq.offer(new NodeDist(e.to, nd));
                }
            }
        }
        List<MeshNodeSnapshot.RouteEntryDto> result = new ArrayList<>();
        for (int target : dist.keySet()) {
            if (target == sourceSysid) {
                continue;
            }
            result.add(new MeshNodeSnapshot.RouteEntryDto(
                    target, firstHop(prev, sourceSysid, target),
                    hops.get(target), dist.get(target),
                    true, nowMs + DERIVED_ROUTE_TTL_MS));
        }
        result.sort(Comparator.comparingInt(MeshNodeSnapshot.RouteEntryDto::targetSysId));
        return result;
    }

    /** 无向图：节点 → 邻接边（含两个方向）。口径-6：只纳入调用者可见的节点与邻接边。 */
    private Map<Integer, List<LinkCost>> buildGraph() {
        Map<Integer, List<LinkCost>> graph = new HashMap<>();
        for (MeshNodeSnapshot snap : nodeSnapshots.values()) {
            if (!TenantVisibilityGuard.isVisible(registry, snap.sysid)) {
                continue;
            }
            for (NeighborDto n : snap.neighbors) {
                if (!TenantVisibilityGuard.isVisible(registry, n.sysid())) {
                    continue;
                }
                double cost = linkCost(n.rssiDbm());
                graph.computeIfAbsent(snap.sysid, k -> new ArrayList<>())
                        .add(new LinkCost(n.sysid(), cost));
                graph.computeIfAbsent(n.sysid(), k -> new ArrayList<>())
                        .add(new LinkCost(snap.sysid, cost));
            }
        }
        return graph;
    }

    /** 链路成本：信号越好（RSSI 越接近 0）成本越低。 */
    private static double linkCost(int rssiDbm) {
        double rssi = Math.max(-100, Math.min(0, rssiDbm));
        return 1.0 + (-rssi) * 0.5;
    }

    /** 从 target 沿 prev 回溯到 source 的第一跳。 */
    private static int firstHop(Map<Integer, Integer> prev, int source, int target) {
        int cur = target;
        Integer p = prev.get(cur);
        while (p != null && p != source) {
            cur = p;
            p = prev.get(cur);
        }
        return cur;
    }

    /** Dijkstra 优先队列元素。 */
    private record NodeDist(int node, double dist) {}

    /** 无向边。 */
    private record LinkCost(int to, double cost) {}

    /** 链路质量序数 → 名称。 */
    private static String qualityName(int ordinal) {
        return switch (ordinal) {
            case 0 -> "EXCELLENT";
            case 1 -> "GOOD";
            case 2 -> "FAIR";
            default -> "POOR";
        };
    }

    /** 拓扑事件类型枚举。 */
    public enum EventType {
        NODE_JOINED, NODE_LEFT, LINK_UP, LINK_DOWN, ROUTE_CHANGED
    }

    /** 拓扑事件。 */
    public record MeshTopologyEvent(EventType type, int fromSysid, int toSysid, long timestamp) {}
}
