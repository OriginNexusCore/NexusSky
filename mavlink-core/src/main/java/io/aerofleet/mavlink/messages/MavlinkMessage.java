package io.aerofleet.mavlink.messages;

import io.aerofleet.mavlink.MavlinkFrame;
import io.aerofleet.mavlink.MavlinkMessageInfo;
import io.aerofleet.mavlink.PayloadCodec;
import io.aerofleet.mavlink.security.MavlinkSigner;
import io.aerofleet.mavlink.security.TimestampTracker;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * MAVLink 消息抽象：每个消息提供 payload 编码与帧解码。
 * 消息类不可变，encode() 产出待组装成帧的 payload 字节。
 * <p>
 * 签名机制：当 {@link MavlinkSigner} 启用时，编码产出的帧会带上 13 字节官方签名块
 * （linkId + 6B 小端时间戳 + 6B sha256_48），解码时分离并验证。签名默认关闭，不影响现有编解码流程。
 */
public abstract class MavlinkMessage {

    private static final Logger log = LoggerFactory.getLogger(MavlinkMessage.class);

    /** 消息默认系统/组件 ID（发送方可通过 wrap 覆盖）。 */
    protected static final int COMP_ID_AUTOPILOT = 1;

    /** 官方签名长度（sha256_48 = SHA-256 摘要前 6 字节）。 */
    public static final int SIGNATURE_LENGTH = MavlinkSigner.SIGNATURE_LENGTH;

    /** 消息签名（6 字节），null 表示未签名。 */
    private byte[] signature;

    public abstract int messageId();

    public abstract byte[] encode();

