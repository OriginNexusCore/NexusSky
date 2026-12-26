package io.aerofleet.cloud.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * OpenAPI 导出的覆盖面契约：{@code /api/v1/openapi/json} 必须导出全仓 Controller，
 * 而不只是 {@code springdoc.packages-to-scan} 里最初那 4 个包。
 * <p>
 * 2026-12-16 发现两个问题，本测试同时钉住：
 * <ol>
 *   <li>扫描范围只有 api/mission/vision/telemetry，dock/show/defect/delivery2/orch
 *       等大量 Controller 根本不在 spec 里；</li>
 *   <li>导出端直接调 {@code OpenAPIService.build()}，在请求上下文之外 mappingsMap
 *       为空 ⇒ 导出 JSON 的 {@code paths={}}（实测 paths=0）。</li>
 * </ol>
 * 修复后：导出走 {@code OpenApiWebMvcResource}（遍历 HandlerMapping），扫描范围改为
 * {@code io.aerofleet.cloud}，操作数与代码实测的 440 端点一致。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "springdoc.api-docs.enabled=true",
        "springdoc.packages-to-scan=io.aerofleet.cloud",
        "springdoc.paths-to-match=/api/v1/**",
        "springdoc.cache.disabled=true",
        "aerofleet.test.fault-endpoint-enabled=true"
})
@DisplayName("OpenAPI 导出覆盖全仓 Controller")
class OpenApiCoverageTest {

    @Autowired
    private org.springframework.context.ApplicationContext context;

    private static final Set<String> METHODS = Set.of(
            "get", "post", "put", "delete", "patch", "head", "options", "trace");

    private static long operations(JsonNode paths) {
        long count = 0;
        for (JsonNode path : paths) {
            for (String method : METHODS) {
                if (path.has(method)) {
                    count++;
                }
            }
        }
        return count;
    }

    @Test
    @DisplayName("导出端点返回非空 spec，覆盖此前四个包之外的 Controller，操作数=440")
    void exportEndpointCoversAllControllerPackages() throws Exception {
        OpenApiExportController controller = context.getBean(OpenApiExportController.class);
        MockHttpServletRequest request =
                new MockHttpServletRequest("GET", "/api/v1/openapi/json");

        ResponseEntity<String> response = controller.exportJson(request);
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getBody()).isNotBlank();

        JsonNode paths = new ObjectMapper().readTree(response.getBody()).path("paths");
        System.out.println("[openapi-coverage] paths=" + paths.size()
                + " operations=" + operations(paths));

        assertThat(paths.size()).as("导出 spec 不能是空 paths").isGreaterThan(0);
        assertThat(paths.has("/api/v1/docks")).as("dock Controller 必须在 spec 里").isTrue();
        assertThat(paths.has("/api/v1/show/tasks")).as("show Controller 必须在 spec 里").isTrue();
        assertThat(paths.has("/api/v1/delivery2/tasks")).as("delivery2 必须在 spec 里").isTrue();
        assertThat(paths.has("/api/v1/orch/plans")).as("orch 必须在 spec 里").isTrue();

        assertThat(operations(paths))
                .as("440 端点口径（scripts/count-rest-endpoints.py）")
                .isEqualTo(440);
    }
}
