package io.aerofleet.mavlink.messages;

import io.aerofleet.mavlink.MavlinkFrame;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * MESH_PAYLOAD (msgId=30066) 编解码单测：mesh 业务载荷逐目的地转发。
 */
@DisplayName("MeshPayloadMsg 编解码 (msgId=30066)")
class MeshPayloadMsgTest {

    private static MeshPayloadMsg roundtrip(MeshPayloadMsg msg) {
        MavlinkFrame frame = msg.toFrame(255, 190, 0);
        return MeshPayloadMsg.decode(frame);
    }

    @Test
    @DisplayName("全字段 encode→decode 往返一致")
    void encodeDecodeRoundtrip() {
        byte[] payload = "hello-mesh".getBytes(StandardCharsets.UTF_8);
        MeshPayloadMsg orig = new MeshPayloadMsg(255, 7, 3, 1, 4242, 1, payload);
        MeshPayloadMsg back = roundtrip(orig);

        assertThat(back.sourceSysid).isEqualTo(255);
        assertThat(back.targetSysid).isEqualTo(7);
        assertThat(back.ttl).isEqualTo(3);
        assertThat(back.hopCount).isEqualTo(1);
        assertThat(back.payloadId).isEqualTo(4242);
        assertThat(back.payloadType).isEqualTo(1);
        assertThat(back.payloadLen).isEqualTo(payload.length);
        assertThat(back.payload).isEqualTo(payload);
    }

    @Test
    @DisplayName("消息 ID=30066、LEN=72、CRC_EXTRA=133")
    void messageIdAndConstants() {
        assertThat(MeshPayloadMsg.ID).isEqualTo(30066);
        assertThat(MeshPayloadMsg.LEN).isEqualTo(72);
        assertThat(MeshPayloadMsg.CRC_EXTRA).isEqualTo(133);
        assertThat(MeshPayloadMsg.MAX_PAYLOAD).isEqualTo(64);
    }

    @Test
    @DisplayName("encode 产出 72 字节 payload，尾部补零")
    void encodeLengthAndZeroPad() {
        MeshPayloadMsg msg = new MeshPayloadMsg(1, 2, 0, 0, 1, 0, new byte[]{1, 2, 3});
        byte[] bytes = msg.encode();
        assertThat(bytes).hasSize(72);
        assertThat(bytes[7]).isEqualTo((byte) 3);
        assertThat(bytes[8]).isEqualTo((byte) 1);
        assertThat(bytes[10]).isEqualTo((byte) 3);
        assertThat(bytes[11]).isZero();
        assertThat(msg.messageId()).isEqualTo(30066);
    }

    @Test
    @DisplayName("空载荷允许（payloadLen=0）")
    void emptyPayload() {
        MeshPayloadMsg msg = new MeshPayloadMsg(1, 2, 0, 0, 1, 0, new byte[0]);
        MeshPayloadMsg back = roundtrip(msg);
        assertThat(back.payloadLen).isZero();
        assertThat(back.payload).isEmpty();
    }

    @Test
    @DisplayName("超过 64 字节直接拒绝")
    void oversizePayloadRejected() {
        assertThatThrownBy(() -> new MeshPayloadMsg(1, 2, 0, 0, 1, 0, new byte[65]))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("64");
    }

    @Test
    @DisplayName("payloadId 按 u16 截断")
    void payloadIdWrapsToU16() {
        MeshPayloadMsg msg = new MeshPayloadMsg(1, 2, 0, 0, 0x1_0001, 0, new byte[]{9});
        assertThat(msg.payloadId).isEqualTo(1);
    }

    @Test
    @DisplayName("MavlinkMessage.decode 能分发到 MeshPayloadMsg")
    void genericDecodeDispatch() {
        MeshPayloadMsg orig = new MeshPayloadMsg(9, 4, 2, 0, 77, 3, new byte[]{5, 6});
        MavlinkMessage decoded = MavlinkMessage.decode(orig.toFrame(255, 190, 0));
        assertThat(decoded).isInstanceOf(MeshPayloadMsg.class);
        assertThat(((MeshPayloadMsg) decoded).payload).isEqualTo(new byte[]{5, 6});
    }

    @Test
    @DisplayName("短 payload 容忍解码：仅头部时字段为 0")
    void decodeShortPayloadTolerant() {
        MavlinkFrame frame = new MavlinkFrame(3, 0, 0, 0, 255, 190, 30066, new byte[]{9, 8, 2}, 0);
        MeshPayloadMsg msg = MeshPayloadMsg.decode(frame);
        assertThat(msg.sourceSysid).isEqualTo(9);
        assertThat(msg.targetSysid).isEqualTo(8);
        assertThat(msg.ttl).isEqualTo(2);
        assertThat(msg.payloadId).isZero();
        assertThat(msg.payload).isEmpty();
    }
}
