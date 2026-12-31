package com.myiot.edge.driver.lora;

import com.myiot.edge.spi.CollectorDriver;
import com.myiot.edge.spi.DriverContext;
import com.myiot.edge.spi.DriverException;
import com.myiot.edge.spi.DriverHealth;
import com.myiot.edge.spi.SampleSink;
import com.myiot.edge.spi.TagDescriptor;
import com.myiot.edge.spi.TagSample;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * LoRa 센서 1대 (스펙 03 §5.2, B05로 팩 분리). 구독형. ts는 LNS 수신 시각, RSSI·SNR·배터리를 태그(rssi, snr, battery)로 함께 낸다.
 * 2.0.0 (B16-5·6, 수집 SPI 2): 장치 params.brokerUrl·topicFilter(필수)·devEui(없으면 deviceId)·expectedIntervalSec(기본 300)·missFactor(기본 3),
 * 태그 addr = 업링크 JSON 필드 경로 (예: temperature, door.open).
 */
final class LoraDriver implements CollectorDriver {
    public static final String TAG_RSSI = "rssi";
    public static final String TAG_SNR = "snr";
    public static final String TAG_BATTERY = "battery";
    static final int DEFAULT_INTERVAL_SEC = 300;
    static final long BROKER_WAIT_MS = 5_000;
    static final long UPLINK_WAIT_MS = 20_000;

    private final DriverContext ctx;
    private final LoraHub hub;
    private LoraHub.Sensor sensor;
    private volatile String reason = "not connected";

    LoraDriver(DriverContext ctx, LoraHub hub) {
        this.ctx = ctx;
        this.hub = hub;
    }

    String eui() {
        Object e = ctx.params().get("devEui");
        return (e == null ? ctx.deviceId() : String.valueOf(e)).toUpperCase(Locale.ROOT);
    }

    long limitMs() {
        Object iv = ctx.params().get("expectedIntervalSec");
        Object mf = ctx.params().get("missFactor");
        int interval = iv instanceof Number n && n.intValue() > 0 ? n.intValue() : DEFAULT_INTERVAL_SEC;
        int miss = mf instanceof Number n && n.intValue() > 0 ? n.intValue() : 3;
        return interval * 1000L * miss;
    }

    @Override
    public void connect() throws DriverException {
        Object url = ctx.params().get("brokerUrl");
        Object filter = ctx.params().get("topicFilter");
        if (url == null || filter == null) throw new DriverException("config", ctx.deviceId() + ": params.brokerUrl and params.topicFilter required");
        if (!eui().matches("^[0-9A-F]{16}$")) throw new DriverException("config", "devEUI malformed: " + eui());
        if (!eui().equals(ctx.deviceId())) ctx.log().warn("deviceId should be the upper-case devEUI " + eui(), null);
        LoraHub.Sensor s = hub.attach(eui(), String.valueOf(url), String.valueOf(filter), limitMs(), System.currentTimeMillis());
        try {
            long until = System.currentTimeMillis() + BROKER_WAIT_MS;
            while (!hub.brokerConnected(String.valueOf(url))) {
                if (System.currentTimeMillis() > until) {
                    hub.detach(s, false);
                    reason = "LNS broker unreachable: " + url;
                    throw new DriverException("lns-unreachable", reason);
                }
                Thread.sleep(100);
            }
            // 무수신으로 끊겼던 센서는 다음 uplink가 올 때까지 conn(true)를 내지 않는다
            if (s.silent && !hub.awaitUplink(s, UPLINK_WAIT_MS)) {
                hub.detach(s, true);
                reason = "no uplink";
                throw new DriverException("no-uplink", "no uplink since " + s.lastSeen);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            hub.detach(s, false);
            throw new DriverException("interrupted", "connect interrupted");
        }
        sensor = s;
        reason = null;
    }

    @Override
    public List<TagDescriptor> describe() {
        List<TagDescriptor> d = new ArrayList<>();
        for (DriverContext.TagConfig t : ctx.tags()) d.add(new TagDescriptor(t.tag(), t.type(), t.engUnit()));
        if (!hasTag(TAG_RSSI)) d.add(new TagDescriptor(TAG_RSSI, "Int32", "dBm"));
        if (!hasTag(TAG_SNR)) d.add(new TagDescriptor(TAG_SNR, "Float", "dB"));
        if (!hasTag(TAG_BATTERY)) d.add(new TagDescriptor(TAG_BATTERY, "Float", "%"));
        return d;
    }

    private boolean hasTag(String tag) {
        return ctx.tags().stream().anyMatch(t -> tag.equals(t.tag()));
    }

    @Override
    public Mode mode() {
        return Mode.SUBSCRIBE;
    }

    @Override
    public void subscribe(SampleSink sink) throws DriverException {
        LoraHub.Sensor s = sensor;
        if (s == null) throw new DriverException("state", "not connected");
        s.disconnectSink = sink;
        s.sink = u -> samples(u).forEach(sink::accept);
        LoraUplink p = s.pending;
        s.pending = null;
        if (p != null) samples(p).forEach(sink::accept);
    }

    List<TagSample> samples(LoraUplink u) {
        List<TagSample> out = new ArrayList<>();
        for (DriverContext.TagConfig t : ctx.tags()) {
            if (t.addr() == null || t.addr().isBlank()) continue;
            Object v = u.field(t.addr());
            out.add(v == null ? new TagSample(t.tag(), null, "BAD", u.lnsTs()) : new TagSample(t.tag(), v, "GOOD", u.lnsTs()));
        }
        if (u.rssi() != null && !hasTag(TAG_RSSI)) out.add(new TagSample(TAG_RSSI, u.rssi(), "GOOD", u.lnsTs()));
        if (u.snr() != null && !hasTag(TAG_SNR)) out.add(new TagSample(TAG_SNR, u.snr().floatValue(), "GOOD", u.lnsTs()));
        if (u.battery() != null && !hasTag(TAG_BATTERY)) out.add(new TagSample(TAG_BATTERY, u.battery().floatValue(), "GOOD", u.lnsTs()));
        return out;
    }

    @Override
    public DriverHealth health() {
        LoraHub.Sensor s = sensor;
        boolean ok = s != null && !s.silent && reason == null;
        return new DriverHealth(ok, ok ? null : s != null && s.silent ? "no uplink" : reason, hub.errors.get(), LoraDriverFactory.VERSION);
    }

    @Override
    public void close() {
        LoraHub.Sensor s = sensor;
        sensor = null;
        if (s != null) hub.detach(s, s.silent);
    }
}
