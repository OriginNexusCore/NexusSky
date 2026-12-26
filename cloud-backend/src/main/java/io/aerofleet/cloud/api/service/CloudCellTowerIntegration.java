package io.aerofleet.cloud.api.service;

import io.aerofleet.cloud.api.dto.CellTowerSnapshot;
import io.aerofleet.cloud.gateway.DeviceRegistry;
import io.aerofleet.cloud.gateway.DroneSnapshot;
import io.aerofleet.cloud.gateway.UdpGateway;
import io.aerofleet.mavlink.messages.CellTowerConfigMsg;
import io.aerofleet.orch.CellTowerIntegration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * M9 编排引擎基站端口 → {@link UdpGateway} 真指令 + 台账。
 * <p>
 * {@code createCellTower} 校验参数（口径同 {@code CellTowerController}：
 * cellType 0–2、txPower −10..30 dBm）后经 CELL_TOWER_CONFIG(30036) 真实下发到目标机
 * （drone-sim {@code CellTowerPayload.applyConfig} 消费），失败只记日志不抛出
 * （引擎对端口返回值不敏感，阶段不因单机下发失败而回滚）；成功后写入部署台账。
 * {@code removeCellTower} 清台账（M6 无「关闭基站」指令语义，不下发）。
 * {@code getCoverageArea} 优先用基站遥测快照的 coverageRadiusM（真实覆盖），
 * 无遥测时返回 0（未知）。{@code triggerHandover} 台账记录——漫游切换由机载
 * 发起（M6 语义），云端无切换指令消息。
 */
@Component
public class CloudCellTowerIntegration implements CellTowerIntegration {

    private static final Logger log = LoggerFactory.getLogger(CloudCellTowerIntegration.class);

    /** 下发命令的函数端口（生产 = UdpGateway.send；测试用捕获式假件）。 */
    @FunctionalInterface
    public interface CommandSink {
        void send(int sysid, CellTowerConfigMsg msg) throws IOException;
    }

    /** 部署台账：droneId → 部署参数。 */
    private final ConcurrentHashMap<Integer, TowerDeployment> deployments = new ConcurrentHashMap<>();
    private final DeviceRegistry registry;
    private final CellTowerTopologyService topology;
    private final CommandSink sink;

    @org.springframework.beans.factory.annotation.Autowired
    public CloudCellTowerIntegration(DeviceRegistry registry,
                                     CellTowerTopologyService topology,
                                     UdpGateway gateway) {
        this(registry, topology, sinkFor(gateway));
    }

    /** UdpGateway → CommandSink 适配（MavLink seq 惯例：0..255 循环）。 */
    private static CommandSink sinkFor(UdpGateway gateway) {
        AtomicInteger seq = new AtomicInteger();
        return (sysid, msg) -> gateway.send(sysid, msg.toFrame(
                UdpGateway.GCS_SYSID, UdpGateway.GCS_COMPID,
                seq.getAndIncrement() & 0xFF));
    }

    CloudCellTowerIntegration(DeviceRegistry registry,
                              CellTowerTopologyService topology,
                              CommandSink sink) {
        this.registry = registry;
        this.topology = topology;
        this.sink = sink;
    }

    @Override
    public void createCellTower(int droneId, int cellType, double lat, double lon, int txPower) {
        if (cellType < 0 || cellType > 2) {
            log.warn("cell tower deploy rejected: cellType {} out of [0,2], droneId={}",
                    cellType, droneId);
            return;
        }
        if (txPower < -10 || txPower > 30) {
            log.warn("cell tower deploy rejected: txPower {} out of [-10,30], droneId={}",
                    txPower, droneId);
            return;
        }
        DroneSnapshot snap = registry.get(droneId);
        if (snap == null || !snap.online) {
            log.info("cell tower deploy skipped (offline/unknown): droneId={}", droneId);
            return;
        }
        // maxTerminals=32 / frequencyChannel=1：编排场景默认值（OrchestrationConfig
        // 无对应配置项；与 CellTowerController 的显式入参端点不同，这里取协议中间值）。
        CellTowerConfigMsg msg = new CellTowerConfigMsg(droneId, cellType, txPower, 32, 1);
        try {
            sink.send(droneId, msg);
        } catch (Exception e) {
            log.warn("cell tower config send failed: droneId={} {}", droneId, e.getMessage());
            return;
        }
        deployments.put(droneId, new TowerDeployment(cellType, txPower, lat, lon));
        log.info("cell tower deployed: droneId={} cellType={} txPower={}dBm lat={} lon={}",
                droneId, cellType, txPower, lat, lon);
    }

    @Override
    public void removeCellTower(int droneId) {
        if (deployments.remove(droneId) != null) {
            log.info("cell tower deployment removed: droneId={}", droneId);
        }
    }

    /** 当前部署台账规模（测试/诊断用）。 */
    public int deployedCount() {
        return deployments.size();
    }

    /** 部署记录（测试可见）。 */
    TowerDeployment deploymentOf(int droneId) {
        return deployments.get(droneId);
    }

    @Override
    public double getCoverageArea(int droneId) {
        CellTowerSnapshot snap = topology.getSnapshot(droneId);
        if (snap == null || snap.coverageRadiusM <= 0) {
            return 0.0;
        }
        double r = snap.coverageRadiusM;
        return Math.PI * r * r;
    }

    @Override
    public void triggerHandover(int fromDroneId, int toDroneId) {
        // M6：漫游切换由机载基站自主发起（CellHandoverMsg 30035 为机载上行事件），
        // 云端无切换指令消息——仅台账记录。
        log.info("cell handover requested (ledger-only): from={} to={}", fromDroneId, toDroneId);
    }

    /** 部署记录。 */
    record TowerDeployment(int cellType, int txPower, double lat, double lon) {}
}
