package io.aerofleet.sim;

import io.aerofleet.mavlink.messages.CellHandoverMsg;
import io.aerofleet.mavlink.messages.CellTowerConfigMsg;
import io.aerofleet.mavlink.messages.CellTowerStatusMsg;
import io.aerofleet.mavlink.messages.GroundTerminalRegisterMsg;
import io.aerofleet.mavlink.messages.MavlinkMessage;
import io.aerofleet.sim.celltower.AccessResult;
import io.aerofleet.sim.celltower.CellTowerPayload;
import io.aerofleet.sim.celltower.CoverageArea;
import io.aerofleet.sim.celltower.GroundTerminal;
import io.aerofleet.sim.celltower.TerminalType;

import java.io.IOException;

/**
 * M6 移动基站载荷（FR-CT-01~06 / FR-TERM-01~07 / FR-HO-01~07）的链路侧协作类。
 * <p>
 * 从 {@link VirtualDrone} 拆出（2026-12-30，拆分第一批）：配置指令、终端注册、
 * 漫游切换信令、每 tick 的位姿/覆盖推进与 1Hz 状态广播。行为与原实现逐行一致
 * （日志文案、异常隔离 try-catch、周期 1000ms 不变）。
 */
final class VirtualDroneCellTowerLink {

    /** 发送回调（由 VirtualDrone 的 send(MavlinkMessage) 提供）。 */
    interface Sender {
        void send(MavlinkMessage msg) throws IOException;
    }

    private final CellTowerPayload cellTower;
    private final int sysid;
    private final Sender sender;
    /** 基站状态广播分频时间戳。 */
    private long lastStatusMs = 0;

    VirtualDroneCellTowerLink(CellTowerPayload cellTower, int sysid, Sender sender) {
        this.cellTower = cellTower;
        this.sysid = sysid;
        this.sender = sender;
    }

    /**
     * 处理基站配置指令（FR-CT-05 制式切换）。
     * 仅接受来自 GCS（sysid=255）的配置（FR-NFR-SEC-01）。
     */
    void onConfig(CellTowerConfigMsg msg, int senderSysid) {
        if (senderSysid != VirtualDrone.GCS_SYSID) {
            SimLog.warn("celltower config rejected: unauthorized sender sysid=" + senderSysid);
            return;
        }
        try {
            cellTower.applyConfig(msg);
        } catch (Exception e) {
            SimLog.warn("celltower applyConfig failed: " + e.getMessage());
        }
    }

    /**
     * 处理终端注册请求（FR-TERM-06）。
     */
    void onRegister(GroundTerminalRegisterMsg msg) {
        try {
            TerminalType type = TerminalType.fromOrdinal(msg.terminalType);
            GroundTerminal terminal = GroundTerminal.fromRegister(
                    msg.terminalId, type, msg.gpsLat, msg.gpsLon, System.currentTimeMillis());
            AccessResult result = cellTower.handleRegister(terminal);
            SimLog.info("celltower register: terminal=" + msg.terminalId
                    + " result=" + result.success + " code=" + result.errorCode);
        } catch (IllegalArgumentException e) {
            SimLog.warn("celltower register rejected: " + e.getMessage());
        }
    }

    /**
     * 处理漫游切换信令（FR-HO-03 目标机侧）。
     */
    void onHandover(CellHandoverMsg msg) {
        // 简化处理：目标机收到后尝试注册终端
        SimLog.info("celltower handover received: terminal=" + msg.terminalId
                + " from=" + msg.fromSysid + " to=" + msg.toSysid);
    }

    /**
     * 每 tick 推进（FR-CT-01 / FR-NFR-PERF-04）：更新位姿 → cellTower.tick → 1Hz 状态广播。
     * 异常 try-catch 隔离，不影响 tick 主循环（FR-NFR-REL-01）。
     */
    void tick(long nowMs, double lat, double lon, double alt) {
        try {
            cellTower.updatePosition(
                    (int) Math.round(lat * 1e7),
                    (int) Math.round(lon * 1e7),
                    (int) Math.round(alt * 1000));
            cellTower.tick(nowMs);
            // 1Hz 状态广播
            if (nowMs - lastStatusMs >= 1000) {
                lastStatusMs = nowMs;
                sendStatus();
            }
        } catch (Exception e) {
            SimLog.warn("celltower tick failed: " + e.getMessage());
        }
    }

    /**
     * 发送基站状态广播（FR-CAP-05 / FR-MSG-02）。
     */
    private void sendStatus() throws IOException {
        if (cellTower.currentCoverage() == null) {
            return;
        }
        CoverageArea cov = cellTower.currentCoverage();
        int utilPct = (int) Math.round(cellTower.capacityUtilization() * 100);
        CellTowerStatusMsg status = new CellTowerStatusMsg(
                sysid,
                cellTower.cellType().ordinalCode(),
                cov.centerLatE7,
                cov.centerLonE7,
                (int) cov.radiusM,
                cellTower.connectedTerminals(),
                utilPct);
        sender.send(status);
    }
}
