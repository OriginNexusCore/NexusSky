package io.aerofleet.sim;

import io.aerofleet.mavlink.enums.AdjustmentReason;
import io.aerofleet.mavlink.messages.ExtendedSysState;

import java.util.ArrayList;
import java.util.List;

/**
 * {@link VirtualDrone} 的纯静态映射/合成助手（VirtualDrone 拆分第一批，2026-12-30）。
 * <p>
 * 从 3.4k 行的 {@code VirtualDrone} 搬出的无状态函数：飞行阶段 → MAV_LANDED_STATE、
 * 决策/原因 → 协议码、热成像合成场景与热点截断、--gcs-host 解析。
 * {@code VirtualDrone} 保留同名静态委托以兼容既有测试（{@code FlightPhaseReportTest}、
 * {@code ThermalDataEmissionTest}、{@code ThermalHotspotEmissionTest} 直接调
 * {@code VirtualDrone.landedStateFor/hottestFirst/synthesizeThermalScene}）。
 */
final class VirtualDroneSupport {

    /** 爬升率超过该值判「起飞中」，低于相反数判「降落中」（m/s）。 */
    private static final double CLIMB_THRESHOLD_MS = 0.5;

    /** 无爬升率且相对高度低于该值判「地面」（m）。 */
    private static final double GROUND_ALT_M = 0.5;

    private VirtualDroneSupport() {
    }

    /** 飞行状态 → MAV_LANDED_STATE 的纯映射（单测直接钉边界）。 */
    static int landedStateFor(FlightState s, double relAlt, double climb) {
        if (s == FlightState.CRASHED || !s.armed()) {
            return ExtendedSysState.LANDED_ON_GROUND;
        }
        if (climb > CLIMB_THRESHOLD_MS) {
            return ExtendedSysState.LANDED_TAKEOFF;
        }
        if (climb < -CLIMB_THRESHOLD_MS) {
            return ExtendedSysState.LANDED_LANDING;
        }
        if (relAlt <= GROUND_ALT_M) {
            return ExtendedSysState.LANDED_ON_GROUND;
        }
        return ExtendedSysState.LANDED_IN_AIR;
    }

    /** 解析 --gcs-host（host:port）为主动心跳目标；空/未配置返回 null（保持被动）。 */
    static java.net.InetSocketAddress parseActiveGcsAddr(String gcsHost) {
        if (gcsHost == null || gcsHost.isBlank()) {
            return null;
        }
        int colon = gcsHost.lastIndexOf(':');
        if (colon <= 0 || colon >= gcsHost.length() - 1) {
            throw new IllegalArgumentException("--gcs-host must be host:port, got: " + gcsHost);
        }
        return new java.net.InetSocketAddress(
                gcsHost.substring(0, colon), Integer.parseInt(gcsHost.substring(colon + 1)));
    }

    /**
     * DecisionEventMsg.decisionType 码：0=RTL, 1=避障(AVOID),
     * 2=自适应航径(ADAPT_PATH), 3=紧急降落(EMERGENCY_LAND), 255=未知。
     */
    static int decisionTypeCodeOf(String decisionType) {
        switch (decisionType) {
            case "RTL":            return 0;
            case "AVOID":          return 1;
            case "ADAPT_PATH":     return 2;
            case "EMERGENCY_LAND": return 3;
            default:               return 255;
        }
    }

    /**
     * DecisionEventMsg.reason 触发原因码（协议未定义枚举，此处固定映射表，
     * 与 ai 策略的 reason 字符串一一对应，255=未知）：
     * 0=low battery, 1=link lost, 2=GPS degraded, 3=strong wind,
     * 4=obstacle ahead, 5=battery optimization。
     */
    static int reasonCodeOf(String reason) {
        if (reason == null) {
            return 255;
        }
        switch (reason) {
            case "low battery":          return 0;
            case "link lost":            return 1;
            case "GPS degraded":         return 2;
            case "strong wind":          return 3;
            case "battery optimization": return 5;
            default: return reason.startsWith("obstacle") ? 4 : 255;
        }
    }

    /**
     * 决策原因 → AdaptivePathMsg.adjustmentReason 码（{@link AdjustmentReason}
     * 的 ordinal）。当前 ADAPT_PATH 决策源只有
     * {@code AdaptivePathStrategy.evaluate} 的两种 reason；未知原因回退 WIND
     * 而不是发明协议外的码值。
     */
    static int adjustmentReasonOf(String reason) {
        if (reason != null && reason.contains("battery")) {
            return AdjustmentReason.BATTERY.ordinal();
        }
        return AdjustmentReason.WIND.ordinal();
    }

    /**
     * P2 #19 条件③：热点按峰值温度降序截断。
     *
     * <p>{@link io.aerofleet.mavlink.messages.ThermalHotspotMsg#MAX_HOTSPOTS} 装不下时保留哪个：
     * 取峰值最热的。理由：截掉"较冷的"比静默丢弃任意一个都更可解释——云端至少看到的是
     * 最危险的那几个，且 {@code truncated} 标志让缺口显式可见。静态 + 无副作用，
     * 供测试直接钉契约（走 UDP 只能断言"到达"，断言不了"选了谁"）。
     *
     * @param hotspots 检测结果，null/空按空处理
     * @param max      保留个数（≤0 返回空）
     * @return 新列表（不改入参），长度 ≤ min(size, max)，按峰值降序
     */
    static List<ThermalSource.Hotspot> hottestFirst(
            List<ThermalSource.Hotspot> hotspots, int max) {
        if (hotspots == null || hotspots.isEmpty() || max <= 0) {
            return List.of();
        }
        List<ThermalSource.Hotspot> sorted = new ArrayList<>(hotspots);
        sorted.sort((a, b) -> Double.compare(b.tempC(), a.tempC()));
        return sorted.subList(0, Math.min(sorted.size(), max));
    }

    /**
     * 合成机下视温度场：基线 22℃ + 两个缓变热源（位置由 sysid 派生——不同机看到
     * 不同场景；强度按 60s 周期正弦缓变——读数非平凡但不抖）。分辨率 32×24：
     * 与 AMG8833 8×8 同量级、远小于模拟 640×480，1Hz 分析成本可忽略。
     * static 供测试断言场景确定性（同 sysid 同时刻同场景）。
     */
    static double[][] synthesizeThermalScene(int sysid, long nowMs) {
        final int w = 32;
        final int h = 24;
        double[][] field = new double[h][w];
        double phase = (nowMs % 60_000) / 60_000.0 * 2 * Math.PI;
        double i1 = 30 + 20 * (0.5 + 0.5 * Math.sin(phase));
        double i2 = 26 + 18 * (0.5 + 0.5 * Math.cos(phase + 1.3));
        int x1 = 4 + (sysid * 7) % (w - 8);
        int y1 = 3 + (sysid * 5) % (h - 6);
        int x2 = (x1 + w / 2) % w;
        int y2 = (y1 + h / 3) % h;
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                double v = 22.0
                        + i1 * Math.exp(-((x - x1) * (double) (x - x1) + (y - y1) * (double) (y - y1)) / 18.0)
                        + i2 * Math.exp(-((x - x2) * (double) (x - x2) + (y - y2) * (double) (y - y2)) / 12.0);
                field[y][x] = v;
            }
        }
        return field;
    }
}
