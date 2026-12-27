package io.aerofleet.cloud.security;

import io.aerofleet.cloud.api.exception.ApiExceptionHandler.NotFoundException;
import io.aerofleet.cloud.gateway.DeviceRegistry;
import org.springframework.stereotype.Component;

/**
 * 设备寻址（sysid）的**唯一租户可见性口径**（2026-12-27 立项 H2）。
 * <p>
 * 口径（与 {@link DeviceRegistry#get} / {@code SysidVisibilityInterceptor} 同源）：
 * <ol>
 *   <li>设备绑定 Key（{@link ApiKeyContext#getSysid()} 非空）只能寻址自己那台——
 *       别的 sysid 一律不可见（含同租户的其它设备）；</li>
 *   <li>无租户域（{@link TenantContext#isGlobalScope()}：全局管理员 / dev / 后台线程）→ 全可见；</li>
 *   <li>否则 {@code registry.get(sysid) != null}：已登记且归属当前租户才可见；
 *       {@link TenantContext#NO_ACCESS} 恒不可见；未登记 / 未归属设备不可见（严格口径）。</li>
 * </ol>
 * <p>
 * 可见性判定**不泄露存在性**：{@link #requireVisible(int)} 对「不存在」与「不可见」一律抛
 * {@link NotFoundException}（404，文案 {@code sysid N unknown or not visible}），
 * 与 {@code SysidVisibilityInterceptor} 对路径 sysid 的响应一致。
 * <p>
 * 使用面：请求体/查询参数里的 sysid（拦截器与 {@code SysidVisibilityBodyAdvice} 自动调用）、
 * 列表/按 ID 查询的控制器过滤，以及资源归属判定（H3）。
 */
@Component
public class TenantVisibilityGuard {

    private final DeviceRegistry registry;

    public TenantVisibilityGuard(DeviceRegistry registry) {
        this.registry = registry;
    }

    /** 当前租户域是否能看到该设备 sysid。 */
    public boolean isVisible(int sysid) {
        return isVisible(registry, sysid);
    }

    /** 不可见（含不存在）统一 404；文案与 SysidVisibilityInterceptor 一致。 */
    public void requireVisible(int sysid) {
        requireVisible(registry, sysid);
    }

    /**
     * 口径的本体（静态）：已经持有 {@link DeviceRegistry} 的服务直接调用，
     * 不必为了这一处判定再注入守卫实例——判定逻辑仍然只在这一个类里。
     */
    public static boolean isVisible(DeviceRegistry registry, int sysid) {
        Integer bound = ApiKeyContext.getSysid();
        if (bound != null && bound != sysid) {
            return false;
        }
        if (TenantContext.isNoAccess()) {
            return false;
        }
        if (TenantContext.isGlobalScope()) {
            return true;
        }
        return registry != null && registry.get(sysid) != null;
    }

    /** {@link #requireVisible(int)} 的静态形态，语义相同。 */
    public static void requireVisible(DeviceRegistry registry, int sysid) {
        if (!isVisible(registry, sysid)) {
            throw new NotFoundException("sysid " + sysid + " unknown or not visible");
        }
    }
}
