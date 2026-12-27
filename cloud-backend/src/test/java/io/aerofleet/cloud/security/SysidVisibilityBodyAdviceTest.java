package io.aerofleet.cloud.security;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.MethodParameter;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * {@link SysidVisibilityBodyAdvice} 单元测试（2026-12-27 立项 H2）。
 * <p>
 * 钉住请求体 sysid 提取与守卫语义：DTO 记录 / Map / sysids 数组 / targetSysids 数组；
 * sysid &lt;= 0 跳过（部分更新 DTO 默认 0）；全局域直通；{@link SysidCheckExempt} 豁免生效。
 */
@DisplayName("SysidVisibilityBodyAdvice：请求体 sysid 统一可见性守卫")
class SysidVisibilityBodyAdviceTest {

    static class SysidDto {
        private final int sysid;

        SysidDto(int sysid) {
            this.sysid = sysid;
        }
    }

    static class FleetDto {
        private final List<Integer> sysids;

        FleetDto(List<Integer> sysids) {
            this.sysids = sysids;
        }
    }

    record PayloadDto(List<Integer> targetSysids) {
    }

    static class PlainTarget {
        @SuppressWarnings("unused")
        public void handle(SysidDto dto) {
        }
    }

    static class ExemptTarget {
        @SysidCheckExempt(reason = "unit test")
        @SuppressWarnings("unused")
        public void handle(SysidDto dto) {
        }
    }

    private final TenantVisibilityGuard guard = mock(TenantVisibilityGuard.class);
    private final SysidVisibilityBodyAdvice advice = new SysidVisibilityBodyAdvice(guard);

    @AfterEach
    void clean() {
        TenantContext.clear();
    }

    private static MethodParameter param(Class<?> type, String method) throws Exception {
        Method m = type.getDeclaredMethod(method, SysidDto.class);
        return new MethodParameter(m, 0);
    }

    @Test
    @DisplayName("DTO 顶层 sysid 字段：租户域下 requireVisible 被调用")
    void dtoSysidIsChecked() {
        TenantContext.setTenantId(7);
        advice.afterBodyRead(new SysidDto(42), null, null, null, null);
        verify(guard).requireVisible(42);
    }

    @Test
    @DisplayName("Map 的 sysid 与 sysids/targetSysids 数组：逐项校验")
    void mapAndListKeysAreChecked() {
        TenantContext.setTenantId(7);
        advice.afterBodyRead(Map.of("sysid", 42), null, null, null, null);
        verify(guard).requireVisible(42);

        advice.afterBodyRead(new PayloadDto(List.of(5, 6)), null, null, null, null);
        verify(guard).requireVisible(5);
        verify(guard).requireVisible(6);

        advice.afterBodyRead(new FleetDto(List.of(8)), null, null, null, null);
        verify(guard).requireVisible(8);

        advice.afterBodyRead(Map.of("targetSysids", List.of(9)), null, null, null, null);
        verify(guard).requireVisible(9);
    }

    @Test
    @DisplayName("sysid <= 0 跳过（部分更新 DTO 的默认 0 不是设备引用）")
    void nonPositiveSysidIsSkipped() {
        TenantContext.setTenantId(7);
        advice.afterBodyRead(new SysidDto(0), null, null, null, null);
        advice.afterBodyRead(Map.of("sysid", -1), null, null, null, null);
        verify(guard, never()).requireVisible(anyInt());
    }

    @Test
    @DisplayName("无 sysid 的请求体不触发守卫")
    void bodyWithoutSysidIsNotChecked() {
        TenantContext.setTenantId(7);
        advice.afterBodyRead(Map.of("name", "x"), null, null, null, null);
        verify(guard, never()).requireVisible(anyInt());
    }

    @Test
    @DisplayName("全局域：supports=false 且 afterBodyRead 直通（dev/test/后台线程不受影响）；返回体原样带回")
    void globalScopePassesThrough() throws Exception {
        MethodParameter p = param(PlainTarget.class, "handle");
        org.assertj.core.api.Assertions.assertThat(advice.supports(p, null, null)).isFalse();

        SysidDto body = new SysidDto(42);
        Object returned = advice.afterBodyRead(body, null, p, null, null);
        org.assertj.core.api.Assertions.assertThat(returned).isSameAs(body);
        verify(guard, never()).requireVisible(anyInt());
    }

    @Test
    @DisplayName("租户域：普通端点 supports=true；@SysidCheckExempt 端点 supports=false")
    void exemptAnnotationSkipsEndpoint() throws Exception {
        TenantContext.setTenantId(7);
        org.assertj.core.api.Assertions.assertThat(
                advice.supports(param(PlainTarget.class, "handle"), null, null)).isTrue();
        org.assertj.core.api.Assertions.assertThat(
                advice.supports(param(ExemptTarget.class, "handle"), null, null)).isFalse();
    }

    @Test
    @DisplayName("键集里的每个名字都真实生效（防止「登记了键但提取漏了」）：逐个键单独送一个机号")
    void everyRegisteredKeyIsHonoured() {
        TenantContext.setTenantId(7);
        int sysid = 100;
        for (String key : SysidVisibilityBodyAdvice.SYSID_KEYS) {
            sysid++;
            advice.afterBodyRead(Map.of(key, sysid), null, null, null, null);
            verify(guard).requireVisible(sysid);
        }
    }

    @Test
    @DisplayName("二轮新增键的列表形态（2026-12-27 H5）：droneSysids / targetSysids / leaderSysid 逐项校验")
    void roundTwoListKeysAreChecked() {
        TenantContext.setTenantId(7);

        advice.afterBodyRead(Map.of("droneSysids", List.of(14, 15)), null, null, null, null);
        verify(guard).requireVisible(14);
        verify(guard).requireVisible(15);
        advice.afterBodyRead(Map.of("targetSysids", List.of(16, 17)), null, null, null, null);
        verify(guard).requireVisible(16);
        verify(guard).requireVisible(17);
        advice.afterBodyRead(Map.of("leaderSysid", 18), null, null, null, null);
        verify(guard).requireVisible(18);
    }

    @Test
    @DisplayName("Iterable 请求体（列表）：逐元素提取——Map 元素与 POJO 元素都校验（列表包装绕不过守卫）")
    void iterableBodyElementsAreChecked() {
        TenantContext.setTenantId(7);

        advice.afterBodyRead(List.of(Map.of("sysid", 21)), null, null, null, null);
        verify(guard).requireVisible(21);

        advice.afterBodyRead(List.of(new SysidDto(22)), null, null, null, null);
        verify(guard).requireVisible(22);
    }
}
