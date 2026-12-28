#!/usr/bin/env bash
# 校验：仓库里的占位凭据不可能被当成真凭据上岗（helm 侧）。
#
# 为什么要有这个脚本：values.yaml / deploy/k8s/secret.yaml 里的
# REPLACE_WITH_* 占位串**长度达标**，能原样通过后端既有的「jwt secret >= 32 字节」
# 强度校验。忘替换的那次部署不是报错，而是安静地把一个公开字符串当 HMAC-SHA256
# 密钥上岗——任何读过本仓库的人都能自造任意租户/ADMIN 的 JWT。
# 后端 DeploymentSecretsGuard 在启动时拒启（见 DeploymentSecretsGuardTest），
# 本脚本管的是更早的那一层：helm 在 install/template 阶段就拒绝。
#
# 三个方向都断言，缺一个就是名义门禁：
#   A 默认 values 必须渲染失败，且失败原因点名占位串；
#   B 真实 values 必须渲染成功；
#   C 渲染结果里不得残留 REPLACE_WITH。
# MAVLink 签名（C5）另有三个方向，因为它的门禁是**条件**的——
# 签名开着的那些天才是硬要求，签名关着时一个 MAVLINK_SIGNING_* 都不该出现：
#   D 开启签名 + 口令仍是占位串 ⇒ 必须拒（否则仓库里公开的字面量当 HMAC 密钥上岗）；
#   E 开启签名 + 真口令       ⇒ 必须渲染出完整的开关与凭据，且无占位串残留；
#   F 关闭签名                 ⇒ 必须一个 MAVLINK_SIGNING_* 都不渲染。
# 机巢 MQTT（F2）另有两个方向：
#   G transport=mqtt 但 broker-url 空 ⇒ helm 必须拒（后端会在启动时 fail-fast）；
#   H password 非空但 username 空     ⇒ helm 必须拒（Paho 会静默忽略口令）。
# F 不是洁癖：env 的优先级高于 profile 专属的 application-<profile>.properties
# （实测属性源顺序 systemProperties > systemEnvironment > Config resource），
# 所以若 chart 在关闭时还无条件渲染 MAVLINK_SIGNING_ENABLED=false，
# 一个用默认 values 部署 staging 的 release 会把 staging 自带的 enabled=true
# **静默改成 false**——安全姿态被「少配一个键」悄悄改掉。
# 任何一步不成立都 exit 1；helm 不存在也 exit 1（跳过不等于通过）。
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
CHART="$ROOT/deploy/helm/nexussky"
PLACEHOLDER_PREFIX="REPLACE_WITH"
# 长度达标即可通过后端强度校验；这里只要求「不是占位串」。
REAL_JWT="check-script-real-jwt-secret-0123456789abcdef"
REAL_ENC="check-script-real-encryption-key-0123456789"
REAL_DB="check-script-real-db-password-0123456789"
REAL_SIGN="check-script-real-signing-key-0123456789"
# JWT 非对称密钥对（prod/staging 自 2026-12-02 起显式 RS256，values 里的两个
# 占位串同样构成门禁）：这里给"非占位串"的假值即可——本脚本验的是**门禁机制**，
# 不是密钥学强度（真值由运维用 openssl 生成，见 docs/deployment-guide.md §2.2）。
REAL_JWT_PRIV="check-script-real-jwt-private-key-pkcs8"
REAL_JWT_PUB="check-script-real-jwt-public-key-x509"
# License 商业授权（2026-12-23 D1）：同样是 REPLACE_WITH_* 占位串门禁（helm $watched）。
REAL_LICENSE="check-script-real-license-key-payload.signature"
REAL_LICENSE_PUB="check-script-real-license-public-key-x509"

# 三个方向共用的基础凭据（否则 MAVLINK_SIGNING_ENABLED 那条断言会被
# jwt/enc/db 的占位串门禁先拒掉，测不到想测的东西）
BASE_SETS=(
    --set "security.jwtSecret=$REAL_JWT"
    --set "security.jwtPrivateKey=$REAL_JWT_PRIV"
    --set "security.jwtPublicKey=$REAL_JWT_PUB"
    --set "security.licenseKey=$REAL_LICENSE"
    --set "security.licensePublicKey=$REAL_LICENSE_PUB"
    --set "security.encryptionKey=$REAL_ENC"
    --set "database.password=$REAL_DB"
)

FAIL=0
say() { printf '%s\n' "$*"; }
ok() { say "  ✓ $*"; }
bad() { say "  ✗ $*"; FAIL=1; }

