package io.aerofleet.cloud.api.service;

import io.aerofleet.mavlink.messages.SatLinkStatusMsg;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 卫星中继端口云端实现（PR：M9 四端口接线）单测：
 * <ul>
 *   <li>可用性 = 任一卫星 visible==1 且过境窗口未结束（来自 SAT_LINK_STATUS 30039 遥测）；</li>
 *   <li>窗口过期 / 不可见 → 不可用；</li>
 *   <li>中继角色 / HAPS 使能只入台账（无云端指令消息，机载自主）。</li>
 * </ul>
 */
@DisplayName("CloudSatRelayIntegration 四端口卫星实现")
class CloudSatRelayIntegrationTest {

    private static SatLinkStatusMsg link(int visible, long windowEndMs) {
        return new SatLinkStatusMsg(7, visible, 45, 180, 120, 50,
                windowEndMs, 2, System.currentTimeMillis(), 0);
    }

    @Test
    @DisplayName("可见 + 窗口未结束 → 可用；无遥测/不可见/窗口过期 → 不可用")
    void availabilityFromTelemetry() {
        SatLinkMonitorService monitor = new SatLinkMonitorService();
        CloudSatRelayIntegration sat = new CloudSatRelayIntegration(monitor);

        assertThat(sat.isSatLinkAvailable()).isFalse(); // 无遥测

        monitor.onSatLinkStatus(255, link(1, System.currentTimeMillis() + 60_000));
        assertThat(sat.isSatLinkAvailable()).isTrue();

        monitor.onSatLinkStatus(255, link(0, System.currentTimeMillis() + 60_000));
        assertThat(sat.isSatLinkAvailable()).isFalse();

        monitor.onSatLinkStatus(255, link(1, System.currentTimeMillis() - 1_000));
        assertThat(sat.isSatLinkAvailable()).isFalse();
    }

    @Test
    @DisplayName("中继角色 / HAPS 使能入台账且可查询")
    void relayRoleLedger() {
        SatLinkMonitorService monitor = new SatLinkMonitorService();
        CloudSatRelayIntegration sat = new CloudSatRelayIntegration(monitor);

        sat.assignRelayRole(101, 1);
        assertThat(sat.relayRoleOf(101)).isEqualTo(1);
        assertThat(sat.relayRolesSnapshot()).containsEntry(101, 1);

        sat.enableHapsRelay(101);
        assertThat(sat.hapsEnabled(101)).isTrue();
    }
}
