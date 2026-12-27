package io.aerofleet.cloud.security.chain;

import com.jayway.jsonpath.JsonPath;
import io.aerofleet.cloud.autodispatch.AutoDispatchService;
import io.aerofleet.cloud.autodispatch.DispatchResult;
import io.aerofleet.cloud.geofence.InterceptLog;
import io.aerofleet.cloud.geofence.InterceptLogStore;
import io.aerofleet.cloud.geofence.InterceptVerdict;
import io.aerofleet.cloud.gateway.DeviceRegistry;
import io.aerofleet.cloud.security.JwtTokenProvider;
import io.aerofleet.cloud.security.Role;
import io.aerofleet.cloud.security.TenantContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.lang.reflect.Method;
import java.time.Duration;
import java.util.List;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 租户面收口链级测试（2026-12-27 立项 H2/H3/H4）：完整过滤器链 + 真实 MVC（拦截器、{@code RequestBodyAdvice}）。
 * <p>
 * 与 {@link HttpAuthChainTest} 同一套 dev-mode=false + rbac-enabled=true 配置（复用同一 ApplicationContext）。
 * 覆盖：body/query sysid 跨租户 404、本租户 200、全局管理员 200；列表按租户过滤；
 * 资源 ID 归属（emergency-command / autodispatch / roc seats）；报警跨租户 upsert 409；ApiKey 豁免不回退。
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "aerofleet.security.dev-mode=false",
        "aerofleet.security.rbac-enabled=true",
        "aerofleet.license.enabled=false",
        "spring.datasource.url=jdbc:h2:mem:authchain-test;MODE=PostgreSQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.flyway.enabled=false",
        "spring.cache.type=none",
        "aerofleet.udp-port=0",
        "aerofleet.device-registry.persist=false",
        "aerofleet.flightlog.persist-to-db=true",
        "aerofleet.flightlog.dir=./flight-logs-chain-test",
        "spring.autoconfigure.exclude=org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration,org.springframework.boot.autoconfigure.data.redis.RedisRepositoriesAutoConfiguration",
        "management.prometheus.metrics.export.enabled=true",
        "management.endpoints.web.exposure.include=health,info,metrics,prometheus",
})
@DisplayName("租户面收口链：sysid body/query、资源 ID 归属、报警 upsert 409")
class TenantSurfaceChainTest {

    private static final int TENANT_A = 7301;
    private static final int TENANT_B = 7302;
    /** A 的设备（OWNED）与 B 的设备（FOREIGN）；MAVLink sysid 合法范围 1..255。 */
    private static final int OWNED = 241;
    private static final int FOREIGN = 242;
    /** A 的第二架机：编队（成员 ≥ 2）与表演任务（机数须等于队形定义）用。 */
    private static final int OWNED2 = 240;

    @Autowired
    private MockMvc mvc;
    @Autowired
    private JwtTokenProvider tokens;
    @Autowired
    private DeviceRegistry registry;
    @Autowired
    private AutoDispatchService autoDispatchService;
    @Autowired
    private InterceptLogStore interceptLogStore;

    private String bearerA;
    private String bearerB;
    private String bearerAdminA;
    private String bearerAdminB;
    private String globalAdmin;

    @BeforeEach
    void setUp() {
        bearerA = bearer(Role.OPERATOR, TENANT_A);
        bearerB = bearer(Role.OPERATOR, TENANT_B);
        bearerAdminA = bearer(Role.ADMIN, TENANT_A);
        bearerAdminB = bearer(Role.ADMIN, TENANT_B);
        globalAdmin = bearer(Role.ADMIN, null);
        registry.registerIfAbsent(OWNED);
        registry.assignTenant(OWNED, TENANT_A);
        registry.registerIfAbsent(OWNED2);
        registry.assignTenant(OWNED2, TENANT_A);
        registry.registerIfAbsent(FOREIGN);
        registry.assignTenant(FOREIGN, TENANT_B);
    }

    private String bearer(Role role, Integer tenantId) {
        return "Bearer " + tokens.generateToken("chain-surface-" + tenantId + "-" + role,
                role, tenantId, Duration.ofMinutes(10));
    }

    // ==================== H2：body / query sysid ====================