if ! command -v helm >/dev/null 2>&1; then
    say "FAIL: 本机/CI 上没有 helm，无法验证占位凭据门禁（跳过不等于通过）"
    exit 1
fi
say "helm: $(helm version --short 2>/dev/null)"

# ---- helm lint ----
if helm lint "$CHART" >/tmp/nx-lint.log 2>&1; then
    ok "helm lint 通过"
else
    bad "helm lint 失败：$(tail -3 /tmp/nx-lint.log | tr '\n' ' ')"
fi

# ---- A：默认 values 必须被拒 ----
DEFAULT_ERR="$(helm template placeholder-probe "$CHART" 2>&1 >/dev/null)"
A_EXIT=$?
if [ "$A_EXIT" -eq 0 ]; then
    bad "A 默认 values 竟然渲染成功——占位凭据门禁被删掉了（这就是本脚本要拦的事）"
elif printf '%s' "$DEFAULT_ERR" | grep -q "$PLACEHOLDER_PREFIX"; then
    ok "A 默认 values 被拒，且错误点名占位串"
else
    bad "A 默认 values 渲染失败，但失败原因不含占位串（可能改坏了别的）：$(printf '%s' "$DEFAULT_ERR" | head -2 | tr '\n' ' ')"
fi

# ---- B + C：真实 values 必须渲染成功且无残留 ----
RENDERED="/tmp/nx-rendered-$$.yaml"
if ! helm template real-secrets "$CHART" \
        --set "security.jwtSecret=$REAL_JWT" \
        --set "security.jwtPrivateKey=$REAL_JWT_PRIV" \
        --set "security.jwtPublicKey=$REAL_JWT_PUB" \
        --set "security.licenseKey=$REAL_LICENSE" \
        --set "security.licensePublicKey=$REAL_LICENSE_PUB" \
        --set "security.encryptionKey=$REAL_ENC" \
        --set "database.password=$REAL_DB" \
        --set "mavlinkSigning.secretKey=$REAL_SIGN" > "$RENDERED" 2>/tmp/nx-real.err; then
    bad "B 真实 values 渲染失败：$(head -2 /tmp/nx-real.err | tr '\n' ' ')"
else
    ok "B 真实 values 渲染成功（$(grep -c '^kind:' "$RENDERED") 个对象）"
    if grep -q "$PLACEHOLDER_PREFIX" "$RENDERED"; then
        bad "C 渲染结果仍残留占位串：$(grep -n "$PLACEHOLDER_PREFIX" "$RENDERED" | head -3 | tr '\n' ' ')"
    else
        ok "C 渲染结果无占位串残留"
    fi
    # ---- F：签名默认**开启**（2026-12-02）⇒ 必须渲染出 MAVLINK_SIGNING_*；
    #         显式关掉时必须一个都不渲染（opt-out 语义仍成立）----
    if grep -qE '^[[:space:]]*MAVLINK_SIGNING_SECRET_KEY' "$RENDERED"; then
        ok "F 签名默认开启 ⇒ MAVLINK_SIGNING_* 已渲染（prod 与 chart 同一姿态）"
    else
        bad "F 签名默认开启却没渲染 MAVLINK_SIGNING_* —— chart 与 prod profile 姿态不一致"
    fi
    RENDERED_OFF="/tmp/nx-rendered-off-$$.yaml"
    if helm template signing-off-probe "$CHART" "${BASE_SETS[@]}" \
            --set "mavlinkSigning.enabled=false" > "$RENDERED_OFF" 2>/dev/null; then
        STRAY="$(grep -nE '^[[:space:]]*MAVLINK_SIGNING_' "$RENDERED_OFF" | head -3 | tr '\n' ' ' || true)"
        if [ -n "$STRAY" ]; then
            bad "F 显式关闭签名却仍渲染了 MAVLINK_SIGNING_*：$STRAY —— 这会把 staging profile 自带的 enabled=true 静默覆盖成 false"
        else
            ok "F 显式关闭签名时无 MAVLINK_SIGNING_* 残留（opt-out 语义成立）"
        fi
    else
        bad "F 显式关闭签名的渲染失败（门禁被改坏了？）"
    fi
    rm -f "$RENDERED_OFF"
fi
rm -f "$RENDERED"

# ---- D：开启签名但口令仍是占位串 ⇒ 必须被拒 ----
D_ERR="$(helm template signing-placeholder-probe "$CHART" "${BASE_SETS[@]}" \
        --set "mavlinkSigning.enabled=true" 2>&1 >/dev/null)"
