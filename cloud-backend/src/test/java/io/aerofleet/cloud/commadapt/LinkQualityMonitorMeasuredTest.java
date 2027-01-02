package io.aerofleet.cloud.commadapt;

import io.aerofleet.cloud.gateway.MavlinkMessageEvent;
import io.aerofleet.mavlink.messages.CellularLinkStatusMsg;
import io.aerofleet.mavlink.messages.MeshNeighborTableMsg;
import io.aerofleet.mavlink.messages.SatLinkStatusMsg;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * LinkQualityMonitor 实测路径测试。
 * <p>
 * 验证设备遥测帧（mesh 邻居表 / 卫星链路状态）进入监控后：
 * 对应指标被实测值覆盖、measuredFields 记录实测范围、simulated 翻转为 false、
 * 评分只对实测指标归一化计分；样本过期或 removeDrone 后回退占位值。
 */
class LinkQualityMonitorMeasuredTest {

    private final LinkQualityMonitor monitor = new LinkQualityMonitor();

    private MavlinkMessageEvent event(int sysid, io.aerofleet.mavlink.messages.MavlinkMessage msg) {
        return new MavlinkMessageEvent(this, sysid, msg.messageId(), msg, 0L);
    }

    @Test
    @DisplayName("mesh 邻居表遥测：最强邻居 RSSI 覆盖 MESH 条目，simulated 翻转为 false")
    void meshEvent_coversRssi() {
        int sysid = 7;
        monitor.onMeshNeighborTableEvent(event(sysid, new MeshNeighborTableMsg(sysid,
                System.currentTimeMillis(), List.of(new MeshNeighborTableMsg.NeighborInfo(2, -70, 5),
                new MeshNeighborTableMsg.NeighborInfo(3, -55, 8)))));

        List<LinkQuality> qualities = monitor.collectQuality(sysid);
        LinkQuality mesh = qualities.stream()
                .filter(q -> q.getLinkType() == LinkQuality.LinkType.MESH)
                .findFirst().orElseThrow();

        assertEquals(-55.0, mesh.getRssiDbm(), "MESH RSSI 应取最强邻居的实测值");
        assertTrue(mesh.getMeasuredFields().contains(LinkQuality.F_RSSI_DBM));
        assertFalse(mesh.isSimulated(), "含实测字段的条目不应标为纯模拟");
        // 未实测指标仍是占位随机数（占位延迟范围 5-25ms）
        assertTrue(mesh.getLatencyMs() > 0 && mesh.getLatencyMs() < 25,
                "未实测延迟仍是占位值，实际=" + mesh.getLatencyMs());
        // 其余两条链路没有遥测来源，保持纯模拟
        LinkQuality cellular = qualities.stream()
                .filter(q -> q.getLinkType() == LinkQuality.LinkType.CELLULAR)
                .findFirst().orElseThrow();
        assertTrue(cellular.getMeasuredFields().isEmpty());
        assertTrue(cellular.isSimulated());
    }

    @Test
    @DisplayName("卫星状态遥测：延迟/带宽实测覆盖 SATELLITE 条目（Mbps→kbps）")
    void satEvent_coversLatencyBandwidth() {
        int sysid = 9;
        monitor.onSatLinkStatusEvent(event(sysid, new SatLinkStatusMsg(
                3, 1, 45, 180, 320, 12, 0L, 2, System.currentTimeMillis(), 1)));

        List<LinkQuality> qualities = monitor.collectQuality(sysid);
        LinkQuality sat = qualities.stream()
                .filter(q -> q.getLinkType() == LinkQuality.LinkType.SATELLITE)
                .findFirst().orElseThrow();

        assertEquals(320.0, sat.getLatencyMs(), "延迟应为帧内实测 delayMs");
        assertEquals(12_000.0, sat.getBandwidthKbps(), "带宽应为帧内 Mbps×1000");
        assertTrue(sat.getMeasuredFields().contains(LinkQuality.F_LATENCY_MS));
        assertTrue(sat.getMeasuredFields().contains(LinkQuality.F_BANDWIDTH_KBPS));
        assertFalse(sat.isSimulated());
    }

