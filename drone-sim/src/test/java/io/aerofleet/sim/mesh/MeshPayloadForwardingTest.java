package io.aerofleet.sim.mesh;

import io.aerofleet.mavlink.MavlinkFrame;
import io.aerofleet.mavlink.messages.MavlinkMessage;
import io.aerofleet.mavlink.messages.MeshHeartbeatMsg;
import io.aerofleet.mavlink.messages.MeshPayloadMsg;
import io.aerofleet.mavlink.messages.MeshRouteErrorMsg;
import io.aerofleet.mavlink.messages.MeshRouteReplyMsg;
import io.aerofleet.mavlink.messages.MeshRouteRequestMsg;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * MESH_PAYLOAD（30066）真正经 MeshRouter 多跳转发、去重、TTL 终止的端到端测试。
 */
@DisplayName("M5 Mesh 业务载荷逐跳转发（30066）")
class MeshPayloadForwardingTest {

    private static final InetSocketAddress MESH_GROUP = new InetSocketAddress("239.0.0.1", 14550);

    private static MeshRouterConfig config() {
        return new MeshRouterConfig(200L, 3000L, 10000L, 15,
                1.0, 0.5, 0.1, 0.5, 5000L, MESH_GROUP, null);
    }

    private MeshRouter newNode(int sysid, TopologyChannel channel, List<MeshPayloadMsg> delivered) {
        MeshRouter router = new MeshRouter(sysid, config(), channel.register(sysid));
        router.transport().addFrameListener(frame -> dispatch(router, frame));
        router.addPayloadListener(delivered::add);
        router.start();
        return router;
    }

    private void dispatch(MeshRouter router, MavlinkFrame frame) {
        MavlinkMessage msg = MavlinkMessage.decode(frame);
        if (msg == null) {
            return;
        }
        InetSocketAddress srcAddr = new InetSocketAddress("127.0.0.1", 10000 + frame.getSystemId());
        int frameSysid = frame.getSystemId();
        if (msg instanceof MeshHeartbeatMsg hello) {
            router.onMeshHeartbeat(hello, srcAddr, -60);
        } else if (msg instanceof MeshRouteRequestMsg rreq) {
            router.onRouteRequest(rreq, srcAddr, -60, frameSysid);
        } else if (msg instanceof MeshRouteReplyMsg rrep) {
            router.onRouteReply(rrep, srcAddr, -60, frameSysid);
        } else if (msg instanceof MeshRouteErrorMsg rerr) {
            router.onRouteError(rerr, srcAddr, frameSysid);
        } else if (msg instanceof MeshPayloadMsg payload) {
            router.onMeshPayload(payload, srcAddr, -60);
        }
    }

    private static void waitFor(BooleanSupplier condition, String description) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        throw new AssertionError("waitFor 超时: " + description);
    }

    @Test
    @DisplayName("A—B—C 无直连：A 经 B 转发到 C，C 只收到一次且 B 不把自己当中继终点")
    void payloadTravelsTwoHopsAfterRouteDiscovery() {
        TopologyChannel channel = new TopologyChannel().link(1, 2).link(2, 3);
        List<MeshPayloadMsg> atA = new CopyOnWriteArrayList<>();
        List<MeshPayloadMsg> atB = new CopyOnWriteArrayList<>();
        List<MeshPayloadMsg> atC = new CopyOnWriteArrayList<>();
        MeshRouter a = newNode(1, channel, atA);
        MeshRouter b = newNode(2, channel, atB);
        MeshRouter c = newNode(3, channel, atC);
        try {
            long now = System.currentTimeMillis();
            a.broadcastHello(now);
            b.broadcastHello(now);
            c.broadcastHello(now);
            assertThat(a.snapshotNeighbors().contains(2)).isTrue();
            assertThat(a.snapshotNeighbors().contains(3)).isFalse();

            byte[] payload = {7, 8, 9};
            MeshRouter.SendResult initial = a.sendTo(3, payload);
            assertThat(initial).isEqualTo(MeshRouter.SendResult.QUEUED_RREQ);

            waitFor(() -> atC.size() == 1, "C 经 B 收到 A 的 MESH_PAYLOAD");
            assertThat(a.snapshotRoutes().lookup(3).nextHop).isEqualTo(2);
            MeshPayloadMsg delivered = atC.get(0);
            assertThat(delivered.sourceSysid).isEqualTo(1);
            assertThat(delivered.targetSysid).isEqualTo(3);
            assertThat(delivered.payload).containsExactly(payload);
            assertThat(delivered.hopCount).isGreaterThan(0);
            assertThat(atA).isEmpty();
            assertThat(atB).isEmpty();

            // 重复抑制：同一份源+payloadId 再来一次不得再次交付上层。
            c.onMeshPayload(delivered, new InetSocketAddress("127.0.0.1", 10002), -60);
            assertThat(atC).hasSize(1);
        } finally {
            a.close();
            b.close();
            c.close();
        }
    }

    @Test
    @DisplayName("TTL=0 的中继帧不再向下一跳转发")
    void ttlZeroIsDroppedAtIntermediateHop() {
        TopologyChannel channel = new TopologyChannel().link(1, 2).link(2, 3);
        List<MeshPayloadMsg> atC = new CopyOnWriteArrayList<>();
        MeshRouter a = newNode(1, channel, new CopyOnWriteArrayList<>());
        MeshRouter b = newNode(2, channel, new CopyOnWriteArrayList<>());
        MeshRouter c = newNode(3, channel, atC);
        try {
            b.onMeshPayload(new MeshPayloadMsg(1, 3, 0, 0, 4242, 0, new byte[]{1}),
                    new InetSocketAddress("127.0.0.1", 10001), -60);
            assertThat(atC).isEmpty();
        } finally {
            a.close();
            b.close();
            c.close();
        }
    }
}
