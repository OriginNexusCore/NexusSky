package io.aerofleet.cloud.api.service;

import io.aerofleet.orch.SatRelayIntegration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * M9 编排引擎卫星中继端口 → {@link SatLinkMonitorService}。
 * <p>
 * {@code isSatLinkAvailable}：任一卫星快照 visible=1 且过境窗口未过期
 * （windowEndMs &gt; 0 时校验，0/缺省视为无窗口约束）→ true。
 * {@code assignRelayRole/enableHapsRelay} 写部署台账并记日志——M7 星-空-地
 * 中继无云端指令消息（SAT_LINK_STATUS/SAT_PASS_SCHEDULE/HIERARCHICAL_ROUTE_DECISION
 * 均为机载上行遥测），中继决策由机载分层路由自主完成，云端只能登记编排意图。
 */
@Component
public class CloudSatRelayIntegration implements SatRelayIntegration {

    private static final Logger log = LoggerFactory.getLogger(CloudSatRelayIntegration.class);

    private final SatLinkMonitorService satLinks;
    /** 中继角色台账：droneId → role。 */
    private final ConcurrentHashMap<Integer, Integer> relayRoles = new ConcurrentHashMap<>();
    /** HAPS 中继台账。 */
    private final Set<Integer> hapsRelays = ConcurrentHashMap.newKeySet();

    public CloudSatRelayIntegration(SatLinkMonitorService satLinks) {
        this.satLinks = satLinks;
    }

    @Override
    public boolean isSatLinkAvailable() {
        long now = System.currentTimeMillis();
        for (SatLinkMonitorService.SatLinkSnapshot s : satLinks.getAllLinkStatuses().values()) {
            if (s.visible() != 1) {
                continue;
            }
            if (s.windowEndMs() > 0 && s.windowEndMs() < now) {
                continue;   // 过境窗口已结束
            }
            return true;
        }
        return false;
    }

    @Override
    public void assignRelayRole(int droneId, int role) {
        relayRoles.put(droneId, role);
        log.info("sat relay role assigned (ledger-only): droneId={} role={}", droneId, role);
    }

    @Override
    public void enableHapsRelay(int droneId) {
        hapsRelays.add(droneId);
        log.info("haps relay enabled (ledger-only): droneId={}", droneId);
    }

    /** 台账查询（测试/诊断用）。 */
    public Integer relayRoleOf(int droneId) {
        return relayRoles.get(droneId);
    }

    /** 台账查询（测试/诊断用）。 */
    public boolean hapsEnabled(int droneId) {
        return hapsRelays.contains(droneId);
    }

    /** 台账规模（测试/诊断用）。 */
    public Map<Integer, Integer> relayRolesSnapshot() {
        return Map.copyOf(relayRoles);
    }
}
