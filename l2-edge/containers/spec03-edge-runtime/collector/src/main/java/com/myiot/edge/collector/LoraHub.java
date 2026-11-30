package com.myiot.edge.collector;

import com.myiot.contracts.Json;
import com.myiot.contracts.Topics;
import com.myiot.contracts.edgeconfig.EdgeConfig;
import com.myiot.contracts.payload.LocalBirth;
import com.myiot.contracts.payload.LocalConn;
import com.myiot.contracts.payload.LocalTagValue;
import com.myiot.contracts.payload.Quality;
import com.myiot.contracts.payload.TagDef;
import com.myiot.contracts.payload.TagType;
import com.myiot.edge.common.InternalApi;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * LoRa 구독형 드라이버의 장치 처리 (스펙 03 §5.2). MQTT 접속은 {@link LoraSubscriber}가 맡고 여기는 브로커 없이 시험할 수 있다.
 * devEUI(대문자)가 device_id다. 엣지 설정에 등록된 devEUI만 받는다. ts는 LNS 수신 시각이다.
 * RSSI·SNR·배터리를 태그(rssi, snr, battery)로 함께 낸다. 기대 주기의 N배 동안 수신이 없으면 conn(false)를 낸다.
 */
public final class LoraHub {
    private static final Logger log = LoggerFactory.getLogger(LoraHub.class);
    public static final String TAG_RSSI = "rssi";
    public static final String TAG_SNR = "snr";
    public static final String TAG_BATTERY = "battery";
    public static final int DEFAULT_INTERVAL_SEC = 300;

    private static final class Sensor {
        final EdgeConfig.Device cfg;
        volatile boolean connected;
        volatile long lastSeen;
        volatile long lastCollectTs;

        Sensor(EdgeConfig.Device cfg, long now) {
            this.cfg = cfg;
            this.lastSeen = now;
        }
    }

    private final Map<String, Sensor> byEui = new LinkedHashMap<>();
    private final BusPublisher bus;
    private final int missFactor;
    private final AtomicLong errors;
    private final AtomicLong unregistered = new AtomicLong();

    public LoraHub(List<EdgeConfig.Device> devices, BusPublisher bus, int missFactor, AtomicLong errors, long nowMs) {
        this.bus = bus;
        this.missFactor = Math.max(1, missFactor);
        this.errors = errors;
        for (EdgeConfig.Device d : devices) {
            String eui = (d.devEui() == null ? d.deviceId() : d.devEui()).toUpperCase();
            if (!eui.equals(d.deviceId())) log.warn("{}: deviceId should be the upper-case devEUI {}", d.deviceId(), eui);
            byEui.put(eui, new Sensor(d, nowMs));
        }
    }

    /** 기동: 모든 센서의 birth를 내고 연결된 것으로 본다. 이후 수신이 없으면 감시가 conn(false)로 바꾼다. */
    public void start(long nowMs) {
        for (Sensor s : byEui.values()) {
            publishBirth(s);
            publishConn(s, true, null, nowMs);
        }
    }

    public void onUplink(byte[] payload, long nowMs) {
        LoraUplink u;
        try {
            u = LoraUplink.parse(payload, nowMs);
        } catch (RuntimeException e) {
            errors.incrementAndGet();
            return;
        }
        Sensor s = byEui.get(u.devEui());
        if (s == null) {
            unregistered.incrementAndGet(); // 등록되지 않은 devEUI는 받지 않는다
            return;
        }
        if (!s.connected) { // 복귀: birth → conn(true)
            publishBirth(s);
            publishConn(s, true, null, nowMs);
        }
        s.lastSeen = nowMs;
        s.lastCollectTs = nowMs;
        List<LocalTagValue> values = new ArrayList<>();
        for (EdgeConfig.Tag t : s.cfg.tags()) {
            if (t.field() == null) continue;
            LocalTagValue v = Values.of(t.tag(), TagType.of(t.type()), u.lnsTs(), u.field(t.field()), Quality.GOOD);
            if (v.quality() == Quality.BAD) errors.incrementAndGet();
            values.add(v);
        }
        if (u.rssi() != null && !hasTag(s, TAG_RSSI)) values.add(new LocalTagValue(TAG_RSSI, u.lnsTs(), u.rssi(), Quality.GOOD));
        if (u.snr() != null && !hasTag(s, TAG_SNR)) values.add(new LocalTagValue(TAG_SNR, u.lnsTs(), u.snr().floatValue(), Quality.GOOD));
        if (u.battery() != null && !hasTag(s, TAG_BATTERY)) values.add(new LocalTagValue(TAG_BATTERY, u.lnsTs(), u.battery().floatValue(), Quality.GOOD));
        if (!values.isEmpty()) bus.publish(Topics.Local.raw(s.cfg.deviceId()), Json.write(values), false);
    }

    /** 주기 감시: 기대 주기 × N 동안 수신이 없는 센서를 conn(false)로. */
    public void watchdog(long nowMs) {
        for (Sensor s : byEui.values()) {
            long limitMs = (long) expectedIntervalSec(s.cfg) * missFactor * 1000L;
            if (s.connected && nowMs - s.lastSeen > limitMs) {
                publishConn(s, false, "no uplink for " + (nowMs - s.lastSeen) / 1000 + "s", nowMs);
            }
        }
    }

    static int expectedIntervalSec(EdgeConfig.Device d) {
        return d.expectedIntervalSec() == null || d.expectedIntervalSec() <= 0 ? DEFAULT_INTERVAL_SEC : d.expectedIntervalSec();
    }

    private static boolean hasTag(Sensor s, String tag) {
        return s.cfg.tags().stream().anyMatch(t -> tag.equals(t.tag()));
    }

    private void publishBirth(Sensor s) {
        List<TagDef> defs = new ArrayList<>();
        for (EdgeConfig.Tag t : s.cfg.tags()) defs.add(new TagDef(t.tag(), TagType.of(t.type()), t.engUnit()));
        if (!hasTag(s, TAG_RSSI)) defs.add(new TagDef(TAG_RSSI, TagType.INT32, "dBm"));
        if (!hasTag(s, TAG_SNR)) defs.add(new TagDef(TAG_SNR, TagType.FLOAT, "dB"));
        if (!hasTag(s, TAG_BATTERY)) defs.add(new TagDef(TAG_BATTERY, TagType.FLOAT, "%"));
        bus.publish(Topics.Local.birth(s.cfg.deviceId()), Json.write(new LocalBirth(s.cfg.deviceId(), "lora", defs)), true);
    }

    private void publishConn(Sensor s, boolean on, String reason, long nowMs) {
        s.connected = on;
        bus.publish(Topics.Local.conn(s.cfg.deviceId()), Json.write(new LocalConn(s.cfg.deviceId(), on, nowMs, reason)), true);
    }

    public Map<String, InternalApi.DeviceStat> stats() {
        Map<String, InternalApi.DeviceStat> m = new LinkedHashMap<>();
        byEui.values().forEach(s -> m.put(s.cfg.deviceId(),
                new InternalApi.DeviceStat(s.connected, s.lastCollectTs, expectedIntervalSec(s.cfg) * 1000)));
        return m;
    }

    public long unregistered() {
        return unregistered.get();
    }
}
