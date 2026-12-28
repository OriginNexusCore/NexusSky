package io.aerofleet.sim.comm;

import io.aerofleet.mavlink.MavlinkFrame;
import io.aerofleet.mavlink.messages.Heartbeat;
import io.aerofleet.sim.mesh.LoRaTransportAdapter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * LoRa 线格式一致性：{@code sim.mesh.LoRaTransportAdapter}（Budget 模式）与
 * {@code sim.comm.LoRaTransport} / {@code LoRaMavlinkTransport}（MeshRouter 的 LoRa 传输）
 * 是 drone-sim 里的两份 LoRa 分片实现。
 *
 * <p>两者的注释都声称分片头是 {@code [senderId(1) | frameId(1) | totalFragments(1) | fragIndex(1)]}、
 * 单帧最大 50 字节——但注释不会变红。本类把「**能互相解码对方的线上字节**」变成断言：
 * 任一实现改头布局 / 字节序 / 分片大小，屏幕上线就接不上了。
 *
 * <p>2026-12-28（外部报告 P2 #10：双 LoRaTransportAdapter 抽公共常量 + 线格式一致性测试钉住）。
 * 未做「抽公共常量」（跨包共享常量类会牵动两边的可见性），先用测试把兼容性钉死。
 */
@DisplayName("LoRa 线格式一致性：mesh.LoRaTransportAdapter ≡ comm.LoRaTransport")
class LoRaWireFormatConsistencyTest {

    /** Mesh 侧 30 字节配置会分片；这里用默认 50 字节（与 mesh 的 LORA_MAX_PAYLOAD_BYTES 一致）。 */
    private static final int LORA_MAX_PAYLOAD = 50;

    private LoRaTransportAdapter meshAdapter;
    private LoRaTransport commTransport;

    @AfterEach
    void tearDown() {
        if (meshAdapter != null) {
            try {
                meshAdapter.close();
            } catch (Exception ignored) {
                // 清理失败不掩盖测试断言
            }
            meshAdapter = null;
        }
        commTransport = null; // comm.LoRaTransport 无线程/无 close()，纯内存状态
    }

    private LoRaTransportAdapter newMeshAdapter() {
        // 每次一个新 channelKey：避免共享空中信道的静态 map 跨测试串扰
        meshAdapter = new LoRaTransportAdapter(new Object(), 7);
        return meshAdapter;
    }

    private LoRaTransport newCommTransport() {
        commTransport = LoRaTransport.defaultConfig();
        return commTransport;
    }

    /** 一个大于单分片上限（46 字节）的 MAVLink v2 帧：强制多片。 */
    private static MavlinkFrame bigFrame() {
        byte[] payload = new byte[100];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) (i * 7 + 3);
        }
        return MavlinkFrame.of(3, 1, 5, Heartbeat.ID, Heartbeat.CRC_EXTRA, payload);
    }

    @Test
    @DisplayName("常量一致：两边的单帧上限都是 50 字节（含 4 字节头）")
    void maxPayloadConstantsAgree() {
        LoRaTransport comm = newCommTransport();
        assertThat(LoRaTransportAdapter.LORA_MAX_PAYLOAD_BYTES).isEqualTo(LORA_MAX_PAYLOAD);
        assertThat(comm.maxPayloadBytes()).isEqualTo(LORA_MAX_PAYLOAD);
        assertThat(comm.maxPayload()).isEqualTo(LORA_MAX_PAYLOAD - 4);
    }

    @Test
    @DisplayName("mesh 分片 → comm 重组：线上字节互通（多片帧逐片喂入，最后一片收齐）")
    void meshFragmentsAreReassembledByComm() {
        LoRaTransportAdapter mesh = newMeshAdapter();
        LoRaTransport comm = newCommTransport();
        MavlinkFrame frame = bigFrame();
        byte[] encoded = frame.encodeV2();

        List<LoRaTransportAdapter.Fragment> fragments = mesh.fragmentFrame(frame);
        assertThat(fragments).as("100 字节 payload 的 v2 帧应分多片").hasSizeGreaterThan(1);

        byte[] reassembled = null;
        for (LoRaTransportAdapter.Fragment f : fragments) {
            byte[] raw = f.toBytes();
            assertThat(raw.length).as("每片线上长度 ≤ 50").isLessThanOrEqualTo(LORA_MAX_PAYLOAD);
            // 头布局：[senderId(1) | frameId(1) | totalFragments(1) | fragIndex(1)]
            assertThat(raw[0] & 0xFF).isEqualTo(7);
            assertThat(raw[2] & 0xFF).isEqualTo(fragments.size());
            assertThat(raw[3] & 0xFF).isEqualTo(f.fragIndex());
            reassembled = comm.reassemble(raw);
        }

        assertThat(reassembled).as("comm 侧重组出的字节必须与原帧逐字节相同").isEqualTo(encoded);
    }

    @Test
    @DisplayName("comm 分片 → mesh 重组：反向同样互通（header 字段被 mesh.Fragment 正确读出）")
    void commFragmentsAreReassembledByMesh() {
        LoRaTransportAdapter mesh = newMeshAdapter();
        LoRaTransport comm = newCommTransport();
        byte[] encoded = bigFrame().encodeV2();

        byte[][] rawFragments = comm.fragment(encoded, 9, 42);
        assertThat(rawFragments.length).isGreaterThan(1);

        List<LoRaTransportAdapter.Fragment> meshFragments = new ArrayList<>();
        for (byte[] raw : rawFragments) {
            LoRaTransportAdapter.Fragment parsed = LoRaTransportAdapter.Fragment.fromBytes(raw);
            assertThat(parsed).as("comm 的线上分片必须能被 mesh.Fragment.fromBytes 解析").isNotNull();
            assertThat(parsed.senderId()).isEqualTo(9);
            assertThat(parsed.frameId()).isEqualTo(42);
            assertThat(parsed.totalFragments()).isEqualTo(rawFragments.length);
            meshFragments.add(parsed);
        }

        byte[] viaMesh = mesh.reassembleFragments(meshFragments);
        assertThat(viaMesh).as("mesh 侧重组出的字节必须与原帧逐字节相同").isEqualTo(encoded);
    }
}
