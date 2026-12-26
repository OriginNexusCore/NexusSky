package io.aerofleet.cloud.commadapt;

import io.aerofleet.cloud.gateway.MavlinkMessageEvent;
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
}