    /** 从帧解码为具体消息；payload 短于所需字段时抛异常。 */
    public static MavlinkMessage decode(MavlinkFrame frame) {
        frame = withZeroPaddedPayload(frame);
        switch (frame.getMessageId()) {
            case Heartbeat.ID:
                return Heartbeat.decode(frame);
            case SysStatus.ID:
                return SysStatus.decode(frame);
            case SystemTimeMsg.ID:
                return SystemTimeMsg.decode(frame);
            case GpsRawInt.ID:
                return GpsRawInt.decode(frame);
            case Attitude.ID:
                return Attitude.decode(frame);
            case GlobalPositionInt.ID:
                return GlobalPositionInt.decode(frame);
            case VfrHud.ID:
                return VfrHud.decode(frame);
            case MissionCurrent.ID:
                return MissionCurrent.decode(frame);
            case MissionRequest.ID:
                return MissionRequest.decode(frame);
            case MissionCountMsg.ID:
                return MissionCountMsg.decode(frame);
            case MissionAckMsg.ID:
                return MissionAckMsg.decode(frame);
            case MissionRequestInt.ID:
                return MissionRequestInt.decode(frame);
            case MissionRequestList.ID:
                return MissionRequestList.decode(frame);
            case ManualControl.ID:
                return ManualControl.decode(frame);
            case CameraInformation.ID:
                return CameraInformation.decode(frame);
            case CameraSettings.ID:
                return CameraSettings.decode(frame);
            case CameraCaptureStatus.ID:
                return CameraCaptureStatus.decode(frame);
            case CameraImageCaptured.ID:
                return CameraImageCaptured.decode(frame);
            case CameraFovStatus.ID:
                return CameraFovStatus.decode(frame);
            case RadioStatus.ID:
                return RadioStatus.decode(frame);
            // 2026-10-24：飞行阶段。不接的话真机发来的这一帧会在下面的 default 里
            // 变成 null 被整个丢掉 —— GCS 上"起飞中/降落中"就永远只能靠 custom_mode 猜。
            case ExtendedSysState.ID:
                return ExtendedSysState.decode(frame);
            case AutopilotVersion.ID:
                return AutopilotVersion.decode(frame);
            // 2026-10-26：RTK 差分改正数入口。此前缺这个 case，帧在 default 里被丢成
            // null——VirtualDrone 那段「收到 RTCM 记 lastRtcmAtMs」的分发是死代码，
            // 发送方发了也不被接收（rtk 上界语义单测当场抓住）。
            case GpsRtcmData.ID:
                return GpsRtcmData.decode(frame);
            case MissionItemInt.ID:
                return MissionItemInt.decode(frame);
            case CommandInt.ID:
                return CommandInt.decode(frame);
            case CommandLong.ID:
                return CommandLong.decode(frame);
            case CommandAck.ID:
                return CommandAck.decode(frame);
            case HomePosition.ID:
                return HomePosition.decode(frame);
            case Statustext.ID:
                return Statustext.decode(frame);
            case LedControlMsg.ID:
                return LedControlMsg.decode(frame);
            // ---- NexusSky 自定义扩展消息（M0b 环境气象）----
            case EnvironmentStatus.ID:
                return EnvironmentStatus.decode(frame);
            case EnvironmentAlert.ID:
                return EnvironmentAlert.decode(frame);
            // ---- NexusSky 自定义扩展消息（M2 喷洒物流，msgId 30003-30006，FR-26~FR-29）----
            case SprayStatus.ID:
                return SprayStatus.decode(frame);
            case SprayCommand.ID:
                return SprayCommand.decode(frame);
            case GripperCommand.ID:
                return GripperCommand.decode(frame);
            case PayloadStatus.ID:
                return PayloadStatus.decode(frame);
            // ---- NexusSky 自定义扩展消息（M3 感知成像增强，msgId 30010-30014）----
            case ObstacleReportMsg.ID:
                return ObstacleReportMsg.decode(frame);
            case MultispectralDataMsg.ID:
                return MultispectralDataMsg.decode(frame);
            case ThermalDataMsg.ID:
                return ThermalDataMsg.decode(frame);
            case ThermalHotspotMsg.ID:
                return ThermalHotspotMsg.decode(frame);
            // ---- NexusSky 自定义扩展消息（遥感载荷设备自身环境读数，msgId=30065）----
            case PayloadEnvStatus.ID:
                return PayloadEnvStatus.decode(frame);
            case DepthDataMsg.ID:
                return DepthDataMsg.decode(frame);
            case VisionDetectionMsg.ID:
                return VisionDetectionMsg.decode(frame);
            // ---- NexusSky 自定义扩展消息（M4 硬件抽象，msgId 30017-30021）----
            case RadarScanMsg.ID:
                return RadarScanMsg.decode(frame);
            case RadarTargetMsg.ID:
                return RadarTargetMsg.decode(frame);
            case RotorTelemetryMsg.ID:
                return RotorTelemetryMsg.decode(frame);
            case LidarDataMsg.ID:
                return LidarDataMsg.decode(frame);
            case ImuDataMsg.ID:
                return ImuDataMsg.decode(frame);
            // ---- NexusSky 自定义扩展消息（M5 应急 mesh 自愈组网，msgId 30030-30034）----
            case MeshHeartbeatMsg.ID:
                return MeshHeartbeatMsg.decode(frame);
            case MeshRouteRequestMsg.ID:
                return MeshRouteRequestMsg.decode(frame);
            case MeshRouteReplyMsg.ID:
                return MeshRouteReplyMsg.decode(frame);
            case MeshRouteErrorMsg.ID:
                return MeshRouteErrorMsg.decode(frame);
            case MeshNeighborTableMsg.ID:
                return MeshNeighborTableMsg.decode(frame);
            // ---- NexusSky 自定义扩展消息（M6 移动基站载荷抽象，msgId 30035-30038）----
            case CellTowerStatusMsg.ID:
                return CellTowerStatusMsg.decode(frame);
            case CellTowerConfigMsg.ID:
                return CellTowerConfigMsg.decode(frame);
            case CellHandoverMsg.ID:
                return CellHandoverMsg.decode(frame);
            case GroundTerminalRegisterMsg.ID:
                return GroundTerminalRegisterMsg.decode(frame);
            // ---- NexusSky 自定义扩展消息（M7 星-空-地多层级中继，msgId 30039-30041）----
            case SatLinkStatusMsg.ID:
                return SatLinkStatusMsg.decode(frame);
            case SatPassScheduleMsg.ID:
                return SatPassScheduleMsg.decode(frame);
            case HierarchicalRouteDecisionMsg.ID:
                return HierarchicalRouteDecisionMsg.decode(frame);
            // ---- NexusSky 自定义扩展消息（M8 复杂地形适配，msgId 30042-30044）----
            case TerrainTypeMapMsg.ID:
                return TerrainTypeMapMsg.decode(frame);
            case TerrainUpdateMsg.ID:
                return TerrainUpdateMsg.decode(frame);
            case FlightRestrictionMsg.ID:
                return FlightRestrictionMsg.decode(frame);
            // ---- NexusSky 自定义扩展消息（M9 应急任务编排，msgId 30045-30047）----
            case EmergencyMissionPlanMsg.ID:
                return EmergencyMissionPlanMsg.decode(frame);
            case CoverageOptimizationMsg.ID:
                return CoverageOptimizationMsg.decode(frame);
            case EmergencyPriorityMsg.ID:
                return EmergencyPriorityMsg.decode(frame);
            // ---- NexusSky 自定义扩展消息（M10 多机协同任务分配，msgId 30048-30050）----
            case TaskAssignmentMsg.ID:
                return TaskAssignmentMsg.decode(frame);
            case ConflictAlertMsg.ID:
                return ConflictAlertMsg.decode(frame);
            case TaskStatusMsg.ID:
                return TaskStatusMsg.decode(frame);
            // ---- NexusSky 自定义扩展消息（M11 自主决策，msgId 30051-30052）----
            case DecisionEventMsg.ID:
                return DecisionEventMsg.decode(frame);
            case AdaptivePathMsg.ID:
                return AdaptivePathMsg.decode(frame);
            // ---- NexusSky 自定义扩展消息（M12 边缘计算与传感器融合，msgId 30053-30054）----
            case EdgeTaskStatusMsg.ID:
                return EdgeTaskStatusMsg.decode(frame);
            case SensorFusionDataMsg.ID:
                return SensorFusionDataMsg.decode(frame);
            // ---- NexusSky 自定义扩展消息（M13 数字孪生与轨迹预测，msgId 30055-30056）----
            case TwinStateSyncMsg.ID:
                return TwinStateSyncMsg.decode(frame);
            case PredictionResultMsg.ID:
                return PredictionResultMsg.decode(frame);
            // ---- NexusSky 自定义扩展消息（M14 安防报警，msgId 30057-30059）----
            case AlarmTriggerMsg.ID:
                return AlarmTriggerMsg.decode(frame);
            case AlarmAckMsg.ID:
                return AlarmAckMsg.decode(frame);
            case SurveillanceStatusMsg.ID:
                return SurveillanceStatusMsg.decode(frame);
            // ---- NexusSky 自定义扩展消息（P2 灾害应急通讯组网，msgId 30060-30062）----
            case QoSRouteDecisionMsg.ID:
                return QoSRouteDecisionMsg.decode(frame);
            case ClusterFormationMsg.ID:
                return ClusterFormationMsg.decode(frame);
            case DisasterModeStatusMsg.ID:
                return DisasterModeStatusMsg.decode(frame);
            // ---- NexusSky 自定义扩展消息（P3 灾害应急搜救信号，msgId=30063）----
            case BuzzerControlMsg.ID:
                return BuzzerControlMsg.decode(frame);
            // ---- C2 开放无人机标识（OPEN_DRONE_ID_*，msgId=12900-12905）----
            case OpenDroneIdBasicId.ID:
                return OpenDroneIdBasicId.decode(frame);
            case OpenDroneIdLocation.ID:
                return OpenDroneIdLocation.decode(frame);
            case OpenDroneIdSelfId.ID:
                return OpenDroneIdSelfId.decode(frame);
            case OpenDroneIdSystem.ID:
                return OpenDroneIdSystem.decode(frame);
            case OpenDroneIdOperatorId.ID:
                return OpenDroneIdOperatorId.decode(frame);
            case OpenDroneIdMessagePack.ID:
                return OpenDroneIdMessagePack.decode(frame);
            case ParamRequestRead.ID:
                return ParamRequestRead.decode(frame);
            case ParamRequestList.ID:
                return ParamRequestList.decode(frame);
            case ParamValue.ID:
                return ParamValue.decode(frame);
            case ParamSet.ID:
                return ParamSet.decode(frame);
            case MeshPayloadMsg.ID:
                return MeshPayloadMsg.decode(frame);
            case CellularLinkStatusMsg.ID:
                return CellularLinkStatusMsg.decode(frame);
            default:
                return null; // 未知消息：由调用方决定忽略或透传
        }
    }