    @Test
    @DisplayName("卫星不可见（visible=0）不产生实测样本，条目保持纯模拟")
    void satInvisible_noSample() {
        int sysid = 11;
        monitor.onSatLinkStatusEvent(event(sysid, new SatLinkStatusMsg(
                3, 0, 10, 90, 320, 12, 0L, 2, System.currentTimeMillis(), 1)));

        List<LinkQuality> qualities = monitor.collectQuality(sysid);
        assertTrue(qualities.stream().allMatch(LinkQuality::isSimulated),
                "没有可见卫星遥测时三条链路都应是占位值");
    }

    @Test
    @DisplayName("实测样本超过新鲜窗口后回退占位值，simulated 回到 true")
    void staleSample_fallsBackToPlaceholder() {
        int sysid = 13;
        long frameTs = 1_000_000L;
        monitor.onSatLinkStatusEvent(event(sysid, new SatLinkStatusMsg(
                3, 1, 45, 180, 320, 12, 0L, 2, frameTs, 1)));

        // 窗口内：实测生效
        LinkQuality fresh = monitor.collectQuality(sysid, frameTs + 1).stream()
                .filter(q -> q.getLinkType() == LinkQuality.LinkType.SATELLITE)
                .findFirst().orElseThrow();
        assertEquals(320.0, fresh.getLatencyMs());

        // 超过 MEASURED_STALENESS_MS：回退占位值
        LinkQuality stale = monitor.collectQuality(sysid, frameTs + LinkQualityMonitor.MEASURED_STALENESS_MS + 1)
                .stream()
                .filter(q -> q.getLinkType() == LinkQuality.LinkType.SATELLITE)
                .findFirst().orElseThrow();
        assertTrue(stale.getMeasuredFields().isEmpty());
        assertTrue(stale.isSimulated(), "过期实测样本不得继续冒充实测");
    }

    @Test
    @DisplayName("removeDrone 同时清掉实测样本，之后采集回退占位值")
    void removeDrone_clearsMeasured() {
        int sysid = 15;
        monitor.onSatLinkStatusEvent(event(sysid, new SatLinkStatusMsg(
                3, 1, 45, 180, 320, 12, 0L, 2, System.currentTimeMillis(), 1)));
        monitor.removeDrone(sysid);

        List<LinkQuality> qualities = monitor.collectQuality(sysid);
        assertTrue(qualities.stream().allMatch(LinkQuality::isSimulated));
    }

    @Test
    @DisplayName("评分只对实测指标归一化计分：仅延迟实测时评分等于延迟单项分")
    void score_renormalizedOverMeasuredFields() {
        // 卫星实测：latency=250ms、bw=2000kbps（若按原全权重会把占位丢包/RSSI 也计入）
        monitor.onSatLinkStatusEvent(event(17, new SatLinkStatusMsg(
                3, 1, 45, 180, 250, 2, 0L, 2, System.currentTimeMillis(), 1)));
        LinkQuality sat = monitor.collectQuality(17).stream()
                .filter(q -> q.getLinkType() == LinkQuality.LinkType.SATELLITE)
                .findFirst().orElseThrow();

        int expected = (int) Math.round(
                (Math.max(0, 100 - (250.0 / 500.0) * 100) * 0.4
                        + Math.min(100, (2000.0 / 2000.0) * 100) * 0.3) / 0.7);
        assertEquals(expected, LinkQualityMonitor.calculateLinkScore(sat),
                "实测部分计分应按权重归一化，占位丢包/RSSI 不得参与");
    }

    @Test
    @DisplayName("仅 RSSI 实测的 MESH 条目评分等于 RSSI 单项分")
    void score_meshRssiOnly() {
        monitor.onMeshNeighborTableEvent(event(19, new MeshNeighborTableMsg(19,
                System.currentTimeMillis(), List.of(new MeshNeighborTableMsg.NeighborInfo(2, -60, 8)))));
        LinkQuality mesh = monitor.collectQuality(19).stream()
                .filter(q -> q.getLinkType() == LinkQuality.LinkType.MESH)
                .findFirst().orElseThrow();

        int expected = (int) Math.round(
                Math.max(0, Math.min(100, ((-60.0 + 100) / 80.0) * 100)));
        assertEquals(expected, LinkQualityMonitor.calculateLinkScore(mesh));
    }

