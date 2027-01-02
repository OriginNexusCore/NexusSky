package io.aerofleet.sim;

import io.aerofleet.mavlink.messages.CellularLinkStatusMsg;
import io.aerofleet.mavlink.messages.MavlinkMessage;

/**
 * 逐机蜂窝链路质量遥测（{@code CELLULAR_LINK_STATUS} 30067）的仿真数据源。
 * <p>
 * 仅在 {@code --cellular-link} 开启时由 {@link VirtualDrone} 创建并每 tick 驱动；
 * 默认关闭，既有默认遥测面不变。每 {@link #DEFAULT_INTERVAL_MS} 周期产出 1 帧，
 * 数值由 {@code (sysid, nowMs)} 确定性派生（同一机同一时刻可复现、不同机取值不同），
 * 并置 {@code simFlag=1} 明标设备侧仿真来源——云端 {@code LinkQualityMonitor} 会把
 * 它当设备遥测消费（measuredFields 记录实测字段），仿真来源由 simFlag 自行暴露。
 */
public final class CellularLinkSimulator {

    /** 默认上报周期（ms），与 mesh/卫星状态上报的 1-2Hz 口径相近。 */
    public static final long DEFAULT_INTERVAL_MS = 1000L;

    /** 发送回调（由 VirtualDrone 的 send(MavlinkMessage) 提供）。 */
    @FunctionalInterface
    public interface Sender {
        void send(MavlinkMessage msg) throws java.io.IOException;
    }

    private final int sysid;
    private final long intervalMs;
    private final Sender sender;
    /** 上次上报的仿真时钟；Long.MIN_VALUE 表示尚未上报（首个 tick 立即发一帧）。 */
    private long lastReportMs = Long.MIN_VALUE;

    public CellularLinkSimulator(int sysid, Sender sender) {
        this(sysid, DEFAULT_INTERVAL_MS, sender);
    }

    public CellularLinkSimulator(int sysid, long intervalMs, Sender sender) {
        if (intervalMs <= 0) {
            throw new IllegalArgumentException("intervalMs must be positive: " + intervalMs);
        }
        this.sysid = sysid;
        this.intervalMs = intervalMs;
        this.sender = sender;
    }

    /**
     * 每个仿真 tick 调用；到达上报周期时发送一帧 {@code CELLULAR_LINK_STATUS}。
     * 发送异常只告警不抛出（与 VirtualDroneCellTowerLink 的异常隔离口径一致）。
     */
    public void tick(long nowMs) {
        if (lastReportMs != Long.MIN_VALUE && nowMs - lastReportMs < intervalMs) {
            return;
        }
        lastReportMs = nowMs;
        try {
            sender.send(sample(nowMs));
        } catch (Exception e) {
            SimLog.warn("cellular link telemetry send failed: " + e.getMessage());
        }
    }

    /**
     * 生成一帧仿真样本（确定性；simFlag=1）。
     * <p>取值范围：RSSI -85..-65 dBm、时延 45..60 ms、带宽 400..600 kbps、丢包 0..2%。</p>
     */
    public CellularLinkStatusMsg sample(long nowMs) {
        double phase = nowMs / 10000.0 + sysid * 0.37;
        int rssiDbm = (int) Math.round(-75 + 10 * Math.sin(phase));
        int latencyMs = (int) Math.round(45 + 15 * (0.5 + 0.5 * Math.sin(phase * 1.7)));
        int bandwidthKbps = (int) Math.round(400 + 200 * (0.5 + 0.5 * Math.cos(phase * 1.3)));
        int packetLossPct = (int) Math.floorMod(nowMs / 1000L + sysid, 3L);
        return CellularLinkStatusMsg.simulated(nowMs, latencyMs, bandwidthKbps,
                rssiDbm, packetLossPct);
    }
}