    /**
     * MAVLink v2 允许发送方裁掉 payload 尾部的全零字节（线上 LEN 小于消息的完整
     * 长度），接收方必须把缺的字节视作 0。真实固件（ArduPilot / PX4 的 C 库）默认
     * 就会裁剪：例如 MISSION_ACK{type=MAV_MISSION_ACCEPTED} 的 type / mission_type /
     * opaque_id 全为 0，整帧 payload 只剩 [target_system, target_component] 两个字节
     * ——按固定偏移直读就会越界。实测（SITL 首验）：ACCEPTED 的 ack 被裁到 2 字节
     * 越界丢弃，而 ERROR{type=1} 的 ack 尾部非零得以保留、被误当成上传结果。
     * <p>
     * 帧解析层刻意不做补零（CRC、签名验证、转发都必须按原始线上字节处理），补零
     * 放在解码入口这一层：每个字段解码器可安全按固定偏移读取；同时
     * {@link MavlinkFrame#getPayloadLength()} 仍返回线上长度，各解码器用它判断
     * “可选字段是否真的在线上”的语义不变（缺字节补零后读出 0，与发送方省略默认值
     * 的意图一致）。
     */
    private static MavlinkFrame withZeroPaddedPayload(MavlinkFrame frame) {
        byte[] payload = frame.getPayload();
        if (payload == null) {
            return frame;
        }
        int fullLength = MavlinkMessageInfo.lengthOf(frame.getMessageId());
        if (fullLength <= payload.length) {
            return frame;
        }
        byte[] padded = Arrays.copyOf(payload, fullLength);
        return new MavlinkFrame(frame.getPayloadLength(), frame.getIncompatibilityFlags(),
                frame.getCompatibilityFlags(), frame.getSequence(), frame.getSystemId(),
                frame.getComponentId(), frame.getMessageId(), padded, frame.getCrc(),
                frame.getLinkId(), frame.getTimestamp(), frame.getSignature());
    }

