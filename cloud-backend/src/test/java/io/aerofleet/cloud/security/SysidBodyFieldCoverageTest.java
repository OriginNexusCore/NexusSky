package io.aerofleet.cloud.security;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.AnnotatedBeanDefinition;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Parameter;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 请求体设备引用字段的**覆盖门禁**（2026-12-27 二轮 H5，口径-4）。
 * <p>
 * {@link SysidVisibilityBodyAdvice} 按字段名自动校验，所以它只对「认得的键名」生效。一轮只认
 * {@code sysid / sysids / targetSysids} 三个键——{@code targetSysid}（喷洒 / 配送）、{@code leaderSysid}
 * （编队长机）、{@code droneSysids}（表演）就这样从守卫旁边走了过去；编队的 {@code members} 更是
 * 字段名里根本没有 Sysid，任何按名字的自动拦截都认不出来。
 * <p>
 * 本门禁用反射扫全仓 {@code @RestController} 的 {@code @RequestBody} 参数（含 {@code List<DTO>} / 数组形态的
 * 元素类型），钉住三件事：
 * <ol>
 *   <li>键集里的每个名字都以 {@code Sysid} / {@code Sysids} 结尾（命名约定本身不许被破坏）；</li>
 *   <li>请求体类型里**以 Sysid 结尾**的字段，要么在键集里，要么在 {@link #METADATA_FIELDS} 登记并写明
 *       为什么不指向被控设备；带 {@link SysidCheckExempt} 的端点整体豁免；</li>
 *   <li>请求体类型里**不以 Sysid 结尾的整数列表 / 集合 / 数组**字段，必须在 {@link #OPAQUE_INT_LISTS} 登记：
 *       若是设备列表，必须在服务创建入口显式校验并写明位置；若不是设备引用，写明它是什么。
 *       新增一个 {@code members} 这样的字段而不登记 ⇒ 这里直接红。</li>
 * </ol>
 * 动态请求体（{@code Map} / {@code JsonNode} / 标量）无法静态判定，不在本门禁范围内——
 * 它们运行时走 advice 的键名匹配。
 */
@DisplayName("请求体设备引用字段覆盖门禁")
class SysidBodyFieldCoverageTest {

    private static final String BASE_PACKAGE = "io.aerofleet.cloud";

    /** 以 Sysid 结尾、但刻意不纳入键集的字段（只具元数据意义，不指向被控设备）。键 = 类简单名#方法名:字段名。 */
    private static final Map<String, String> METADATA_FIELDS = Map.of(
            "CellTowerController#triggerHandover:toSysid",
            "基站切换消息里的目标（切往的终端），不是被控无人机；被寻址的无人机在路径 {sysid} 上，由拦截器守卫",
            "LoRaRelayController#receiveLoRaAlarm:relayDroneSysid",
            "LoRa 回传报警里「哪台中继机捎带的事件」，元数据；报警归属按提交者租户落库",
            "AirGroundCoordinationController#triggerPtzTrack:sourceSysid",
            "空地协同 PTZ 联动的来源机，元数据；联动目标是 lat/lon，不是该无人机",
            "DockController#register:droneSysid",
            "机巢托管机：DockService.validateDroneBinding 按机巢归属校验，口径更严（跨租户 400），不走 advice",
            "DockController#osd:droneSysid",
            "机巢上报的停放机，元数据；若该上报改变绑定，DockService 对新绑定另行校验归属");

    /** 不以 Sysid 结尾的整数列表字段。键 = 类型名#*:字段名（嵌套 DTO 带外部类）；值 = 它是什么 / 在哪里显式校验。 */
    private static final Map<String, String> OPAQUE_INT_LISTS = Map.of(
            "FormationCreateRequest#*:members",
            "编队成员无人机 sysid 集合——FormationService.create 逐个 requireVisible（口径-4）；"
                    + "链级用例见 TenantSurfaceChainTest 编队一例",
            "EmergencyOrchRequests.Start#*:droneIds",
            "应急编排的参与机号。调用方显式给出的在 Web 入口逐个 requireVisible"
                    + "（EmergencyOrchController.visibleDroneIds，口径-4）；服务层 start() 另有报警桥 / "
                    + "EmergencyAdapter / replan 三个内部调用方，预设场景默认填的 1..N 是系统占位号，都不设此检——"
                    + "它们影响他人的面由事件作用域兜住（口径-7，TriggerManager.onEmergencyStart / onEmergencyEnd；"
                    + "EmergencyOrchControllerTest、TriggerManagerTest）",
            "OrchestrationController.CreatePlanRequest#*:resourcePool",
            "编排计划的资源池声明，不据此下发任何无人机命令——全仓只有两处消费：LicenseCapacityGuard "
                    + "按机数计容量、TriggerManager.onEmergencyStart 按交集暂停；后者已按应急归属租户收口（口径-7），"
                    + "所以池里混进别家机号只会暂停自己的计划");

    @Test
    @DisplayName("键集守约定、Sysid 结尾的字段都被认领、整数列表字段都有登记")
    void everyDeviceReferenceFieldIsClassified() throws Exception {
        List<String> problems = new ArrayList<>();
        for (String key : SysidVisibilityBodyAdvice.SYSID_KEYS) {
            String lower = key.toLowerCase();
            if (!lower.endsWith("sysid") && !lower.endsWith("sysids")) {
                problems.add("键集里的 " + key + " 不以 Sysid / Sysids 结尾——命名约定见 decisions §7.2 口径-4");
            }
        }

        Set<String> seenMetadata = new TreeSet<>();
        Set<String> seenOpaque = new TreeSet<>();
        for (Class<?> controller : restControllers()) {
            for (Method method : controller.getDeclaredMethods()) {
                for (Parameter parameter : method.getParameters()) {
                    if (!parameter.isAnnotationPresent(RequestBody.class)) {
                        continue;
                    }
                    if (method.getAnnotation(SysidCheckExempt.class) != null) {
                        continue; // 整端点豁免，清单由 SysidCheckExemptCoverageTest 钉住
                    }
                    Class<?> body = elementType(parameter.getType(), parameter.getParameterizedType());
                    if (isDynamic(body)) {
                        continue;
                    }
                    String where = controller.getSimpleName() + "#" + method.getName();
                    for (Field field : instanceFields(body)) {
                        String name = field.getName();
                        String lower = name.toLowerCase();
                        String key = where + ":" + name;
                        if (lower.endsWith("sysid") || lower.endsWith("sysids")) {
                            if (SysidVisibilityBodyAdvice.SYSID_KEYS.contains(name)) {
                                continue;
                            }
                            if (METADATA_FIELDS.containsKey(key)) {
                                seenMetadata.add(key);
                            } else {
                                problems.add(key + " 以 Sysid 结尾却不在 SysidVisibilityBodyAdvice.SYSID_KEYS 里，"
                                        + "也没登记为元数据字段——要么加进键集（并给 advice 补用例），"
                                        + "要么在 METADATA_FIELDS 写明为什么不指向被控设备");
                            }
                        } else if (isIntCollection(field)) {
                            String opaqueKey = typeLabel(body) + "#*:" + name;
                            if (OPAQUE_INT_LISTS.containsKey(opaqueKey)) {
                                seenOpaque.add(opaqueKey);
                            } else {
                                problems.add(key + " 是整数列表却不以 Sysids 命名（登记键：" + opaqueKey
                                        + "）：若是无人机列表，改成 *sysids 命名或在入口显式 requireVisible 并登记到 "
                                        + "OPAQUE_INT_LISTS；若不是设备引用，也请登记并写明它是什么");
                            }
                        }
                    }
                }
            }
        }

        // 登记表不许腐烂：登记了却已不存在的条目要报出来，否则它会在下一次有人想「照着豁免」时误导
        for (String key : METADATA_FIELDS.keySet()) {
            if (!seenMetadata.contains(key)) {
                problems.add("METADATA_FIELDS 里的 " + key + " 已不存在（字段改名 / 删除 / 已纳入键集），请移除登记");
            }
        }
        for (String key : OPAQUE_INT_LISTS.keySet()) {
            if (!seenOpaque.contains(key)) {
                problems.add("OPAQUE_INT_LISTS 里的 " + key + " 已不存在，请移除登记");
            }
        }

        assertTrue(problems.isEmpty(), () -> "请求体设备引用字段覆盖缺口：\n  " + String.join("\n  ", problems));
    }

    /** 登记表用的类型名：嵌套 DTO 带上外部类（{@code EmergencyOrchRequests.Start}），避免「Start」这类重名。 */
    private static String typeLabel(Class<?> type) {
        Class<?> enclosing = type.getEnclosingClass();
        return enclosing == null ? type.getSimpleName()
                : enclosing.getSimpleName() + "." + type.getSimpleName();
    }

    /** 请求体的「字段所在类型」：数组取元素类型，{@code Collection<X>} 取 X，其余就是它自己。 */
    private static Class<?> elementType(Class<?> raw, Type generic) {
        if (raw.isArray()) {
            return raw.getComponentType();
        }
        if (Collection.class.isAssignableFrom(raw) && generic instanceof ParameterizedType parameterized) {
            Type argument = parameterized.getActualTypeArguments()[0];
            if (argument instanceof Class<?> clazz) {
                return clazz;
            }
            return Object.class;
        }
        return raw;
    }

    private static boolean isDynamic(Class<?> type) {
        return Map.class.isAssignableFrom(type)
                || JsonNode.class.isAssignableFrom(type)
                || Object.class.equals(type)
                || CharSequence.class.isAssignableFrom(type)
                || Number.class.isAssignableFrom(type)
                || type.isPrimitive();
    }

    private static List<Class<?>> restControllers() throws ClassNotFoundException {
        ClassPathScanningCandidateComponentProvider scanner =
                new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(RestController.class));
        List<Class<?>> controllers = new ArrayList<>();
        for (BeanDefinition candidate : scanner.findCandidateComponents(BASE_PACKAGE)) {
            if (candidate instanceof AnnotatedBeanDefinition) {
                controllers.add(Class.forName(candidate.getBeanClassName()));
            }
        }
        return controllers;
    }

    private static List<Field> instanceFields(Class<?> type) {
        List<Field> fields = new ArrayList<>();
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field field : c.getDeclaredFields()) {
                if (!Modifier.isStatic(field.getModifiers())) {
                    fields.add(field);
                }
            }
        }
        return fields;
    }

    private static boolean isIntCollection(Field field) {
        Class<?> raw = field.getType();
        if (raw.isArray()) {
            return raw.getComponentType().equals(int.class) || raw.getComponentType().equals(Integer.class);
        }
        if (!Collection.class.isAssignableFrom(raw)) {
            return false;
        }
        if (!(field.getGenericType() instanceof ParameterizedType parameterized)) {
            return false;
        }
        Type argument = parameterized.getActualTypeArguments()[0];
        return argument.equals(Integer.class) || argument.equals(int.class);
    }
}