D_EXIT=$?
if [ "$D_EXIT" -eq 0 ]; then
    bad "D 开启签名 + 占位串口令竟然渲染成功——公开字面量会被当 HMAC 密钥写进 etcd"
elif printf '%s' "$D_ERR" | grep -q "mavlinkSigning"; then
    ok "D 开启签名 + 占位串口令被拒，且错误点名 mavlinkSigning"
else
    bad "D 渲染失败但原因不含 mavlinkSigning（可能改坏了别的）：$(printf '%s' "$D_ERR" | head -2 | tr '\n' ' ')"
fi

# ---- E：开启签名 + 真口令 ⇒ 必须渲染出完整的开关与凭据 ----
RENDERED_SIGN="/tmp/nx-rendered-sign-$$.yaml"
if ! helm template real-signing "$CHART" "${BASE_SETS[@]}" \
        --set "mavlinkSigning.enabled=true" \
        --set "mavlinkSigning.secretKey=$REAL_SIGN" > "$RENDERED_SIGN" 2>/tmp/nx-sign.err; then
    bad "E 开启签名 + 真口令渲染失败：$(head -2 /tmp/nx-sign.err | tr '\n' ' ')"
else
    ok "E 开启签名 + 真口令渲染成功"
    for k in MAVLINK_SIGNING_ENABLED MAVLINK_SIGNING_REJECT_UNSIGNED MAVLINK_SIGNING_SECRET_KEY; do
        if grep -q "$k" "$RENDERED_SIGN"; then
            ok "  E 含 $k"
        else
            bad "  E 缺 $k（签名开了但配置没注入，等于没开）"
        fi
    done
    if grep -q "$PLACEHOLDER_PREFIX" "$RENDERED_SIGN"; then
        bad "E 渲染结果残留占位串：$(grep -n "$PLACEHOLDER_PREFIX" "$RENDERED_SIGN" | head -3 | tr '\n' ' ')"
    else
        ok "E 渲染结果无占位串残留"
    fi
    # 签名姿态：prod/staging 自 2026-12-02 起是 **permissive**（只签不砍）——
    # reject-unsigned=false。未签名帧放行但记账（aerofleet.signing.unsigned），
    # 这正是"谁还没配密钥"的证据，也是 strict（第 2 步）的进入判据。
    # 直接上 strict 的失败模式是"某台设备没配密钥 ⇒ 那台机遥测静默消失"。
    if grep -qE '^[[:space:]]*MAVLINK_SIGNING_REJECT_UNSIGNED:[[:space:]]*"false"' "$RENDERED_SIGN"; then
        ok "  E MAVLINK_SIGNING_REJECT_UNSIGNED 为 false（第 1 步 permissive：只签不砍）"
    else
        bad "  E MAVLINK_SIGNING_REJECT_UNSIGNED 不是 false（与 prod profile 的 permissive 姿态不一致）"
    fi
    # JWT 非对称密钥对必须被注入（prod 显式 RS256 ⇒ 无默认值 ⇒ 缺失即启动失败）
    for k in AEROFLEET_JWT_PRIVATE_KEY AEROFLEET_JWT_PUBLIC_KEY; do
        if grep -q "$k" "$RENDERED_SIGN"; then
            ok "  E 含 $k"
        else
            bad "  E 缺 $k（prod 用 RS256 签发，密钥对没注入 ⇒ 后端启动失败）"
        fi
    done
fi
rm -f "$RENDERED_SIGN"

# ---- G：mqtt 但缺 broker-url ⇒ 必须被拒 ----
# G/H 只验 dock 校验；mavlinkSigning 自 2026-12-02 起默认开启（permissive），
# 不关会先撞签名缺密钥的报错，掩盖被测的 dock 分支。
G_ERR="$(helm template dock-mqtt-no-url "$CHART" "${BASE_SETS[@]}" \
        --set "mavlinkSigning.enabled=false" \
        --set "dock.transport=mqtt" 2>&1 >/dev/null)"
G_EXIT=$?
if [ "$G_EXIT" -eq 0 ]; then
    bad "G transport=mqtt 但 broker-url 为空竟然渲染成功——后端会在启动时才 fail-fast"
elif printf '%s' "$G_ERR" | grep -q "dock.mqtt.brokerUrl"; then
    ok "G mqtt 缺 broker-url 被拒，且错误点名 dock.mqtt.brokerUrl"
