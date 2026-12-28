package io.aerofleet.cloud.api.ws;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import io.aerofleet.cloud.gateway.DeviceRegistry;
import io.aerofleet.cloud.gateway.MavlinkMessageEvent;
import io.aerofleet.cloud.security.JwtTokenProvider;
import io.aerofleet.cloud.security.StreamTokenService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Raw WebSocket endpoint /ws/telemetry (no SockJS). Sessions are kept in an
 * in-memory set; frames are delivered per tenant — see {@link #broadcastToTenant}
 * — so one tenant's GCS never receives another tenant's telemetry.
 * <p>
 * 认证：非开发模式下，handshake 时优先用 query parameter {@code streamToken}
 * （{@code POST /api/v1/auth/stream-token} 签发的 60s 单次用 opaque 令牌，与 SSE 同源，
 * 安全审计 F-10）认证；仍兼容 {@code Authorization: Bearer} header 与历史 query
 * {@code token}（长效 JWT，已弃用，新前端不再使用）。无效则拒绝连接。
 * 开发模式（{@code aerofleet.security.dev-mode=true}）跳过认证。
 * <p>
 * 连接数限制：单 IP 最大 {@code maxConnectionsPerIp} 条连接，
 * 单租户最大 {@code maxConnectionsPerTenant} 条连接，超限拒绝。
 * IP 取握手来源：默认 remote address，仅 {@code trustForwardedFor}
 * （{@code aerofleet.security.trust-forwarded-for=true}）时采用
 * {@code X-Forwarded-For} 首段——与 {@code AuthController.extractClientIp} /
 * {@code AuditInterceptor} 同一开关；握手头客户端可控，默认信任等于分桶可被随意换头绕过。
 */
public class TelemetryWebSocketHandler extends TextWebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(TelemetryWebSocketHandler.class);

    /** Session attribute key for stored client IP. */
    private static final String ATTR_CLIENT_IP = "clientIp";
    /** Session attribute key for stored tenant ID. */
    private static final String ATTR_TENANT_ID = "tenantId";
    /** Session attribute key for the consumed {@link StreamTokenService.Grant} (streamToken handshake). */
    private static final String ATTR_STREAM_GRANT = "streamTokenGrant";

    /** 分桶哨兵：条目 sysid 不属于机队设备（基站/卫星/地面中继等基础设施）。 */
    private static final Object PUBLIC_INFRA = new Object() {
        @Override
        public String toString() {
            return "PUBLIC_INFRA";
        }
    };

    /** 分桶哨兵：机队里的设备但尚未指派租户——只发给全局会话，不进任何租户界面。 */
    private static final Object UNASSIGNED = new Object() {
        @Override
        public String toString() {
            return "UNASSIGNED";
        }
    };

    private final Map<String, WebSocketSession> sessions = new ConcurrentHashMap<>();
    private final JwtTokenProvider jwtTokenProvider;
    private final StreamTokenService streamTokenService;
    private final DeviceRegistry registry;
    private final boolean devMode;
    private final boolean trustForwardedFor;
    private final int maxConnectionsPerIp;
    private final int maxConnectionsPerTenant;
    private final ObjectMapper objectMapper;

    /** IP → current connection count. */
    private final Map<String, Integer> ipConnectionCounts = new ConcurrentHashMap<>();
    /** Tenant ID → current connection count. */
    private final Map<Integer, Integer> tenantConnectionCounts = new ConcurrentHashMap<>();

    /**
     * 扇出队列容量。满时丢最旧（遥测要新不要旧），**绝不阻塞调用线程**。
     * <p>
     * 4096 帧 ≈ 50 机 × 5Hz 下约 16 秒的积压余量，足够吸收一次 GC 停顿或瞬时调度抖动；
     * 积压超过这个量级说明客户端已经不可用，继续攒只会把内存和时延一起拖坏。
     */
    static final int OUTBOUND_QUEUE_CAPACITY = 4096;

    /**
     * 待发送的一帧。<b>不可变</b>：入队后由单一消费者线程读取，序列化在调用线程已完成，
     * 队列里只留 String，避免持有可变 frame map 造成跨线程竞态。
     * <p>{@code exactTenantOnly=true}：只投给归属 {@code ownerTenantId} 的会话（不含全局会话）——
     * 用于 {@link #broadcastByTenantScope} 的逐租户帧，全局会话另投一份全局域帧，避免重复/串帧。
     */
    private record Outbound(String json, Integer ownerTenantId, boolean toEverySession,
                            boolean exactTenantOnly) {
    }

    private final BlockingQueue<Outbound> outbound = new ArrayBlockingQueue<>(OUTBOUND_QUEUE_CAPACITY);
    private final AtomicLong droppedFrames = new AtomicLong();
    /** 提交的帧数（每次 enqueue 调用一次）。 */
    private final AtomicLong submittedFrames = new AtomicLong();
    /** 已了结的帧数 = 已发送 + 已丢弃。 */
    private final AtomicLong completedFrames = new AtomicLong();
    private volatile boolean dispatcherRunning = true;
    private final Thread dispatcher;

    /**
     * 未知 sysid 告警哨兵上限。设备白名单关闭时（dev）任何 UDP 说话方都能填任意报头 sysid，
     * 去重集合必须有硬上界，否则又是一张「进程内只增表」。
     */
    private static final int MAX_WARNED_UNKNOWN_SYSIDS = 1024;
    private final Set<Integer> warnedUnknownSysids = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean warnCapNotified = new AtomicBoolean();

    /** msgId → WS frame type 映射（从 TelemetryIngestService.forwardToWs 迁移）。 */
    private static final Map<Integer, String> WS_TYPE_MAP = Map.ofEntries(
            Map.entry(io.aerofleet.mavlink.messages.VisionDetectionMsg.ID, "vision-detection"),
            Map.entry(io.aerofleet.mavlink.messages.TaskAssignmentMsg.ID, "task-assignment"),
            Map.entry(io.aerofleet.mavlink.messages.ConflictAlertMsg.ID, "conflict-alert"),
            Map.entry(io.aerofleet.mavlink.messages.TaskStatusMsg.ID, "task-status"),
            Map.entry(io.aerofleet.mavlink.messages.DecisionEventMsg.ID, "decision-event"),
            Map.entry(io.aerofleet.mavlink.messages.AdaptivePathMsg.ID, "adaptive-path"),
            Map.entry(io.aerofleet.mavlink.messages.EdgeTaskStatusMsg.ID, "edge-task-status"),
            Map.entry(io.aerofleet.mavlink.messages.SensorFusionDataMsg.ID, "sensor-fusion"),
            Map.entry(io.aerofleet.mavlink.messages.TwinStateSyncMsg.ID, "twin-state-sync"),
            Map.entry(io.aerofleet.mavlink.messages.PredictionResultMsg.ID, "prediction-result"),
            Map.entry(io.aerofleet.mavlink.messages.AlarmTriggerMsg.ID, "alarm-trigger"),
            Map.entry(io.aerofleet.mavlink.messages.AlarmAckMsg.ID, "alarm-ack"),
            Map.entry(io.aerofleet.mavlink.messages.SurveillanceStatusMsg.ID, "surveillance-status")
    );

    public TelemetryWebSocketHandler(JwtTokenProvider jwtTokenProvider, DeviceRegistry registry,
                                     boolean devMode, boolean trustForwardedFor,
                                     int maxConnectionsPerIp, int maxConnectionsPerTenant,
                                     ObjectMapper objectMapper) {
        this(jwtTokenProvider, registry, devMode, trustForwardedFor,
                maxConnectionsPerIp, maxConnectionsPerTenant, objectMapper, null);
    }

    /**
     * 带流令牌服务的构造器：{@code ?streamToken=} 握手走 {@link StreamTokenService#consume}
     * （60s 单次用，租户域取自签发时快照）。{@code streamTokenService == null} 时该参数
     * 不可用（仅保留 JWT 握手，供单测/旧装配）。
     */
    public TelemetryWebSocketHandler(JwtTokenProvider jwtTokenProvider, DeviceRegistry registry,
                                     boolean devMode, boolean trustForwardedFor,
                                     int maxConnectionsPerIp, int maxConnectionsPerTenant,
                                     ObjectMapper objectMapper, StreamTokenService streamTokenService) {
        this.jwtTokenProvider = jwtTokenProvider;
        this.streamTokenService = streamTokenService;
        this.registry = registry;
        this.devMode = devMode;
        this.trustForwardedFor = trustForwardedFor;
        this.maxConnectionsPerIp = maxConnectionsPerIp;
        this.maxConnectionsPerTenant = maxConnectionsPerTenant;
        this.objectMapper = objectMapper;
        // 单一消费者：保证同一会话的帧按入队顺序发送（顺序语义与改造前一致），
        // 同时把「可能阻塞的 socket 写」从 UDP 接收线程 / 调度线程上彻底剥离。
        this.dispatcher = new Thread(this::drainOutbound, "ws-telemetry-dispatch");
        this.dispatcher.setDaemon(true);
        this.dispatcher.start();
    }

    /** 容器关闭时停掉消费者线程，避免上下文刷新后线程泄漏（测试里会反复建上下文）。 */
    @PreDestroy
    void stopDispatcher() {
        dispatcherRunning = false;
        dispatcher.interrupt();
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        if (!devMode && !authenticate(session)) {
            log.warn("WS handshake 认证失败，拒绝连接: {}", session.getId());
            closeQuietly(session, CloseStatus.POLICY_VIOLATION);
            return;
        }

        // Extract and store client IP for connection-limit checks
        String clientIp = extractClientIp(session);
        // ConcurrentHashMap 不接受 null value：写 null 会抛 NPE 并把整条连接
        // 以 1011 打死（客户端表现为"遥测连上了又立刻断"）。取不到就干脆不写，
        // 读取侧本来就按 null 处理（见下方限流分支与断连清理）。
        if (clientIp != null) {
            session.getAttributes().put(ATTR_CLIENT_IP, clientIp);
        }

        // Check per-IP connection limit
        if (clientIp != null && maxConnectionsPerIp > 0) {
            int ipCount = ipConnectionCounts.merge(clientIp, 1, Integer::sum);
            if (ipCount > maxConnectionsPerIp) {
                // 不在这里扣减：连接关闭时 afterConnectionClosed 会按
                // ATTR_CLIENT_IP 扣一次。两处都扣 = 被拒连接被扣两次，计数只减不增，
                // 限流会随时间漂移成"形同虚设"。
                log.warn("WS 连接数超限（IP {} 现活跃 {} 连接含本次，上限 {}），拒绝: {}",
                        clientIp, ipCount, maxConnectionsPerIp, session.getId());
                closeQuietly(session, CloseStatus.POLICY_VIOLATION);
                return;
            }
        }

        // Extract and store tenant ID for connection-limit checks
        Integer tenantId = extractTenantId(session);
        // 同上：dev 模式与"token 无租户归属"都会得到 null（全局域），
        // 此时不写属性 = 全局会话，dispatch 的可见性判定按 null 语义走。
        if (tenantId != null) {
            session.getAttributes().put(ATTR_TENANT_ID, tenantId);
        }

        // Check per-tenant connection limit
        if (tenantId != null && maxConnectionsPerTenant > 0) {
            int tenantCount = tenantConnectionCounts.merge(tenantId, 1, Integer::sum);
            if (tenantCount > maxConnectionsPerTenant) {
                // 同 IP 分支：扣减只发生在 afterConnectionClosed
                log.warn("WS 连接数超限（租户 {} 现活跃 {} 连接含本次，上限 {}），拒绝: {}",
                        tenantId, tenantCount, maxConnectionsPerTenant, session.getId());
                closeQuietly(session, CloseStatus.POLICY_VIOLATION);
                return;
            }
        }

        sessions.put(session.getId(), session);
        log.info("WS client connected: {} ip={} tenant={} (total {})",
                session.getId(), clientIp, tenantId, sessions.size());
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        sessions.remove(session.getId());

        // Decrement per-IP connection count
        String clientIp = (String) session.getAttributes().get(ATTR_CLIENT_IP);
        if (clientIp != null && maxConnectionsPerIp > 0) {
            ipConnectionCounts.computeIfPresent(clientIp, (k, v) -> v <= 1 ? null : v - 1);
        }

        // Decrement per-tenant connection count
        Integer tenantId = (Integer) session.getAttributes().get(ATTR_TENANT_ID);
        if (tenantId != null && maxConnectionsPerTenant > 0) {
            tenantConnectionCounts.computeIfPresent(tenantId, (k, v) -> v <= 1 ? null : v - 1);
        }

        log.info("WS client disconnected: {} status={} (total {})",
                session.getId(), status, sessions.size());
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        // /ws/telemetry 为只读广播通道：服务端 1Hz pusher 向所有连接的 GCS 客户端单向推送遥测 JSON 帧，
        // 客户端不应上行数据。此处不处理客户端帧，仅记录 debug 日志以便排查客户端误发消息的情况。
        // 若未来需支持 GCS 下行命令（如任务下发、返航指令），应在此解析 JSON 帧并路由到对应命令处理器，
        // 并补充相应的认证/鉴权与限流逻辑。
        log.debug("WS /ws/telemetry 收到客户端上行帧（只读通道，已忽略）: session={} payloadLen={}",
                session.getId(), message.getPayloadLength());
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable error) {
        sessions.remove(session.getId());

        // Decrement per-IP connection count
        String clientIp = (String) session.getAttributes().get(ATTR_CLIENT_IP);
        if (clientIp != null && maxConnectionsPerIp > 0) {
            ipConnectionCounts.computeIfPresent(clientIp, (k, v) -> v <= 1 ? null : v - 1);
        }

        // Decrement per-tenant connection count
        Integer tenantId = (Integer) session.getAttributes().get(ATTR_TENANT_ID);
        if (tenantId != null && maxConnectionsPerTenant > 0) {
            tenantConnectionCounts.computeIfPresent(tenantId, (k, v) -> v <= 1 ? null : v - 1);
        }
    }

    /**
     * 投递给所有连接：仅限<b>无租户归属的基础设施态势</b>（基站/卫星链路/地形/灾害区聚合等）。
     * <p>
     * 任何由设备或任务派生的数据都必须走 {@link #tryBroadcastByDeviceOwner} 或
     * {@link #broadcastToTenant}；调用本方法即是在声明"这帧不属于任何租户"，请写明依据。
     */
    public void broadcastPublicInfra(String json) {
        enqueue(json, null, true);
    }

    /**
     * 按租户投递一帧。
     * <p>
     * 带租户上下文的连接只收本租户的帧；无租户上下文的全局会话（全局管理员与 dev-mode）收全部。
     * {@code ownerTenantId} 为 null 表示「不对任何租户会话放行」，只有全局会话可见。
     * 传 null 的调用方有两类：已登记但尚未归属的设备，以及
     * {@link #resolveScope(int)} 判为 {@code UNKNOWN} 的未知 sysid（后者仍投递、但先经首现告警）。
     * 口径与 {@code DeviceRegistry} 的可见性判定一致。
     *
     * @param ownerTenantId 帧所属租户 ID，null 表示不对租户会话放行
     */
    public void broadcastToTenant(Integer ownerTenantId, String json) {
        enqueue(json, ownerTenantId, false);
    }

    /**
     * 逐租户域渲染并投递一帧（含嵌套结构 / from-to 两端的数据用；单 ownerKey 的分区器认不出它们的归属）。
     * <p>
     * 与 {@link #tryBroadcastByDeviceOwner} 的单帧分区不同：调用方提供 {@code renderer}，
     * 由它按租户域（参数 = 租户 ID；{@code null} = 全局域）构建「该域可见」的整帧 JSON
     * （该域无可发内容时返回 {@code null}）。本方法枚举当前在线会话覆盖的域：
     * 每个有连接的租户域渲一份、只投给该租户的会话（不含全局会话）；有全局会话时再渲一份全局域帧、
     * 只投给全局会话。渲染发生在调用线程（与其它 pusher 的 @Scheduled 线程一致，小帧同步构建）。
     *
     * @param renderer 租户域（Integer 租户 ID / null 全局域）→ 该域可见的整帧 JSON（null=不发）
     */
    public void broadcastByTenantScope(Function<Integer, String> renderer) {
        if (sessions.isEmpty()) {
            return;
        }
        Set<Integer> tenantScopes = new HashSet<>();
        boolean hasGlobalSession = false;
        for (WebSocketSession s : sessions.values()) {
            if (!s.isOpen()) {
                continue;
            }
            Integer t = (Integer) s.getAttributes().get(ATTR_TENANT_ID);
            if (t == null) {
                hasGlobalSession = true;
            } else {
                tenantScopes.add(t);
            }
        }
        for (Integer scope : tenantScopes) {
            String json;
            try {
                json = renderer.apply(scope);
            } catch (Exception e) {
                log.warn("WS tenant-scope render failed for tenant {}: {}", scope, e.toString());
                continue;
            }
            if (json != null) {
                enqueue(json, scope, false, true);
            }
        }
        if (hasGlobalSession) {
            String json;
            try {
                json = renderer.apply(null);
            } catch (Exception e) {
                log.warn("WS tenant-scope render failed for global scope: {}", e.toString());
                return;
            }
            if (json != null) {
                // ownerTenantId=null + toEverySession=false → 只投给无租户域的全局会话（isVisible 语义）
                enqueue(json, null, false, false);
            }
        }
    }

    /**
     * 定向投递机制（按条目里的 {@code sysid} 归属分区）。等价于
     * {@code tryBroadcastByOwnerKey(frame, "sysid", mapper)}。
     */
    public boolean tryBroadcastByDeviceOwner(Map<String, Object> frame, ObjectMapper mapper) {
        return tryBroadcastByOwnerKey(frame, "sysid", mapper);
    }

    /**
     * 定向投递机制：把一帧按其中条目的设备归属拆开，逐租户各发一份"只含自己条目"的帧。
     * <p>
     * 帧里凡是「元素带 {@code ownerKey} 的列表」都会被分区（例如 mesh 的 nodes/events、
     * hardware 的 radar/rotor、obstacle 的 drones、formation 的 formations 按 leader 设备）；
     * 其余字段（type、时间戳等）原样复制进每一帧。分区依据：
     * <ul>
     *   <li>已知设备且已归属 → 只发给该租户；</li>
     *   <li>已知设备但未归属 → 只发给全局会话（不进任何租户界面）；</li>
     *   <li>ownerKey 缺失或不是已知设备（基站/卫星等基础设施）→ 按公共基础设施发给所有连接。</li>
     * </ul>
     * 帧内找不到任何可分区的条目时返回 false——调用方必须显式决定归属（而不是静默全员广播）。
     *
     * @param frame    待投递的帧（本方法不修改它）
     * @param ownerKey 条目里承载设备 system id 的字段名
     * @param mapper   序列化用的 ObjectMapper
     * @return 完成定向投递返回 true；帧内无归属信息返回 false
     */
    public boolean tryBroadcastByOwnerKey(Map<String, Object> frame, String ownerKey,
                                          ObjectMapper mapper) {
        List<String> listKeys = new ArrayList<>();
        for (Map.Entry<String, Object> entry : frame.entrySet()) {
            if (entry.getValue() instanceof List<?> list && !list.isEmpty()
                    && list.get(0) instanceof Map<?, ?> first && first.containsKey(ownerKey)) {
                listKeys.add(entry.getKey());
            }
        }
        if (listKeys.isEmpty()) {
            return false;
        }

        // 桶：真实租户 ID / UNASSIGNED（机队里的设备但尚未归属）/ PUBLIC_INFRA（不是机队设备）
        Map<Object, Map<String, List<Map<String, Object>>>> byOwner = new LinkedHashMap<>();
        for (String key : listKeys) {
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> items = (List<Map<String, Object>>) frame.get(key);
            for (Map<String, Object> item : items) {
                Object bucket = ownerBucketFor(item, ownerKey);
                Map<String, List<Map<String, Object>>> scopedLists = byOwner.computeIfAbsent(
                        bucket, k -> {
                            Map<String, List<Map<String, Object>>> fresh = new LinkedHashMap<>();
                            listKeys.forEach(listKey -> fresh.put(listKey, new ArrayList<>()));
                            return fresh;
                        });
                scopedLists.get(key).add(item);
            }
        }

        for (Map.Entry<Object, Map<String, List<Map<String, Object>>>> group : byOwner.entrySet()) {
            Map<String, Object> scopedFrame = new HashMap<>(frame);
            scopedFrame.putAll(group.getValue());
            String json;
            try {
                json = mapper.writeValueAsString(scopedFrame);
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                log.warn("Failed to serialize scoped frame: {}", e.getMessage());
                continue;
            }
            Object bucket = group.getKey();
            if (PUBLIC_INFRA.equals(bucket)) {
                broadcastPublicInfra(json);
            } else if (UNASSIGNED.equals(bucket)) {
                broadcastToTenant(null, json);
            } else {
                broadcastToTenant((Integer) bucket, json);
            }
        }
        return true;
    }

    /**
     * 一条目的归属桶：已归属设备→租户 ID；机队内未归属设备→{@link #UNASSIGNED}；
     * 归属键缺失或该 sysid 不是机队设备（基站/卫星/地面中继）→{@link #PUBLIC_INFRA}。
     */
    private Object ownerBucketFor(Map<String, Object> item, String ownerKey) {
        if (!(item.get(ownerKey) instanceof Number sysid)) {
            return PUBLIC_INFRA;
        }
        int id = sysid.intValue();
        if (!registry.isKnownDevice(id)) {
            return PUBLIC_INFRA;
        }
        Integer tenantId = registry.tenantOf(id);
        return tenantId != null ? tenantId : UNASSIGNED;
    }

    /**
     * 入队一帧待发。**调用线程只做入队，绝不做 socket 写**。
     * <p>
     * 为什么要这一层：遥测帧由 {@code UdpMavlinkTransport} 的<b>唯一接收线程</b>内联回调
     * {@code UdpGateway.onFrame → ingest.handle → publishEvent}，而本类是同步
     * {@code @EventListener}。改造前 {@code sendMessage} 直接跑在那条线程上，
     * 任一「连上但不读」的客户端一旦把 socket 发送缓冲填满，就会把整条机队的遥测摄入
     * 一起堵住（见 {@code docs/architecture-deepening-plan.md} 热点 1 方案 3）。
     * <p>
     * 队列满时的取舍：**丢最旧、保最新并计数**。遥测的价值随时间衰减，攒着旧帧只会
     * 让积压无限增长、让「实时」变成「回放」；有界 + 丢弃计数让过载变成可观测事件，
     * 而不是内存泄漏或线程挂死。
     */
    private void enqueue(String json, Integer ownerTenantId, boolean toEverySession) {
        enqueue(json, ownerTenantId, toEverySession, false);
    }

    private void enqueue(String json, Integer ownerTenantId, boolean toEverySession,
                         boolean exactTenantOnly) {
        Outbound item = new Outbound(json, ownerTenantId, toEverySession, exactTenantOnly);
        submittedFrames.incrementAndGet();
        if (outbound.offer(item)) {
            return;
        }
        // 队列满：腾一个最旧的位置给最新帧。被挤掉的那帧已经提交过，
        // 这里必须同步记入 completed（它是"了结"而不是"待发"），否则
        // 提交/了结两个计数永远对不上——那会让 drained() 永远为 false。
        //
        // 必须判 poll() 的返回值：offer 失败与 poll 之间消费者可能已把队列清空，
        // 此时 poll 返回 null，**没有任何帧被挤掉**。若照样 +1，completed 会多计，
        // drained() 就会在真帧还在路上时提前为真——负向断言会因此假绿。
        Outbound evicted = outbound.poll();
        if (evicted != null) {
            countDrop();
            completedFrames.incrementAndGet();
        }
        if (!outbound.offer(item)) {
            // 极端并发下连腾出的位置都被抢走：本帧也丢，仍要计数，不能静默
            countDrop();
            completedFrames.incrementAndGet();
        }
    }

    /**
     * 记一次丢弃；首次丢弃时打一条 WARN。
     * <p>
     * 只在第一次告警：饱和时每帧都打日志会把日志系统也一起拖垮（同一类「过载放大」错误）。
     * 之后的丢弃由 {@link #droppedFrames()} 的单调计数体现，供指标/排障读取。
     */
    private void countDrop() {
        if (droppedFrames.incrementAndGet() == 1L) {
            log.warn("WS outbound queue saturated (capacity={}): dropping oldest frames — "
                    + "at least one client is not consuming fast enough", OUTBOUND_QUEUE_CAPACITY);
        }
    }

    /** 单一消费者：顺序发送，异常不外溢（否则线程会静默死掉，WS 全哑）。 */
    private void drainOutbound() {
        while (dispatcherRunning) {
            Outbound item;
            try {
                item = outbound.poll(500, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            if (item == null) {
                continue;
            }
            try {
                dispatch(item.json(), item.ownerTenantId(), item.toEverySession(),
                        item.exactTenantOnly());
            } catch (Throwable t) {
                log.warn("WS dispatch loop error: {}", t.toString());
            } finally {
                completedFrames.incrementAndGet();
            }
        }
    }

    /** 因队列饱和被丢弃的帧数（单调递增，供指标/排障读取）。 */
    public long droppedFrames() {
        return droppedFrames.get();
    }

    /** 当前积压深度（诊断用；持续接近容量说明客户端消费不过来）。 */
    public int outboundQueueDepth() {
        return outbound.size();
    }

    /**
     * 已接收的帧是否都已发送完毕。
     * <p>
     * package-private 供测试做确定性等待：断言前先等到 {@code true}，
     * 负向断言（「某会话不应收到」）才不会在消费者还没跑到之前空转成假绿。
     */
    boolean drained() {
        return completedFrames.get() >= submittedFrames.get();
    }

    /**
     * @param toEverySession  true=无归属的基础设施帧，发给所有连接；
     *                        false=按 {@code ownerTenantId} 做租户可见性判定
     * @param exactTenantOnly true=只投给归属 {@code ownerTenantId} 的会话（不含全局会话；
     *                        用于逐租户渲染的帧，全局会话另投全局域帧）
     */
    private void dispatch(String json, Integer ownerTenantId, boolean toEverySession,
                          boolean exactTenantOnly) {
        if (sessions.isEmpty()) {
            return;
        }
        TextMessage msg = new TextMessage(json);
        for (WebSocketSession s : sessions.values()) {
            if (!s.isOpen()) {
                sessions.remove(s.getId());
                continue;
            }
            Integer sessionTenant = (Integer) s.getAttributes().get(ATTR_TENANT_ID);
            if (!toEverySession) {
                if (exactTenantOnly) {
                    if (sessionTenant == null || !sessionTenant.equals(ownerTenantId)) {
                        continue;
                    }
                } else if (!isVisible(ownerTenantId, sessionTenant)) {
                    continue;
                }
            }
            try {
                // 同一会话可能被多个线程同时广播（遥测帧 + 调度帧 + 告警帧来源不同）。
                // 改造后本方法只由 ws-telemetry-dispatch 单线程调用，但 @Scheduled 推送器
                // 仍可能并发命中同一会话（它们同样走队列，故实际已串行化）——装饰器保留作为
                // 第二道防线。WebSocketSession 不是线程安全的：并发 sendMessage 会帧交错/抛
                // IllegalStateException（客户端表现=偶发断连或半包 JSON）。
                // 本类唯一发送入口是 dispatch()。同会话发送的互斥不再由本类加锁，
                // 而由 WebSocketConfig 套上的 ConcurrentWebSocketSessionDecorator 内部 flushLock 提供
                // （取代原先的 synchronized(s)）。该装饰器同时在「首帧阻塞超过 sendTimeLimit 或缓冲堆积
                // 超过 bufferSizeLimit」时抛 SessionLimitExceededException 并主动断开会话，
                // 防止慢客户端（连上但不读/慢读数据）占住调度线程——见 GAPS §十五。异常在此被捕获并移出会话集。
                s.sendMessage(msg);
            } catch (Exception e) {
                log.debug("WS send failed to {}: {}", s.getId(), e.getMessage());
                sessions.remove(s.getId());
            }
        }
    }

    /**
     * 帧可见性判定：全局会话（无租户上下文）看全部；租户会话只看本租户。
     */
    private static boolean isVisible(Integer ownerTenantId, Integer sessionTenantId) {
        if (sessionTenantId == null) {
            return true;
        }
        return ownerTenantId != null && ownerTenantId.equals(sessionTenantId);
    }

    public int connectionCount() {
        return sessions.size();
    }

    /**
     * 监听 MavlinkMessageEvent，将匹配的消息以 JSON 帧广播到所有连接的 /ws/telemetry 客户端。
     * <p>
     * 从 TelemetryIngestService.forwardToWs 迁移。帧格式：
     * {"type":"<type>","sysid":N,"data":<msg>,"timestamp":T}
     * <p>
     * 租户路由：设备源帧（安防报警/监控设备）经 {@link MavlinkMessageEvent#isTenantExplicit()}
     * 携带显式租户，优先采用（其 sysid 是设备 ID 哈希，不可反查）；无人机源帧走
     * {@link #resolveScope(int)} 三分：
     * <ul>
     *   <li>{@code TENANT} → 只投该租户（及其全局会话）；</li>
     *   <li>{@code GLOBAL} → 已登记但未归属，只投全局会话；</li>
     *   <li>{@code UNKNOWN} → 注册表无此 sysid，<b>仍只投全局会话</b>并首现告警，
     *       绝不落到任何租户连接。</li>
     * </ul>
     * 后两者都向 {@link #broadcastToTenant} 传 null，但语义由三分显式区分，不再裸消费
     * {@code DeviceRegistry.tenantOf} 的二义 null（它同时代表「未知」与「已登记未归属」）。
     * <p>
     * 本判据与 {@link #PUBLIC_INFRA} <b>正交</b>：后者是路径 A 的「帧级公共基础设施态势」
     * 语义（按 ownerKey 缺失判定），本方法问的是「这条 MAVLink 事件帧的 sysid 归属」，
     * 两者不共用常量、不合并语义（owner 裁决 B'，2026-11-05）。
     * <p>
     * 无 WS 连接时降级为日志输出，不阻塞事件处理。
     */
    @EventListener
    public void onMavlinkMessage(MavlinkMessageEvent event) {
        String type = WS_TYPE_MAP.get(event.getMsgId());
        if (type == null) {
            return; // 不需要 WS 转发的消息类型
        }
        if (sessions.isEmpty()) {
            log.debug("WS forward (no clients): sysid={} type={}", event.getSysid(), type);
            return;
        }
        try {
            Map<String, Object> frame = new LinkedHashMap<>();
            frame.put("type", type);
            frame.put("sysid", event.getSysid());
            frame.put("data", event.getMessage());
            frame.put("timestamp", event.getMsgTimestamp());
            Integer tenant;
            if (event.isTenantExplicit()) {
                // 6 参构造：非机队设备源帧，sysid 是设备 ID 哈希，不做 sysid 反查。
                tenant = event.getOwnerTenantId();
            } else {
                MavlinkScope scope = resolveScope(event.getSysid());
                if (scope.kind() == MavlinkScope.Kind.UNKNOWN) {
                    // 显式收敛为「只投全局」：不丢弃帧（全局管理员/dev 排障仍可观测），
                    // 也不把「碰巧 tenantOf 返回 null」当成未经判定的默认放行。
                    warnUnknownSysidOnce(event.getSysid(), type);
                }
                // 用同一次解析的结果投递（GLOBAL/UNKNOWN 的 tenantId 都是 null）
                tenant = scope.tenantId();
            }
            broadcastToTenant(tenant,
                    objectMapper.writeValueAsString(frame));
        } catch (Exception e) {
            log.warn("WS forward failed: sysid={} type={}: {}", event.getSysid(), type, e.getMessage());
        }
    }

    /**
     * 路径 B 的 sysid 归属三分结果：{@code TENANT} 携带租户 ID，其余两者为 null。
     * <p>
     * 一次解析即定稿，投递不再二次反查，避免解析与投递之间归属变化造成口径漂移。
     * 与路径 A 的帧级 {@link #PUBLIC_INFRA} 判据无关。
     */
    record MavlinkScope(Kind kind, Integer tenantId) {
        enum Kind { TENANT, GLOBAL, UNKNOWN }

        static final MavlinkScope GLOBAL = new MavlinkScope(Kind.GLOBAL, null);
        static final MavlinkScope UNKNOWN = new MavlinkScope(Kind.UNKNOWN, null);

        static MavlinkScope tenant(int tenantId) {
            return new MavlinkScope(Kind.TENANT, tenantId);
        }
    }

    /**
     * 解析 5 参 MAVLink 事件帧的 sysid 归属。
     * <p>
     * package-private 便于测试直接钉住三分判据，而不必靠广播副作用反推。
     * 运行时可达性取决于部署配置：{@code UdpGateway.onFrame} 的设备白名单
     * （prod/staging=true，dev=false）在 ingest 之前拒掉未注册 sysid，但
     * {@code GCS_SYSID=255} 与 {@code sysid<=0} 是豁免项（`UdpGateway.java:226-232`），
     * 而 `TelemetryIngestService.handle` 对每条 CRC-valid 帧无条件发 5 参事件
     * ⇒ **prod 也不能保证 UNKNOWN 不可达**。dev / 豁免路径下任意 UDP 说话方可造出 UNKNOWN。
     */
    MavlinkScope resolveScope(int sysid) {
        if (!registry.isKnownDevice(sysid)) {
            return MavlinkScope.UNKNOWN;
        }
        Integer tenantId = registry.tenantOf(sysid);
        return tenantId == null ? MavlinkScope.GLOBAL : MavlinkScope.tenant(tenantId);
    }

    /**
     * 未知 sysid 首现告警：每个 sysid 只报一次，防 dev 下未知 sysid 洪水刷日志。
     * 集合有硬上界（{@link #MAX_WARNED_UNKNOWN_SYSIDS}），超限后只发一条汇总告警——
     * 去重表不能变成又一张「进程内只增表」。告警不影响投递：帧仍只投全局会话。
     */
    private void warnUnknownSysidOnce(int sysid, String type) {
        if (!warnedUnknownSysids.add(sysid)) {
            return;
        }
        if (warnedUnknownSysids.size() > MAX_WARNED_UNKNOWN_SYSIDS) {
            warnedUnknownSysids.remove(sysid);
            if (warnCapNotified.compareAndSet(false, true)) {
                log.warn("WS forward: unknown-sysid sentinel reached cap={}; further unknown sysids "
                        + "are still delivered to global sessions only but not logged individually",
                        MAX_WARNED_UNKNOWN_SYSIDS);
            }
            return;
        }
        log.warn("WS forward: unknown sysid={} type={} — frame delivered to global sessions only. "
                + "Reachable when UdpGateway deviceWhitelistEnabled=false (dev), via the GCS_SYSID=255 "
                + "whitelist exemption, or from non-UDP producers.", sysid, type);
    }

    /**
     * 握手认证：优先单次用流令牌（{@code ?streamToken=}），其次 JWT（header 或历史 query）。
     * <p>
     * 流令牌由 {@code POST /api/v1/auth/stream-token} 用正常认证头换取，60s 内单次有效，
     * 消费后把签发时的租户域快照存进 session 属性——握手 URL 被日志记录也不泄露 bearer
     * （安全审计 F-10）。只要请求带了 {@code streamToken} 参数就<b>只认它</b>：无效即拒，
     * 不回落 JWT（防"坏流令牌 + 有效 JWT"的歧义凭证请求）。
     */
    private boolean authenticate(WebSocketSession session) {
        String streamToken = queryParam(session, "streamToken");
        if (streamToken != null) {
            if (streamTokenService == null) {
                log.warn("收到 streamToken 握手但本实例未装配 StreamTokenService，拒绝");
                return false;
            }
            StreamTokenService.Grant grant = streamTokenService.consume(streamToken);
            if (grant == null) {
                return false;
            }
            session.getAttributes().put(ATTR_STREAM_GRANT, grant);
            return true;
        }
        return validateToken(session);
    }

    /** 读取握手 URL 的 query 参数（无则 null）。 */
    private String queryParam(WebSocketSession session, String name) {
        URI uri = session.getUri();
        if (uri == null || uri.getQuery() == null) {
            return null;
        }
        for (String param : uri.getQuery().split("&")) {
            String[] kv = param.split("=", 2);
            if (name.equals(kv[0]) && kv.length == 2) {
                return kv[1];
            }
        }
        return null;
    }

    /**
     * 从 handshake 请求中提取并验证 JWT token。
     * <p>
     * 优先从 query parameter {@code token} 提取，其次从 {@code Authorization} header 提取。
     */
    private boolean validateToken(WebSocketSession session) {
        String token = extractToken(session);
        if (token == null) {
            return false;
        }
        return jwtTokenProvider.validateToken(token);
    }

    private String extractToken(WebSocketSession session) {
        // 1. 从 query parameter 提取
        URI uri = session.getUri();
        if (uri != null && uri.getQuery() != null) {
            String query = uri.getQuery();
            for (String param : query.split("&")) {
                String[] kv = param.split("=", 2);
                if ("token".equals(kv[0]) && kv.length == 2) {
                    return kv[1];
                }
            }
        }
        // 2. 从 Authorization header 提取
        var handshakeHeaders = session.getHandshakeHeaders();
        if (handshakeHeaders != null) {
            String auth = handshakeHeaders.getFirst("Authorization");
            if (auth != null && auth.startsWith("Bearer ")) {
                return auth.substring(7);
            }
        }
        return null;
    }

    /**
     * 从 WebSocket session 中提取客户端 IP 地址。
     * <p>
     * 默认取 remote address；仅 {@code trustForwardedFor}（反向代理部署显式开启
     * {@code aerofleet.security.trust-forwarded-for=true}）时采用 X-Forwarded-For 首段
     * ——与 {@code AuthController.extractClientIp} / {@code AuditInterceptor} 同一口径：
     * 握手头客户端可控，默认信任等于 per-IP 分桶可被随意换头绕过。
     */
    private String extractClientIp(WebSocketSession session) {
        // X-Forwarded-For 只在显式信任代理时参与分桶（与登录限流/审计同一开关，默认不信任）
        if (trustForwardedFor) {
            var handshakeHeaders = session.getHandshakeHeaders();
            if (handshakeHeaders != null) {
                String forwarded = handshakeHeaders.getFirst("X-Forwarded-For");
                if (forwarded != null && !forwarded.isBlank()) {
                    return forwarded.split(",")[0].trim();
                }
            }
        }
        InetSocketAddress remoteAddr = session.getRemoteAddress();
        if (remoteAddr != null && remoteAddr.getAddress() != null) {
            return remoteAddr.getAddress().getHostAddress();
        }
        return null;
    }

    /**
     * 从 WebSocket session 的 JWT token 中解析三态租户域（与 HTTP 入口同一规则）。
     * <p>
     * 开发模式下无 token，返回 null（全局域，不做租户限制）。
     */
    private Integer extractTenantId(WebSocketSession session) {
        if (devMode) {
            return null;
        }
        // 流令牌握手：租户域取自签发时快照（三态值，含 NO_ACCESS 哨兵），不放大权限
        Object grant = session.getAttributes().get(ATTR_STREAM_GRANT);
        if (grant instanceof StreamTokenService.Grant g) {
            return g.tenantScope();
        }
        String token = extractToken(session);
        if (token == null) {
            return null;
        }
        return jwtTokenProvider.resolveTenantScope(token);
    }

    private void closeQuietly(WebSocketSession session, CloseStatus status) {
        try {
            session.close(status);
        } catch (IOException e) {
            log.debug("关闭 WS session 失败: {}", e.getMessage());
        }
    }
}
