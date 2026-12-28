package io.aerofleet.cloud.commadapt;

import io.aerofleet.cloud.gateway.DeviceRegistry;
import io.aerofleet.cloud.security.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CommSituationController 读面租户可见性单测（口径-6，2026-12-28 PR-D）。
 * <p>
 * 通信质量总览 / 切换建议 / 拓扑失败机名单都是遥测派生的机队级列表：租户域只列
 * 调用者可见设备；全局域不变。per-sysid 端点由 SysidVisibilityInterceptor +
 * {@code registry.get} 守卫，不在此重复。
 */
@DisplayName("通信自适应读面租户可见性（口径-6，PR-D）")
class CommSituationTenantVisibilityTest {

    /** 租户 7：设备 1；租户 8：设备 2。 */
    private LinkQualityMonitor monitor;
    private CommAdaptConfig config;
    private DeviceRegistry registry;
    private FailoverManager failoverManager;
    private CommSituationController controller;

    @BeforeEach
    void setUp() {
        monitor = new LinkQualityMonitor();
        config = new CommAdaptConfig();
        registry = new DeviceRegistry();
        registry.registerIfAbsent(1);
        registry.assignTenant(1, 7);
        registry.registerIfAbsent(2);
        registry.assignTenant(2, 8);
        // 推荐列表用桩 router 固定返回两台切换建议，不受模拟链路质量随机性影响
        AdaptiveRouter router = new AdaptiveRouter(monitor, config) {
            @Override
            public Map<Integer, SwitchDecision> getRecommendations() {
                Map<Integer, SwitchDecision> out = new LinkedHashMap<>();
                out.put(1, new SwitchDecision(1, LinkQuality.LinkType.MESH, LinkQuality.LinkType.SATELLITE,
                        30, 80, "weak", SwitchDecision.Urgency.IMMEDIATE));
                out.put(2, new SwitchDecision(2, LinkQuality.LinkType.MESH, LinkQuality.LinkType.SATELLITE,
                        30, 80, "weak", SwitchDecision.Urgency.IMMEDIATE));
                return out;
            }
        };
        failoverManager = new FailoverManager(monitor, router, config);
        controller = new CommSituationController(monitor, router, failoverManager, config, registry);
    }

    @AfterEach
    void clearTenant() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("quality/fleet 按可见性过滤：租户 7 只见设备 1，租户 8 只见设备 2，全局域见两台")
    void fleetQualityFiltersByTenant() {
        monitor.collectQuality(1);
        monitor.collectQuality(2);

        TenantContext.setTenantId(7);
        Map<String, Object> body7 = controller.getFleetQuality().getBody();
        assertThat(body7).isNotNull();
        assertThat(body7.get("total")).isEqualTo(1);
        assertThat(items(body7)).extracting(i -> i.get("sysid")).containsExactly(1);

        TenantContext.setTenantId(8);
        Map<String, Object> body8 = controller.getFleetQuality().getBody();
        assertThat(body8).isNotNull();
        assertThat(body8.get("total")).isEqualTo(1);
        assertThat(items(body8)).extracting(i -> i.get("sysid")).containsExactly(2);

        TenantContext.clear();
        Map<String, Object> global = controller.getFleetQuality().getBody();
        assertThat(global).isNotNull();
        assertThat(global.get("total")).isEqualTo(2);
    }

    @Test
    @DisplayName("recommendations 按 sysid 可见性逐条过滤")
    void recommendationsFilterByTenant() {
        TenantContext.setTenantId(7);
        Map<String, Object> body7 = controller.getRecommendations().getBody();
        assertThat(body7).isNotNull();
        assertThat(body7.get("total")).isEqualTo(1);
        assertThat(items(body7)).extracting(i -> i.get("sysid")).containsExactly(1);

        TenantContext.setTenantId(8);
        Map<String, Object> body8 = controller.getRecommendations().getBody();
        assertThat(body8).isNotNull();
        assertThat(body8.get("total")).isEqualTo(1);
        assertThat(items(body8)).extracting(i -> i.get("sysid")).containsExactly(2);

        TenantContext.clear();
        Map<String, Object> global = controller.getRecommendations().getBody();
        assertThat(global).isNotNull();
        assertThat(global.get("total")).isEqualTo(2);
    }

    @Test
    @DisplayName("topology 的 failedDrones 只列调用者可见设备，failedCount 同步")
    void topologyFailedDronesFilterByTenant() {
        config.setFailoverThreshold(100);
        monitor.collectQuality(1);
        monitor.collectQuality(2);
        for (int i = 0; i < 3; i++) {
            failoverManager.detectFailure(1);
            failoverManager.detectFailure(2);
        }
        assertThat(failoverManager.getFailedDrones()).containsExactlyInAnyOrder(1, 2);

        TenantContext.setTenantId(7);
        Map<String, Object> topo7 = controller.getTopology().getBody();
        assertThat(topo7).isNotNull();
        assertThat((List<Integer>) topo7.get("failedDrones")).containsExactly(1);
        assertThat(topo7.get("failedCount")).isEqualTo(1);

        TenantContext.setTenantId(8);
        Map<String, Object> topo8 = controller.getTopology().getBody();
        assertThat(topo8).isNotNull();
        assertThat((List<Integer>) topo8.get("failedDrones")).containsExactly(2);
        assertThat(topo8.get("failedCount")).isEqualTo(1);

        TenantContext.clear();
        Map<String, Object> topoGlobal = controller.getTopology().getBody();
        assertThat(topoGlobal).isNotNull();
        assertThat((List<Integer>) topoGlobal.get("failedDrones")).containsExactlyInAnyOrder(1, 2);
        assertThat(topoGlobal.get("failedCount")).isEqualTo(2);
    }

    @Test
    @DisplayName("per-sysid 端点：租户 7 查设备 2 的质量按未注册 404")
    void perSysidEndpointHidesForeignDevice() {
        monitor.collectQuality(2);
        TenantContext.setTenantId(7);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> controller.getQuality(2))
                .isInstanceOf(io.aerofleet.cloud.api.exception.ApiExceptionHandler.NotFoundException.class);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> items(Map<String, Object> body) {
        return (List<Map<String, Object>>) body.get("items");
    }
}
