package io.aerofleet.cloud.api.service;

import io.aerofleet.cloud.gateway.DeviceRegistry;
import io.aerofleet.cloud.gateway.DroneSnapshot;
import io.aerofleet.mavlink.messages.CellTowerConfigMsg;
import io.aerofleet.mavlink.messages.CellTowerStatusMsg;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * 蜂窝基站端口云端实现（PR：M9 四端口接线）单测：
 * <ul>
 *   <li>基站创建只对在线机下发 CELL_TOWER_CONFIG（30036）并入台账；离线机跳过；</li>
 *   <li>参数越界 / sink 异常 → 不入台账、不抛出；</li>
 *   <li>覆盖面积来自 CELL_TOWER_STATUS（30033）遥测快照。</li>
 * </ul>
 */
@DisplayName("CloudCellTowerIntegration 四端口蜂窝实现")
class CloudCellTowerIntegrationTest {

    private DeviceRegistry registryWithOnline(int sysid, boolean online) {
        DeviceRegistry registry = new DeviceRegistry();
        DroneSnapshot s = registry.registerIfAbsent(sysid);
        s.online = online;
        return registry;
    }

    @Test
    @DisplayName("在线机建站：下发配置 + 台账；离线机跳过")
    void createTowerOnlineOnly() {
        DeviceRegistry registry = new DeviceRegistry();
        DroneSnapshot online = registry.registerIfAbsent(101);
        online.online = true;
        DroneSnapshot offline = registry.registerIfAbsent(102);
        offline.online = false; // registerIfAbsent 默认 online，显式置离线
        List<Map.Entry<Integer, CellTowerConfigMsg>> sent = new ArrayList<>();
        CloudCellTowerIntegration cell = new CloudCellTowerIntegration(
                registry, new CellTowerTopologyService(),
                (sysid, msg) -> sent.add(Map.entry(sysid, msg)));

        cell.createCellTower(101, 0, 45.0, -73.0, 23);
        assertThat(sent).hasSize(1);
        assertThat(sent.get(0).getKey()).isEqualTo(101);
        assertThat(sent.get(0).getValue().cellType).isZero();
        assertThat(sent.get(0).getValue().txPowerDbm).isEqualTo(23);
        assertThat(cell.deploymentOf(101)).isNotNull();
        assertThat(cell.deployedCount()).isEqualTo(1);

        // 离线机：不下发、不入台账
        cell.createCellTower(102, 0, 45.0, -73.0, 23);
        assertThat(sent).hasSize(1);
        assertThat(cell.deploymentOf(102)).isNull();
        assertThat(cell.deployedCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("参数越界（cellType/txPower）不下发")
    void invalidParamsRejected() {
        DeviceRegistry registry = registryWithOnline(101, true);
        List<Map.Entry<Integer, CellTowerConfigMsg>> sent = new ArrayList<>();
        CloudCellTowerIntegration cell = new CloudCellTowerIntegration(
                registry, new CellTowerTopologyService(),
                (sysid, msg) -> sent.add(Map.entry(sysid, msg)));

        cell.createCellTower(101, 5, 45.0, -73.0, 23); // cellType 越界
        cell.createCellTower(101, 0, 45.0, -73.0, 50); // txPower 越界
        assertThat(sent).isEmpty();
        assertThat(cell.deploymentOf(101)).isNull();
    }

    @Test
    @DisplayName("sink 抛 IO 异常 → 不入台账、不向调用方抛出")
    void sinkFailureDoesNotThrow() {
        DeviceRegistry registry = registryWithOnline(101, true);
        CloudCellTowerIntegration cell = new CloudCellTowerIntegration(
                registry, new CellTowerTopologyService(),
                (sysid, msg) -> { throw new IOException("链路不可用"); });
        cell.createCellTower(101, 0, 45.0, -73.0, 23);
        assertThat(cell.deploymentOf(101)).isNull();
        assertThat(cell.deployedCount()).isZero();
    }

    @Test
    @DisplayName("removeCellTower 清台账；覆盖面积来自遥测快照")
    void removeAndCoverageArea() {
        DeviceRegistry registry = registryWithOnline(101, true);
        CellTowerTopologyService topology = new CellTowerTopologyService();
        CloudCellTowerIntegration cell = new CloudCellTowerIntegration(
                registry, topology, (sysid, msg) -> { });

        cell.createCellTower(101, 0, 45.0, -73.0, 23);
        cell.removeCellTower(101);
        assertThat(cell.deploymentOf(101)).isNull();

        // 无遥测 → 0
        assertThat(cell.getCoverageArea(101)).isZero();
        // CELL_TOWER_STATUS 半径 500 m → π·500²
        topology.onCellTowerStatus(101, new CellTowerStatusMsg(
                101, 0, 450_000_000, -730_000_000, 500, 3, 40));
        assertThat(cell.getCoverageArea(101)).isCloseTo(Math.PI * 500 * 500, within(1.0));
    }
}
