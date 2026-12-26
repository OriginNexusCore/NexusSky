package io.aerofleet.cloud.security;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.AnnotatedBeanDefinition;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.web.bind.annotation.RestController;

import java.lang.reflect.Method;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * {@link SysidCheckExempt} 豁免点覆盖率门禁（2026-12-27 立项 H2）。
 * <p>
 * 请求体 sysid 的统一守卫默认对所有端点生效；豁免必须显式标注并写明理由。
 * 本门禁用反射扫全仓 {@code @RestController}，钉住：
 * <ol>
 *   <li>每个豁免点 {@code reason()} 非空；</li>
 *   <li>全仓豁免集合**只允许**当前这一处（{@code ApiKeyController#createApiKey}：
 *       设备 Key 签发自有 403/404/400 契约）。新增豁免必须改这里并显式评审——
 *       否则「加个注解绕过守卫」就成了新的暗门。</li>
 * </ol>
 */
@DisplayName("SysidCheckExempt 豁免点清单审计")
class SysidCheckExemptCoverageTest {

    private static final String BASE_PACKAGE = "io.aerofleet.cloud";

    @Test
    @DisplayName("豁免点理由必填，且清单与评审过的集合一致")
    void exemptSetIsPinnedAndJustified() throws Exception {
        ClassPathScanningCandidateComponentProvider scanner =
                new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(RestController.class));

        Set<String> found = new TreeSet<>();
        for (BeanDefinition candidate : scanner.findCandidateComponents(BASE_PACKAGE)) {
            if (!(candidate instanceof AnnotatedBeanDefinition)) {
                continue;
            }
            Class<?> type = Class.forName(candidate.getBeanClassName());
            if (type.getName().contains("$")) {
                continue;
            }
            for (Method method : type.getDeclaredMethods()) {
                SysidCheckExempt exempt = method.getAnnotation(SysidCheckExempt.class);
                if (exempt == null) {
                    continue;
                }
                assertFalse(exempt.reason().isBlank(),
                        "豁免理由必填: " + type.getSimpleName() + "#" + method.getName());
                found.add(type.getSimpleName() + "#" + method.getName());
            }
        }

        assertEquals(Set.of("ApiKeyController#createApiKey"), found,
                "豁免点清单变更必须显式评审（新增豁免要么补等价契约，要么改走统一守卫）");
    }
}
