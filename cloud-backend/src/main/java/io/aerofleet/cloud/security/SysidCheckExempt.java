package io.aerofleet.cloud.security;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 豁免 {@link SysidVisibilityBodyAdvice} 对请求体 sysid 的自动租户可见性校验。
 * <p>
 * 只给「自己有等价的、更贴合业务的契约」的端点用（例如签发设备 API Key：
 * 跨租户 403、未登记 404、非法 400），且必须在 {@code reason} 写明原因——
 * 覆盖测试 {@code SysidBodyAdviceCoverageTest} 会列出全仓豁免点供审计。
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface SysidCheckExempt {
    /** 为什么豁免（必填，非空）。 */
    String reason();
}
