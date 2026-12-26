package io.aerofleet.cloud.api.controller;

import io.aerofleet.cloud.api.dto.MeshNodeSnapshot;
import io.aerofleet.cloud.api.dto.MeshNodeSnapshot.LinkDto;
import io.aerofleet.cloud.api.dto.MeshNodeSnapshot.NeighborDto;
import io.aerofleet.cloud.api.service.MeshPayloadService;
import io.aerofleet.cloud.api.service.MeshTopologyService;
import io.aerofleet.mavlink.messages.MeshPayloadMsg;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import io.aerofleet.cloud.security.RequireRole;
import io.aerofleet.cloud.security.Role;
import io.aerofleet.cloud.security.TenantVisibilityGuard;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Mesh 拓扑 REST 端点（M5 应急 mesh，FR-28）。
 * <p>
 * 独立路径前缀 /api/v1/mesh/*，既有端点不受影响（DFX 4.5）。
 * <p>
 * 端点清单（全部只读 GET）：
 * <pre>
 * GET /api/v1/mesh/topology           获取全网拓扑
 * GET /api/v1/mesh/topology/{sysid}   获取单节点拓扑
 * GET /api/v1/mesh/routes/{sysid}     获取单节点路由表（云端派生最短路）
 * GET /api/v1/mesh/neighbors/{sysid}  获取单节点邻居表
 * GET /api/v1/mesh/links              获取所有链路及质量分级
 * POST /api/v1/mesh/payload           逐目的地发送业务载荷（MESH_PAYLOAD，需 OPERATOR）
 * </pre>
 */
@RestController
@RequestMapping("/api/v1/mesh")
@RequireRole(Role.OBSERVER)
public class MeshController {

    private final MeshTopologyService topologyService;
    private final MeshPayloadService payloadService;
    private final TenantVisibilityGuard visibilityGuard;

    /** 兼容旧单测构造（无 registry 的守卫：全局域恒可见，租户域恒不可见）。 */
    public MeshController(MeshTopologyService topologyService,
                          MeshPayloadService payloadService) {
        this(topologyService, payloadService, new TenantVisibilityGuard(null));
    }

    @Autowired
    public MeshController(MeshTopologyService topologyService,
                          MeshPayloadService payloadService,
                          TenantVisibilityGuard visibilityGuard) {
        this.topologyService = topologyService;
        this.payloadService = payloadService;
        this.visibilityGuard = visibilityGuard;
    }

    /**
     * 逐目的地发送业务载荷（MESH_PAYLOAD, msgId=30066）。
     * <p>
     * 每个目标节点一条独立帧，不广播；返回逐目标成功/失败，调用方据此知道哪一跳没发出。
     */
    @PostMapping("/payload")
    @RequireRole(Role.OPERATOR)
    public ResponseEntity<Map<String, Object>> sendPayload(@RequestBody PayloadRequest body) {
        if (body.targetSysids == null || body.targetSysids.isEmpty()) {
            return ResponseEntity.badRequest().body(
                    Map.of("error", "targetSysids must not be empty"));
        }
        if (new LinkedHashSet<>(body.targetSysids).size() != body.targetSysids.size()) {
            return ResponseEntity.badRequest().body(
                    Map.of("error", "targetSysids must not contain duplicates"));
        }
        for (int sysid : body.targetSysids) {
            if (sysid < 1 || sysid > 255) {
                return ResponseEntity.badRequest().body(
                        Map.of("error", "sysid must be in [1, 255]: " + sysid));
            }
        }
        // 2026-12-27 立项 H2：逐目标做租户可见性校验（严格口径；任一不可见即 404，不下发任何一帧）
        for (int sysid : body.targetSysids) {
            visibilityGuard.requireVisible(sysid);
        }
        if (body.payloadType < 0 || body.payloadType > 255) {
            return ResponseEntity.badRequest().body(
                    Map.of("error", "payloadType must be in [0, 255]"));
        }
        if (body.ttl < 0 || body.ttl > 255) {
            return ResponseEntity.badRequest().body(
                    Map.of("error", "ttl must be in [0, 255]"));
        }
        byte[] payload;
        try {
            payload = Base64.getDecoder().decode(body.payloadBase64 == null ? "" : body.payloadBase64);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(
                    Map.of("error", "payloadBase64 is not valid base64"));
        }
        if (payload.length > MeshPayloadMsg.MAX_PAYLOAD) {
            return ResponseEntity.badRequest().body(
                    Map.of("error", "payload exceeds 64 bytes: " + payload.length));
        }
        int ttl = body.ttl == 0 ? 3 : body.ttl;
        List<MeshPayloadService.SendResult> results =
                payloadService.sendToAll(body.targetSysids, body.payloadType, payload, ttl);
        List<Map<String, Object>> resultList = new ArrayList<>();
        int sent = 0;
        for (MeshPayloadService.SendResult r : results) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("sysid", r.sysid());
            item.put("ok", r.ok());
            if (r.error() != null) {
                item.put("error", r.error());
            } else {
                sent++;
            }
            resultList.add(item);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("requested", results.size());
        result.put("sent", sent);
        result.put("failed", results.size() - sent);
        result.put("results", resultList);
        return ResponseEntity.ok(result);
    }