    @Test
    @DisplayName("H2 调度预约：跨租户 body sysid 404；本租户 200；租户列表过滤、全局管理员全量")
    void schedulingReservationBodySysidIsTenantScoped() throws Exception {
        double now = System.currentTimeMillis();
        String foreignBody = "{\"sysid\":" + FOREIGN + ",\"lat\":39.71,\"lon\":116.41,\"alt\":100,"
                + "\"startTime\":" + now + ",\"endTime\":" + (now + 60_000) + ",\"radius\":30}";
        mvc.perform(post("/api/v1/scheduling/reservations")
                        .header("Authorization", bearerA)
                        .contentType("application/json").content(foreignBody))
                .andExpect(status().isNotFound());

        String ownBody = "{\"sysid\":" + OWNED + ",\"lat\":39.72,\"lon\":116.42,\"alt\":100,"
                + "\"startTime\":" + now + ",\"endTime\":" + (now + 60_000) + ",\"radius\":30}";
        mvc.perform(post("/api/v1/scheduling/reservations")
                        .header("Authorization", bearerA)
                        .contentType("application/json").content(ownBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("reserved"));

        mvc.perform(get("/api/v1/scheduling/reservations").header("Authorization", bearerB))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reservations[?(@.sysid==" + OWNED + ")]").isEmpty());
        mvc.perform(get("/api/v1/scheduling/reservations").header("Authorization", globalAdmin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reservations[?(@.sysid==" + OWNED + ")]").isNotEmpty());
    }

    @Test
    @DisplayName("H2 热成像任务：跨租户 create 404；本租户 get 200、他租户 get 404")
    void thermalTaskIsTenantScoped() throws Exception {
        mvc.perform(post("/api/v1/thermal/tasks").header("Authorization", bearerA)
                        .contentType("application/json")
                        .content("{\"sysid\":" + FOREIGN
                                + ",\"region\":{\"lat\":22.5,\"lon\":113.9,\"radiusM\":50}}"))
                .andExpect(status().isNotFound());

        MvcResult created = mvc.perform(post("/api/v1/thermal/tasks").header("Authorization", bearerA)
                        .contentType("application/json")
                        .content("{\"sysid\":" + OWNED
                                + ",\"region\":{\"lat\":22.5,\"lon\":113.9,\"radiusM\":50}}"))
                .andExpect(status().isOk())
                .andReturn();
        String taskId = JsonPath.read(created.getResponse().getContentAsString(), "$.taskId");

        mvc.perform(get("/api/v1/thermal/tasks/" + taskId).header("Authorization", bearerB))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/thermal/tasks/" + taskId).header("Authorization", bearerA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sysid").value(OWNED));
    }

    @Test
    @DisplayName("H2 多光谱任务：跨租户 create 404；本租户 get 200、他租户 get 404")
    void multispectralTaskIsTenantScoped() throws Exception {
        mvc.perform(post("/api/v1/multispectral/tasks").header("Authorization", bearerA)
                        .contentType("application/json")
                        .content("{\"sysid\":" + FOREIGN + ",\"bands\":[\"NIR\",\"RED\"]}"))
                .andExpect(status().isNotFound());

        MvcResult created = mvc.perform(post("/api/v1/multispectral/tasks").header("Authorization", bearerA)
                        .contentType("application/json")
                        .content("{\"sysid\":" + OWNED + ",\"bands\":[\"NIR\",\"RED\"]}"))
                .andExpect(status().isOk())
                .andReturn();
        String taskId = JsonPath.read(created.getResponse().getContentAsString(), "$.taskId");

        mvc.perform(get("/api/v1/multispectral/tasks/" + taskId).header("Authorization", bearerB))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/multispectral/tasks/" + taskId).header("Authorization", bearerA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sysid").value(OWNED));
    }

    @Test
    @DisplayName("H2 Mesh 载荷：targetSysids 含他租户设备 404；本租户设备 200")
    void meshPayloadTargetSysidsIsTenantScoped() throws Exception {
        String foreign = "{\"targetSysids\":[" + FOREIGN
                + "],\"payloadType\":1,\"payloadBase64\":\"AQ==\",\"ttl\":1}";
        mvc.perform(post("/api/v1/mesh/payload").header("Authorization", bearerA)
                        .contentType("application/json").content(foreign))
                .andExpect(status().isNotFound());

        String own = "{\"targetSysids\":[" + OWNED
                + "],\"payloadType\":1,\"payloadBase64\":\"AQ==\",\"ttl\":1}";
        mvc.perform(post("/api/v1/mesh/payload").header("Authorization", bearerA)
                        .contentType("application/json").content(own))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("H2 查询参数 sysid：他租户已登记设备 404（拦截器）；本租户设备 200")
    void queryParamSysidIsTenantScoped() throws Exception {
        mvc.perform(get("/api/v1/flightlog?sysid=" + FOREIGN).header("Authorization", bearerA))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/flightlog?sysid=" + OWNED).header("Authorization", bearerA))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("H2 拦截日志：按设备可见性过滤；?sysid= 他租户设备 404")
    void interceptLogsAreTenantFiltered() throws Exception {
        long ts = System.currentTimeMillis();
        interceptLogStore.record(new InterceptLog(OWNED, "ARM", 22.5, 113.9,
                InterceptVerdict.Verdict.ALLOW, null, null, ts));
        interceptLogStore.record(new InterceptLog(FOREIGN, "ARM", 22.6, 113.8,
                InterceptVerdict.Verdict.ALLOW, null, null, ts));

        mvc.perform(get("/api/v1/geofence/intercept/logs").header("Authorization", bearerB))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[?(@.sysid==" + OWNED + ")]").isEmpty())
                .andExpect(jsonPath("$.items[?(@.sysid==" + FOREIGN + ")]").isNotEmpty());
        mvc.perform(get("/api/v1/geofence/intercept/logs").header("Authorization", bearerA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[?(@.sysid==" + OWNED + ")]").isNotEmpty())
                .andExpect(jsonPath("$.items[?(@.sysid==" + FOREIGN + ")]").isEmpty());
        mvc.perform(get("/api/v1/geofence/intercept/logs?sysid=" + FOREIGN)
                        .header("Authorization", bearerA))
                .andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("H2 维护记录：跨租户建 404；列表过滤；跨租户改 404；本租户改 200")
    void maintenanceRecordsAreTenantScoped() throws Exception {
        MvcResult created = mvc.perform(post("/api/v1/maintenance/records")
                        .header("Authorization", bearerA)
                        .contentType("application/json")
                        .content("{\"sysid\":" + OWNED
                                + ",\"componentType\":\"BATTERY\",\"maintenanceType\":\"INSPECT\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String recId = JsonPath.read(created.getResponse().getContentAsString(), "$.id");

        mvc.perform(get("/api/v1/maintenance/records").header("Authorization", bearerB))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.id=='" + recId + "')]").isEmpty());
        mvc.perform(get("/api/v1/maintenance/records").header("Authorization", bearerA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.id=='" + recId + "')]").isNotEmpty());

        mvc.perform(put("/api/v1/maintenance/records/" + recId).header("Authorization", bearerB)
                        .contentType("application/json").content("{\"notes\":\"hack\"}"))
                .andExpect(status().isNotFound());
        mvc.perform(put("/api/v1/maintenance/records/" + recId).header("Authorization", bearerA)
                        .contentType("application/json").content("{\"notes\":\"ok\"}"))
                .andExpect(status().isOk());

        mvc.perform(post("/api/v1/maintenance/records").header("Authorization", bearerB)
                        .contentType("application/json")
                        .content("{\"sysid\":" + OWNED
                                + ",\"componentType\":\"BATTERY\",\"maintenanceType\":\"INSPECT\"}"))
                .andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("H2 豁免端点：设备 API Key 签发保留 403 自有契约（未被自动守卫改成 404）")
    void apiKeyDeviceKeyKeepsOwnContract() throws Exception {
        mvc.perform(post("/api/v1/auth/api-key").header("Authorization", bearerAdminA)
                        .contentType("application/json")
                        .content("{\"name\":\"chain-device-key\",\"sysid\":" + FOREIGN + "}"))
                .andExpect(status().isForbidden());
    }

    // ==================== H3：资源 ID 归属 ====================

    @Test
    @DisplayName("H3 应急指挥命令：他租户读 404、动作 400；租户 ADMIN 列表过滤；全局 ADMIN 全量")
    void emergencyCommandIsTenantScoped() throws Exception {
        MvcResult created = mvc.perform(post("/api/v1/emergency-command").header("Authorization", bearerA)
                        .contentType("application/json")
                        .content("{\"incidentType\":\"FIRE\",\"severity\":\"WARN\",\"lat\":22.5,"
                                + "\"lon\":113.9,\"alt\":10,\"description\":\"chain-h3\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String cmdId = JsonPath.read(created.getResponse().getContentAsString(), "$.id");

        mvc.perform(get("/api/v1/emergency-command/" + cmdId).header("Authorization", bearerB))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/v1/emergency-command/" + cmdId + "/assess")
                        .header("Authorization", bearerB)
                        .contentType("application/json").content("{\"assessmentResult\":\"x\"}"))
                .andExpect(status().isBadRequest());

        mvc.perform(get("/api/v1/emergency-command").header("Authorization", bearerAdminB))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.commands[?(@.id=='" + cmdId + "')]").isEmpty());
        mvc.perform(get("/api/v1/emergency-command").header("Authorization", bearerAdminA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.commands[?(@.id=='" + cmdId + "')]").isNotEmpty());
        mvc.perform(get("/api/v1/emergency-command").header("Authorization", globalAdmin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.commands[?(@.id=='" + cmdId + "')]").isNotEmpty());
    }

    @Test
    @DisplayName("H3 自动出警：history/active 按租户过滤；跨租户 abort 404 且记录仍在活跃；本租户 abort 200")
    void autoDispatchIsTenantScoped() throws Exception {
        String dispatchId = "chain-dispatch-a-1";
        injectDispatch(dispatchId, TENANT_A);

        mvc.perform(get("/api/v1/autodispatch/history").header("Authorization", bearerB))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[?(@.dispatchId=='" + dispatchId + "')]").isEmpty());
        mvc.perform(get("/api/v1/autodispatch/active").header("Authorization", bearerB))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[?(@.dispatchId=='" + dispatchId + "')]").isEmpty());
        mvc.perform(get("/api/v1/autodispatch/history").header("Authorization", bearerA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[?(@.dispatchId=='" + dispatchId + "')]").isNotEmpty());
        mvc.perform(get("/api/v1/autodispatch/active").header("Authorization", bearerA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[?(@.dispatchId=='" + dispatchId + "')]").isNotEmpty());

        // 跨租户 abort → 404，且不得把 A 的活跃记录偷偷移除
        mvc.perform(post("/api/v1/autodispatch/" + dispatchId + "/abort")
                        .header("Authorization", bearerB))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/autodispatch/active").header("Authorization", bearerA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[?(@.dispatchId=='" + dispatchId + "')]").isNotEmpty());

        // 本租户 abort → 200
        mvc.perform(post("/api/v1/autodispatch/" + dispatchId + "/abort")
                        .header("Authorization", bearerA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ABORTED"));
    }

    @Test
    @DisplayName("H3 ROC 席位：按租户隔离（列表/详情/绑定）；跨租户设备绑定 404")
    void rocSeatsAreTenantScoped() throws Exception {
        MvcResult created = mvc.perform(post("/api/v1/roc/seats").header("Authorization", bearerA)
                        .contentType("application/json")
                        .content("{\"operatorName\":\"chain-op-a-1\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        long seatId = ((Number) JsonPath.read(created.getResponse().getContentAsString(), "$.seatId"))
                .longValue();

        mvc.perform(get("/api/v1/roc/seats").header("Authorization", bearerB))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.seatId==" + seatId + ")]").isEmpty());
        mvc.perform(get("/api/v1/roc/seats/" + seatId).header("Authorization", bearerB))
                .andExpect(status().isNotFound());
        // B 把自己的设备绑到 A 的席位 → 400（与「席位不存在」同一响应形状）
        mvc.perform(put("/api/v1/roc/seats/" + seatId + "/fleet").header("Authorization", bearerB)
                        .contentType("application/json")
                        .content("{\"sysids\":[" + FOREIGN + "]}"))
                .andExpect(status().isBadRequest());
        // A 把他租户设备绑到自己席位 → 404（body sysid 守卫）
        mvc.perform(put("/api/v1/roc/seats/" + seatId + "/fleet").header("Authorization", bearerA)
                        .contentType("application/json")
                        .content("{\"sysids\":[" + FOREIGN + "]}"))
                .andExpect(status().isNotFound());
        // A 绑自己的设备 → 200
        mvc.perform(put("/api/v1/roc/seats/" + seatId + "/fleet").header("Authorization", bearerA)
                        .contentType("application/json")
                        .content("{\"sysids\":[" + OWNED + "]}"))
                .andExpect(status().isOk());
    }

    // ==================== H4：报警事件跨租户 upsert 409 ====================

    @Test
    @DisplayName("H4 报警事件：他租户同 id 重放 → 409 且原行不被覆盖；同租户重放 → 200")
    void alarmCrossTenantUpsertIsRejected() throws Exception {
        String eventId = "chain-shared-alarm-1";
        String bodyA = "{\"id\":\"" + eventId + "\",\"eventType\":\"FIRE\",\"severity\":\"WARN\","
                + "\"description\":\"from-A\",\"lat\":22.5,\"lon\":113.9}";
        String bodyB = "{\"id\":\"" + eventId + "\",\"eventType\":\"FIRE\",\"severity\":\"WARN\","
                + "\"description\":\"from-B\",\"lat\":22.5,\"lon\":113.9}";

        mvc.perform(post("/api/v1/alarms/events").header("Authorization", bearerA)
                        .contentType("application/json").content(bodyA))
                .andExpect(status().isOk());
        mvc.perform(post("/api/v1/alarms/events").header("Authorization", bearerB)
                        .contentType("application/json").content(bodyB))
                .andExpect(status().isConflict());

        mvc.perform(get("/api/v1/alarms/events/" + eventId).header("Authorization", bearerA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.description").value("from-A"));

        // 同租户重放保留（幂等重试不被误伤）
        mvc.perform(post("/api/v1/alarms/events").header("Authorization", bearerA)
                        .contentType("application/json")
                        .content(bodyA.replace("from-A", "from-A-2")))
                .andExpect(status().isOk());
        mvc.perform(get("/api/v1/alarms/events/" + eventId).header("Authorization", bearerA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.description").value("from-A-2"));
    }

    @Test
    @DisplayName("H2+回归：body sysid 跨租户对 schema 合法而设备未登记时也 fail-closed（unknown 亦 404）")
    void unknownBodySysidIsFailClosed() throws Exception {
        // 999 未登记：租户域下同样 404（严格口径，与 regulator/edge 补偿检查一致）
        mvc.perform(post("/api/v1/scheduling/reservations").header("Authorization", bearerA)
                        .contentType("application/json")
                        .content("{\"sysid\":999,\"lat\":39.73,\"lon\":116.43,\"alt\":100,"
                                + "\"startTime\":" + System.currentTimeMillis()
                                + ",\"endTime\":" + (System.currentTimeMillis() + 60_000)
                                + ",\"radius\":10}"))
                .andExpect(status().isNotFound());
    }

    // ==================== 二轮 H5：创建 / 绑定时的设备归属（口径-4） ====================

    private static String formationBody(String leader, int... members) {
        StringBuilder sb = new StringBuilder("{\"members\":[");
        for (int i = 0; i < members.length; i++) {
            sb.append(i > 0 ? "," : "").append(members[i]);
        }
        sb.append("],\"shape\":\"LINE\",\"spacing\":10,\"heading\":90,\"refLat\":39.9,\"refLon\":116.3,\"refAlt\":100");
        if (leader != null) {
            sb.append(",\"leaderSysid\":").append(leader);
        }
        return sb.append('}').toString();
    }

    @Test
    @DisplayName("H5 编队创建：members 含他租户飞机 404；leaderSysid 指向他租户飞机 404；全是本租户飞机 200")
    void formationMembersAreTenantScoped() throws Exception {
        // members 不以 Sysid 命名，按名拦截的 advice 认不出——靠 FormationService.create 的显式 requireVisible
        mvc.perform(post("/api/v1/formation").header("Authorization", bearerA)
                        .contentType("application/json").content(formationBody(null, OWNED, FOREIGN)))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/v1/formation").header("Authorization", bearerA)
                        .contentType("application/json")
                        .content(formationBody(String.valueOf(FOREIGN), OWNED, OWNED2)))
                .andExpect(status().isNotFound());

        mvc.perform(post("/api/v1/formation").header("Authorization", bearerA)
                        .contentType("application/json")
                        .content(formationBody(String.valueOf(OWNED), OWNED, OWNED2)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.formationId").isNumber());
    }

    private static String showTaskBody(String formationId, int... drones) {
        StringBuilder sb = new StringBuilder("{\"name\":\"chain-show-task\",\"formationId\":\"")
                .append(formationId).append("\",\"droneSysids\":[");
        for (int i = 0; i < drones.length; i++) {
            sb.append(i > 0 ? "," : "").append(drones[i]);
        }
        return sb.append("],\"durationSec\":60,\"altitudeM\":50,\"centerLat\":39.9,\"centerLon\":116.3}")
                .toString();
    }

    private static String sprayBody(int sysid) {
        return "{\"targetSysid\":" + sysid + ",\"waypoints\":[[39.90,116.30],[39.91,116.31]],"
                + "\"targetRate\":1,\"capacityMl\":100,\"sprayWidth\":2}";
    }

    @Test
    @DisplayName("H5 表演任务：droneSysids 含他租户飞机 404；喷洒任务：targetSysid 他租户 404、本租户 200")
    void showAndSprayDeviceReferencesAreTenantScoped() throws Exception {
        MvcResult formation = mvc.perform(post("/api/v1/show/formations").header("Authorization", bearerA)
                        .contentType("application/json")
                        .content("{\"name\":\"chain-show\",\"type\":\"LINE\",\"droneCount\":2,\"spacingM\":10}"))
                .andExpect(status().isOk())
                .andReturn();
        String formationId = JsonPath.read(formation.getResponse().getContentAsString(), "$.id");

        mvc.perform(post("/api/v1/show/tasks").header("Authorization", bearerA)
                        .contentType("application/json")
                        .content(showTaskBody(formationId, OWNED, FOREIGN)))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/v1/show/tasks").header("Authorization", bearerA)
                        .contentType("application/json")
                        .content(showTaskBody(formationId, OWNED, OWNED2)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").isString());

        mvc.perform(post("/api/v1/spray").header("Authorization", bearerA)
                        .contentType("application/json").content(sprayBody(FOREIGN)))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/v1/spray").header("Authorization", bearerA)
                        .contentType("application/json").content(sprayBody(OWNED)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.taskId").isNumber());
    }

    // ==================== 二轮 H8：编排 / 应急 / 报警联动的作用域（口径-7） ====================

    private static String emergencyBody(int... drones) {
        StringBuilder sb = new StringBuilder(
                "{\"scenarioType\":3,\"centerLat\":399000000,\"centerLon\":1163000000,\"radius\":5000,\"droneIds\":[");
        for (int i = 0; i < drones.length; i++) {
            sb.append(i > 0 ? "," : "").append(drones[i]);
        }
        return sb.append("]}").toString();
    }

    private static long jsonNumber(MvcResult result, String path) throws Exception {
        return ((Number) JsonPath.read(result.getResponse().getContentAsString(), path)).longValue();
    }

    @Test
    @DisplayName("H8 应急编排：显式给出他租户机号 404；本租户机号 200；他租户按 id 读 / 中止 404；全局管理员不受限")
    void emergencyOrchDroneIdsAreTenantScoped() throws Exception {
        mvc.perform(post("/api/v1/emergency/orch/start").header("Authorization", bearerA)
                        .contentType("application/json").content(emergencyBody(FOREIGN)))
                .andExpect(status().isNotFound());

        MvcResult started = mvc.perform(post("/api/v1/emergency/orch/start").header("Authorization", bearerA)
                        .contentType("application/json").content(emergencyBody(OWNED)))
                .andExpect(status().isOk())
                .andReturn();
        long planId = jsonNumber(started, "$.planId");

        mvc.perform(get("/api/v1/emergency/orch/" + planId).header("Authorization", bearerB))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/v1/emergency/orch/" + planId + "/abort").header("Authorization", bearerB))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/emergency/orch/" + planId).header("Authorization", bearerA))
                .andExpect(status().isOk());

        mvc.perform(post("/api/v1/emergency/orch/start").header("Authorization", globalAdmin)
                        .contentType("application/json").content(emergencyBody(FOREIGN, OWNED)))
                .andExpect(status().isOk());
    }

    private static String orchPlanBody(int poolDrone, String trigger) {
        return "{\"name\":\"chain-plan\",\"resourcePool\":[" + poolDrone + "],"
                + "\"steps\":[{\"stepId\":\"s1\",\"module\":\"SHOW\",\"action\":\"CREATE_TASK\"}]"
                + (trigger == null ? "" : ",\"triggers\":[" + trigger + "]") + "}";
    }

    /** 「到点恢复 targetPlanId」的定时触发器——触发器动作里唯一会改别人计划状态的形态。 */
    private static String resumeTrigger(long targetPlanId) {
        return "{\"triggerId\":\"t1\",\"type\":\"TIMER\",\"condition\":\"{\\\"triggerTime\\\":1}\","
                + "\"action\":\"RESUME_PLAN\",\"targetPlanId\":" + targetPlanId + "}";
    }

    @Test
    @DisplayName("H8 编排计划触发器：目标是他租户的计划 404；目标不存在 404；目标是本租户计划 200")
    void orchestrationTriggerTargetIsTenantScoped() throws Exception {
        MvcResult foreignPlan = mvc.perform(post("/api/v1/orch/plans").header("Authorization", bearerB)
                        .contentType("application/json").content(orchPlanBody(FOREIGN, null)))
                .andExpect(status().isOk())
                .andReturn();
        long bPlan = jsonNumber(foreignPlan, "$.planId");
        MvcResult ownPlan = mvc.perform(post("/api/v1/orch/plans").header("Authorization", bearerA)
                        .contentType("application/json").content(orchPlanBody(OWNED, null)))
                .andExpect(status().isOk())
                .andReturn();
        long aPlan = jsonNumber(ownPlan, "$.planId");

        mvc.perform(post("/api/v1/orch/plans").header("Authorization", bearerA)
                        .contentType("application/json").content(orchPlanBody(OWNED, resumeTrigger(bPlan))))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/v1/orch/plans").header("Authorization", bearerA)
                        .contentType("application/json")
                        .content(orchPlanBody(OWNED, resumeTrigger(Long.MAX_VALUE))))
                .andExpect(status().isNotFound());
        // B 的计划不会因 A 的「创建」而多出任何东西：A 仍看不到它
        mvc.perform(get("/api/v1/orch/plans/" + bPlan).header("Authorization", bearerA))
                .andExpect(status().isNotFound());

        mvc.perform(post("/api/v1/orch/plans").header("Authorization", bearerA)
                        .contentType("application/json").content(orchPlanBody(OWNED, resumeTrigger(aPlan))))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("H8 报警联动规则：他租户看不到 / 改不了 / 删不了 / 试不了；拿别人 id 创建 404；他租户规则不对本租户事件生效")
    void alarmRulesAreTenantScoped() throws Exception {
        String suffix = Long.toString(System.nanoTime() % 1_000_000_000L);
        String ruleA = "chain-rule-a-" + suffix;
        String ruleB = "chain-rule-b-" + suffix;
        mvc.perform(post("/api/v1/alarms/rules").header("Authorization", bearerA)
                        .contentType("application/json")
                        .content("{\"id\":\"" + ruleA + "\",\"name\":\"a\",\"enabled\":true,"
                                + "\"matchEventType\":\"FIRE\",\"matchSeverity\":\"INFO\",\"matchDeviceIds\":[],"
                                + "\"actionType\":\"NOTIFY_ONLY\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ruleId").value(ruleA));
        mvc.perform(post("/api/v1/alarms/rules").header("Authorization", bearerB)
                        .contentType("application/json")
                        .content("{\"id\":\"" + ruleB + "\",\"name\":\"b\",\"enabled\":true,"
                                + "\"matchEventType\":\"FIRE\",\"matchSeverity\":\"INFO\",\"matchDeviceIds\":[],"
                                + "\"actionType\":\"RECORD_VIDEO\"}"))
                .andExpect(status().isOk());

        // B 对 A 的规则：更新 / 删除 / 试触发一律按不存在
        mvc.perform(put("/api/v1/alarms/rules/" + ruleA).header("Authorization", bearerB)
                        .contentType("application/json")
                        .content("{\"name\":\"hijack\",\"matchEventType\":\"DOOR\",\"actionType\":\"DEPLOY_DRONE\"}"))
                .andExpect(status().isNotFound());
        mvc.perform(delete("/api/v1/alarms/rules/" + ruleA).header("Authorization", bearerB))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/v1/alarms/rules/" + ruleA + "/test").header("Authorization", bearerB)
                        .contentType("application/json").content("{}"))
                .andExpect(status().isNotFound());
        // B 拿 A 的 id 调「创建」：此前是无条件覆盖
        mvc.perform(post("/api/v1/alarms/rules").header("Authorization", bearerB)
                        .contentType("application/json")
                        .content("{\"id\":\"" + ruleA + "\",\"name\":\"hijack\",\"matchEventType\":\"DOOR\","
                                + "\"matchSeverity\":\"INFO\",\"matchDeviceIds\":[],\"actionType\":\"DEPLOY_DRONE\"}"))
                .andExpect(status().isNotFound());

        // 列表各见各的；A 的规则动作没被改掉
        mvc.perform(get("/api/v1/alarms/rules").header("Authorization", bearerA))
                .andExpect(jsonPath("$.items[?(@.id=='" + ruleA + "' && @.actionType=='NOTIFY_ONLY')]").isNotEmpty())
                .andExpect(jsonPath("$.items[?(@.id=='" + ruleB + "')]").isEmpty());
        mvc.perform(get("/api/v1/alarms/rules").header("Authorization", bearerB))
                .andExpect(jsonPath("$.items[?(@.id=='" + ruleA + "')]").isEmpty())
                .andExpect(jsonPath("$.items[?(@.id=='" + ruleB + "')]").isNotEmpty());

        // 执行面：A 的报警只触发 A 的规则——B 的规则（同为 FIRE）不因 A 的事件执行
        mvc.perform(post("/api/v1/alarms/events").header("Authorization", bearerA)
                        .contentType("application/json")
                        .content("{\"id\":\"chain-alarm-" + suffix + "\",\"sourceDeviceId\":\"cam-a\","
                                + "\"sourceDeviceName\":\"cam\",\"eventType\":\"FIRE\",\"severity\":\"CRITICAL\","
                                + "\"description\":\"chain\",\"lat\":39.9,\"lon\":116.3,\"alt\":0,"
                                + "\"timestampMs\":" + System.currentTimeMillis() + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.executions[?(@.ruleId=='" + ruleA + "')]").isNotEmpty())
                .andExpect(jsonPath("$.executions[?(@.ruleId=='" + ruleB + "')]").isEmpty());

        // 联动日志同样各见各的
        mvc.perform(get("/api/v1/alarms/linkage-logs").header("Authorization", bearerA))
                .andExpect(jsonPath("$.items[?(@.ruleId=='" + ruleA + "')]").isNotEmpty())
                .andExpect(jsonPath("$.items[?(@.ruleId=='" + ruleB + "')]").isEmpty());
        mvc.perform(get("/api/v1/alarms/linkage-logs").header("Authorization", bearerB))
                .andExpect(jsonPath("$.items[?(@.ruleId=='" + ruleA + "')]").isEmpty());
    }

    // ==================== 二轮 H6：按 id 的资源控制 ====================

    @Test
    @DisplayName("H6 巡检任务：列表过滤；他租户 get / start / abort / progress / report 按不存在 404；本租户 200")
    void inspectionTasksAreTenantScoped() throws Exception {
        MvcResult created = mvc.perform(post("/api/v1/inspection/tasks").header("Authorization", bearerA)
                        .contentType("application/json")
                        .content("{\"templateId\":\"preset-power-line\",\"sysid\":" + OWNED
                                + ",\"startLat\":39.9,\"startLon\":116.3,"
                                + "\"area\":{\"type\":\"circle\",\"centerLat\":39.9,\"centerLon\":116.3,\"radiusM\":50}}"))
                .andExpect(status().isOk())
                .andReturn();
        String id = JsonPath.read(created.getResponse().getContentAsString(), "$.id");

        mvc.perform(get("/api/v1/inspection/tasks").header("Authorization", bearerB))
                .andExpect(jsonPath("$[?(@.id=='" + id + "')]").isEmpty());
        mvc.perform(get("/api/v1/inspection/tasks/" + id).header("Authorization", bearerB))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/v1/inspection/tasks/" + id + "/start").header("Authorization", bearerB))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/v1/inspection/tasks/" + id + "/abort").header("Authorization", bearerB))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/inspection/tasks/" + id + "/progress").header("Authorization", bearerB))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/inspection/reports/" + id).header("Authorization", bearerB))
                .andExpect(status().isNotFound());

        mvc.perform(get("/api/v1/inspection/tasks/" + id).header("Authorization", bearerA))
                .andExpect(status().isOk());
        mvc.perform(get("/api/v1/inspection/tasks").header("Authorization", bearerA))
                .andExpect(jsonPath("$[?(@.id=='" + id + "')]").isNotEmpty());
    }

    @Test
    @DisplayName("H6 喷洒任务：他租户按 id 读 / 控制 404；本租户 200")
    void sprayTasksAreTenantScoped() throws Exception {
        MvcResult created = mvc.perform(post("/api/v1/spray").header("Authorization", bearerA)
                        .contentType("application/json").content(sprayBody(OWNED)))
                .andExpect(status().isOk())
                .andReturn();
        int id = (int) jsonNumber(created, "$.taskId");

        mvc.perform(get("/api/v1/spray/" + id).header("Authorization", bearerB))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/v1/spray/" + id + "/control").header("Authorization", bearerB)
                        .contentType("application/json").content("{\"action\":\"PAUSE\"}"))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/spray/" + id).header("Authorization", bearerA))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("H6 表演任务：列表过滤；他租户 get / start / abort / actions 404；本租户 200")
    void showTasksAreTenantScoped() throws Exception {
        MvcResult formation = mvc.perform(post("/api/v1/show/formations").header("Authorization", bearerA)
                        .contentType("application/json")
                        .content("{\"name\":\"chain-show-byid\",\"type\":\"LINE\",\"droneCount\":2,\"spacingM\":10}"))
                .andExpect(status().isOk())
                .andReturn();
        String formationId = JsonPath.read(formation.getResponse().getContentAsString(), "$.id");
        MvcResult created = mvc.perform(post("/api/v1/show/tasks").header("Authorization", bearerA)
                        .contentType("application/json")
                        .content(showTaskBody(formationId, OWNED, OWNED2)))
                .andExpect(status().isOk())
                .andReturn();
        String id = JsonPath.read(created.getResponse().getContentAsString(), "$.id");

        mvc.perform(get("/api/v1/show/tasks").header("Authorization", bearerB))
                .andExpect(jsonPath("$..[?(@.id=='" + id + "')]").isEmpty());
        mvc.perform(get("/api/v1/show/tasks/" + id).header("Authorization", bearerB))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/v1/show/tasks/" + id + "/start").header("Authorization", bearerB))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/v1/show/tasks/" + id + "/abort").header("Authorization", bearerB))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/show/tasks/" + id + "/actions").header("Authorization", bearerB))
                .andExpect(status().isNotFound());

        mvc.perform(get("/api/v1/show/tasks/" + id).header("Authorization", bearerA))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("H6 安防设备：他租户 get / 注销 / 置状态 / PTZ 404 且列表不见；本租户 200")
    void surveillanceDevicesAreTenantScoped() throws Exception {
        String camId = "chain-cam-" + (System.nanoTime() % 1_000_000_000L);
        String registerBody = "{\"id\":\"" + camId + "\",\"name\":\"cam\",\"vendor\":\"HIKVISION\","
                + "\"ip\":\"127.0.0.1\",\"port\":1,\"channels\":1,\"username\":\"admin\",\"password\":\"x\"}";
        // 顺带钉住：缺 username 是 400 而不是 500（构造器硬性要求，入口此前不校验）
        mvc.perform(post("/api/v1/surveillance/devices").header("Authorization", bearerA)
                        .contentType("application/json")
                        .content("{\"id\":\"" + camId + "-nouser\",\"vendor\":\"HIKVISION\",\"ip\":\"127.0.0.1\"}"))
                .andExpect(status().isBadRequest());

        mvc.perform(post("/api/v1/surveillance/devices").header("Authorization", bearerA)
                        .contentType("application/json").content(registerBody))
                .andExpect(status().isOk());

        mvc.perform(get("/api/v1/surveillance/devices/" + camId).header("Authorization", bearerB))
                .andExpect(status().isNotFound());
        mvc.perform(delete("/api/v1/surveillance/devices/" + camId).header("Authorization", bearerB))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/v1/surveillance/devices/" + camId + "/status").header("Authorization", bearerB)
                        .contentType("application/json").content("{\"status\":\"OFFLINE\"}"))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/v1/surveillance/devices/" + camId + "/ptz").header("Authorization", bearerB)
                        .contentType("application/json").content("{\"action\":\"STOP\"}"))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/surveillance/devices").header("Authorization", bearerB))
                .andExpect(jsonPath("$.devices[?(@.id=='" + camId + "')]").isEmpty());

        mvc.perform(get("/api/v1/surveillance/devices/" + camId).header("Authorization", bearerA))
                .andExpect(status().isOk());
        mvc.perform(delete("/api/v1/surveillance/devices/" + camId).header("Authorization", bearerA))
                .andExpect(status().isOk());
    }

    /** 通过服务私有入口注入一条归属指定租户的活跃出警记录（不触发真实电机指令）。 */
    private void injectDispatch(String dispatchId, Integer tenant) throws Exception {
        TenantContext.setTenantId(tenant);
        try {
            DispatchResult result = new DispatchResult(dispatchId, DispatchResult.Status.SUCCESS,
                    List.of(new DispatchResult.DispatchedDrone(OWNED, true, 10)), "chain-test");
            Method recordDispatch = AutoDispatchService.class.getDeclaredMethod("recordDispatch",
                    String.class, String.class, long.class, double.class, double.class,
                    DispatchResult.class);
            recordDispatch.setAccessible(true);
            recordDispatch.invoke(autoDispatchService, dispatchId, "chain-alarm-" + dispatchId,
                    System.currentTimeMillis(), 22.5, 113.9, result);
        } finally {
            TenantContext.clear();
        }
    }
}
