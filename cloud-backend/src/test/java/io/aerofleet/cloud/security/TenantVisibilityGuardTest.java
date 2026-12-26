package io.aerofleet.cloud.security;

import io.aerofleet.cloud.api.exception.ApiExceptionHandler.NotFoundException;
import io.aerofleet.cloud.gateway.DeviceRegistry;
import io.aerofleet.cloud.gateway.DroneSnapshot;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link TenantVisibilityGuard} 单元测试（2026-12-27 立项 H2）。
 * <p>
 * 钉住设备寻址的**唯一可见性口径**：全局域全见；租户域以 registry.get 为准；
 * NO_ACCESS 恒不可见；设备绑定 Key 只能寻址自己那台；不可见与不存在同一 404 文案。
 */
@DisplayName("TenantVisibilityGuard：设备寻址唯一可见性口径")
class TenantVisibilityGuardTest {

    private final DeviceRegistry registry = mock(DeviceRegistry.class);
    private final TenantVisibilityGuard guard = new TenantVisibilityGuard(registry);

    @AfterEach
    void clean() {
        TenantContext.clear();
        ApiKeyContext.clear();
    }

    @Test
    @DisplayName("全局域（无租户）全可见，即便 registry 里没有这台")
    void globalScopeSeesEverything() {
        assertThat(guard.isVisible(42)).isTrue();
        guard.requireVisible(42); // 不抛即通过
    }

    @Test
    @DisplayName("租户域：registry 可见才可见；不可见 requireVisible 抛 404 文案")
    void tenantScopeUsesRegistryVisibility() {
        TenantContext.setTenantId(7);
        when(registry.get(42)).thenReturn(new DroneSnapshot(42));
        assertThat(guard.isVisible(42)).isTrue();

        when(registry.get(99)).thenReturn(null);
        assertThat(guard.isVisible(99)).isFalse();
        assertThatThrownBy(() -> guard.requireVisible(99))
                .isInstanceOf(NotFoundException.class)
                .hasMessage("sysid 99 unknown or not visible");
    }

    @Test
    @DisplayName("NO_ACCESS 什么都不可见")
    void noAccessSeesNothing() {
        TenantContext.setTenantId(TenantContext.NO_ACCESS);
        when(registry.get(42)).thenReturn(new DroneSnapshot(42));
        assertThat(guard.isVisible(42)).isFalse();
    }

    @Test
    @DisplayName("设备绑定 Key 只能寻址自己那台（同租户其它设备也不可见）")
    void boundDeviceKeyOnlySeesItsOwnSysid() {
        TenantContext.setTenantId(7);
        ApiKeyContext.set("k-1", 7, "[ingest]", "OPERATOR", 42);
        when(registry.get(42)).thenReturn(new DroneSnapshot(42));
        when(registry.get(43)).thenReturn(new DroneSnapshot(43));

        assertThat(guard.isVisible(42)).isTrue();
        assertThat(guard.isVisible(43)).isFalse();
    }

    @Test
    @DisplayName("registry 缺失时租户域 fail-closed")
    void nullRegistryIsFailClosedForTenantScope() {
        TenantVisibilityGuard noRegistry = new TenantVisibilityGuard(null);
        TenantContext.setTenantId(7);
        assertThat(noRegistry.isVisible(42)).isFalse();
    }
}
