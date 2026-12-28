package io.aerofleet.cloud.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Set;

/**
 * 未替换的部署占位凭据在启动时即拒绝。
 *
 * <p>{@code deploy/k8s/secret.yaml} 与 {@code deploy/helm/.../values.yaml} 里给运营方抄的
 * 占位串（{@code REPLACE_WITH_AEROFLEET_JWT_SECRET} 等）本身长度达标、
 * 能通过既有的「≥32 字节」强度校验，于是一次忘替换的部署会**安静地**把仓库里公开的
 * 字符串当 HMAC-SHA256 密钥上岗：任何读过本仓库的人都能自造任意租户/任意角色（含 ADMIN）
 * 的 JWT，凭据加密（{@code aerofleet.encryption.key}）同理变成可解的密文。
 *
 * <p>刻意不挂在 {@code dev-mode} 开关下：dev/test profile 用的是自己的字面量
 * （{@code aerofleet-dev-encryption-key}、{@code test-encryption-key-for-integration-tests}），
 * 不含本前缀，因此这道判定对本地与 CI 零影响；而「prod 才检查」等于把判定挂在
 * 一个可能被忘设的 profile 上——正是这次要修的失效类型。
 *
 * <h2>占位串命名规范（2026-12-02）</h2>
 *
 * <p>占位串一律取 {@code REPLACE_WITH_<部署环境变量名>}，helm 与 k8s 两侧**逐字相同**：
 * <pre>
 *   REPLACE_WITH_AEROFLEET_JWT_SECRET
 *   REPLACE_WITH_AEROFLEET_JWT_PRIVATE_KEY
 *   REPLACE_WITH_AEROFLEET_JWT_PUBLIC_KEY
 *   REPLACE_WITH_AEROFLEET_ENCRYPTION_KEY
 *   REPLACE_WITH_MAVLINK_SIGNING_SECRET_KEY
 *   REPLACE_WITH_SPRING_DATASOURCE_PASSWORD
 * </pre>
 * 这样"该设哪个环境变量"不用再心算映射——占位串自己就写着；而守卫的报错同时给出
 * **属性名**与**部署变量名**，两边都能零心算定位到该改的那一行。
 */
public final class PlaceholderSecrets {

    /** 仓库内所有占位凭据的共同前缀（k8s Secret 与 helm values 两侧一致）。 */
    public static final String PLACEHOLDER_PREFIX = "REPLACE_WITH";

    /**
     * 根 {@code docker-compose.yml} 里公开的**本地开发/演示栈**开发值前缀（2026-12-28）。
     *
     * <p>这些值公开在仓库里（也不是 {@link #PLACEHOLDER_PREFIX} 占位串），长度达标、
     * 过得了强度校验——照抄 compose 开发栈到生产部署就等于公开密钥上岗：任何读过仓库
     * 的人都能自造任意租户/ADMIN 的 JWT、解密已存凭据或伪造 MAVLink 签名帧。
     * 与占位串同一后果 ⇒ 同一道守卫拦（本地开发栈需显式设
     * {@code aerofleet.security.allow-dev-literals=true} 才放行）。
     */
    public static final String DEV_LITERAL_PREFIX = "compose-dev-";

    /**
     * 根 {@code docker-compose.yml} 里其余公开开发凭据的 SHA-256（小写 hex）黑名单——
     * 它们不带 {@link #DEV_LITERAL_PREFIX} 前缀：测试 RSA 私钥
     * （{@code AEROFLEET_JWT_PRIVATE_KEY}）、测试 RSA 公钥（{@code AEROFLEET_JWT_PUBLIC_KEY}）、
     * 本地库口令 {@code aerofleet_dev_password}（{@code SPRING_DATASOURCE_PASSWORD}）。
     * 存指纹而不是原值：原值已公开在 compose 里，黑名单只需能「认出」它。
     */
    static final Set<String> KNOWN_DEV_LITERAL_SHA256 = Set.of(
            "249148c11fca51352fa7056bc0a12bf03569a7ff3c0de69bccece4928d1dc1b8", // 测试 RSA 私钥
            "fc252c11b2f7c66199484f3294fd600109fb1a9af13bfba52f5b6b3bc23c6ade", // 测试 RSA 公钥
            "ccb5c06d6f0997acaf4fbc9b7f0f496ca3c3b959589eddd419c4c1f2f80f3dda"); // aerofleet_dev_password

    private PlaceholderSecrets() {
    }

