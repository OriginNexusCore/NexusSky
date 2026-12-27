package io.aerofleet.cloud.security.chain;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.aerofleet.cloud.gateway.DeviceRegistry;
import io.aerofleet.cloud.gateway.DroneSnapshot;
import io.aerofleet.cloud.health.HealthMonitorService;
import io.aerofleet.cloud.rid.RidStateManager;
import io.aerofleet.cloud.rid.model.BasicIdData;
import io.aerofleet.cloud.security.JwtTokenProvider;
import io.aerofleet.cloud.security.Role;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 机队级读面的**泄露清单**（口径-6，2026-12-27 二轮 H7）：租户域的任何列表 / 态势 / 汇总响应里
 * 都不得出现调用者看不见的设备 sysid。
 * <p>
 * 为什么做成机械清单而不是逐个端点写断言：这类泄露分散在十几个互不相干的控制器里
 * （健康 / 锁定 / 通信态势 / RID / 城市孪生 / 感知 …），每个都是「取全量机队再汇总」的同一种写法，
 * 而且新端点还会继续长出来。这里直接问运行中的 {@code RequestMappingHandlerMapping}，枚举这个上下文里
 * 实际映射的全部<b>无路径变量的 GET</b>（路径带变量的是「按 id 寻址」，归 {@code SysidVisibilityInterceptor}
 * 与各资源入口管），以租户 A 的身份逐个调用，把响应里指向 B 租户飞机的痕迹全部找出来。
 * <p>
 * 判定「痕迹」：JSON 里任何等于 {@value #FOREIGN} 的整数、或内容恰为该编号的字符串。
 * 宁可误报——误报必须在 {@link #ALLOWED} 写明理由；漏报则是别人的飞机编号出现在我方界面。
 * <p>
 * 新端点默认进清单；要豁免只能在 {@link #EXCLUDED} / {@link #ALLOWED} 写明为什么，登记过期的条目会被报出来。
 * 与 {@link TenantSurfaceChainTest} 同一套配置（复用同一 ApplicationContext）。
 * <p>
 * <b>已知盲区（清单「通过」不等于这些端点没泄露）</b>：
 * <ol>
 *   <li>条件装配关着的控制器（{@code @ConditionalOnProperty} 等）在这个上下文里没被映射，不在清单里；</li>
 *   <li>测试上下文里没有 MAVLink 上报，遥测派生的每机状态存储是空的：Mesh、卫星链路、应急通信、
 *       通信质量 / 切换建议、离线报警、锁定（{@code lock()} 会真向飞机发指令并等 ACK）……
 *       种子只写进了健康评分与 RID。这些端点的过滤各自靠服务级单测钉住；新发现的按 decisions §7.7 另立项处理。</li>
 * </ol>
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
@DisplayName("机队级读面泄露清单：租户 A 的响应里不得出现 B 租户的设备 sysid")
class TenantReadLeakInventoryTest {

    /**
     * 本类独占的租户与机号——刻意不用 {@link TenantSurfaceChainTest} 的 7301/7302 与 240–242：
     * {@code TenantInterceptor} 按<b>租户</b>每分钟限流 100 次（全局管理员落 IP 桶），清单一次要打近三百个请求；
     * 共用编号会把别人的配额吃掉，造成那边的偶发 429。
     */
    private static final int OWNED = 239;
    private static final int FOREIGN = 244;
    private static final int FOREIGN2 = 245;
    /** 种进 B 租户飞机标识里的记号：抓「机号嵌在别的字段里」（如 net-rid 的 uasId）的泄露。 */
    private static final String FOREIGN_MARKER = "LEAKB";
    private static final int TENANT_B = 7491;
    /** A 侧轮换用的租户：每 {@link #CHUNK} 个请求换一个，语义不变（都看不见 B 的飞机）。 */
    private static final List<Integer> OPERATOR_TENANTS = List.of(7401, 7411, 7421, 7431);
    private static final List<Integer> ADMIN_TENANTS = List.of(7441, 7451, 7461, 7471);
    private static final int CHUNK = 40;
    private static final ObjectMapper JSON = new ObjectMapper();

    /**
     * 不进清单的端点与理由。
     * <p>
     * 只允许两类：拿不到帧体的长连接 / 流式端点，以及按设计不返回业务数据的端点。
     */
    private static final Map<String, String> EXCLUDED = Map.of(
            "/api/v1/alarms/stream", "SSE 长连接：同步 MockMvc 拿不到帧体；推送面的租户定向另见 HttpAuthChainTest");

    /** 命中 FOREIGN 却不算泄露的端点与理由（键 = 路径）。 */
    private static final Map<String, String> ALLOWED = Map.of();

    /** 必填查询参数的取值覆盖（键 = 路径）；没覆盖的按参数名猜。 */
    private static final Map<String, Map<String, String>> QUERY_OVERRIDES = Map.of();

    /** 每个角色至少要有这么多端点真正被调用到（2xx）——防止「全部报错 ⇒ 没有泄露」的假绿。 */
    private static final int MIN_EXERCISED_PER_ROLE = 60;

    @Autowired
    private MockMvc mvc;
    @Autowired
    private JwtTokenProvider tokens;
    @Autowired
    private DeviceRegistry registry;
    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    private RequestMappingHandlerMapping mappings;
    @Autowired
    private HealthMonitorService health;
    @Autowired
    private RidStateManager rid;

    /** 一个无路径变量的 GET 端点。 */
    private record Endpoint(String path, Method method) {
    }

    @Test
    @Timeout(240)
    @DisplayName("以租户 A 的 OPERATOR / ADMIN 身份调用全部无路径变量的 GET：响应里不得出现 B 租户的飞机编号")
    void fleetLevelReadsDoNotLeakForeignDrones() throws Exception {
        seed();
        Map<String, Endpoint> endpoints = inventory();

        List<String> problems = new ArrayList<>();
        checkRegistryIsFresh(endpoints, "EXCLUDED", EXCLUDED.keySet());
        checkRegistryIsFresh(endpoints, "ALLOWED", ALLOWED.keySet());
        checkRegistryIsFresh(endpoints, "QUERY_OVERRIDES", QUERY_OVERRIDES.keySet());
        assertFalse(endpoints.isEmpty(), "清单是空的：端点枚举失效");

        Map<Role, List<Integer>> tenantsByRole = Map.of(
                Role.OPERATOR, OPERATOR_TENANTS, Role.ADMIN, ADMIN_TENANTS);
        for (Map.Entry<Role, List<Integer>> pass : tenantsByRole.entrySet()) {
            Role role = pass.getKey();
            int exercised = 0;
            int limited = 0;
            Map<String, Integer> notExercised = new TreeMap<>();
            int served = 0;
            String bearer = null;
            for (Endpoint endpoint : endpoints.values()) {
                if (EXCLUDED.containsKey(endpoint.path())) {
                    continue;
                }
                if (served % CHUNK == 0) {
                    int tenant = pass.getValue().get(Math.min(served / CHUNK, pass.getValue().size() - 1));
                    registry.assignTenant(OWNED, tenant);
                    bearer = bearer(role, tenant);
                }
                served++;
                MvcResult result = mvc.perform(requestFor(endpoint, bearer)).andReturn();
                int status = result.getResponse().getStatus();
                if (status == 429) {
                    limited++;
                    notExercised.put(endpoint.path(), status);
                } else if (status >= 200 && status < 300) {
                    exercised++;
                } else {
                    notExercised.put(endpoint.path(), status);
                }
                List<String> hits =
                        foreignHits(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
                if (!hits.isEmpty() && !ALLOWED.containsKey(endpoint.path())) {
                    problems.add(endpoint.path() + " [" + role + "] 泄露 B 租户飞机 " + FOREIGN + "：" + hits);
                }
            }
            if (limited > 0) {
                problems.add("[" + role + "] " + limited + " 个端点被限流（429）——清单没有跑到它们，"
                        + "加租户或调小 CHUNK；限流绝不能成为「没有泄露」的原因");
            }
            if (exercised < MIN_EXERCISED_PER_ROLE) {
                problems.add("[" + role + "] 只有 " + exercised + " 个端点返回 2xx（下限 "
                        + MIN_EXERCISED_PER_ROLE + "）——清单没有真正跑到，先修这里再谈泄露；未跑到的端点："
                        + notExercised);
            }
        }

        assertTrue(problems.isEmpty(), () -> "机队级读面泄露 / 清单失效：\n  " + String.join("\n  ", problems));
    }

    /** B 租户的两架飞机 + B 自己的几类带机号资源：给机队级 / 资源列表端点准备「可能被泄露」的内容。 */
    private void seed() throws Exception {
        registry.registerIfAbsent(OWNED);
        registry.assignTenant(OWNED, OPERATOR_TENANTS.get(0));
        // 把 B 的飞机摆得足够显眼：在线、有位置、有电量、有飞行态——机队级端点什么字段都能带出它们
        decorate(registry.registerIfAbsent(FOREIGN));
        registry.assignTenant(FOREIGN, TENANT_B);
        decorate(registry.registerIfAbsent(FOREIGN2));
        registry.assignTenant(FOREIGN2, TENANT_B);

        String bearerB = bearer(Role.OPERATOR, TENANT_B);
        long suffix = System.nanoTime() % 1_000_000_000L;
        mvc.perform(post("/api/v1/spray").header("Authorization", bearerB)
                .contentType("application/json").content("{\"targetSysid\":" + FOREIGN
                        + ",\"waypoints\":[[39.95,116.35],[39.96,116.36]],\"targetRate\":1,"
                        + "\"capacityMl\":100,\"sprayWidth\":2}")).andReturn();
        mvc.perform(post("/api/v1/inspection/tasks").header("Authorization", bearerB)
                .contentType("application/json").content("{\"templateId\":\"preset-power-line\",\"sysid\":"
                        + FOREIGN + ",\"startLat\":39.95,\"startLon\":116.35,"
                        + "\"area\":{\"type\":\"circle\",\"centerLat\":39.95,\"centerLon\":116.35,\"radiusM\":50}}"))
                .andReturn();
        mvc.perform(post("/api/v1/alarms/events").header("Authorization", bearerB)
                .contentType("application/json").content("{\"id\":\"leak-" + suffix
                        + "\",\"sourceDeviceId\":\"cam-b\",\"sourceDeviceName\":\"cam\",\"eventType\":\"FIRE\","
                        + "\"severity\":\"CRITICAL\",\"description\":\"leak\",\"lat\":39.95,\"lon\":116.35,\"alt\":0,"
                        + "\"timestampMs\":" + System.currentTimeMillis() + "}")).andReturn();

        // 遥测派生的每机状态：能直接从服务入口写入的先种上（健康评分 / RID）。
        // 写不进去的（锁定——lock() 会真向飞机发指令并等 ACK；Mesh、卫星链路、应急通信、通信质量、离线报警——
        // 靠 MAVLink 上报驱动）在这里是空的，清单对那些端点空转，见类注释「已知盲区」。
        for (int sysid : new int[] {FOREIGN, FOREIGN2}) {
            health.updateScore(health.calculateScore(sysid, health.toTelemetry(registry.get(sysid))));
            rid.updateBasicId(sysid, new BasicIdData(1, 1, FOREIGN_MARKER + "-" + sysid));
        }
    }

    private static void decorate(DroneSnapshot drone) {
        drone.online = true;
        drone.lastHeartbeatMs = System.currentTimeMillis();
        drone.lat = 39.95;
        drone.lon = 116.35;
        drone.relativeAlt = 120;
        drone.battery = 55;
        drone.mode = "POSCTL";
        drone.armed = true;
        drone.baseMode = 209;
        drone.systemStatus = 4;
    }

    private String bearer(Role role, int tenantId) {
        return "Bearer " + tokens.generateToken("leak-inventory-" + tenantId + "-" + role, role, tenantId,
                Duration.ofMinutes(10));
    }

    /**
     * 这个上下文里实际映射的无路径变量 GET 端点——直接问 {@link RequestMappingHandlerMapping}，
     * 比扫类文件忠实：条件装配（{@code @ConditionalOnProperty} 等）关着的控制器不会映射，也就不在清单里
     * （这是清单的已知盲区：生产环境多开的开关会多出端点，它们要靠各自的用例或把开关打开的测试上下文覆盖）。
     */
    private Map<String, Endpoint> inventory() {
        Map<String, Endpoint> endpoints = new TreeMap<>();
        mappings.getHandlerMethods().forEach((info, handler) -> {
            if (!info.getMethodsCondition().getMethods().contains(RequestMethod.GET)) {
                return;
            }
            for (String path : info.getDirectPaths()) {
                if (!path.contains("{")) {
                    endpoints.put(path, new Endpoint(path, handler.getMethod()));
                }
            }
        });
        return endpoints;
    }

    private MockHttpServletRequestBuilder requestFor(Endpoint endpoint, String bearer) {
        MockHttpServletRequestBuilder request = get(endpoint.path())
                .header("Authorization", bearer)
                .accept(MediaType.APPLICATION_JSON);
        Map<String, String> overrides = QUERY_OVERRIDES.getOrDefault(endpoint.path(), Map.of());
        for (Parameter parameter : endpoint.method().getParameters()) {
            RequestParam requestParam = parameter.getAnnotation(RequestParam.class);
            if (requestParam == null || !requestParam.required()) {
                continue;
            }
            String name = requestParam.value().isEmpty() ? requestParam.name() : requestParam.value();
            if (name.isEmpty()) {
                name = parameter.getName();
            }
            request.param(name, overrides.getOrDefault(name, defaultValue(name)));
        }
        return request;
    }

    private static String defaultValue(String name) {
        switch (name.toLowerCase(Locale.ROOT)) {
            case "lat": case "latitude": return "39.9";
            case "lon": case "lng": case "longitude": return "116.3";
            case "radius": case "radiusm": return "500";
            case "sysid": return String.valueOf(OWNED);
            case "day": return LocalDate.now().toString();
            case "from": return String.valueOf(System.currentTimeMillis() - 86_400_000L);
            case "to": return String.valueOf(System.currentTimeMillis());
            case "format": return "json";
            case "source": return "all";
            default: return "1";
        }
    }

    /**
     * 在响应里找「指向 B 租户飞机」的痕迹：等于 B 机号的整数、恰为该编号的字符串，
     * 或含 B 机标识记号的字符串。
     */
    private static List<String> foreignHits(String body) throws Exception {
        List<String> hits = new ArrayList<>();
        JsonNode root = null;
        try {
            root = JSON.readTree(body);
        } catch (Exception ignored) {
            // 非 JSON（文件 / 纯文本）：退回正则
        }
        if (root != null && root.isContainerNode()) {
            walk(root, "$", hits);
        } else if (body != null) {
            if (Pattern.compile("(?<![0-9.])" + FOREIGN + "(?![0-9.])").matcher(body).find()
                    || body.contains(FOREIGN_MARKER)) {
                hits.add("<非 JSON 响应体>");
            }
        }
        return hits;
    }

    private static void walk(JsonNode node, String path, List<String> hits) {
        if (node.isObject()) {
            node.fields().forEachRemaining(entry -> walk(entry.getValue(), path + "." + entry.getKey(), hits));
        } else if (node.isArray()) {
            for (int i = 0; i < node.size(); i++) {
                walk(node.get(i), path + "[" + i + "]", hits);
            }
        } else if (node.isIntegralNumber() && node.asLong() == FOREIGN) {
            hits.add(path + "=" + node);
        } else if (node.isTextual()
                && (node.asText().equals(String.valueOf(FOREIGN)) || node.asText().contains(FOREIGN_MARKER))) {
            hits.add(path + "=\"" + node.asText() + "\"");
        }
    }

    private static void checkRegistryIsFresh(Map<String, Endpoint> endpoints, String registry, Set<String> keys) {
        for (String key : keys) {
            assertTrue(endpoints.containsKey(key), () -> registry + " 里的 " + key
                    + " 已不是无路径变量的 GET 端点，请移除登记（清单共 " + endpoints.size()
                    + " 个端点；同前缀的有：" + prefixesUnder(key, endpoints) + "）");
        }
    }

    private static List<String> prefixesUnder(String key, Map<String, Endpoint> endpoints) {
        String prefix = key.substring(0, key.lastIndexOf('/') + 1);
        return endpoints.keySet().stream().filter(p -> p.startsWith(prefix)).limit(8).toList();
    }
}