    /** 组装为可发送帧（自动查 CRC_EXTRA，v2 格式）。 */
    public MavlinkFrame toFrame(int systemId, int componentId, int sequence) {
        return MavlinkFrame.of(systemId, componentId, sequence, messageId(),
                MavlinkMessageInfo.crcExtraOf(messageId()), encode());
    }

    /**
     * 组装为可发送帧，并在签名启用时使用标准协议签名。
     * <p>
     * 标准签名流程：
     * <ol>
     *   <li>用 {@link MavlinkFrame#ofSigned} 构造临时签名帧（占位签名）</li>
     *   <li>调用 {@link MavlinkFrame#encodeV2()} 获取帧字节，截取帧头至 CRC 部分</li>
     *   <li>用 {@link MavlinkSigner#sign(byte[], int, long)} 计算标准协议签名</li>
     *   <li>用 {@link MavlinkFrame#ofSigned} 构造最终签名帧</li>
     * </ol>
     *
     * @param systemId    系统 ID
     * @param componentId 组件 ID
     * @param sequence    序列号
     * @param signer      签名器（null 或未启用时等同于 {@link #toFrame(int, int, int)}）
     * @return 可发送的 MAVLink v2 帧
     */
    public MavlinkFrame toFrame(int systemId, int componentId, int sequence, MavlinkSigner signer) {
        byte[] payload = encode();
        int crcExtra = MavlinkMessageInfo.crcExtraOf(messageId());

        if (signer == null || !signer.isEnabled()) {
            return MavlinkFrame.of(systemId, componentId, sequence, messageId(), crcExtra, payload);
        }

        // 标准协议签名：先构造临时签名帧获取 frameBytes（帧头至 CRC），再对其计算真正的签名
        int linkId = signer.getLinkId();
        // 官方时间戳口径：48 位、单位 10 微秒、纪元 2015-01-01（不是 10ms tick）。
        // 取「单调递增」而非「当前墙钟」：规范要求每发一帧 timestamp +1，
        // 直接取墙钟会在同 tick 内多帧拿到相同值、被对端判重放（实测曾致
        // 大规模遥测被拒）。见 MavlinkSigner#nextTimestamp 的完整说明。
        long timestamp = signer.nextTimestamp(linkId, systemId, componentId);

        // 用占位签名构造临时帧，以获取正确的帧字节（INC=0x01 的 CRC）
        byte[] placeholderSig = new byte[SIGNATURE_LENGTH];
        MavlinkFrame tempFrame = MavlinkFrame.ofSigned(systemId, componentId, sequence,
                messageId(), crcExtra, payload, linkId, timestamp, placeholderSig);
        byte[] allBytes = tempFrame.encodeV2();
        // 截取帧头至 CRC（不含签名数据）：12 + payloadLength 字节
        int frameBytesLen = 12 + payload.length;
        byte[] frameBytes = Arrays.copyOf(allBytes, frameBytesLen);

        // 计算真正的签名
        this.signature = signer.sign(frameBytes, linkId, timestamp);

        // 构造最终签名帧
        return MavlinkFrame.ofSigned(systemId, componentId, sequence,
                messageId(), crcExtra, payload, linkId, timestamp, this.signature);
    }

