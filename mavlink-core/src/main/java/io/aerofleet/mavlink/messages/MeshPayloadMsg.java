package io.aerofleet.mavlink.messages;

import io.aerofleet.mavlink.MavlinkFrame;
import io.aerofleet.mavlink.PayloadCodec;

import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * MESH_PAYLOAD (msgId=30066, LEN=72) —— NexusSky M5 mesh 业务数据承载消息。
 * <p>
 * 与 30030–30034 的路由/心跳消息不同，本消息承载**应用层字节**，由云端或 mesh 节点
 * 按目的地逐条发送（不广播）：接收节点用 {@code payloadId} 去重，用 {@code hopCount}/{@code ttl}
 * 做环路与跳数控制。
 * <p>
 * 字段布局（小端）：
 * <pre>
 * 偏移  字段              类型      单位/精度
 * 0    sourceSysid       u8       源节点 sysid
 * 1    targetSysid       u8       目标节点 sysid
 * 2    ttl               u8       剩余跳数（0=不再转发）
 * 3    hopCount          u8       已经历跳数
 * 4    payloadId         u16      载荷 ID（源内单调递增，用于去重）
 * 6    payloadType       u8       载荷类型（应用自定义，如 0=文本, 1=二进制）
 * 7    payloadLen        u8       有效字节数（0..64）
 * 8    payload           u8[64]   载荷字节（不足补 0）
 * </pre>
 * CRC_EXTRA = 133（由 scripts/mavlink-crc-extra-gen.py 按字段重算）。
 */
public final class MeshPayloadMsg extends MavlinkMessage {

    public static final int ID = 30066;
    public static final int LEN = 72;
    public static final int CRC_EXTRA = 133;
    public static final int MAX_PAYLOAD = 64;
    private static final int PAYLOAD_OFFSET = 8;

    public final int sourceSysid;
    public final int targetSysid;
    public final int ttl;
    public final int hopCount;
    public final int payloadId;
    public final int payloadType;
    public final int payloadLen;
    public final byte[] payload;

    public MeshPayloadMsg(int sourceSysid, int targetSysid, int ttl, int hopCount,
                          int payloadId, int payloadType, byte[] payload) {
        if (payload == null) {
            throw new IllegalArgumentException("payload must not be null");
        }
        if (payload.length > MAX_PAYLOAD) {
            throw new IllegalArgumentException("payload exceeds " + MAX_PAYLOAD + " bytes: " + payload.length);
        }
        if (ttl < 0 || ttl > 255 || hopCount < 0 || hopCount > 255) {
            throw new IllegalArgumentException("ttl/hopCount must be in [0,255]");
        }
        this.sourceSysid = sourceSysid;
        this.targetSysid = targetSysid;
        this.ttl = ttl;
        this.hopCount = hopCount;
        this.payloadId = payloadId & 0xFFFF;
        this.payloadType = payloadType & 0xFF;
        this.payloadLen = payload.length;
        this.payload = Arrays.copyOf(payload, payload.length);
    }

    @Override
    public int messageId() {
        return ID;
    }

    @Override
    public byte[] encode() {
        byte[] buf = PayloadCodec.alloc(LEN);
        PayloadCodec.putU8(buf, 0, sourceSysid);
        PayloadCodec.putU8(buf, 1, targetSysid);
        PayloadCodec.putU8(buf, 2, ttl);
        PayloadCodec.putU8(buf, 3, hopCount);
        PayloadCodec.putU16(buf, 4, payloadId);
        PayloadCodec.putU8(buf, 6, payloadType);
        PayloadCodec.putU8(buf, 7, payloadLen);
        for (int i = 0; i < payload.length; i++) {
            PayloadCodec.putU8(buf, PAYLOAD_OFFSET + i, payload[i]);
        }
        return buf;
    }

    public static MeshPayloadMsg decode(MavlinkFrame f) {
        ByteBuffer b = PayloadCodec.littleEndian(f.getPayload());
        int len = f.getPayloadLength();
        int declared = len > 7 ? PayloadCodec.u8(b, 7) : 0;
        int n = Math.min(declared, Math.max(0, len - PAYLOAD_OFFSET));
        n = Math.min(n, MAX_PAYLOAD);
        byte[] bytes = new byte[n];
        for (int i = 0; i < n; i++) {
            bytes[i] = (byte) PayloadCodec.u8(b, PAYLOAD_OFFSET + i);
        }
        return new MeshPayloadMsg(
                len > 0 ? PayloadCodec.u8(b, 0) : 0,
                len > 1 ? PayloadCodec.u8(b, 1) : 0,
                len > 2 ? PayloadCodec.u8(b, 2) : 0,
                len > 3 ? PayloadCodec.u8(b, 3) : 0,
                len > 5 ? PayloadCodec.u16(b, 4) : 0,
                len > 6 ? PayloadCodec.u8(b, 6) : 0,
                bytes);
    }

    @Override
    public String toString() {
        return "MeshPayloadMsg{src=" + sourceSysid + ", dst=" + targetSysid
                + ", id=" + payloadId + ", type=" + payloadType + ", len=" + payloadLen
                + ", ttl=" + ttl + ", hop=" + hopCount + "}";
    }
}
