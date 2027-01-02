package io.aerofleet.cloud.commadapt;

import io.aerofleet.cloud.gateway.MavlinkMessageEvent;
import io.aerofleet.mavlink.messages.CellularLinkStatusMsg;
import io.aerofleet.mavlink.messages.MeshNeighborTableMsg;
import io.aerofleet.mavlink.messages.SatLinkStatusMsg;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 通信链路质量监控服务。
 * <p>
 * 定期采集三种通信链路（mesh/卫星/基站）的质量指标，
 * 为每架无人机生成综合通信质量评分。
 * <p>
 * 数据来源分两层（2026-12-27 起）：
 * <ul>
 *   <li><b>实测层</b>：监听设备遥测帧——mesh 邻居表（{@link MeshNeighborTableMsg}，
 *       实测 RSSI）与卫星链路状态（{@link SatLinkStatusMsg}，实测延迟/带宽），
 *       蜂窝链路状态（{@link CellularLinkStatusMsg}，实测延迟/带宽/RSSI/丢包）——
 *       覆盖对应字段并记入 {@code measuredFields}；样本超过
 *       {@link #MEASURED_STALENESS_MS} 未刷新则视为过期，回退占位值。
 *       帧内时间戳是 u32 毫秒（epoch ms 低 32 位），年龄计算见 {@link #sampleAgeMs}。</li>
 *   <li><b>占位层</b>：无实测覆盖的指标仍由随机占位值填充，整条 {@code simulated}
 *       语义见 {@link LinkQuality}（如三条链路都未实测，或某链路只覆盖了部分指标）。</li>
 * </ul>
 *
 * @see LinkQuality
 * @see CommQualityScore
 */
@Service
public class LinkQualityMonitor {

    private static final Logger log = LoggerFactory.getLogger(LinkQualityMonitor.class);

    /** 各无人机的最新链路质量数据：sysid → (linkType → LinkQuality) */
    private final Map<Integer, Map<LinkQuality.LinkType, LinkQuality>> qualityData =
            new ConcurrentHashMap<>();

    /**
     * 实测样本新鲜窗口：超过该时长的遥测样本视为过期，采集时回退占位值。
     * <p>
     * 设备侧 mesh 拓扑/卫星状态上报周期均为 2s（MeshRouterConfig/SatRelayConfig），
     * 30s 窗口容忍连续 15 次丢报，不至于频繁在实测/占位之间抖动。
     */
    static final long MEASURED_STALENESS_MS = 30_000L;

    /** 各无人机的最新实测样本：sysid → (linkType → 样本)。值只含遥测帧真正携带的指标。 */
    private final Map<Integer, Map<LinkQuality.LinkType, MeasuredSample>> measuredData =
            new ConcurrentHashMap<>();

    /** 一条设备遥测实测样本：timestamp 取自帧内时间戳，values 只放帧里有的指标。 */
    private record MeasuredSample(long timestamp, Map<String, Double> values) {
        double value(String field) {
            Double v = values.get(field);
            return v == null ? Double.NaN : v;
        }
    }

    /**
     * mesh 邻居表遥测 → 实测 RSSI。
     * <p>
     * 一帧含多个邻居，取 RSSI 最强（数值最大，dBm 为负）的邻居作为该机 mesh 链路信号；
     * 帧内时间戳作为样本时间。邻居表没有延迟/带宽/丢包/抖动，这些指标继续走占位值。
     */
    @EventListener(condition = "#event.msgId == T(io.aerofleet.mavlink.messages.MeshNeighborTableMsg).ID")
    public void onMeshNeighborTableEvent(MavlinkMessageEvent event) {
        MeshNeighborTableMsg msg = (MeshNeighborTableMsg) event.getMessage();
        Double bestRssi = null;
        for (MeshNeighborTableMsg.NeighborInfo n : msg.neighbors) {
            if (bestRssi == null || n.rssiDbm() > bestRssi) {
                bestRssi = (double) n.rssiDbm();
            }
        }
        if (bestRssi == null) {
            return;
        }
        measuredData.computeIfAbsent(event.getSysid(), k -> new ConcurrentHashMap<>())
                .put(LinkQuality.LinkType.MESH, new MeasuredSample(
                        msg.timestamp, Map.of(LinkQuality.F_RSSI_DBM, bestRssi)));
    }

    /**
     * 卫星链路状态遥测 → 实测延迟/带宽。
     * <p>
     * 仅记录 visible=1 的样本（不可见即链路不可用，保留旧样本让其自然过期）；
     * 带宽帧内单位 Mbps，统一换算为 kbps。注意 {@code simFlag=1}（设备侧仿真）的帧
     * 仍算设备遥测——dataSource 回答的是"云端是否编造"，设备内部数据源由
     * {@code simFlag} 自行暴露（{@code SatLinkMonitorService} 已透出）。
     */
    @EventListener(condition = "#event.msgId == T(io.aerofleet.mavlink.messages.SatLinkStatusMsg).ID")
    public void onSatLinkStatusEvent(MavlinkMessageEvent event) {
        SatLinkStatusMsg msg = (SatLinkStatusMsg) event.getMessage();
        if (!msg.isVisible()) {
            return;
        }
        Map<String, Double> values = Map.of(
                LinkQuality.F_LATENCY_MS, (double) msg.delayMs,
                LinkQuality.F_BANDWIDTH_KBPS, msg.bandwidthMbps * 1000.0);
        measuredData.computeIfAbsent(event.getSysid(), k -> new ConcurrentHashMap<>())
                .put(LinkQuality.LinkType.SATELLITE, new MeasuredSample(msg.timestamp, values));
    }

    /**
     * 蜂窝链路状态遥测（CELLULAR_LINK_STATUS 30067）→ 实测延迟/带宽/信号/丢包。
     * <p>四个指标都是计分项（延迟 40% / 带宽 30% / 丢包 20% / RSSI 10%），因此一条 CELLULAR
     * 记录会带着这四个 measuredFields 且 {@code simulated=false}；抖动不在计分项内、帧也不携带，
     * 仍走占位值（与卫星链路的未测字段同口径）。帧内时间戳为 u32 ms，年龄按
     * {@link #sampleAgeMs} 做回绕安全计算。</p>
     */
    @EventListener(condition = "#event.msgId == T(io.aerofleet.mavlink.messages.CellularLinkStatusMsg).ID")
    public void onCellularLinkStatusEvent(MavlinkMessageEvent event) {
        CellularLinkStatusMsg msg = (CellularLinkStatusMsg) event.getMessage();
        Map<String, Double> values = Map.of(
                LinkQuality.F_LATENCY_MS, (double) msg.latencyMs,
                LinkQuality.F_BANDWIDTH_KBPS, (double) msg.bandwidthKbps,
                LinkQuality.F_RSSI_DBM, (double) msg.rssiDbm,
                LinkQuality.F_PACKET_LOSS_PCT, (double) msg.packetLossPct);
        measuredData.computeIfAbsent(event.getSysid(), k -> new ConcurrentHashMap<>())
                .put(LinkQuality.LinkType.CELLULAR, new MeasuredSample(msg.timestamp, values));
    }


    /**
     * 定期采集所有已注册无人机的链路质量。
     * <p>
     * 每 5 秒执行一次（可通过配置调整）。
     */
    @Scheduled(fixedDelayString = "${aerofleet.comm-adapt.detection-interval-ms:5000}")
    public void scheduledCollect() {
        log.debug("Scheduled link quality collection for {} drones", qualityData.size());
        for (Integer sysid : qualityData.keySet()) {
            collectQuality(sysid);
        }
    }

    /**
     * 采集指定无人机的三种链路质量。
     * <p>
     * 为 MESH、SATELLITE、CELLULAR 三种链路类型分别生成模拟质量指标。
     *
     * @param sysid 无人机 systemId
     * @return 三种链路的质量列表
     */
    public List<LinkQuality> collectQuality(int sysid) {
        return collectQuality(sysid, System.currentTimeMillis());
    }

    /**
     * 采集指定无人机的三种链路质量（可注入当前时间，测试过期回退用）。
     * <p>
     * 先生成三条占位链路，再用未过期的实测样本覆盖对应字段：
     * 被覆盖的指标记入 {@code measuredFields}；一条里只要有任一实测字段，
     * {@code simulated} 即为 false（语义见 {@link LinkQuality}）。
     *
     * @param sysid 无人机 systemId
     * @param nowMs 当前时间（epoch ms）
     * @return 三种链路的质量列表
     */
    List<LinkQuality> collectQuality(int sysid, long nowMs) {
        List<LinkQuality> qualities = new ArrayList<>(3);
        long now = nowMs;

        // MESH 链路：低延迟、中等带宽、信号较强
        LinkQuality mesh = new LinkQuality(
                LinkQuality.LinkType.MESH,
                5 + ThreadLocalRandom.current().nextDouble() * 20,         // latencyMs: 5-25ms
                500 + ThreadLocalRandom.current().nextDouble() * 1500,     // bandwidthKbps: 500-2000kbps
                -40 + ThreadLocalRandom.current().nextDouble() * 20,       // rssiDbm: -40 to -20 dBm
                ThreadLocalRandom.current().nextDouble() * 2,              // packetLossPct: 0-2%
                1 + ThreadLocalRandom.current().nextDouble() * 4,          // jitterMs: 1-5ms
                now,
                sysid
        );
        qualities.add(mesh);

        // SATELLITE 链路：高延迟、低带宽、信号较弱
        LinkQuality satellite = new LinkQuality(
                LinkQuality.LinkType.SATELLITE,
                200 + ThreadLocalRandom.current().nextDouble() * 300,      // latencyMs: 200-500ms
                50 + ThreadLocalRandom.current().nextDouble() * 150,       // bandwidthKbps: 50-200kbps
                -100 + ThreadLocalRandom.current().nextDouble() * 30,      // rssiDbm: -100 to -70 dBm
                ThreadLocalRandom.current().nextDouble() * 5,              // packetLossPct: 0-5%
                10 + ThreadLocalRandom.current().nextDouble() * 20,        // jitterMs: 10-30ms
                now,
                sysid
        );
        qualities.add(satellite);

        // CELLULAR 链路：中等延迟、中等带宽、信号中等
        LinkQuality cellular = new LinkQuality(
                LinkQuality.LinkType.CELLULAR,
                30 + ThreadLocalRandom.current().nextDouble() * 70,        // latencyMs: 30-100ms
                200 + ThreadLocalRandom.current().nextDouble() * 800,      // bandwidthKbps: 200-1000kbps
                -80 + ThreadLocalRandom.current().nextDouble() * 30,       // rssiDbm: -80 to -50 dBm
                ThreadLocalRandom.current().nextDouble() * 3,              // packetLossPct: 0-3%
                5 + ThreadLocalRandom.current().nextDouble() * 10,         // jitterMs: 5-15ms
                now,
                sysid
        );
        qualities.add(cellular);

        // 用未过期的实测样本覆盖占位值，并按实测覆盖情况推导 simulated 标记。
        Map<LinkQuality.LinkType, MeasuredSample> samples = measuredData.get(sysid);
        for (LinkQuality lq : qualities) {
            MeasuredSample sample = samples == null ? null : samples.get(lq.getLinkType());
            Set<String> measured = applyMeasured(lq, sample, now);
            lq.setMeasuredFields(measured);
            lq.setSimulated(measured.isEmpty());
        }

        // P1-fix: 使用 ConcurrentHashMap 替代 EnumMap，保证多线程安全
        Map<LinkQuality.LinkType, LinkQuality> droneData = qualityData.computeIfAbsent(
                sysid, k -> new ConcurrentHashMap<>());
        for (LinkQuality lq : qualities) {
            droneData.put(lq.getLinkType(), lq);
        }

        log.debug("Collected quality for sysid={}: mesh={}, satellite={}, cellular={}",
                sysid, mesh.getLatencyMs(), satellite.getLatencyMs(), cellular.getLatencyMs());

        return qualities;
    }

    /**
     * 把实测样本覆盖到链路数据上（仅覆盖样本里真正携带的指标），返回实测字段名集合。
     * <p>
     * 样本缺失或已过 {@link #MEASURED_STALENESS_MS} 未刷新时不覆盖，返回空集
     * （整条回退占位值——宁可诚实标注"模拟"，也不用旧值冒充实测）。
     */
    private static Set<String> applyMeasured(LinkQuality lq, MeasuredSample sample, long now) {
        if (sample == null || sampleAgeMs(now, sample.timestamp()) > MEASURED_STALENESS_MS) {
            return java.util.Collections.emptySet();
        }
        java.util.Set<String> measured = new java.util.LinkedHashSet<>();
        double v = sample.value(LinkQuality.F_LATENCY_MS);
        if (!Double.isNaN(v)) {
            lq.setLatencyMs(v);
            measured.add(LinkQuality.F_LATENCY_MS);
        }
        v = sample.value(LinkQuality.F_BANDWIDTH_KBPS);
        if (!Double.isNaN(v)) {
            lq.setBandwidthKbps(v);
            measured.add(LinkQuality.F_BANDWIDTH_KBPS);
        }
        v = sample.value(LinkQuality.F_PACKET_LOSS_PCT);
        if (!Double.isNaN(v)) {
            lq.setPacketLossPct(v);
            measured.add(LinkQuality.F_PACKET_LOSS_PCT);
        }
        v = sample.value(LinkQuality.F_RSSI_DBM);
        if (!Double.isNaN(v)) {
            lq.setRssiDbm(v);
            measured.add(LinkQuality.F_RSSI_DBM);
        }
        return measured;
    }

    /**
     * 计算实测样本年龄（ms），兼容帧内 u32 时间戳（epoch ms 低 32 位，约 49.7 天回绕）。
     * <p><b>为什么不能直接 {@code now - timestamp}</b>：{@link MeshNeighborTableMsg} /
     * {@link SatLinkStatusMsg} / {@link CellularLinkStatusMsg} 的 {@code timestamp} 字段都是
     * u32 毫秒——编码时 epoch ms 被截成低 32 位（解码值 ≤ 2^32-1），而采集侧 {@code now} 是完整
     * epoch ms（~1.7e12）。直接相减恒得 ~1.7e12，远超 30s 新鲜窗口 ⇒ 真实时钟下所有实测样本
     * 都会被判过期、实测字段永不生效（此前单测只用小时间戳，没暴露这条）。这里两端都取低 32 位做
     * 模 2^32 差，得到真实年龄（0..2^32-1 ms）。</p>
     * <p>{@code timestamp == 0} 视为缺失/无效（短帧缺字段解码的默认值），返回
     * {@link Long#MAX_VALUE} 直接判过期，避免回绕瞬间把缺时间戳的帧误判为新鲜。</p>
     */
    static long sampleAgeMs(long nowMs, long timestamp) {
        if (timestamp == 0L) {
            return Long.MAX_VALUE;
        }
        return ((nowMs & 0xFFFFFFFFL) - (timestamp & 0xFFFFFFFFL)) & 0xFFFFFFFFL;
    }

    /**
     * 获取指定无人机的综合通信质量评分。
     * <p>
     * 综合评分基于各链路的加权评分（延迟40% + 带宽30% + 丢包20% + RSSI10%），
     * 取最优链路的评分作为总体评分，并给出等级（A/B/C/D/F）。
     *
     * @param sysid 无人机 systemId
     * @return 综合质量评分，若无数据则返回 null
     */
    public CommQualityScore getOverallQuality(int sysid) {
        Map<LinkQuality.LinkType, LinkQuality> droneData = qualityData.get(sysid);
        if (droneData == null || droneData.isEmpty()) {
            return null;
        }

        // 计算各链路评分
        LinkQuality.LinkType bestLink = null;
        int bestScore = -1;
        // P1-fix: 使用 ConcurrentHashMap 替代 EnumMap，保证多线程安全
        Map<LinkQuality.LinkType, LinkQuality> details = new ConcurrentHashMap<>();

        for (Map.Entry<LinkQuality.LinkType, LinkQuality> entry : droneData.entrySet()) {
            LinkQuality lq = entry.getValue();
            int score = calculateLinkScore(lq);
            details.put(entry.getKey(), lq);
            if (score > bestScore) {
                bestScore = score;
                bestLink = entry.getKey();
            }
        }

        CommQualityScore.Grade grade = scoreToGrade(bestScore);

        return new CommQualityScore(bestScore, grade, bestLink, details);
    }

    /**
     * 获取机队所有无人机的综合通信质量评分列表。
     *
     * @return 各无人机的综合质量评分列表
     */
    public List<CommQualityScore> getFleetQuality() {
        List<CommQualityScore> fleet = new ArrayList<>();
        for (Integer sysid : qualityData.keySet()) {
            CommQualityScore score = getOverallQuality(sysid);
            if (score != null) {
                fleet.add(score);
            }
        }
        return fleet;
    }

    /**
     * 获取指定无人机的最新链路质量数据。
     *
     * @param sysid 无人机 systemId
     * @return 链路类型到质量数据的映射，若无数据则返回空映射
     */
    public Map<LinkQuality.LinkType, LinkQuality> getLatestData(int sysid) {
        Map<LinkQuality.LinkType, LinkQuality> data = qualityData.get(sysid);
        if (data == null) {
            // P1-fix: 使用 ConcurrentHashMap 替代 EnumMap，保证线程安全
            return new ConcurrentHashMap<>();
        }
        // P1-fix: 返回 ConcurrentHashMap 的副本，保证线程安全
        return new ConcurrentHashMap<>(data);
    }

    /**
     * 计算单条链路的质量评分（0-100）。
     * <p>
     * 评分权重：延迟40% + 带宽30% + 丢包20% + RSSI10%。
     * <p>
     * 若链路带实测字段（{@link LinkQuality#getMeasuredFields()} 非空），只对实测指标
     * 计分并按其权重归一化——占位值不参与计分，避免未实测指标（占位随机数）扭曲实测结论。
     *
     * @param lq 链路质量数据
     * @return 质量评分（0-100）
     */
    public static int calculateLinkScore(LinkQuality lq) {
        // 延迟评分：延迟越低越好，0ms=100分，500ms=0分
        double latencyScore = Math.max(0, 100 - (lq.getLatencyMs() / 500.0) * 100);

        // 带宽评分：带宽越高越好，0kbps=0分，2000kbps=100分
        double bandwidthScore = Math.min(100, (lq.getBandwidthKbps() / 2000.0) * 100);

        // 丢包评分：丢包越低越好，0%=100分，10%=0分
        double packetLossScore = Math.max(0, 100 - (lq.getPacketLossPct() / 10.0) * 100);

        // RSSI评分：信号越强越好，-100dBm=0分，-20dBm=100分
        double rssiScore = Math.max(0, Math.min(100, ((lq.getRssiDbm() + 100) / 80.0) * 100));

        Set<String> measured = lq.getMeasuredFields();
        if (measured != null && !measured.isEmpty()) {
            double weighted = 0;
            double weightSum = 0;
            if (measured.contains(LinkQuality.F_LATENCY_MS)) {
                weighted += latencyScore * 0.4;
                weightSum += 0.4;
            }
            if (measured.contains(LinkQuality.F_BANDWIDTH_KBPS)) {
                weighted += bandwidthScore * 0.3;
                weightSum += 0.3;
            }
            if (measured.contains(LinkQuality.F_PACKET_LOSS_PCT)) {
                weighted += packetLossScore * 0.2;
                weightSum += 0.2;
            }
            if (measured.contains(LinkQuality.F_RSSI_DBM)) {
                weighted += rssiScore * 0.1;
                weightSum += 0.1;
            }
            if (weightSum > 0) {
                return (int) Math.round(weighted / weightSum);
            }
        }

        // 加权综合评分（无实测字段，或实测集合不含任何计分指标时走原公式）
        double overall = latencyScore * 0.4
                + bandwidthScore * 0.3
                + packetLossScore * 0.2
                + rssiScore * 0.1;

        return (int) Math.round(overall);
    }

    /**
     * 将评分转换为等级。
     * <p>
     * A: 90-100, B: 80-89, C: 70-79, D: 60-69, F: <60
     *
     * @param score 质量评分（0-100）
     * @return 质量等级
     */
    public static CommQualityScore.Grade scoreToGrade(int score) {
        if (score >= 90) {
            return CommQualityScore.Grade.A;
        } else if (score >= 80) {
            return CommQualityScore.Grade.B;
        } else if (score >= 70) {
            return CommQualityScore.Grade.C;
        } else if (score >= 60) {
            return CommQualityScore.Grade.D;
        } else {
            return CommQualityScore.Grade.F;
        }
    }

    /**
     * 初始化指定无人机的质量数据（首次注册时调用）。
     *
     * @param sysid 无人机 systemId
     */
    /**
     * 已纳入采集的无人机 sysid 集合（副本）。
     * <p>
     * 为什么需要它：注册循环要清掉"已离线/已删除"的机，但 qualityData 的 key 只有
     * 采集才知道。没有这个入口，接线层就只能加不能减，质量表会无限增长。
     */
    public java.util.Set<Integer> knownDrones() {
        return java.util.Collections.unmodifiableSet(qualityData.keySet());
    }

    public void initDrone(int sysid) {
        // P1-fix: 使用 ConcurrentHashMap 替代 EnumMap，保证多线程安全
        qualityData.computeIfAbsent(sysid, k -> new ConcurrentHashMap<>());
        collectQuality(sysid);
    }

    /**
     * 移除指定无人机的质量数据。
     *
     * @param sysid 无人机 systemId
     */
    public void removeDrone(int sysid) {
        qualityData.remove(sysid);
        measuredData.remove(sysid);
    }
}
