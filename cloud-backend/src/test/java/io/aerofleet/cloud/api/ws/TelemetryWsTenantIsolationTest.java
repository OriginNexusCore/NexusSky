package io.aerofleet.cloud.api.ws;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.aerofleet.cloud.gateway.DeviceRegistry;
import io.aerofleet.cloud.gateway.MavlinkMessageEvent;
import io.aerofleet.cloud.security.JwtTokenProvider;
import io.aerofleet.cloud.security.Role;
import io.aerofleet.mavlink.messages.TaskStatusMsg;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.TestPropertySource;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 遥测 WebSocket 的租户隔离与握手鉴权测试。
 * <p>
 * 走生产入口 {@link TelemetryWebSocketHandler#onMavlinkMessage}：一条归属租户 A 的设备帧，
 * 只能投递给 A 的连接；他租户连接必须收不到。修复前 handler 无条件下发全部连接，
 * 本类既是该泄露的实测证据，也是回归护栏。
 */
@SpringBootTest
@TestPropertySource(properties = {
        "aerofleet.security.dev-mode=false",
        "aerofleet.security.rbac-enabled=true",
        "aerofleet.license.enabled=false",
        "spring.datasource.url=jdbc:h2:mem:ws-chain-test;MODE=PostgreSQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.flyway.enabled=false",
        "spring.cache.type=none",
        "aerofleet.udp-port=0",
        "aerofleet.device-registry.persist=false",
        "spring.autoconfigure.exclude=org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration,org.springframework.boot.autoconfigure.data.redis.RedisRepositoriesAutoConfiguration",
})
@DisplayName("WS 遥测：租户隔离与匿名握手")
class TelemetryWsTenantIsolationTest {

    private static final int TENANT_A = 7301;
    private static final int TENANT_B = 7302;
    private static final int DEVICE_OF_A = 7301;

    @Autowired
    private JwtTokenProvider tokens;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private DeviceRegistry registry;

    private TelemetryWebSocketHandler handler;

    @BeforeEach
    void setUp() {
        handler = newHandler(false);
        registry.registerIfAbsent(DEVICE_OF_A);
        registry.assignTenant(DEVICE_OF_A, TENANT_A);
    }

    /** handler 由 WebSocketConfig 以相同参数手工构造，便于按用例设定 devMode。 */
    private TelemetryWebSocketHandler newHandler(boolean devMode) {
        return new TelemetryWebSocketHandler(tokens, registry, devMode, false, 10, 20, objectMapper);
    }

    private WebSocketSession connectedSession(String id, String ip, Integer tenantId) throws Exception {
        return connectedSession(id, ip, tenantId, Role.OPERATOR);
    }

    private WebSocketSession connectedSession(String id, String ip, Integer tenantId, Role role)
            throws Exception {
        WebSocketSession session = mock(WebSocketSession.class);
        when(session.getId()).thenReturn(id);
        when(session.isOpen()).thenReturn(true);
        when(session.getAttributes()).thenReturn(new HashMap<>());
        when(session.getHandshakeHeaders()).thenReturn(new HttpHeaders());
        when(session.getRemoteAddress()).thenReturn(new InetSocketAddress(ip, 40000));
        String jwt = tokens.generateToken("ws-user-" + id, role, tenantId,
                Duration.ofMinutes(10));
        when(session.getUri()).thenReturn(new URI("ws://gcs.local/ws/telemetry?token=" + jwt));
        handler.afterConnectionEstablished(session);
        return session;
    }

    private MavlinkMessageEvent frameFor(int sysid) {
        return new MavlinkMessageEvent(this, sysid, TaskStatusMsg.ID, null,
                System.currentTimeMillis());
    }

    @Test
    @DisplayName("他租户连接不得收到本租户设备的遥测帧")
    void crossTenantFramesAreNotBroadcast() throws Exception {
        WebSocketSession sessionA = connectedSession("A", "10.9.0.1", TENANT_A);
        WebSocketSession sessionB = connectedSession("B", "10.9.0.2", TENANT_B);

        handler.onMavlinkMessage(frameFor(DEVICE_OF_A));
        awaitDrained();

        verify(sessionA, atLeastOnce()).sendMessage(any(TextMessage.class));
        verify(sessionB, never()).sendMessage(any(TextMessage.class));
    }

    @Test
    @DisplayName("未归属设备不对任何租户连接投递")
    void unassignedDeviceReachesNoTenantSession() throws Exception {
        registry.registerIfAbsent(DEVICE_OF_A);
        registry.assignTenant(DEVICE_OF_A, null);

        WebSocketSession sessionB = connectedSession("B", "10.9.0.3", TENANT_B);

        handler.onMavlinkMessage(frameFor(DEVICE_OF_A));
        awaitDrained();

        verify(sessionB, never()).sendMessage(any(TextMessage.class));
    }

    @Test
    @DisplayName("dev-mode=false 时缺少有效 JWT 的握手被拒")
    void anonymousHandshakeIsRejected() throws Exception {
        WebSocketSession anonymous = mock(WebSocketSession.class);
        Map<String, Object> attrs = new HashMap<>();
        when(anonymous.getId()).thenReturn("anon");
        when(anonymous.isOpen()).thenReturn(true);
        when(anonymous.getAttributes()).thenReturn(attrs);
        when(anonymous.getHandshakeHeaders()).thenReturn(new HttpHeaders());
        when(anonymous.getRemoteAddress()).thenReturn(new InetSocketAddress("10.9.0.9", 40000));
        when(anonymous.getUri()).thenReturn(new URI("ws://gcs.local/ws/telemetry"));

        handler.afterConnectionEstablished(anonymous);

        verify(anonymous).close(CloseStatus.POLICY_VIOLATION);
        assertThat(attrs).doesNotContainKey("tenantId");
    }

    @Test
    @DisplayName("同租户多连接均可见本租户帧")
    void sameTenantSessionsBothReceive() throws Exception {
        WebSocketSession first = connectedSession("A1", "10.9.1.1", TENANT_A);
        WebSocketSession second = connectedSession("A2", "10.9.1.2", TENANT_A);

        handler.onMavlinkMessage(frameFor(DEVICE_OF_A));
        awaitDrained();

        verify(first, times(1)).sendMessage(any(TextMessage.class));
        verify(second, times(1)).sendMessage(any(TextMessage.class));
    }

    // ==================== 定向投递机制（按条目归属分区） ====================

    /** 注册一台归属租户 B 的设备，供分区测试用。 */
    private static final int DEVICE_OF_B = 7302;
    /** 机队里已登记但尚未指派租户的设备。 */
    private static final int DEVICE_UNASSIGNED = 7303;
    /** 不是机队设备的基础设施 id（基站/卫星一类）。 */
    private static final int INFRA_SYSID = 9101;
    /** 注册表里压根不存在的 sysid（5 参帧的「未知设备」形态）。 */
    private static final int UNKNOWN_SYSID = 9201;
    /** 另一个未知 sysid，用来验告警哨兵是「按 sysid」而非全局只报一次。 */
    private static final int OTHER_UNKNOWN_SYSID = 9202;

    private Map<String, Object> node(int sysid) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("sysid", sysid);
        v.put("online", true);
        return v;
    }

    private Map<String, Object> frameWith(String listKey, List<Map<String, Object>> items) {
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("type", "mesh-topology");
        frame.put(listKey, items);
        return frame;
    }

    private List<String> payloadsOf(WebSocketSession session) throws Exception {
        awaitDrained();
        ArgumentCaptor<TextMessage> captor = ArgumentCaptor.forClass(TextMessage.class);
        verify(session, atLeastOnce()).sendMessage(captor.capture());
        return captor.getAllValues().stream().map(TextMessage::getPayload).toList();
    }

    /**
     * 等扇出消费者把已入队的帧全部发完，再做断言。
     * <p>
     * 扇出已从调用线程剥离（有界队列 + 单消费者），所以「发了」与「断言」之间不再是同步关系。
     * 不等待就断言 {@code never()} 会在消费者还没跑到时**空转成假绿**——那比红灯更危险。
     */
    private void awaitDrained() {
        await().atMost(Duration.ofSeconds(5)).until(handler::drained);
    }

    @Test
    @DisplayName("混合帧按设备归属拆分：每租户只收自己的条目")
    void mixedFrameIsPartitionedByDeviceOwner() throws Exception {
        registry.registerIfAbsent(DEVICE_OF_B);
        registry.assignTenant(DEVICE_OF_B, TENANT_B);

        WebSocketSession sessionA = connectedSession("A", "10.9.3.1", TENANT_A);
        WebSocketSession sessionB = connectedSession("B", "10.9.3.2", TENANT_B);

        boolean scoped = handler.tryBroadcastByDeviceOwner(
                frameWith("nodes", List.of(node(DEVICE_OF_A), node(DEVICE_OF_B), node(INFRA_SYSID))),
                objectMapper);
        assertThat(scoped).isTrue();

        List<String> aFrames = payloadsOf(sessionA);
        List<String> bFrames = payloadsOf(sessionB);

        // A 收到含自己设备的帧，且没有任何一帧带 B 的设备
        assertThat(aFrames).anyMatch(p -> p.contains("\"sysid\":" + DEVICE_OF_A)
                && !p.contains("\"sysid\":" + DEVICE_OF_B));
        assertThat(aFrames).noneMatch(p -> p.contains("\"sysid\":" + DEVICE_OF_B));
        // 反过来对 B 同样成立
        assertThat(bFrames).anyMatch(p -> p.contains("\"sysid\":" + DEVICE_OF_B)
                && !p.contains("\"sysid\":" + DEVICE_OF_A));
        assertThat(bFrames).noneMatch(p -> p.contains("\"sysid\":" + DEVICE_OF_A));
        // 非机队条目按公共基础设施投递，两个租户都收得到（与改动前一致）
        assertThat(aFrames).anyMatch(p -> p.contains("\"sysid\":" + INFRA_SYSID));
        assertThat(bFrames).anyMatch(p -> p.contains("\"sysid\":" + INFRA_SYSID));
    }

    @Test
    @DisplayName("未归属设备条目不进任何租户界面，只给全局会话")
    void unassignedEntriesGoOnlyToGlobalSessions() throws Exception {
        registry.registerIfAbsent(DEVICE_UNASSIGNED);
        registry.assignTenant(DEVICE_UNASSIGNED, null);

        WebSocketSession sessionB = connectedSession("B", "10.9.4.1", TENANT_B);
        WebSocketSession globalAdmin = connectedSession("G", "10.9.4.2", null, Role.ADMIN);

        handler.tryBroadcastByDeviceOwner(
                frameWith("nodes", List.of(node(DEVICE_UNASSIGNED))), objectMapper);
        awaitDrained();

        verify(sessionB, never()).sendMessage(any(TextMessage.class));
        verify(globalAdmin, times(1)).sendMessage(any(TextMessage.class));
    }

    @Test
    @DisplayName("帧内没有归属信息时返回 false，由调用方显式决定通道")
    void frameWithoutOwnerInfoIsNotSilentlyBroadcast() throws Exception {
        WebSocketSession sessionB = connectedSession("B", "10.9.5.1", TENANT_B);
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("type", "disaster-status");
        frame.put("timestamp", 1L);

        boolean scoped = handler.tryBroadcastByDeviceOwner(frame, objectMapper);

        assertThat(scoped).isFalse();
        verify(sessionB, never()).sendMessage(any(TextMessage.class));
    }

    @Test
    @DisplayName("归属键可指定（编队按长机 leader 分区）")
    void ownerKeyIsConfigurable() throws Exception {
        registry.registerIfAbsent(DEVICE_OF_B);
        registry.assignTenant(DEVICE_OF_B, TENANT_B);

        WebSocketSession sessionA = connectedSession("A", "10.9.6.1", TENANT_A);
        WebSocketSession sessionB = connectedSession("B", "10.9.6.2", TENANT_B);

        Map<String, Object> formationOfA = new LinkedHashMap<>();
        formationOfA.put("formationId", 1);
        formationOfA.put("leader", DEVICE_OF_A);
        Map<String, Object> formationOfB = new LinkedHashMap<>();
        formationOfB.put("formationId", 2);
        formationOfB.put("leader", DEVICE_OF_B);

        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("type", "formation");
        frame.put("formations", List.of(formationOfA, formationOfB));

        assertThat(handler.tryBroadcastByOwnerKey(frame, "leader", objectMapper)).isTrue();
        assertThat(payloadsOf(sessionA)).allMatch(p -> p.contains("\"formationId\":1")
                && !p.contains("\"formationId\":2"));
        assertThat(payloadsOf(sessionB)).allMatch(p -> p.contains("\"formationId\":2")
                && !p.contains("\"formationId\":1"));
    }

    @Test
    @DisplayName("broadcastByTenantScope：逐租户域渲染——租户只收自己的帧、全局会话只收全局帧")
    void broadcastByTenantScopeRendersPerTenant() throws Exception {
        WebSocketSession sessionA = connectedSession("A", "10.9.9.1", TENANT_A);
        WebSocketSession sessionB = connectedSession("B", "10.9.9.2", TENANT_B);
        WebSocketSession globalAdmin = connectedSession("G", "10.9.9.3", null, Role.ADMIN);

        handler.broadcastByTenantScope(scope -> "scope=" + scope);
        awaitDrained();

        assertThat(payloadsOf(sessionA)).containsExactly("scope=" + TENANT_A);
        assertThat(payloadsOf(sessionB)).containsExactly("scope=" + TENANT_B);
        assertThat(payloadsOf(globalAdmin)).containsExactly("scope=null");
    }

    @Test
    @DisplayName("broadcastByTenantScope：某域 renderer 返回 null 时不发帧")
    void broadcastByTenantScopeSkipsNullRender() throws Exception {
        WebSocketSession sessionA = connectedSession("A", "10.9.9.4", TENANT_A);

        handler.broadcastByTenantScope(scope -> null);
        awaitDrained();

        verify(sessionA, never()).sendMessage(any(TextMessage.class));
    }

    @Test
    @DisplayName("投递内容仅含本租户设备（帧级复核）")
    void deliveredFrameCarriesOnlyOwnDevice() throws Exception {
        WebSocketSession sessionA = connectedSession("A", "10.9.2.1", TENANT_A);
        connectedSession("B", "10.9.2.2", TENANT_B);

        handler.onMavlinkMessage(frameFor(DEVICE_OF_A));
        awaitDrained();

        ArgumentCaptor<TextMessage> captor = ArgumentCaptor.forClass(TextMessage.class);
        verify(sessionA, times(1)).sendMessage(captor.capture());
        String payload = captor.getValue().getPayload();
        assertThat(payload).contains("\"sysid\":" + DEVICE_OF_A);
        assertThat(payload).contains("task-status");
    }

    // ============ 5 参帧的 sysid 归属三分（owner 裁决 B'，2026-11-05） ============

    @Test
    @DisplayName("已登记但未归属的 sysid → GLOBAL：仍只投全局会话（不丢弃、不进租户）")
    void registeredUnassignedSysidStillReachesGlobalOnly() throws Exception {
        registry.registerIfAbsent(DEVICE_UNASSIGNED);
        registry.assignTenant(DEVICE_UNASSIGNED, null);

        assertThat(handler.resolveScope(DEVICE_UNASSIGNED).kind())
                .isEqualTo(TelemetryWebSocketHandler.MavlinkScope.Kind.GLOBAL);
        assertThat(handler.resolveScope(DEVICE_UNASSIGNED).tenantId()).isNull();
        assertThat(handler.resolveScope(DEVICE_OF_A).kind())
                .isEqualTo(TelemetryWebSocketHandler.MavlinkScope.Kind.TENANT);
        assertThat(handler.resolveScope(DEVICE_OF_A).tenantId()).isEqualTo(Integer.valueOf(TENANT_A));

        WebSocketSession tenantB = connectedSession("B", "10.9.7.1", TENANT_B);
        WebSocketSession globalAdmin = connectedSession("G", "10.9.7.2", null, Role.ADMIN);

        handler.onMavlinkMessage(frameFor(DEVICE_UNASSIGNED));
        awaitDrained();

        verify(tenantB, never()).sendMessage(any(TextMessage.class));
        // 裁决 B' 否决「log.warn 后丢弃」：全局会话本来就不越权，帧必须仍可见
        verify(globalAdmin, times(1)).sendMessage(any(TextMessage.class));
    }

    @Test
    @DisplayName("未知 sysid → UNKNOWN：仍只投全局会话，且按 sysid 首现各告警一次")
    void unknownSysidStaysGlobalOnlyAndWarnsOncePerSysid() throws Exception {
        ch.qos.logback.classic.Logger logger = (ch.qos.logback.classic.Logger)
                org.slf4j.LoggerFactory.getLogger(TelemetryWebSocketHandler.class);
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        logger.addAppender(logs);
        try {
            assertThat(handler.resolveScope(UNKNOWN_SYSID).kind())
                    .isEqualTo(TelemetryWebSocketHandler.MavlinkScope.Kind.UNKNOWN);
            assertThat(handler.resolveScope(UNKNOWN_SYSID).tenantId()).isNull();

            WebSocketSession tenantB = connectedSession("B", "10.9.8.1", TENANT_B);
            WebSocketSession globalAdmin = connectedSession("G", "10.9.8.2", null, Role.ADMIN);

            handler.onMavlinkMessage(frameFor(UNKNOWN_SYSID));
            handler.onMavlinkMessage(frameFor(UNKNOWN_SYSID));       // 同一未知 sysid 再来一帧
            handler.onMavlinkMessage(frameFor(OTHER_UNKNOWN_SYSID)); // 另一个未知 sysid
            awaitDrained();

            // 行为不变：不丢弃（全局会话收到 3 帧），也绝不落到租户连接
            verify(tenantB, never()).sendMessage(any(TextMessage.class));
            verify(globalAdmin, times(3)).sendMessage(any(TextMessage.class));

            List<String> warns = logs.list.stream()
                    .filter(e -> "WARN".equals(e.getLevel().toString()))
                    .map(ILoggingEvent::getFormattedMessage)
                    .filter(m -> m.contains("unknown sysid="))
                    .toList();
            assertThat(warns).hasSize(2);
            assertThat(warns).anyMatch(m -> m.contains("unknown sysid=" + UNKNOWN_SYSID));
            assertThat(warns).anyMatch(m -> m.contains("unknown sysid=" + OTHER_UNKNOWN_SYSID));
        } finally {
            logger.detachAppender(logs);
        }
    }

    @Test
    @DisplayName("6 参显式租户帧不按 sysid 反查，投递口径不变")
    void explicitTenantFrameBypassesSysidLookup() throws Exception {
        WebSocketSession sessionA = connectedSession("A", "10.9.9.1", TENANT_A);
        WebSocketSession sessionB = connectedSession("B", "10.9.9.2", TENANT_B);

        // 故意用未注册的 sysid：若误走 resolveScope 三分，UNKNOWN 会只投全局 ⇒ sessionA 收不到
        MavlinkMessageEvent explicitTenantFrame = new MavlinkMessageEvent(
                this, UNKNOWN_SYSID, TaskStatusMsg.ID, null, System.currentTimeMillis(), TENANT_A);
        handler.onMavlinkMessage(explicitTenantFrame);
        awaitDrained();

        verify(sessionA, times(1)).sendMessage(any(TextMessage.class));
        verify(sessionB, never()).sendMessage(any(TextMessage.class));
    }
}
