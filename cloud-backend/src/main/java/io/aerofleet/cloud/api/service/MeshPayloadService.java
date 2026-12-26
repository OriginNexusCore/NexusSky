package io.aerofleet.cloud.api.service;

import io.aerofleet.cloud.gateway.UdpGateway;
import io.aerofleet.mavlink.MavlinkFrame;
import io.aerofleet.mavlink.messages.MeshPayloadMsg;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Mesh 业务载荷逐目的地转发（MESH_PAYLOAD, msgId=30066）。
 * <p>
 * 与 30030–30034 的路由/心跳消息不同：这里承载的是**应用层字节**，每个目标节点一条帧
 * （不广播）。云端按 {@code targetSysids} 逐个发送，返回逐目标结果，便于调用方知道
 * 哪一跳失败，而不是一个笼统的 200。
 * <p>
 * 载荷上限 64 字节（协议定长），超限由 {@link MeshPayloadMsg} 直接拒绝。
 */
@Component
public class MeshPayloadService {

    private static final Logger log = LoggerFactory.getLogger(MeshPayloadService.class);

    /** 单目标发送结果。error 为 null 表示成功。 */
    public record SendResult(int sysid, boolean ok, String error) {}

    /** 可注入的帧发送口（生产用 UdpGateway，测试用 lambda）。 */
    @FunctionalInterface
    public interface FrameSink {
        void send(int sysid, MavlinkFrame frame) throws IOException;
    }

    private final FrameSink sink;
    private final AtomicInteger seq = new AtomicInteger();
    private final AtomicInteger payloadIds = new AtomicInteger();

    @Autowired
    public MeshPayloadService(UdpGateway gateway) {
        this((sysid, frame) -> gateway.send(sysid, frame));
    }

    /** 测试用：直接注入帧发送口（静态工厂，避免为测试加第二个构造器导致 Spring 无法选构造器）。 */
    public static MeshPayloadService withSink(FrameSink sink) {
        return new MeshPayloadService(sink);
    }

    private MeshPayloadService(FrameSink sink) {
        this.sink = sink;
    }

    /**
     * 向单个目标发送一帧载荷。
     *
     * @param targetSysid 目标节点 sysid（1..255）
     * @param payloadType 应用自定义类型（0..255）
     * @param payload     载荷字节（0..64）
     * @param ttl         剩余跳数（0..255）
     */
    public SendResult send(int targetSysid, int payloadType, byte[] payload, int ttl) {
        int payloadId = payloadIds.incrementAndGet() & 0xFFFF;
        MeshPayloadMsg msg = new MeshPayloadMsg(
                UdpGateway.GCS_SYSID, targetSysid, ttl, 0, payloadId, payloadType, payload);
        try {
            sink.send(targetSysid, msg.toFrame(
                    UdpGateway.GCS_SYSID, UdpGateway.GCS_COMPID, seq.getAndIncrement() & 0xFF));
            log.debug("mesh payload sent: dst={} id={} type={} len={}",
                    targetSysid, payloadId, payloadType, payload.length);
            return new SendResult(targetSysid, true, null);
        } catch (Exception e) {
            // 宽捕：跨 IO/序列化错误统一通用文案，细节只进服务端日志。
            log.warn("failed to send mesh payload to sysid={}", targetSysid, e);
            return new SendResult(targetSysid, false, "send failed");
        }
    }

    /** 逐目的地发送（每个目标一条独立帧，不广播）。 */
    public List<SendResult> sendToAll(List<Integer> targetSysids, int payloadType,
                                      byte[] payload, int ttl) {
        List<SendResult> results = new ArrayList<>(targetSysids.size());
        for (int sysid : targetSysids) {
            results.add(send(sysid, payloadType, payload, ttl));
        }
        return results;
    }
}