    /**
     * 校验取到的配置值不是未替换的占位串。
     *
     * @param value    实际取到的密钥值；null / 空由调用方既有的必填校验处理
     * @param property 属性名（如 {@code jwt.secret}），用于报错可定位
     * @throws IllegalStateException 值以 {@link #PLACEHOLDER_PREFIX} 开头
     */
    public static void rejectUnsubstituted(String value, String property) {
        rejectUnsubstituted(value, property, null);
    }

    /**
     * 同上，但额外点名**部署环境变量名**。
     *
     * <p>为什么需要：运维手上有的是 {@code deploy/k8s/secret.yaml} 里的环境变量名
     * （{@code AEROFLEET_JWT_PRIVATE_KEY}），而后端只认属性名（{@code jwt.private-key}）。
     * 只报属性名 ⇒ 运维得自己做一次映射才能找到该改哪一行；两样都报 ⇒ 零心算定位。
     *
     * @param value          实际取到的密钥值
     * @param property       属性名
     * @param deploymentName 对应的部署环境变量名；null/unknown 时只报属性名
     * @throws IllegalStateException 值以 {@link #PLACEHOLDER_PREFIX} 开头
     */
    public static void rejectUnsubstituted(String value, String property, String deploymentName) {
        if (value == null) {
            return;
        }
        if (value.trim().startsWith(PLACEHOLDER_PREFIX)) {
            String where = (deploymentName == null || deploymentName.isBlank())
                    ? "属性 '" + property + "'"
                    : "属性 '" + property + "'（部署变量 " + deploymentName + "）";
            throw new IllegalStateException("部署凭据未替换：" + where
                    + " 仍是仓库内公开的占位串（前缀 " + PLACEHOLDER_PREFIX + "）。"
                    + "该值长度达标，会骗过既有的 ≥32 字节强度校验，但它写在 "
                    + "deploy/k8s/secret.yaml 与 deploy/helm/nexussky/values.yaml 里，"
                    + "任何人据此可伪造任意租户/ADMIN 的 JWT、解密已存凭据或自造通过验签的 MAVLink 帧。"
                    + "请用部署侧的密钥管理生成真实值后重启"
                    + "（helm 侧：--set security.jwtSecret=…；k8s 侧：改 Secret 里对应的环境变量）。");
        }
    }

    /**
     * 2026-12-28：拒绝「仓库里公开的本地开发栈凭据」上岗（根 {@code docker-compose.yml} 的开发值）。
     *
     * <p>与 {@link #rejectUnsubstituted} 的区别：占位串（{@code REPLACE_WITH_*}）一眼看得出
     * 没替换；本地开发栈的值（{@code compose-dev-*}、测试 RSA 密钥对、{@code aerofleet_dev_password}）
     * 长度达标、也不带占位前缀，**原来能安静地通过**——照抄 compose 到生产就是公开密钥上岗。
     *
     * <p>本地 docker-compose 演示栈必须显式设 {@code aerofleet.security.allow-dev-literals=true}
     * （根 docker-compose.yml 已设）才放行；生产部署不得设该开关、也不得用这些值。
     *
     * @param value          实际取到的凭据值
     * @param property       属性名
     * @param deploymentName 对应的部署环境变量名；null/unknown 时只报属性名
     * @throws IllegalStateException 值命中开发凭据前缀或已知指纹
     */
    public static void rejectKnownDevLiterals(String value, String property, String deploymentName) {
        if (value == null || value.isBlank()) {
            return;
        }
        String trimmed = value.trim();
        boolean hit = trimmed.startsWith(DEV_LITERAL_PREFIX)
                || KNOWN_DEV_LITERAL_SHA256.contains(sha256Hex(trimmed));
        if (!hit) {
            return;
        }
        String where = (deploymentName == null || deploymentName.isBlank())
                ? "属性 '" + property + "'"
                : "属性 '" + property + "'（部署变量 " + deploymentName + "）";
        throw new IllegalStateException("部署凭据是仓库公开的本地开发栈值：" + where
                + " 命中了根 docker-compose.yml 里的开发凭据（前缀 " + DEV_LITERAL_PREFIX
                + " 或已知指纹）。这些值公开在本仓库里：任何人据此可伪造任意租户/ADMIN 的 JWT、"
                + "解密已存凭据或自造通过验签的 MAVLink 帧。本地 docker-compose 演示栈需显式设 "
                + "aerofleet.security.allow-dev-literals=true 才允许；生产部署请用部署侧的密钥管理生成真实值。");
    }

    private static String sha256Hex(String s) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(s.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }
}
