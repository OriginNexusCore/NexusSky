package io.aerofleet.mavlink.messages;

import io.aerofleet.mavlink.MavlinkFrame;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CELLULAR_LINK_STATUS (msgId=30067) 编解码单测：逐机蜂窝链路质量遥测。
 */
@DisplayName("CellularLinkStatusMsg 编解码 (msgId=30067)")
class CellularLinkStatusMsgTest {

    private static CellularLinkStatusMsg roundtrip(CellularLinkStatusMsg msg) {
        MavlinkFrame frame = msg.toFrame(7, 1, 0);
        return CellularLinkStatusMsg.decode(frame);
    }

    @Test
    @DisplayName("全字段 encode→decode 往返一致（含负 RSSI）")
    void encodeDecodeRoundtrip() {
        CellularLinkStatusMsg orig = new CellularLinkStatusMsg(
                123_456_789L, 48, 520, -72, 2, 1);
        CellularLinkStatusMsg back = roundtrip(orig);

        assertThat(back.timestamp).isEqualTo(123_456_789L);
        assertThat(back.latencyMs).isEqualTo(48);
        assertThat(back.bandwidthKbps).isEqualTo(520);
        assertThat(back.rssiDbm).isEqualTo(-72);
        assertThat(back.packetLossPct).isEqualTo(2);
        assertThat(back.simFlag).isEqualTo(1);
    }

    @Test
    @DisplayName("消息 ID=30067、LEN=11、CRC_EXTRA=13")
    void messageIdAndConstants() {
        assertThat(CellularLinkStatusMsg.ID).isEqualTo(30067);
        assertThat(CellularLinkStatusMsg.LEN).isEqualTo(11);
        assertThat(CellularLinkStatusMsg.CRC_EXTRA).isEqualTo(13);
    }

    @Test
    @DisplayName("encode 产出 11 字节，字段按布局表偏移，i8 保持符号")
    void wireLayoutOffsets() {
        CellularLinkStatusMsg msg = new CellularLinkStatusMsg(0x01020304L, 0x0506, 0x0708, -56, 9, 1);
        byte[] bytes = msg.encode();

        assertThat(bytes).hasSize(11);
        assertThat(bytes[0]).isEqualTo((byte) 4);
        assertThat(bytes[3]).isEqualTo((byte) 1);
        assertThat(bytes[4]).isEqualTo((byte) 6);
        assertThat(bytes[5]).isEqualTo((byte) 5);
        assertThat(bytes[6]).isEqualTo((byte) 8);
        assertThat(bytes[7]).isEqualTo((byte) 7);
        assertThat(bytes[8]).isEqualTo((byte) -56);
        assertThat(bytes[9]).isEqualTo((byte) 9);
        assertThat(bytes[10]).isEqualTo((byte) 1);
        assertThat(msg.messageId()).isEqualTo(30067);
    }

    @Test
    @DisplayName("simulated 工厂置 simFlag=1；时间戳按 u32 截断（与线上值一致）")
    void simulatedFactoryAndU32Timestamp() {
        long epochWithHighBits = 1_800_000_123_456L;
        CellularLinkStatusMsg msg = CellularLinkStatusMsg.simulated(
                epochWithHighBits, 50, 450, -70, 1);

        assertThat(msg.simFlag).isEqualTo(1);
        assertThat(msg.timestamp).isEqualTo(epochWithHighBits & 0xFFFFFFFFL);
        assertThat(roundtrip(msg).timestamp).isEqualTo(msg.timestamp);
    }

    @Test
    @DisplayName("短 payload 容忍解码：缺失字段填 0，不越界")
    void shortPayloadIsTolerated() {
        MavlinkFrame truncated = MavlinkFrame.of(1, 1, 0, CellularLinkStatusMsg.ID,
                CellularLinkStatusMsg.CRC_EXTRA, new byte[]{1, 2, 3});

        CellularLinkStatusMsg back = CellularLinkStatusMsg.decode(truncated);
        assertThat(back.latencyMs).isZero();
        assertThat(back.bandwidthKbps).isZero();
        assertThat(back.rssiDbm).isZero();
        assertThat(back.packetLossPct).isZero();
        assertThat(back.simFlag).isZero();
    }
}
