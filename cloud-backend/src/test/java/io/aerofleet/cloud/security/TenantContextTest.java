package io.aerofleet.cloud.security;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link TenantContext#canAccess(Integer)} 的口径测试（2026-12-27 二轮口径-3：未归属资源仅全局可见）。
 * <p>
 * 这个方法要替换掉散落在各服务里的租户判定，所以三态 × 「归属 / 他租户 / 未归属 / 哨兵污染」
 * 每一格都要有正向断言——任何一格缺失，对应分支被改坏都不会红。
 */
@DisplayName("TenantContext.canAccess 资源归属口径")
class TenantContextTest {

    private static final int TENANT = 7;
    private static final int OTHER_TENANT = 8;

    @AfterEach
    void tearDown() {
        TenantContext.clear();
        ApiKeyContext.clear();
    }

    @Test
    @DisplayName("全局域（无上下文）：归属 / 未归属 / 他租户 / 哨兵污染的资源全可见")
    void globalScopeSeesEverything() {
        assertTrue(TenantContext.canAccess(TENANT));
        assertTrue(TenantContext.canAccess(OTHER_TENANT));
        assertTrue(TenantContext.canAccess(null));
        assertTrue(TenantContext.canAccess(TenantContext.NO_ACCESS));
    }

    @Test
    @DisplayName("租户域：只见本租户归属的资源；他租户与未归属都不可见")
    void tenantSeesOnlyOwnResources() {
        TenantContext.setTenantId(TENANT);

        assertTrue(TenantContext.canAccess(TENANT));
        assertFalse(TenantContext.canAccess(OTHER_TENANT), "他租户的资源不可见");
        assertFalse(TenantContext.canAccess(null), "未归属资源仅全局可见——这一格是口径-3 的全部内容");
    }

    @Test
    @DisplayName("NO_ACCESS：什么都不可见，包括被哨兵值污染的资源行")
    void noAccessSeesNothing() {
        TenantContext.setTenantId(TenantContext.NO_ACCESS);

        assertFalse(TenantContext.canAccess(TENANT));
        assertFalse(TenantContext.canAccess(null));
        assertFalse(TenantContext.canAccess(TenantContext.NO_ACCESS),
                "哨兵值永不入库；万一入了几行，也不得让无归属调用者据此互相看见");
    }

    @Test
    @DisplayName("API Key 的租户优先于 JWT 上下文（与 getEffectiveTenantId 同序）")
    void apiKeyTenantTakesPrecedence() {
        TenantContext.setTenantId(TENANT);
        ApiKeyContext.set("key-1", OTHER_TENANT, null, null);

        assertTrue(TenantContext.canAccess(OTHER_TENANT));
        assertFalse(TenantContext.canAccess(TENANT), "有效租户取 API Key 的，JWT 上下文里的那个不算");
    }

    @Test
    @DisplayName("设备 Key 不带租户时回落到 JWT 上下文")
    void fallsBackToJwtContextWhenApiKeyHasNoTenant() {
        TenantContext.setTenantId(TENANT);
        ApiKeyContext.set("device-key", null, null, null, 241);

        assertTrue(TenantContext.canAccess(TENANT));
        assertFalse(TenantContext.canAccess(null));
    }
}
