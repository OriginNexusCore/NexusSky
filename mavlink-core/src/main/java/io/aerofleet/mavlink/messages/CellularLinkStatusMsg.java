package io.aerofleet.mavlink.messages;

import io.aerofleet.mavlink.MavlinkFrame;
import io.aerofleet.mavlink.PayloadCodec;

import java.nio.ByteBuffer;

/**
 * CELLULAR_LINK_STATUS (msgId=30067, LEN=11) —— NexusSky 逐机蜂窝链路质量遥测消息。
 * <p>
 * 对端（drone-sim 或真实机载蜂窝模组）周期上报**本机**蜂窝数据链路的质量指标，
 * 供云端通信质量监控（{@code LinkQualityMonitor}）消费 CELLULAR 链路实测字段：
 * 延迟 / 带宽 / 信号强度 / 丢包率。与基站侧的 {@link CellTowerStatusMsg}（覆盖半径、
 * 接入终端数、容量利用率）语义不同：本消息是终端侧链路质量，不是基站容量。
 * <p>
 * 时间戳为 u32 毫秒（epoch ms 低 32 位，约 49.7 天回绕一次）；云端按回绕安全的方式
 * 计算样本年龄（{@code (now32 - ts32) & 0xFFFFFFFFL}），不要求两端时钟高位一致。
 * <p>
 * 字段布局（小端）：
 * <pre>
 * 偏移  字段              类型    单位/精度
 * 0    timestamp         u32     ms（epoch ms 低 32 位）
 * 4    latencyMs         u16     ms（链路时延）
 * 6    bandwidthKbps     u16     kbps（可用带宽）
 * 8    rssiDbm           i8      dBm（信号强度，-128..127）
 * 9    packetLossPct     u8      %（丢包率，0-100）
 * 10   simFlag           u8      1=设备侧仿真数据（0 表示实测/真实模组）
 * </pre>
 * CRC_EXTRA = 13（由 scripts/mavlink-crc-extra-gen.py 按字段重算，勿手改）。
 */
public final class CellularLinkStatusMsg extends MavlinkMessage {

    public static final int ID = 30067;
    public static final int LEN = 11;
    public static final int CRC_EXTRA = 13;

    public final long timestamp;       // u32 ms（已按 u32 截断，与线上值一致）
    public final int latencyMs;        // u16
    public final int bandwidthKbps;    // u16
    public final int rssiDbm;          // i8（-128..127）
    public final int packetLossPct;    // u8（0-100）
    public final int simFlag;          // u8（1=仿真）

    public CellularLinkStatusMsg(long timestamp, int latencyMs, int bandwidthKbps,
                                 int rssiDbm, int packetLossPct, int simFlag) {
        this.timestamp = timestamp & 0xFFFFFFFFL;
        this.latencyMs = latencyMs & 0xFFFF;
        this.bandwidthKbps = bandwidthKbps & 0xFFFF;
        this.rssiDbm = rssiDbm;
        this.packetLossPct = packetLossPct & 0xFF;
        this.simFlag = simFlag & 0xFF;
    }

    /** 便捷工厂：设备侧仿真数据（simFlag=1）。 */
    public static CellularLinkStatusMsg simulated(long timestamp, int latencyMs, int bandwidthKbps,
                                                  int rssiDbm, int packetLossPct) {
        return new CellularLinkStatusMsg(timestamp, latencyMs, bandwidthKbps,
                rssiDbm, packetLossPct, 1);
    }

    @Override
    public int messageId() {
        return ID;
    }

    @Override
    public byte[] encode() {
        byte[] buf = PayloadCodec.alloc(LEN);
        PayloadCodec.putU32(buf, 0, timestamp);
        PayloadCodec.putU16(buf, 4, latencyMs);
        PayloadCodec.putU16(buf, 6, bandwidthKbps);
        PayloadCodec.putI8(buf, 8, rssiDbm);
        PayloadCodec.putU8(buf, 9, packetLossPct);
        PayloadCodec.putU8(buf, 10, simFlag);
        return buf;
    }

    /** 从帧解码；payload 短于 LEN 时容忍（缺失字段填 0）。 */
    public static CellularLinkStatusMsg decode(MavlinkFrame f) {
        ByteBuffer b = le(f.getPayload());
        int len = f.getPayloadLength();
        return new CellularLinkStatusMsg(
                len > 3 ? PayloadCodec.u32(b, 0) : 0L,
                len > 5 ? PayloadCodec.u16(b, 4) : 0,
                len > 7 ? PayloadCodec.u16(b, 6) : 0,
                len > 8 ? PayloadCodec.i8(b, 8) : 0,
                len > 9 ? PayloadCodec.u8(b, 9) : 0,
                len > 10 ? PayloadCodec.u8(b, 10) : 0);
    }

    @Override
    public String toString() {
        return "CellularLinkStatusMsg{latency=" + latencyMs + "ms, bw=" + bandwidthKbps
                + "kbps, rssi=" + rssiDbm + "dBm, loss=" + packetLossPct
                + "%, ts=" + timestamp + ", sim=" + simFlag + "}";
    }
}