    // ===== 2027-01-02：蜂窝逐机遥测 + u32 时间戳新鲜度 =====

    @Test
    @DisplayName("蜂窝遥测：延迟/带宽/RSSI/丢包四项实测覆盖 CELLULAR，measuredFields 逐项记录、simulated=false")
    void cellularEvent_coversFourScoredFields() {
        int sysid = 21;
        monitor.onCellularLinkStatusEvent(event(sysid, CellularLinkStatusMsg.simulated(
                System.currentTimeMillis(), 48, 520, -72, 2)));

        List<LinkQuality> qualities = monitor.collectQuality(sysid);
        LinkQuality cellular = qualities.stream()
                .filter(q -> q.getLinkType() == LinkQuality.LinkType.CELLULAR)
                .findFirst().orElseThrow();

        assertEquals(48.0, cellular.getLatencyMs());
        assertEquals(520.0, cellular.getBandwidthKbps());
        assertEquals(-72.0, cellular.getRssiDbm());
        assertEquals(2.0, cellular.getPacketLossPct());
        assertTrue(cellular.getMeasuredFields().containsAll(List.of(
                LinkQuality.F_LATENCY_MS, LinkQuality.F_BANDWIDTH_KBPS,
                LinkQuality.F_RSSI_DBM, LinkQuality.F_PACKET_LOSS_PCT)));
        assertFalse(cellular.isSimulated(), "含实测字段的蜂窝条目不应标为纯模拟");
        // 四条目测：按权重归一化后评分（延迟 90.4×0.4 + 带宽 26×0.3 + 丢包 80×0.2 + RSSI 35×0.1）
        assertEquals(63, LinkQualityMonitor.calculateLinkScore(cellular));
        // 其余两条链路没有遥测来源，保持纯模拟
        assertTrue(qualities.stream()
                .filter(q -> q.getLinkType() != LinkQuality.LinkType.CELLULAR)
                .allMatch(LinkQuality::isSimulated));
    }

    @Test
    @DisplayName("epoch 毫秒时间戳经 u32 截断后仍判新鲜（真实时钟回归；否则既有 mesh/卫星实测恒过期）")
    void satWireEpochTimestampIsFreshAfterU32Truncation() {
        int sysid = 23;
        long now = 1_800_000_000_000L;
        // 构造对象时 timestamp 放宽 32 位；再走一遍 encode→decode，与真实 UDP 入站一致
        SatLinkStatusMsg wire = new SatLinkStatusMsg(
                3, 1, 45, 180, 250, 4, 0L, 2, now, 1);
        var frame = wire.toFrame(sysid, 1, 0);
        SatLinkStatusMsg decoded = SatLinkStatusMsg.decode(frame);
        assertTrue(decoded.timestamp < (1L << 32), "线上 u32 时间戳应已被截断");

        monitor.onSatLinkStatusEvent(event(sysid, decoded));
        LinkQuality sat = monitor.collectQuality(sysid, now + 1_000L).stream()
                .filter(q -> q.getLinkType() == LinkQuality.LinkType.SATELLITE)
                .findFirst().orElseThrow();
        assertEquals(250.0, sat.getLatencyMs(), "u32 截断后的样本必须仍被判定为新鲜");
        assertFalse(sat.isSimulated());
    }

    @Test
    @DisplayName("u32 时间戳回绕安全：跨 2^32 边界年龄正确；timestamp=0 判过期")
    void u32SampleAgeIsWrapAware() {
        long ts = 0xFFFFF000L;
        assertEquals(1_000L, LinkQualityMonitor.sampleAgeMs(ts + 1_000L, ts));
        assertEquals(LinkQualityMonitor.MEASURED_STALENESS_MS + 1L,
                LinkQualityMonitor.sampleAgeMs(ts + LinkQualityMonitor.MEASURED_STALENESS_MS + 1L, ts));
        assertEquals(Long.MAX_VALUE, LinkQualityMonitor.sampleAgeMs(1_800_000_000_000L, 0L));
    }
}
