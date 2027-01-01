package io.aerofleet.cloud.api.pusher;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.aerofleet.cloud.api.ws.TelemetryWebSocketHandler;
import io.aerofleet.cloud.gateway.DeviceRegistry;
import io.aerofleet.cloud.security.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 灾害通信 WebSocket 推送（P2 灾害应急通讯组网扩展）。
 * <p>
 * 由 {@link io.aerofleet.cloud.api.service.DisasterCommService} 在状态变更时主动调用。
 * 灾害模式状态（mode / triggerReason / affectedNodes 等标量）按公共基础设施通道广播；
 * 分簇拓扑与 QoS 队列含无人机 sysid ⇒ 按租户域逐份渲染投递（口径-6，2026-12-29 PR-E）：
 * 簇头不可见整簇隐藏、成员逐个过滤；QoS 队列两端都可见才出现（targetSysid=0 是广播哨兵，不算设备）。
 * <p>2027-01-02（复核 Low 项）：租户域过滤后一条可见内容都没有时渲染器返回 {@code null} 不发帧
 * （否则「空分簇 / 空 QoS 帧」的有无与节奏本身就是其他租户活动的侧信道）；全局域行为不变。
 * <p>
 * 推送帧类型：
 * <pre>
 * {"type":"disaster-status",  "status":{...}, "timestamp":T}
 * {"type":"disaster-cluster", "topology":{...}, "timestamp":T}
 * {"type":"disaster-qos",     "qos":{...}, "timestamp":T}
 * </pre>
 * 连接数为 0 或 handler 为 null（测试场景）时降级为日志输出。
 */
@Component
public class DisasterCommPusher {

    private static final Logger log = LoggerFactory.getLogger(DisasterCommPusher.class);

    private final TelemetryWebSocketHandler handler;
    private final ObjectMapper mapper;
    /** 设备归属解析（逐租户域出帧用；null=单测姿势——租户域 fail-closed、全局域照常）。 */
    private final DeviceRegistry registry;

    @Autowired
    public DisasterCommPusher(TelemetryWebSocketHandler handler, ObjectMapper mapper,
                              DeviceRegistry registry) {
        this.handler = handler;
        this.mapper = mapper;
        this.registry = registry;
    }

    /** 兼容构造（单测）：无注册表 ⇒ 租户域无可见设备（fail-closed），全局域照常。 */
    public DisasterCommPusher(TelemetryWebSocketHandler handler, ObjectMapper mapper) {
        this(handler, mapper, null);
    }

    /** 推送灾害模式状态变更（标量聚合，无设备归属信息 → 公共基础设施通道）。 */
    public void pushDisasterStatus(Map<String, Object> status) {
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("type", "disaster-status");
        frame.put("status", status);
        frame.put("timestamp", System.currentTimeMillis());
        broadcast(frame);
    }

    /** 推送分簇拓扑更新（按租户域逐份渲染：簇头不可见整簇隐藏 + 成员逐个过滤）。 */
    public void pushClusterTopology(Map<String, Object> topology) {
        if (handler == null || handler.connectionCount() == 0) {
            log.debug("disaster push (no ws clients): type=disaster-cluster");
            return;
        }
        handler.broadcastByTenantScope(scope -> {
            try {
                Map<String, Object> filtered = filterClusterTopology(scope, topology);
                if (scope != null && ((List<?>) filtered.get("clusters")).isEmpty()) {
                    // 租户域没有可见簇：本域可见态势未变，不发空帧
                    return null;
                }
                Map<String, Object> frame = new LinkedHashMap<>();
                frame.put("type", "disaster-cluster");
                frame.put("topology", filtered);
                frame.put("timestamp", System.currentTimeMillis());
                return mapper.writeValueAsString(frame);
            } catch (Exception e) {
                log.warn("disaster cluster push failed (scope={}): {}", scope, e.getMessage());
                return null;
            }
        });
    }

