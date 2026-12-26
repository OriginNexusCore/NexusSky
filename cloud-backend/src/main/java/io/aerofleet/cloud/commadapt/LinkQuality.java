package io.aerofleet.cloud.commadapt;

/**
 * 通信链路质量模型。
 * <p>
 * 描述某一时刻某条通信链路（mesh/卫星/基站）的质量指标，
 * 包括延迟、带宽、信号强度、丢包率、抖动等。
 *
 * @see LinkQualityMonitor
 * @see CommQualityScore
 */
public class LinkQuality {

    /** 链路类型 */
    public enum LinkType {
        MESH,
        SATELLITE,
        CELLULAR
    }

    /** 实测指标名：延迟（{@code measuredFields} 里用，与 JSON 字段同名） */
    public static final String F_LATENCY_MS = "latencyMs";
    /** 实测指标名：带宽 */
    public static final String F_BANDWIDTH_KBPS = "bandwidthKbps";
    /** 实测指标名：丢包率 */
    public static final String F_PACKET_LOSS_PCT = "packetLossPct";
    /** 实测指标名：信号强度 */
    public static final String F_RSSI_DBM = "rssiDbm";

    /** 链路类型 */
    private LinkType linkType;
    /** 延迟（毫秒） */
    private double latencyMs;
    /** 带宽（kbps） */
    private double bandwidthKbps;
    /** 信号强度 RSSI（dBm） */
    private double rssiDbm;
    /** 丢包率（百分比，0-100） */
    private double packetLossPct;
    /** 抖动（毫秒） */
    private double jitterMs;
    /** 采集时间戳（epoch ms） */
    private long timestamp;
    /** 无人机 systemId */
    private int sysid;
    /**
     * 是否为模拟值（非真实链路测量）。
     * <p>
     * 语义（2026-12-27 起与 {@link #measuredFields} 配合）：
     * <ul>
     *   <li>{@code true}：本条不含任何真实遥测字段，全部数值是生产者生成的占位值；</li>
     *   <li>{@code false}：本条至少含一个来自设备遥测的字段（具体哪些字段是实测看
     *       {@code measuredFields}，未列出的字段仍是占位值）。</li>
     * </ul>
     * 该标记让 API/UI 能明确区分"模拟"与"实测"，避免把编造数值当真实链路质量。
     */
    private boolean simulated;
    /**
     * 本条中来自真实设备遥测的指标名集合（取值见 F_* 常量；空集 = 整条是占位值）。
     * <p>
     * 逐字段记录是因为当前遥测帧只能覆盖部分指标：mesh 邻居表只有 RSSI，
     * 卫星状态只有延迟/带宽；未实测字段仍由占位值填充，调用方据此甄别。
     */
    private java.util.Set<String> measuredFields = java.util.Collections.emptySet();

    public boolean isSimulated() {
        return simulated;
    }

    public void setSimulated(boolean simulated) {
        this.simulated = simulated;
    }

    public java.util.Set<String> getMeasuredFields() {
        return measuredFields;
    }

    public void setMeasuredFields(java.util.Set<String> measuredFields) {
        this.measuredFields = measuredFields == null
                ? java.util.Collections.emptySet()
                : java.util.Set.copyOf(measuredFields);
    }

    public LinkQuality() {
    }

    public LinkQuality(LinkType linkType, double latencyMs, double bandwidthKbps,
                       double rssiDbm, double packetLossPct, double jitterMs,
                       long timestamp, int sysid) {
        this.linkType = linkType;
        this.latencyMs = latencyMs;
        this.bandwidthKbps = bandwidthKbps;
        this.rssiDbm = rssiDbm;
        this.packetLossPct = packetLossPct;
        this.jitterMs = jitterMs;
        this.timestamp = timestamp;
        this.sysid = sysid;
    }

    public LinkType getLinkType() {
        return linkType;
    }

    public void setLinkType(LinkType linkType) {
        this.linkType = linkType;
    }

    public double getLatencyMs() {
        return latencyMs;
    }

    public void setLatencyMs(double latencyMs) {
        this.latencyMs = latencyMs;
    }

    public double getBandwidthKbps() {
        return bandwidthKbps;
    }

    public void setBandwidthKbps(double bandwidthKbps) {
        this.bandwidthKbps = bandwidthKbps;
    }

    public double getRssiDbm() {
        return rssiDbm;
    }

    public void setRssiDbm(double rssiDbm) {
        this.rssiDbm = rssiDbm;
    }

    public double getPacketLossPct() {
        return packetLossPct;
    }

    public void setPacketLossPct(double packetLossPct) {
        this.packetLossPct = packetLossPct;
    }

    public double getJitterMs() {
        return jitterMs;
    }

    public void setJitterMs(double jitterMs) {
        this.jitterMs = jitterMs;
    }

    public long getTimestamp() {
        return timestamp;
    }

    public void setTimestamp(long timestamp) {
        this.timestamp = timestamp;
    }

    public int getSysid() {
        return sysid;
    }

    public void setSysid(int sysid) {
        this.sysid = sysid;
    }

    @Override
    public String toString() {
        return "LinkQuality{linkType=" + linkType
                + ", latencyMs=" + latencyMs
                + ", bandwidthKbps=" + bandwidthKbps
                + ", rssiDbm=" + rssiDbm
                + ", packetLossPct=" + packetLossPct
                + ", jitterMs=" + jitterMs
                + ", timestamp=" + timestamp
                + ", sysid=" + sysid + '}';
    }
}