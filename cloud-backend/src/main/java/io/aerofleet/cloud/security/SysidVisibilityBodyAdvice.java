package io.aerofleet.cloud.security;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.RequestBodyAdviceAdapter;

import java.lang.reflect.Field;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * JSON 请求体里设备 sysid 的**统一租户可见性守卫**（2026-12-27 立项 H2）。
 * <p>
 * 为什么是 {@code RequestBodyAdvice} 而不是每个 controller 补一行 if：
 * sysid 放在请求体里的端点（调度预约 / 热成像 / 多光谱 / Mesh 载荷 / ROC 机队绑定 / 维护记录 …）
 * 不经过 {@code SysidVisibilityInterceptor}（它只看路径与查询参数），且 2026-12-21 的清单
 * 并不完整（漏了 multispectral / mesh payload 等）。在消息转换完成后统一看一眼请求体：
 * 顶层出现 {@code sysid}（数字）、{@code sysids}（数字数组）、{@code targetSysids}（数字数组）
 * 就按 {@link TenantVisibilityGuard} 的口径逐项 {@code requireVisible}（严格：未登记/不可见一律 404）。
 * 新端点无需记得调用即自动受保护。
 * <p>
 * 例外：全局域（{@link TenantContext#isGlobalScope()}，含 dev/test 与后台线程）直接跳过；
 * {@code sysid <= 0}（例如部分更新 DTO 的默认 0）跳过；带 {@link SysidCheckExempt} 的端点跳过。
 */
@RestControllerAdvice
public class SysidVisibilityBodyAdvice extends RequestBodyAdviceAdapter {

    /**
     * 识别的请求体顶层键。
     * <p>
     * 口径-4（2026-12-27 二轮 H5）：**设备引用字段以 {@code Sysid} / {@code Sysids} 结尾**，被引用的无人机
     * 必须对调用者可见（任务创建 / 绑定时的设备归属）。一轮只认前三个键，于是 {@code targetSysid}
     * （喷洒 / 配送）、{@code leaderSysid}（编队长机）、{@code droneSysids}（表演）都从守卫旁边走了过去。
     * <p>
     * 刻意**不**收录的同形字段（只具元数据意义，不指向被控设备，登记见
     * {@code SysidBodyFieldCoverageTest}）：{@code toSysid}（基站切换消息里的目标，不是无人机）、
     * {@code relayDroneSysid}（LoRa 回传的中继机）、{@code sourceSysid}（空地协同的来源机）、
     * {@code droneSysid}（机巢的托管机：注册与 OSD 更新绑定由 {@code DockService.validateDroneBinding}
     * 按机巢归属校验，口径更严，不走这里）。
     */
    static final List<String> SYSID_KEYS = List.of(
            "sysid", "sysids", "targetSysids",
            "targetSysid", "leaderSysid", "assignedSysid", "droneSysids");

    private static final Logger log = LoggerFactory.getLogger(SysidVisibilityBodyAdvice.class);

    private final TenantVisibilityGuard guard;

    public SysidVisibilityBodyAdvice(TenantVisibilityGuard guard) {
        this.guard = guard;
    }

    @Override
    public boolean supports(MethodParameter methodParameter, Type targetType,
                            Class<? extends HttpMessageConverter<?>> converterType) {
        if (TenantContext.isGlobalScope()) {
            return false;
        }
        return methodParameter.getMethodAnnotation(SysidCheckExempt.class) == null;
    }

    @Override
    public Object afterBodyRead(Object body, HttpInputMessage inputMessage, MethodParameter parameter,
                                Type targetType, Class<? extends HttpMessageConverter<?>> converterType) {
        if (TenantContext.isGlobalScope()) {
            return body;
        }
        List<Integer> sysids = extract(body);
        for (int sysid : sysids) {
            if (sysid > 0) {
                guard.requireVisible(sysid);
            }
        }
        return body;
    }

    /** 从请求体对象提取顶层设备引用（Map / 记录 / POJO 字段；Iterable 逐元素）。 */
    static List<Integer> extract(Object body) {
        List<Integer> out = new ArrayList<>();
        if (body == null) {
            return out;
        }
        if (body instanceof Map<?, ?> map) {
            for (String key : SYSID_KEYS) {
                addValue(out, map.get(key));
            }
            return out;
        }
        if (body instanceof Iterable<?> items && !(body instanceof CharSequence)) {
            for (Object item : items) {
                if (item instanceof Map<?, ?> || (!isJdkType(item))) {
                    out.addAll(extract(item));
                }
            }
            return out;
        }
        if (isJdkType(body)) {
            return out;
        }
        for (String key : SYSID_KEYS) {
            Field f = findField(body.getClass(), key);
            if (f != null) {
                try {
                    f.setAccessible(true);
                    addValue(out, f.get(body));
                } catch (ReflectiveOperationException | RuntimeException e) {
                    // 读不到就当没有（真正的业务校验仍由控制器完成）
                    log.debug("请求体 sysid 反射读取失败 type={} field={}: {}",
                            body.getClass().getSimpleName(), key, e.getMessage());
                }
            }
        }
        return out;
    }

    private static boolean isJdkType(Object o) {
        return o == null || o.getClass().getName().startsWith("java.");
    }

    private static void addValue(List<Integer> out, Object value) {
        if (value instanceof Number n) {
            out.add(n.intValue());
        } else if (value instanceof Iterable<?> it) {
            for (Object item : it) {
                if (item instanceof Number n) {
                    out.add(n.intValue());
                }
            }
        }
    }

    private static Field findField(Class<?> type, String name) {
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                return c.getDeclaredField(name);
            } catch (NoSuchFieldException e) {
                // 继续往上找（父类链上可能有同名字段）
                log.trace("请求体类型 {} 无字段 {}，继续查父类", c.getSimpleName(), name);
            }
        }
        return null;
    }
}