    /** 推送 QoS 优先级队列状态（按租户域逐份渲染：两端都可见才出现）。 */
    public void pushQoSStatus(Map<String, Object> qosStatus) {
        if (handler == null || handler.connectionCount() == 0) {
            log.debug("disaster push (no ws clients): type=disaster-qos");
            return;
        }
        handler.broadcastByTenantScope(scope -> {
            try {
                Map<String, Object> filtered = filterQoSStatus(scope, qosStatus);
                if (scope != null && ((List<?>) filtered.get("queues")).isEmpty()) {
                    // 租户域没有可见 QoS 队列：本域可见态势未变，不发空帧
                    return null;
                }
                Map<String, Object> frame = new LinkedHashMap<>();
                frame.put("type", "disaster-qos");
                frame.put("qos", filtered);
                frame.put("timestamp", System.currentTimeMillis());
                return mapper.writeValueAsString(frame);
            } catch (Exception e) {
                log.warn("disaster qos push failed (scope={}): {}", scope, e.getMessage());
                return null;
            }
        });
    }

    /** 广播帧；无连接或无 handler 时降级为日志。 */
    private void broadcast(Map<String, Object> frame) {
        if (handler == null || handler.connectionCount() == 0) {
            log.debug("disaster push (no ws clients): type={}", frame.get("type"));
            return;
        }
        try {
            // 仅灾害模式状态（标量聚合：mode/triggerReason/affectedNodes/recoveryRate，无设备/任务归属信息）
            // 可走公共基础设施通道；含 sysid 的分簇/QoS 帧走 broadcastByTenantScope 逐域渲染。
            handler.broadcastPublicInfra(mapper.writeValueAsString(frame));
        } catch (Exception e) {
            log.warn("disaster push failed: type={}: {}", frame.get("type"), e.getMessage());
        }
    }

    /** 按租户域过滤分簇拓扑（簇头不可见整簇隐藏；成员逐个过滤；计数同步）。 */
    private Map<String, Object> filterClusterTopology(Integer scope, Map<String, Object> topology) {
        List<Map<String, Object>> clusters = new ArrayList<>();
        Object raw = topology == null ? null : topology.get("clusters");
        if (raw instanceof List<?> list) {
            for (Object o : list) {
                if (!(o instanceof Map<?, ?> c)) {
                    continue;
                }
                Object head = c.get("clusterHead");
                if (!(head instanceof Number hn) || !visible(scope, hn.intValue())) {
                    continue;
                }
                Map<String, Object> copy = new LinkedHashMap<>();
                for (Map.Entry<?, ?> e : c.entrySet()) {
                    copy.put(String.valueOf(e.getKey()), e.getValue());
                }
                List<Integer> members = new ArrayList<>();
                Object rawMembers = c.get("members");
                if (rawMembers instanceof List<?> ml) {
                    for (Object m : ml) {
                        if (m instanceof Number mn && visible(scope, mn.intValue())) {
                            members.add(mn.intValue());
                        }
                    }
                }
                copy.put("members", members);
                copy.put("memberCount", members.size());
                clusters.add(copy);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("clusterCount", clusters.size());
        out.put("clusters", clusters);
        return out;
    }

    /** 按租户域过滤 QoS 队列（source/target 两端都可见才保留；target=0 为广播哨兵不算设备）。 */
    private Map<String, Object> filterQoSStatus(Integer scope, Map<String, Object> qosStatus) {
        List<Map<String, Object>> queues = new ArrayList<>();
        Object raw = qosStatus == null ? null : qosStatus.get("queues");
        if (raw instanceof List<?> list) {
            for (Object o : list) {
                if (!(o instanceof Map<?, ?> q)) {
                    continue;
                }
                Object src = q.get("sourceSysid");
                Object tgt = q.get("targetSysid");
                if (!(src instanceof Number sn) || !(tgt instanceof Number tn)) {
                    continue;
                }
                if (!visible(scope, sn.intValue()) || !visible(scope, tn.intValue())) {
                    continue;
                }
                Map<String, Object> copy = new LinkedHashMap<>();
                for (Map.Entry<?, ?> e : q.entrySet()) {
                    copy.put(String.valueOf(e.getKey()), e.getValue());
                }
                queues.add(copy);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("queueCount", queues.size());
        out.put("queues", queues);
        return out;
    }

    /** 设备在该租户域是否可见（null=全局域全可见；租户域取 DeviceRegistry 归属；无注册表 fail-closed）。 */
    private boolean visible(Integer scope, int sysid) {
        if (scope == null) {
            return true;
        }
        if (TenantContext.NO_ACCESS.equals(scope)) {
            return false;
        }
        if (sysid == 0) {
            return true; // QoS targetSysid=0 是广播哨兵，不是设备
        }
        return registry != null && registry.isVisibleToScope(scope, sysid);
    }
}
