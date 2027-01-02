package io.aerofleet.sim;

import io.aerofleet.mavlink.MavlinkFrame;
import io.aerofleet.mavlink.enums.MavEnums;
import io.aerofleet.mavlink.messages.CellularLinkStatusMsg;
import io.aerofleet.mavlink.messages.Heartbeat;
import io.aerofleet.mavlink.messages.MavlinkMessage;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 蜂窝逐机链路质量遥测（CELLULAR_LINK_STATUS 30067）守卫：
 * 仿真数据源确定性/周期/取值范围 + {@code --cellular-link} 开关（默认关）+ 真实 UDP 下发。
 */
@DisplayName("蜂窝链路遥测 CELLULAR_LINK_STATUS(30067)：仿真源 + --cellular-link + 真实 UDP")
class CellularLinkTelemetryTest {

    private static final int AUTOPILOT_COMP = 1;
    private static final long FRAME_TIMEOUT_MS = 8_000;

    @Test
    @DisplayName("仿真源按周期 1Hz 发送、首 tick 即发；字段有界且 simFlag=1、时间戳为 u32 截断")
    void simulatorEmitsAtIntervalWithBoundedMetrics() {
        List<CellularLinkStatusMsg> sent = new ArrayList<>();
        CellularLinkSimulator sim = new CellularLinkSimulator(7, 1000L,
                msg -> sent.add((CellularLinkStatusMsg) msg));

        long t0 = 1_800_000_123_456L;
        sim.tick(t0);
        assertThat(sent).hasSize(1);
        sim.tick(t0 + 500);
        assertThat(sent).as("周期内不重复发送").hasSize(1);
        sim.tick(t0 + 1000);
        assertThat(sent).hasSize(2);

        CellularLinkStatusMsg first = sent.get(0);
        assertThat(first.simFlag).isEqualTo(1);
        assertThat(first.timestamp).isEqualTo(t0 & 0xFFFFFFFFL);
        assertThat(first.latencyMs).isBetween(45, 60);
        assertThat(first.bandwidthKbps).isBetween(400, 600);
        assertThat(first.rssiDbm).isBetween(-85, -65);
        assertThat(first.packetLossPct).isBetween(0, 2);
        // 同一 (sysid, nowMs) 确定性：重新生成结果一致
        assertThat(sim.sample(t0).latencyMs).isEqualTo(first.latencyMs);
        assertThat(sim.sample(t0).rssiDbm).isEqualTo(first.rssiDbm);
        assertThat(sim.sample(t0).bandwidthKbps).isEqualTo(first.bandwidthKbps);
        assertThat(sim.sample(t0).packetLossPct).isEqualTo(first.packetLossPct);
    }

    @Test
    @DisplayName("--cellular-link 默认关、开关可开，且作为布尔开关不吞下一个参数")
    void configFlagDefaultsOffAndParsesOn() {
        assertThat(SimConfig.defaults().cellularLinkEnabled).isFalse();
        assertThat(SimConfig.parse(new String[]{"--port=0"}).cellularLinkEnabled).isFalse();
        assertThat(SimConfig.parse(new String[]{"--cellular-link"}).cellularLinkEnabled).isTrue();

        SimConfig both = SimConfig.parse(new String[]{"--cellular-link", "--port=0"});
        assertThat(both.cellularLinkEnabled).isTrue();
        assertThat(both.port).isZero();
    }

    @Test
    @DisplayName("--cellular-link 开启时经真实 UDP 收到 30067（sysid 正确、simFlag=1）")
    void cellularLinkFlowsOverRealUdpWhenEnabled() throws Exception {
        SimConfig config = SimConfig.parse(new String[]{"--port=0", "--cellular-link"});
        try (VirtualDrone drone = new VirtualDrone(config);
             DatagramSocket gcs = new DatagramSocket()) {
            drone.start();
            InetAddress addr = InetAddress.getLoopbackAddress();
            int[] seq = {0};
            send(gcs, addr, drone.getLocalPort(), seq,
                    new Heartbeat(0, 2, 6, 0, MavEnums.MAV_STATE_ACTIVE));

            CellularLinkStatusMsg msg = awaitFrame(gcs, CellularLinkStatusMsg.ID,
                    CellularLinkStatusMsg::decode);

            assertThat(msg.simFlag).isEqualTo(1);
            assertThat(msg.latencyMs).isBetween(45, 60);
            assertThat(msg.bandwidthKbps).isBetween(400, 600);
            assertThat(msg.rssiDbm).isBetween(-85, -65);
            assertThat(msg.packetLossPct).isBetween(0, 2);
            assertThat(msg.timestamp).isPositive();
        }
    }

    @Test
    @DisplayName("未加 --cellular-link 时默认不发送 30067（既有遥测面不变）")
    void noCellularFramesWithoutFlag() throws Exception {
        SimConfig config = SimConfig.parse(new String[]{"--port=0"});
        try (VirtualDrone drone = new VirtualDrone(config);
             DatagramSocket gcs = new DatagramSocket()) {
            drone.start();
            InetAddress addr = InetAddress.getLoopbackAddress();
            int[] seq = {0};
            send(gcs, addr, drone.getLocalPort(), seq,
                    new Heartbeat(0, 2, 6, 0, MavEnums.MAV_STATE_ACTIVE));

            long deadline = System.currentTimeMillis() + 1_500L;
            while (System.currentTimeMillis() < deadline) {
                CellularLinkStatusMsg msg = pollFrame(gcs, CellularLinkStatusMsg.ID,
                        CellularLinkStatusMsg::decode);
                assertThat(msg).as("默认关闭时不应出现 30067 帧").isNull();
            }
        }
    }

    private void send(DatagramSocket gcs, InetAddress addr, int dronePort, int[] seq, MavlinkMessage msg)
            throws Exception {
        byte[] frame = msg.toFrame(VirtualDrone.GCS_SYSID, AUTOPILOT_COMP, seq[0]++).encodeV2();
        gcs.send(new DatagramPacket(frame, frame.length, addr, dronePort));
    }

    /** 收一个 MAVLink 帧；不是目标 msgId 就丢弃继续（心跳/遥测噪声多）。 */
    private <T> T pollFrame(DatagramSocket gcs, int msgId,
                            java.util.function.Function<MavlinkFrame, T> decoder) throws Exception {
        gcs.setSoTimeout(200);
        byte[] buf = new byte[512];
        DatagramPacket pkt = new DatagramPacket(buf, buf.length);
        try {
            gcs.receive(pkt);
        } catch (java.net.SocketTimeoutException e) {
            return null;
        }
        MavlinkFrame frame;
        try {
            frame = MavlinkFrame.decodeV2(Arrays.copyOf(pkt.getData(), pkt.getLength()));
        } catch (Exception e) {
            return null;   // 坏帧丢弃，继续扫描
        }
        return frame.getMessageId() == msgId ? decoder.apply(frame) : null;
    }

    /** 阻塞等待指定 msgId 的帧并解码；超时抛断言失败。 */
    private <T> T awaitFrame(DatagramSocket gcs, int msgId,
                             java.util.function.Function<MavlinkFrame, T> decoder) throws Exception {
        long deadline = System.currentTimeMillis() + FRAME_TIMEOUT_MS;
        while (System.currentTimeMillis() < deadline) {
            T decoded = pollFrame(gcs, msgId, decoder);
            if (decoded != null) {
                return decoded;
            }
        }
        throw new AssertionError("等待 msgId=" + msgId + " 超时（" + FRAME_TIMEOUT_MS + "ms）"
                + "——CELLULAR_LINK_STATUS 没有下发（--cellular-link 挂钩退线？）");
    }
}
