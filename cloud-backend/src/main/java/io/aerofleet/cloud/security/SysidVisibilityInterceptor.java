package io.aerofleet.cloud.security;

import io.aerofleet.cloud.gateway.DeviceRegistry;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.convert.ConversionService;
import org.springframework.core.convert.support.DefaultConversionService;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;

import java.util.Map;

/**
 * 路径带 {@code {sysid}} 的端点统一做租户可见性守卫。
 * <p>
 * <b>为什么放拦截器而不是逐个控制器加</b>：可见性判断此前只在 {@code DroneController.require()}
 * 与个别控制器里有。2026-12-21 审计按 {@code @PathVariable("sysid")} 扫全仓，另有 11 个控制器
 * 共 25 个端点直接拿 sysid 调下游服务——视频流启停、语音广播、视觉环绕（会给无人机下飞行任务）、
 * 配送控制、指派长机……任何租户的操作员枚举 1~255 就能对<b>别租户的无人机</b>下令。
 * 逐个补等于每新增一个端点都要记得补；按路径变量名集中拦截则对新端点自动生效。
 * <p>
 * <b>规则</b>（与 {@link DeviceRegistry#get} / {@code DroneController.require()} 同口径）：
 * <ol>
 *   <li>sysid 不是已登记的设备（基站、卫星、地面中继等基础设施，或压根不存在）⇒ 放行，
 *       交控制器按原语义处理。基础设施本就没有租户归属，属公共态势；</li>
 *   <li>已登记，且对当前租户域可见 ⇒ 放行；</li>
 *   <li>已登记但不可见（他租户的设备，或未归属设备而当前会话带租户域 / {@link TenantContext#NO_ACCESS}）
 *       ⇒ 404 {@code {"error":"sysid N unknown or not visible"}}——不泄露存在性，控制器不被触达。</li>
 * </ol>
 * 无租户域的会话（全局管理员、dev-mode、未带租户的凭证）在 {@link DeviceRegistry} 那里本就是全可见，
 * 单租户私有化部署不受影响。
 * <p>
 * <b>设备 Key 只能寻址自己那台</b>：{@link ApiKeyContext#getSysid()} 非空表示这是绑定单台设备的 Key
 * （签发时写明「绑定单台设备」，但此前没有任何执行点——一把绑单机的 Key 可以操作整个租户的设备）。
 * 这类 Key 访问别的 sysid 一律按不可见拒绝，不看租户。
 * <p>
 * <b>解析必须与控制器绑定同源</b>：Spring 给 {@code @PathVariable int} 绑定值时接受 {@code 0x} 前缀、
 * 正负号，并忽略内部空白（{@code 1%202} 绑成 12）。守卫若自己写一套更严格的解析并在解析失败时放行，
 * 就会留下「守卫看不懂、控制器却绑得上」的缝（{@code /video-stream/0x1/start}）。所以这里用 Spring
 * 同一套转换器取值，且<b>解析不出来一律拒绝</b>——全仓 {@code {sysid}} 路径变量都是 int，
 * 解析不出来的请求控制器本来也绑不上。
 * <p>
 * <b>覆盖路径变量 + 查询参数</b>（2026-12-27 立项 H2）：路径 {@code {sysid}} 与查询 {@code ?sysid=}
 * 都按上述口径守卫；请求体里的 sysid 由 {@link SysidVisibilityBodyAdvice} 统一校验（不经此处）。
 * 租户上下文由过滤器链写入、拦截器只读；异步派发（SSE）线程上上下文可能为空，此时按「无租户域」放行
 * ——真正的校验已在首个请求派发完成。
 */
@Component
public class SysidVisibilityInterceptor implements HandlerInterceptor {

    private static final Logger log = LoggerFactory.getLogger(SysidVisibilityInterceptor.class);

    /** 与 Spring MVC 绑定路径变量同源的数值转换（共享实例，线程安全）。 */
    private static final ConversionService CONVERSION = DefaultConversionService.getSharedInstance();

    private final DeviceRegistry registry;

    public SysidVisibilityInterceptor(DeviceRegistry registry) {
        this.registry = registry;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws Exception {
        if (!(handler instanceof HandlerMethod)) {
            return true;
        }
        Object raw = sysidPathVariable(request);
        boolean fromQuery = false;
        if (raw == null) {
            // 2026-12-27 立项 H2：查询参数 ?sysid= 也按同一口径守卫（过滤类 GET 端点）。
            raw = request.getParameter("sysid");
            fromQuery = raw != null;
        }
        if (raw == null) {
            return true;
        }
        Integer sysid = parseSysid(raw);
        if (sysid == null) {
            if (fromQuery) {
                // 查询参数解析不出 int：控制器本来就会 400，交回控制器（不改 400 语义）
                return true;
            }
            reject(request, response, null);
            return false;
        }
        Integer boundSysid = ApiKeyContext.getSysid();
        if (boundSysid != null && !boundSysid.equals(sysid)) {
            reject(request, response, sysid);
            return false;
        }
        if (!registry.isKnownDevice(sysid) || registry.get(sysid) != null) {
            return true;
        }
        reject(request, response, sysid);
        return false;
    }

    /**
     * 写 404 拒绝响应并记日志。返回 void 而不是 boolean：写成 {@code return reject(...)} 时
     * PIT 会把返回值替成 {@code false} 产生等价变异（reject 恒为 false，永远杀不掉）。
     */
    private static void reject(HttpServletRequest request, HttpServletResponse response, Integer sysid)
            throws Exception {
        Integer tenant = TenantContext.getEffectiveTenantId();
        log.warn("租户可见性拒绝: method={}, path={}, sysid={}, tenant={}, apiKeyId={}",
                request.getMethod(), request.getRequestURI(), sysid,
                TenantContext.NO_ACCESS.equals(tenant) ? "NO_ACCESS" : tenant, ApiKeyContext.getKeyId());
        response.setStatus(HttpServletResponse.SC_NOT_FOUND);
        response.setContentType("application/json;charset=UTF-8");
        // sysid 为 Integer 才回显；解析不出来的原始值由客户端控制，不进响应体也不进日志
        response.getWriter().write(sysid == null
                ? "{\"error\":\"sysid unknown or not visible\"}"
                : "{\"error\":\"sysid " + sysid + " unknown or not visible\"}");
    }

    /** 取路径模板里的 {@code sysid} 原值；路径里没有这个变量时返回 null。 */
    private static Object sysidPathVariable(HttpServletRequest request) {
        if (!(request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE) instanceof Map<?, ?> vars)) {
            return null;
        }
        return vars.get("sysid");
    }

    /** 与控制器绑定同一套转换；转不出 Integer（含空串）返回 null。 */
    static Integer parseSysid(Object raw) {
        if (raw instanceof Number n) {
            return n.intValue();
        }
        if (raw == null) {
            return null;
        }
        try {
            return CONVERSION.convert(raw.toString(), Integer.class);
        } catch (RuntimeException e) {
            return null;
        }
    }
}