else
    bad "G 渲染失败但原因不含 dock.mqtt.brokerUrl（可能改坏了别的）：$(printf '%s' "$G_ERR" | head -2 | tr '\n' ' ')"
fi

# ---- H：有口令没用户名 ⇒ 必须被拒 ----
H_ERR="$(helm template dock-mqtt-pw-no-user "$CHART" "${BASE_SETS[@]}" \
        --set "mavlinkSigning.enabled=false" \
        --set "dock.transport=mqtt" \
        --set "dock.mqtt.brokerUrl=tcp://broker:1883" \
        --set "dock.mqtt.password=temp-check-password" 2>&1 >/dev/null)"
H_EXIT=$?
if [ "$H_EXIT" -eq 0 ]; then
    bad "H dock 口令非空但 username 为空竟然渲染成功——Paho 会静默忽略口令"
elif printf '%s' "$H_ERR" | grep -q "dock.mqtt.username"; then
    ok "H 口令无用户名被拒，且错误点名 dock.mqtt.username"
else
    bad "H 渲染失败但原因不含 dock.mqtt.username（可能改坏了别的）：$(printf '%s' "$H_ERR" | head -2 | tr '\n' ' ')"
fi

# ---- J：mTLS 只给 client cert、不给 key ⇒ 必须被拒 ----
# 同 G/H：mavlinkSigning 自 2026-12-02 起默认开启，不关会先撞签名缺密钥，
# 掩盖本用例要验的 clientKeyFile 分支。
J_ERR="$(helm template dock-mqtt-tls-half "$CHART" "${BASE_SETS[@]}" \
        --set "mavlinkSigning.enabled=false" \
        --set "dock.transport=mqtt" \
        --set "dock.mqtt.brokerUrl=ssl://broker:8883" \
        --set "dock.mqtt.tls.secretName=dock-tls" \
        --set "dock.mqtt.tls.clientCertFile=client.crt" 2>&1 >/dev/null)"
J_EXIT=$?
if [ "$J_EXIT" -eq 0 ]; then
    bad "J dock.mqtt.tls 只给 clientCertFile 竟然渲染成功——后端会在连接时才失败"
elif printf '%s' "$J_ERR" | grep -q "clientKeyFile"; then
    ok "J mTLS 只给证书不给私钥被拒，且错误点名 clientKeyFile"
else
    bad "J 渲染失败但原因不含 clientKeyFile（可能改坏了别的）：$(printf '%s' "$J_ERR" | head -2 | tr '\n' ' ')"
fi

# ---- I：外部 existingSecret ⇒ 不应再渲染 chart 自己的 Secret ----
EXTERNAL_RENDER="$(helm template external-secret-probe "$CHART" \
        --set "existingSecret=pilot-external-secrets" 2>/tmp/nx-external.err)"
I_EXIT=$?
if [ "$I_EXIT" -ne 0 ]; then
    bad "I existingSecret 设置后渲染失败：$(head -2 /tmp/nx-external.err | tr '\n' ' ')"
elif printf '%s' "$EXTERNAL_RENDER" | grep -q '^kind: Secret'; then
    bad "I existingSecret 已设置，chart 仍渲染了自己的 Secret（会与外部 Secret 双源）"
elif ! printf '%s' "$EXTERNAL_RENDER" | grep -q 'name: pilot-external-secrets'; then
    bad "I Deployment 没有引用 existingSecret=pilot-external-secrets"
elif printf '%s' "$EXTERNAL_RENDER" | grep -q 'external-secret-probe-nexussky-secret'; then
    # 除了 Deployment，备份/分区 CronJob 与内置 PG 也消费同一个 Secret。它们曾写死
    # chart 自己的 <fullname>-secret（existingSecret 模式下该对象不存在）⇒ Deployment
    # 起得来、CronJob 却 secretKeyRef 找不到。本探针的 release 名是 external-secret-probe，
    # chart 生成的 fullname 是 external-secret-probe-nexussky，对应旧 Secret 名如下。
    bad "I existingSecret 生效，但仍有模板引用 chart 自己的 Secret：$(printf '%s' "$EXTERNAL_RENDER" | grep -n 'external-secret-probe-nexussky-secret' | head -3 | tr '\n' ' ')"
else
    ok "I existingSecret 生效：不渲染 chart Secret，所有消费方都引用外部名称"
fi

