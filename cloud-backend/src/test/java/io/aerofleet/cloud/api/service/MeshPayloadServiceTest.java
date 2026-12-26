package io.aerofleet.cloud.api.service;

import io.aerofleet.cloud.gateway.UdpGateway;
import io.aerofleet.mavlink.MavlinkFrame;
import io.aerofleet.mavlink.messages.MeshPayloadMsg;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * MeshPayloadService 逐目的地转发单测：每个目标一条独立帧。
 */
@DisplayName("MeshPayloadService 逐目的地转发 (MESH_PAYLOAD)")
class MeshPayloadServiceTest {

    private static final class Recorder {
        final List<int[]> calls = new ArrayList<>(); // {sysid, msgId}
        boolean fail = false;

        MeshPayloadService.FrameSink sink() {
            return (sysid, frame) -> {
                if (fail) {
                    throw new IOException("boom");
                }
                calls.add(new int[]{sysid, frame.getMessageId()});
            };
        }
    }

    @Test
    @DisplayName("sendToAll 对每个目标各发一条帧，且 msgId=30066")
    void sendsOneFramePerTarget() {
        Recorder rec = new Recorder();
        MeshPayloadService service = MeshPayloadService.withSink(rec.sink());

        List<MeshPayloadService.SendResult> results =
                service.sendToAll(List.of(3, 4, 5), 1, new byte[]{1, 2, 3}, 3);

        assertThat(rec.calls).hasSize(3);
        assertThat(rec.calls.get(0)).containsExactly(3, MeshPayloadMsg.ID);
        assertThat(rec.calls.get(1)).containsExactly(4, MeshPayloadMsg.ID);
        assertThat(rec.calls.get(2)).containsExactly(5, MeshPayloadMsg.ID);
        assertThat(results).extracting(r -> r.sysid()).containsExactly(3, 4, 5);
        assertThat(results).allMatch(r -> r.ok() && r.error() == null);
    }

    @Test
    @DisplayName("发送失败时逐目标返回 ok=false 与通用错误文案")
    void failureIsPerTarget() {
        Recorder rec = new Recorder();
        rec.fail = true;
        MeshPayloadService service = MeshPayloadService.withSink(rec.sink());

        List<MeshPayloadService.SendResult> results =
                service.sendToAll(List.of(7), 0, new byte[]{9}, 0);

        assertThat(results).hasSize(1);
        assertThat(results.get(0).ok()).isFalse();
        assertThat(results.get(0).error()).isEqualTo("send failed");
    }

    @Test
    @DisplayName("超过 64 字节载荷被协议拒绝")
    void oversizeRejected() {
        MeshPayloadService service = MeshPayloadService.withSink(new Recorder().sink());
        assertThatThrownBy(() -> service.send(1, 0, new byte[65], 0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("空载荷允许，帧仍然发出")
    void emptyPayloadAllowed() {
        Recorder rec = new Recorder();
        MeshPayloadService service = MeshPayloadService.withSink(rec.sink());
        List<MeshPayloadService.SendResult> results = service.sendToAll(List.of(2), 0, new byte[0], 1);
        assertThat(rec.calls).hasSize(1);
        assertThat(results.get(0).ok()).isTrue();
    }
}