    /** POST /payload 请求体。 */
    public static final class PayloadRequest {
        public List<Integer> targetSysids;
        public int payloadType;
        public String payloadBase64;
        public int ttl;
    }

    /** FR-28 获取全网拓扑（2026-12-23 D4：全网视图无租户过滤，收紧为仅 ADMIN）。 */
    @GetMapping("/topology")
    @RequireRole(Role.ADMIN)
    public ResponseEntity<Map<String, Object>> getTopology() {
        Map<Integer, MeshNodeSnapshot> snapshots = topologyService.getAllSnapshots();
        List<Map<String, Object>> nodes = new ArrayList<>();
        for (MeshNodeSnapshot s : snapshots.values()) {
            nodes.add(snapshotView(s));
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("version", topologyService.currentVersion());
        result.put("nodeCount", nodes.size());
        result.put("nodes", nodes);
        return ResponseEntity.ok(result);
    }

    /** FR-28 获取单节点拓扑；不存在返回 404。 */
    @GetMapping("/topology/{sysid}")
    public ResponseEntity<Map<String, Object>> getNodeTopology(@PathVariable("sysid") int sysid) {
        MeshNodeSnapshot s = topologyService.getSnapshot(sysid);
        if (s == null) {
            return ResponseEntity.status(404).body(
                    Map.of("error", "sysid " + sysid + " not found in mesh topology"));
        }
        return ResponseEntity.ok(snapshotView(s));
    }

    /** FR-28 获取单节点路由表（云端派生最短路，非节点字面 AODV 状态）。 */
    @GetMapping("/routes/{sysid}")
    public ResponseEntity<Map<String, Object>> getRoutes(@PathVariable("sysid") int sysid) {
        MeshNodeSnapshot s = topologyService.getSnapshot(sysid);
        if (s == null) {
            return ResponseEntity.status(404).body(
                    Map.of("error", "sysid " + sysid + " not found in mesh topology"));
        }
        List<MeshNodeSnapshot.RouteEntryDto> routes = topologyService.deriveRoutes(sysid);
        List<Map<String, Object>> routeList = new ArrayList<>();
        for (MeshNodeSnapshot.RouteEntryDto r : routes) {
            Map<String, Object> rv = new LinkedHashMap<>();
            rv.put("targetSysId", r.targetSysId());
            rv.put("nextHop", r.nextHop());
            rv.put("hopCount", r.hopCount());
            rv.put("metric", r.metric());
            rv.put("isPrimary", r.isPrimary());
            rv.put("expireAtMs", r.expireAtMs());
            routeList.add(rv);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("sysid", sysid);
        result.put("routeCount", routeList.size());
        result.put("routes", routeList);
        return ResponseEntity.ok(result);
    }

    /** FR-28 获取单节点邻居表；不存在返回 404。 */
    @GetMapping("/neighbors/{sysid}")
    public ResponseEntity<Map<String, Object>> getNeighbors(@PathVariable("sysid") int sysid) {
        MeshNodeSnapshot s = topologyService.getSnapshot(sysid);
        if (s == null) {
            return ResponseEntity.status(404).body(
                    Map.of("error", "sysid " + sysid + " not found in mesh topology"));
        }
        List<Map<String, Object>> neighborList = new ArrayList<>();
        for (NeighborDto n : s.neighbors) {
            Map<String, Object> nv = new LinkedHashMap<>();
            nv.put("sysid", n.sysid());
            nv.put("rssiDbm", n.rssiDbm());
            nv.put("quality", n.quality());
            neighborList.add(nv);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("sysid", sysid);
        result.put("neighborCount", neighborList.size());
        result.put("neighbors", neighborList);
        return ResponseEntity.ok(result);
    }

    /** FR-28 获取所有链路及质量分级（A-B 与 B-A 合并）。（2026-12-23 D4：全网视图仅 ADMIN） */
    @GetMapping("/links")
    @RequireRole(Role.ADMIN)
    public ResponseEntity<Map<String, Object>> getLinks() {
        List<LinkDto> links = topologyService.getAllLinks();
        List<Map<String, Object>> linkList = new ArrayList<>();
        for (LinkDto l : links) {
            Map<String, Object> lv = new LinkedHashMap<>();
            lv.put("from", l.from());
            lv.put("to", l.to());
            lv.put("rssiDbm", l.rssiDbm());
            lv.put("quality", l.quality());
            linkList.add(lv);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("linkCount", linkList.size());
        result.put("links", linkList);
        return ResponseEntity.ok(result);
    }

    /** 快照视图辅助。 */
    private Map<String, Object> snapshotView(MeshNodeSnapshot s) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("sysid", s.sysid);
        v.put("lastUpdateMs", s.lastUpdateMs);
        List<Map<String, Object>> neighborList = new ArrayList<>();
        for (NeighborDto n : s.neighbors) {
            Map<String, Object> nv = new LinkedHashMap<>();
            nv.put("sysid", n.sysid());
            nv.put("rssiDbm", n.rssiDbm());
            nv.put("quality", n.quality());
            neighborList.add(nv);
        }
        v.put("neighborCount", neighborList.size());
        v.put("neighbors", neighborList);
        return v;
    }
}