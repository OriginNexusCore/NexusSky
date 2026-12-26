package io.aerofleet.cloud.api.service;

import io.aerofleet.cloud.api.dto.MeshNodeSnapshot;
import io.aerofleet.orch.MeshIntegration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * M9 编排引擎 mesh 端口（部署台账 + 连通性派生）。
 * <p>
 * {@code addNode/removeNode} 维护引擎部署的 mesh 节点登记表（droneId → 部署坐标）；
 * {@code isReachable/getHopCount} 在<b>合并图</b>上做 BFS：
 * <ul>
 *   <li><b>遥测边</b>：{@link MeshTopologyService} 聚合的邻居表（节点字面上报，
 *       真实链路质量）；</li>
 *   <li><b>几何边</b>：部署台账内两节点距离 ≤ oneHopRangeM（引擎
 *       {@code OrchestrationConfig.meshOneHopRangeM} 同值，默认 2000 m）视为一跳。</li>
 * </ul>
 * 注意：mesh 真实组网由机载自主完成（M5 里程碑无云端组网指令消息），
 * 本端口是部署台账 + 云端派生读模型，不向无人机下发组网命令。
 */
@Component
public class CloudMeshIntegration implements MeshIntegration {

    private static final Logger log = LoggerFactory.getLogger(CloudMeshIntegration.class);

    /** 引擎 OrchestrationConfig.meshOneHopRangeM 的同值常量（几何边判定用）。 */
    static final double DEFAULT_ONE_HOP_RANGE_M = 2000.0;

    /** 部署台账：droneId → [lat, lon]。 */
    private final ConcurrentHashMap<Integer, double[]> deployedNodes = new ConcurrentHashMap<>();
    /** 遥测拓扑（只读）。 */
    private final MeshTopologyService topology;
    /** 一跳距离（米）。 */
    private final double oneHopRangeM;

    @org.springframework.beans.factory.annotation.Autowired
    public CloudMeshIntegration(MeshTopologyService topology) {
        this(topology, DEFAULT_ONE_HOP_RANGE_M);
    }

    CloudMeshIntegration(MeshTopologyService topology, double oneHopRangeM) {
        this.topology = topology;
        this.oneHopRangeM = oneHopRangeM;
    }

    @Override
    public void addNode(int droneId, double lat, double lon) {
        deployedNodes.put(droneId, new double[]{lat, lon});
        log.info("mesh node deployed: droneId={} lat={} lon={}", droneId, lat, lon);
    }

    @Override
    public void removeNode(int droneId) {
        if (deployedNodes.remove(droneId) != null) {
            log.info("mesh node removed: droneId={}", droneId);
        }
    }

    /** 当前部署台账规模（测试/诊断用）。 */
    public int deployedCount() {
        return deployedNodes.size();
    }

    @Override
    public boolean isReachable(int fromId, int toId) {
        return getHopCount(fromId, toId) >= 0;
    }

    @Override
    public int getHopCount(int fromId, int toId) {
        if (fromId == toId) {
            return 0;
        }
        Map<Integer, Set<Integer>> graph = combinedGraph();
        if (!graph.containsKey(fromId)) {
            return -1;
        }
        // BFS 最短跳数
        ArrayDeque<Integer> queue = new ArrayDeque<>();
        Set<Integer> visited = new HashSet<>();
        Map<Integer, Integer> hops = new HashMap<>();
        queue.offer(fromId);
        visited.add(fromId);
        hops.put(fromId, 0);
        while (!queue.isEmpty()) {
            int cur = queue.poll();
            for (int next : graph.getOrDefault(cur, Set.of())) {
                if (next == toId) {
                    return hops.get(cur) + 1;
                }
                if (visited.add(next)) {
                    hops.put(next, hops.get(cur) + 1);
                    queue.offer(next);
                }
            }
        }
        return -1;
    }

    /** 合并图：遥测邻居边 + 部署台账几何边（无向）。 */
    private Map<Integer, Set<Integer>> combinedGraph() {
        Map<Integer, Set<Integer>> graph = new HashMap<>();
        // 遥测边
        for (MeshNodeSnapshot snap : topology.getAllSnapshots().values()) {
            for (MeshNodeSnapshot.NeighborDto n : snap.neighbors) {
                graph.computeIfAbsent(snap.sysid, k -> new HashSet<>()).add(n.sysid());
                graph.computeIfAbsent(n.sysid(), k -> new HashSet<>()).add(snap.sysid);
            }
        }
        // 部署台账几何边（一跳范围内）
        List<Map.Entry<Integer, double[]>> entries =
                new java.util.ArrayList<>(deployedNodes.entrySet());
        for (int i = 0; i < entries.size(); i++) {
            for (int j = i + 1; j < entries.size(); j++) {
                double[] a = entries.get(i).getValue();
                double[] b = entries.get(j).getValue();
                if (distanceM(a[0], a[1], b[0], b[1]) <= oneHopRangeM) {
                    int ia = entries.get(i).getKey();
                    int ib = entries.get(j).getKey();
                    graph.computeIfAbsent(ia, k -> new HashSet<>()).add(ib);
                    graph.computeIfAbsent(ib, k -> new HashSet<>()).add(ia);
                }
            }
        }
        return graph;
    }

    private static double distanceM(double lat1, double lon1, double lat2, double lon2) {
        double rad = Math.PI / 180.0;
        double dLat = (lat2 - lat1) * rad;
        double dLon = (lon2 - lon1) * rad;
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(lat1 * rad) * Math.cos(lat2 * rad)
                * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return 2 * 6_371_000.0 * Math.asin(Math.min(1.0, Math.sqrt(a)));
    }
}
