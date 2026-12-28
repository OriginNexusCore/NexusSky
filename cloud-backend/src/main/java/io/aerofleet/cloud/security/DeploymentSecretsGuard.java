package io.aerofleet.cloud.security;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 启动时检查部署凭据里没有被未替换的占位串上岗（规则见 {@link PlaceholderSecrets}）。
 *
 * <p>放在单一组件而不是散在 {@code JwtTokenProvider}/{@code PasswordConverter}/
 * {@code WebhookService} 里：三处读的是同一批属性，各自写一份判定就会各自漂移，
 * 而这类缺陷的形态正是「某一处漏了」。启动失败（{@code @PostConstruct} 抛异常会中断
 * context refresh）比「运行到第一次加解密才发现密钥是公开的」有用。
 */
@Component
public class DeploymentSecretsGuard {

    private static final Logger log = LoggerFactory.getLogger(DeploymentSecretsGuard.class);

    /** 属性名 → 实际取到的值；空值由各自既有的必填校验负责，本守卫只拦占位串。 */
    private final java.util.Map<String, String> watched;

    /**
     * 本地 docker-compose 演示栈的显式放行开关（2026-12-28，默认 false）。
     * <p>true 时跳过「仓库公开的本地开发栈凭据」黑名单（{@link PlaceholderSecrets#rejectKnownDevLiterals}）；
     * 占位串判定（REPLACE_WITH_*）不受该开关影响。只有根 docker-compose.yml 设它；生产部署不得设。
     */
    private final boolean allowDevLiterals;

    /**
     * 属性名 → 部署环境变量名。
     *
     * <p>运维手上是 {@code deploy/k8s/secret.yaml} 里的**环境变量名**，后端只认**属性名**；
     * 只报属性名就得自己做一次映射才知道该改哪一行。两样都报 ⇒ 零心算定位。
     *
     * <p>映射来源：{@code application-prod.properties} 里的占位符
     * （{@code jwt.private-key=${AEROFLEET_JWT_PRIVATE_KEY}} 等）与 k8s Secret 的键名。
     */
    private static final java.util.Map<String, String> DEPLOYMENT_NAMES = java.util.Map.of(
            "jwt.secret", "JWT_SECRET",
            "aerofleet.security.jwt-secret", "AEROFLEET_JWT_SECRET",
            "jwt.private-key", "AEROFLEET_JWT_PRIVATE_KEY",
            "jwt.public-key", "AEROFLEET_JWT_PUBLIC_KEY",
            "aerofleet.license.key", "AEROFLEET_LICENSE_KEY",
            "aerofleet.license.public-key", "AEROFLEET_LICENSE_PUBLIC_KEY",
            "aerofleet.encryption.key", "AEROFLEET_ENCRYPTION_KEY",
            "mavlink.signing.secret-key", "MAVLINK_SIGNING_SECRET_KEY",
            "spring.datasource.password", "SPRING_DATASOURCE_PASSWORD");

    public DeploymentSecretsGuard(
            @Value("${jwt.secret:}") String jwtSecret,
            @Value("${aerofleet.security.jwt-secret:}") String legacyJwtSecret,
            @Value("${jwt.private-key:}") String jwtPrivateKey,
            @Value("${jwt.public-key:}") String jwtPublicKey,
            @Value("${aerofleet.license.key:}") String licenseKey,
            @Value("${aerofleet.license.public-key:}") String licensePublicKey,
            @Value("${aerofleet.encryption.key:}") String encryptionKey,
            @Value("${mavlink.signing.secret-key:}") String mavlinkSigningSecretKey,
            @Value("${spring.datasource.password:}") String datasourcePassword,
            @Value("${aerofleet.security.allow-dev-literals:false}") boolean allowDevLiterals) {
        this.allowDevLiterals = allowDevLiterals;
        this.watched = new java.util.LinkedHashMap<>();
        this.watched.put("jwt.secret", jwtSecret);
        this.watched.put("aerofleet.security.jwt-secret", legacyJwtSecret);
        // 2026-12-02：prod/staging 显式 jwt.algorithm=RS256（此前"配置说 RS256、实际签
        // HS256"），密钥对与链路签名口令因此也成了部署凭据——它们在 deploy/k8s/secret.yaml
        // 与 helm values 里同样以 REPLACE_WITH_* 占位串形态交付给运营方。
        // 不接进本守卫 = 那两个占位串会**安静地**上岗：公钥是公开的（任何读过本仓库的人
        // 都能自造 RS256 token 用它验签通过），签名口令是公开的（能自造通过验签的
        // MAVLink 帧）。两者都长度达标、骗得过既有的强度校验。
        this.watched.put("jwt.private-key", jwtPrivateKey);
        this.watched.put("jwt.public-key", jwtPublicKey);
        // 2026-12-23 D1：License 授权同样以 REPLACE_WITH_* 占位串交付（helm/k8s）。
        // 不拦的话占位串会被当成 license key 交给 LicenseService → 验签失败拒启（也是
        // fail-closed，但报错不如本守卫点名部署变量直观）。
        this.watched.put("aerofleet.license.key", licenseKey);
        this.watched.put("aerofleet.license.public-key", licensePublicKey);
        this.watched.put("aerofleet.encryption.key", encryptionKey);
        this.watched.put("mavlink.signing.secret-key", mavlinkSigningSecretKey);
        this.watched.put("spring.datasource.password", datasourcePassword);
    }

    @PostConstruct
    void rejectUnsubstitutedSecrets() {
        for (java.util.Map.Entry<String, String> e : watched.entrySet()) {
            PlaceholderSecrets.rejectUnsubstituted(e.getValue(), e.getKey(),
                    DEPLOYMENT_NAMES.get(e.getKey()));
            if (!allowDevLiterals) {
                PlaceholderSecrets.rejectKnownDevLiterals(e.getValue(), e.getKey(),
                        DEPLOYMENT_NAMES.get(e.getKey()));
            }
        }
        log.info("部署凭据占位检查通过（{} 项）", watched.size());
    }
}
