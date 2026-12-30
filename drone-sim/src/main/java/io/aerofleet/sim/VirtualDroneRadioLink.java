package io.aerofleet.sim;

import io.aerofleet.mavlink.enums.MavEnums;
import io.aerofleet.mavlink.messages.MavlinkMessage;
import io.aerofleet.mavlink.messages.RadioStatus;

import java.io.IOException;

/**
 * RADIO_STATUS (E1) 链路质量上报与低链路告警状态机。
 * <p>
 * 从 {@link VirtualDrone} 拆出（2026-12-30，拆分第一批）：1Hz 上报、-90 dBm 持续 5s 的
 * 告警状态机（60s 节流）、以及供 e2e 断言读取的最近 RSSI。行为与原实现逐行一致
 * （SiK 单位换算、日志文案、节流窗口不变）。
 */
final class VirtualDroneRadioLink {

    /** 发送回调（由 VirtualDrone 的 send(MavlinkMessage) 提供）。 */
    interface Sender {
        void send(MavlinkMessage msg) throws IOException;
    }

    /** STATUSTEXT 回调（由 VirtualDrone 的 pushStatus 提供）。 */
    interface StatusSink {
        void pushStatus(int severity, String text);
    }

    /** RSSI below this for this long -> one low-link WARNING (throttled). */
    private static final double LINK_WARN_DBM = -90.0;
    private static final long LINK_WARN_SUSTAIN_MS = 5_000;
    private static final long LINK_WARN_THROTTLE_MS = 60_000;

    private final RadioEnvironment radio;
    private final Sender sender;
    private final StatusSink statusSink;

    /** Last RSSI sample [dBm] and low-link state for the warning logic. */
    private double lastRssiDbm = 0;
    private long lowLinkSinceMs;
    private long lastLinkWarnMs;

    VirtualDroneRadioLink(RadioEnvironment radio, Sender sender, StatusSink statusSink) {
        this.radio = radio;
        this.sender = sender;
        this.statusSink = statusSink;
    }

    /** Truth HTTP exposes the same RSSI for e2e assertions (debug aid). */
    double currentRssiDbm() {
        return lastRssiDbm;
    }

    /**
     * 1 Hz link report: the radio module's view of the downlink. rssi is
     * SiK-style raw (2x dB), remrssi mirrors it (symmetric link at this
     * abstraction), txbuf is free (UDP has no real buffer pressure), noise
     * is a quiet channel. Also drives the low-link warning: sustained
     * -90 dBm for 5 s emits one WARNING, re-armed after 60 s.
     */
    void sendStatus(double north, double east, double alt) throws IOException {
        double dbm = radio.rssiDbm(north, east, alt);
        lastRssiDbm = dbm;
        long now = System.currentTimeMillis();
        if (dbm < LINK_WARN_DBM) {
            if (lowLinkSinceMs == 0) {
                lowLinkSinceMs = now;
            } else if (now - lowLinkSinceMs > LINK_WARN_SUSTAIN_MS
                    && now - lastLinkWarnMs > LINK_WARN_THROTTLE_MS) {
                lastLinkWarnMs = now;
                SimLog.warn(String.format("link quality poor: %.0f dBm", dbm));
                statusSink.pushStatus(MavEnums.MAV_SEVERITY_WARNING,
                        String.format("Link quality poor: %.0f dBm - check range/terrain", dbm));
            }
        } else {
            lowLinkSinceMs = 0;
        }
        int raw = RadioEnvironment.toSikUnits(dbm);
        sender.send(new RadioStatus(raw, raw, 100, 20, 20, 0, 0));
    }
}