# ---- 附：原始 k8s 清单里的占位串必须都带前缀（防止有人把真密钥提交进示例清单）----
RAW="$ROOT/deploy/k8s/secret.yaml"
if [ -f "$RAW" ]; then
    # 前缀从 AEROFLEET_ 扩到 MAVLINK_SIGNING_：签名口令同样是 HMAC 密钥，
    # 放进 etcd 后任何能读 etcd 的人都能自造通过验签的 MAVLink 帧。
    # DB 密码一并纳入（它本来也只有占位串这一种合法取值）。
    SUSPECT="$(grep -nE '^[[:space:]]*(AEROFLEET_|MAVLINK_SIGNING_|SPRING_DATASOURCE_PASSWORD)[A-Z_]*:[[:space:]]+"[^"]{20,}"' "$RAW" \
        | grep -v "$PLACEHOLDER_PREFIX" || true)"
    if [ -n "$SUSPECT" ]; then
        bad "示例清单 deploy/k8s/secret.yaml 出现不像占位串的长密钥（疑似真凭据入库）：$SUSPECT"
    else
        ok "示例清单 deploy/k8s/secret.yaml 的长值全是占位串"
    fi
fi

# ---- K：本地开发栈凭据（compose-dev-* / 测试 RSA 密钥对）不得进入部署清单 ----
# 2026-12-28（外部报告 P1 #6）：根 docker-compose.yml 内置公开的开发凭据（compose-dev-*、
# 测试 RSA 密钥对、aerofleet_dev_password），长度达标、绕过 REPLACE_WITH 占位门禁。
# DeploymentSecretsGuard 现在把它们的指纹/前缀列入黑名单，并且只对显式设了
# AEROFLEET_SECURITY_ALLOW_DEV_LITERALS=true 的本地演示栈放行。本段从「部署清单侧」再钉一遍：
#   ① 部署路径（deploy/ 与 docker-compose.multi.yml）不得出现 compose-dev- 或测试私钥片段；
#   ② allow-dev-literals 开关只允许出现在根 docker-compose.yml，且必须为 true。
DEV_MARK='compose-dev-'
# 测试 RSA 私钥的独特前缀片段（不写全 key，只用于在部署清单里 grep）
DEV_KEY_SNIPPET='MIIEvAIBADANBgkqhkiG9w0BAQEFAASCBKYwggSiAgEAAoIBAQC2'
DEPLOY_HITS="$(grep -rnE "$DEV_MARK|$DEV_KEY_SNIPPET" "$ROOT/deploy" "$ROOT/docker-compose.multi.yml" 2>/dev/null || true)"
if [ -n "$DEPLOY_HITS" ]; then
    bad "部署清单（deploy/ 与 docker-compose.multi.yml）出现了本地开发栈凭据（compose-dev-* / 测试私钥）：$(printf '%s\n' "$DEPLOY_HITS" | head -3 | tr '\n' ' ')"
else
    ok "部署清单不含本地开发栈凭据（compose-dev-* / 测试 RSA 私钥）"
fi

ALLOW_HITS="$(grep -rlnE 'AEROFLEET_SECURITY_ALLOW_DEV_LITERALS|allow-dev-literals' \
    "$ROOT"/docker-compose*.yml "$ROOT"/deploy "$ROOT"/cloud-backend/src/main/resources 2>/dev/null || true)"
ALLOW_OUTSIDE="$(printf '%s\n' "$ALLOW_HITS" | awk 'NF' | grep -v "^$ROOT/docker-compose.yml\$" || true)"
if [ -n "$ALLOW_OUTSIDE" ]; then
    bad "allow-dev-literals 开关只允许出现在根 docker-compose.yml，实际还出现在：$ALLOW_OUTSIDE"
elif grep -q 'AEROFLEET_SECURITY_ALLOW_DEV_LITERALS=true' "$ROOT/docker-compose.yml"; then
    ok "allow-dev-literals 开关只在根 docker-compose.yml 出现且为 true（本地演示栈）"
else
    bad "根 docker-compose.yml 缺少 AEROFLEET_SECURITY_ALLOW_DEV_LITERALS=true —— 守卫会拒启本地演示栈"
fi

say ""
if [ "$FAIL" -eq 0 ]; then
    say "PASS: 占位凭据门禁有效（helm 拒默认 / 收真实 / 渲染无残留 / 签名开关条件门禁成立 / compose 开发凭据隔离成立）"
    exit 0
fi
say "FAIL: 占位凭据门禁存在问题（见上面 ✗ 行）"
exit 1