    /**
     * 从帧解码为具体消息，并在签名启用时验证签名。
     * <p>
     * 验证流程：
     * <ul>
     *   <li>从帧字段直接获取 signature（{@link MavlinkFrame#getSignature()}）</li>
     *   <li>signature 为 null：按 {@link MavlinkSigner#isRejectUnsigned()} 决定拒绝或告警通过</li>
     *   <li>signature 非 null：调用 {@link MavlinkSigner#verify(byte[], int, long, byte[])} 验证，
     *       失败抛 {@link io.aerofleet.mavlink.MavlinkException}</li>
     * </ul>
     *
     * @param frame  接收到的 MAVLink 帧
     * @param signer 签名器（null 或未启用时等同于 {@link #decode(MavlinkFrame)}）
     * @return 解码后的消息对象
     * @throws io.aerofleet.mavlink.MavlinkException 签名验证失败或拒绝未签名消息时
     */
    public static MavlinkMessage decode(MavlinkFrame frame, MavlinkSigner signer) {
        if (signer != null && signer.isEnabled()) {
            byte[] extractedSig = frame.getSignature();
            if (extractedSig == null) {
                // 帧中未包含签名数据
                if (signer.isRejectUnsigned()) {
                    throw new io.aerofleet.mavlink.MavlinkException(
                            "MAVLink签名已启用且rejectUnsigned=true，拒绝未签名消息: msgId="
                                    + frame.getMessageId());
                }
                log.warn("MAVLink签名已启用但帧中未包含签名数据，告警通过（rejectUnsigned=false）: msgId={}",
                        frame.getMessageId());
            } else {
                // 获取帧字节（帧头至 CRC，不含签名数据）用于标准协议签名验证
                byte[] allBytes = frame.encodeV2();
                int frameBytesLen = 12 + frame.getPayloadLength();
                byte[] frameBytes = Arrays.copyOf(allBytes, frameBytesLen);

                if (!signer.verify(frameBytes, frame.getLinkId(), frame.getTimestamp(), extractedSig)) {
                    throw new io.aerofleet.mavlink.MavlinkException(
                            "MAVLink签名验证失败: msgId=" + frame.getMessageId());
                }
            }
        }
        return decode(frame);
    }

    /**
     * 从帧解码为具体消息，验证签名后额外校验 timestamp 单调性。
     * <p>
     * 在 {@link #decode(MavlinkFrame, MavlinkSigner)} 的基础上，使用 {@link TimestampTracker}
     * 校验签名帧的 timestamp 是否满足单调性要求（防止重放攻击）。
     * timestamp 校验失败时抛 {@link io.aerofleet.mavlink.MavlinkException}。
     *
     * @param frame     接收到的 MAVLink 帧
     * @param signer    签名器
     * @param tsTracker 时间戳跟踪器
     * @return 解码后的消息对象
     * @throws io.aerofleet.mavlink.MavlinkException 签名验证失败、拒绝未签名消息或 timestamp 回退时
     */
    public static MavlinkMessage decode(MavlinkFrame frame, MavlinkSigner signer, TimestampTracker tsTracker) {
        // 先执行签名验证（包含 rejectUnsigned 逻辑）
        MavlinkMessage msg = decode(frame, signer);

        // 签名启用且帧包含签名数据时，额外校验 timestamp 单调性（官方按 link+sysid+compid 分流）
        if (signer != null && signer.isEnabled() && frame.isSigned()) {
            if (tsTracker != null && !tsTracker.check(frame.getLinkId(), frame.getSystemId(),
                    frame.getComponentId(), frame.getTimestamp())) {
                throw new io.aerofleet.mavlink.MavlinkException(
                        "MAVLink timestamp单调性校验失败（疑似重放攻击）: linkId="
                                + frame.getLinkId() + ", sysid=" + frame.getSystemId()
                                + ", compid=" + frame.getComponentId()
                                + ", timestamp=" + frame.getTimestamp());
            }
        }

        return msg;
    }

    /**
     * 获取消息签名。
     *
     * @return 6 字节 sha256_48 签名，或 null 表示未签名
     */
    public byte[] getSignature() {
        return signature;
    }

    /**
     * 设置消息签名（通常由 {@link #toFrame(int, int, int, MavlinkSigner)} 自动设置）。
     *
     * @param signature 6 字节 sha256_48 签名
     */
    public void setSignature(byte[] signature) {
        this.signature = signature;
    }

    /** 常用解码辅助：小端视图。 */
    protected static ByteBuffer le(byte[] payload) {
        return PayloadCodec.littleEndian(payload);
    }
}
