package com.myiot.sim.mqtt;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.myiot.sim.SimRuntime;
import com.myiot.sim.config.SimConfig;
import com.myiot.sim.engine.Model;
import com.myiot.sim.expr.Expr;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.eclipse.paho.client.mqttv3.MqttAsyncClient;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 선택 모듈 (스펙 01 §7). 기본은 꺼져 있다.
 * <ul>
 * <li>일반 MQTT 장치: 지정 브로커에 JSON을 주기 발행한다 (사이트 ext 리스너·C08 시험).</li>
 * <li>LoRa LNS: ChirpStack 형식 {@code application/{appId}/device/{devEUI}/event/up} uplink를 LNS 브로커에 발행한다.</li>
 * </ul>
 * 값은 신호 모델(§4.2)을 그대로 쓴다. formula는 쓸 수 없다.
 */
@Component
public class MqttModules {
    private static final Logger log = LoggerFactory.getLogger(MqttModules.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Expr.Env NO_ENV = new Expr.Env() {
        @Override public double var(String name) { return Double.NaN; }

        @Override public double tag(String name) { return Double.NaN; }
    };

    private final SimRuntime rt;
    private final String mqttEnabledOverride, mqttUrlOverride, lnsEnabledOverride, lnsUrlOverride;
    private final ScheduledExecutorService exec = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "sim-mqtt");
        t.setDaemon(true);
        return t;
    });
    private final List<MqttAsyncClient> clients = new ArrayList<>();
    private final Map<String, Object> mqttStatus = new LinkedHashMap<>();
    private final Map<String, Object> lnsStatus = new LinkedHashMap<>();
    private final AtomicLong mqttPublished = new AtomicLong(), lnsPublished = new AtomicLong();
    private MqttAsyncClient mqttClient, lnsClient;

    public MqttModules(SimRuntime rt,
                       @Value("${sim.mqtt.enabled:}") String mqttEnabled, @Value("${sim.mqtt.broker-url:}") String mqttUrl,
                       @Value("${sim.lns.enabled:}") String lnsEnabled, @Value("${sim.lns.broker-url:}") String lnsUrl) {
        this.rt = rt;
        this.mqttEnabledOverride = mqttEnabled;
        this.mqttUrlOverride = mqttUrl;
        this.lnsEnabledOverride = lnsEnabled;
        this.lnsUrlOverride = lnsUrl;
    }

    /** 한 필드의 값 생성기. */
    private static final class Field {
        final String name;
        final Model model;
        final Random rng;

        Field(String name, Map<String, Object> spec, long seed) {
            this.name = name;
            this.model = Model.of(spec, null);
            if (model.isFormula()) throw new IllegalArgumentException("MQTT 모듈에서는 formula 모델을 쓸 수 없다: " + name);
            this.rng = new Random(seed);
        }

        double next(double t) { return Math.round(model.next(t, rng, NO_ENV) * 1000) / 1000.0; }
    }

    @PostConstruct
    void start() {
        SimConfig cfg = rt.config();
        long seed = cfg.seedOrDefault();
        SimConfig.MqttDevicesDef md = cfg.mqttDevices();
        boolean mqttOn = flag(mqttEnabledOverride, md != null && Boolean.TRUE.equals(md.enabled()));
        mqttStatus.put("enabled", mqttOn);
        if (mqttOn && md != null && md.devices() != null && !md.devices().isEmpty()) {
            String url = pick(mqttUrlOverride, md.brokerUrl(), "tcp://localhost:1883");
            mqttStatus.put("brokerUrl", url);
            mqttStatus.put("devices", md.devices().size());
            try {
                mqttClient = connect(url, md.username(), md.password(), "sim-mqtt-dev");
                for (SimConfig.MqttDeviceDef d : md.devices()) scheduleDevice(d, seed);
                log.info("일반 MQTT 장치 모듈 시작: {} ({}대)", url, md.devices().size());
            } catch (Exception e) {
                mqttStatus.put("error", e.toString());
                log.error("일반 MQTT 장치 모듈을 시작하지 못했다: {}", e.toString());
            }
        }
        SimConfig.LnsDef ld = cfg.lns();
        boolean lnsOn = flag(lnsEnabledOverride, ld != null && Boolean.TRUE.equals(ld.enabled()));
        lnsStatus.put("enabled", lnsOn);
        if (lnsOn) {
            if (ld == null) ld = new SimConfig.LnsDef(true, null, null, null, null, null, null, null, null, null, null);
            String url = pick(lnsUrlOverride, ld.brokerUrl(), "tcp://localhost:1883");
            lnsStatus.put("brokerUrl", url);
            try {
                lnsClient = connect(url, ld.username(), ld.password(), "sim-lns");
                scheduleLns(ld, seed);
                log.info("LoRa LNS 모듈 시작: {}", url);
            } catch (Exception e) {
                lnsStatus.put("error", e.toString());
                log.error("LoRa LNS 모듈을 시작하지 못했다: {}", e.toString());
            }
        }
    }

    private static boolean flag(String override, boolean def) {
        return override == null || override.isBlank() ? def : Boolean.parseBoolean(override.trim());
    }

    private static String pick(String override, String cfg, String def) {
        return override != null && !override.isBlank() ? override.trim() : cfg != null && !cfg.isBlank() ? cfg : def;
    }

    /** 브로커가 아직 없어도 뜨게 한다. 자동 재접속으로 계속 시도한다. */
    private MqttAsyncClient connect(String url, String user, String pass, String idPrefix) throws Exception {
        MqttAsyncClient c = new MqttAsyncClient(url, idPrefix + "-" + UUID.randomUUID().toString().substring(0, 8), new MemoryPersistence());
        MqttConnectOptions o = new MqttConnectOptions();
        o.setAutomaticReconnect(true);
        o.setCleanSession(true);
        o.setConnectionTimeout(5);
        if (user != null && !user.isBlank()) {
            o.setUserName(user);
            if (pass != null) o.setPassword(pass.toCharArray());
        }
        clients.add(c);
        Runnable[] attempt = new Runnable[1];
        attempt[0] = () -> {
            try {
                if (!c.isConnected()) c.connect(o).waitForCompletion(6000);
            } catch (Exception e) {
                log.warn("MQTT 접속 실패 {} ({}). 10초 뒤 다시 시도", url, e.getMessage());
                exec.schedule(attempt[0], 10, TimeUnit.SECONDS);
            }
        };
        exec.execute(attempt[0]);
        return c;
    }

    private void scheduleDevice(SimConfig.MqttDeviceDef d, long seed) {
        if (d.deviceId() == null || d.topic() == null) throw new IllegalArgumentException("mqttDevices.devices 에 deviceId와 topic이 필요하다");
        List<Field> fields = fields(d.fields(), seed, d.deviceId());
        double interval = d.intervalSec() == null ? 5 : Math.max(0.1, d.intervalSec());
        int qos = d.qos() == null ? 1 : d.qos();
        long[] n = {0};
        exec.scheduleAtFixedRate(() -> {
            try {
                if (!mqttClient.isConnected()) return;
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("deviceId", d.deviceId());
                m.put("ts", System.currentTimeMillis());
                double t = n[0]++ * interval;
                for (Field f : fields) m.put(f.name, f.next(t));
                publish(mqttClient, d.topic(), m, qos);
                mqttPublished.incrementAndGet();
            } catch (Exception e) {
                log.warn("MQTT 장치 {} 발행 실패: {}", d.deviceId(), e.toString());
            }
        }, 1000, (long) (interval * 1000), TimeUnit.MILLISECONDS);
    }

    /** 센서 수와 전송 주기(분)를 지정한다. 센서들은 주기 안에서 고르게 흩어져 보낸다. */
    private void scheduleLns(SimConfig.LnsDef ld, long seed) {
        int sensors = ld.sensors() == null ? 10 : ld.sensors();
        double intervalMin = ld.intervalMin() == null ? 1 : ld.intervalMin();
        long intervalMs = Math.max(1000, (long) (intervalMin * 60_000));
        String appId = ld.applicationId() == null ? "1" : ld.applicationId();
        String appName = ld.applicationName() == null ? "iiot-sim" : ld.applicationName();
        String prefix = ld.devEuiPrefix() == null ? "70b3d57ed005" : ld.devEuiPrefix();
        boolean upper = Boolean.TRUE.equals(ld.devEuiUpperCase());
        Map<String, Map<String, Object>> fdef = ld.fields();
        if (fdef == null || fdef.isEmpty()) {
            fdef = new LinkedHashMap<>();
            fdef.put("temperature", Map.of("kind", "sine", "min", 18, "max", 32, "periodSec", 3600, "noise", 0.2));
            fdef.put("humidity", Map.of("kind", "randomWalk", "start", 55, "step", 0.5, "min", 30, "max", 90));
        }
        lnsStatus.put("sensors", sensors);
        lnsStatus.put("intervalMin", intervalMin);
        lnsStatus.put("topic", "application/" + appId + "/device/{devEUI}/event/up");
        for (int i = 0; i < sensors; i++) {
            String eui = String.format("%s%04x", prefix, i + 1);
            String devEui = upper ? eui.toUpperCase() : eui.toLowerCase();
            List<Field> fields = fields(fdef, seed, devEui);
            Random radio = new Random(seed + 7919L * (i + 1));
            String devName = String.format("sim-sensor-%04d", i + 1);
            String topic = "application/" + appId + "/device/" + devEui + "/event/up";
            long[] fcnt = {0};
            long first = 1000 + intervalMs * i / sensors;
            exec.scheduleAtFixedRate(() -> {
                try {
                    if (!lnsClient.isConnected()) return;
                    double t = fcnt[0] * intervalMs / 1000.0;
                    Map<String, Object> obj = new LinkedHashMap<>();
                    for (Field f : fields) obj.put(f.name, f.next(t));
                    obj.put("battery", Math.max(2.4, Math.round((3.6 - fcnt[0] * 0.0001) * 100) / 100.0));
                    String now = Instant.now().toString();
                    Map<String, Object> info = new LinkedHashMap<>();
                    info.put("tenantId", "00000000-0000-0000-0000-000000000001");
                    info.put("tenantName", "iiot");
                    info.put("applicationId", appId);
                    info.put("applicationName", appName);
                    info.put("deviceProfileId", "00000000-0000-0000-0000-0000000000a1");
                    info.put("deviceProfileName", "sim-sensor");
                    info.put("deviceName", devName);
                    info.put("devEui", devEui);
                    Map<String, Object> rx = new LinkedHashMap<>();
                    rx.put("gatewayId", "0016c001f1500001");
                    rx.put("uplinkId", radio.nextInt(1 << 30));
                    rx.put("time", now);
                    rx.put("rssi", -60 - radio.nextInt(50));
                    rx.put("snr", Math.round((radio.nextDouble() * 18 - 6) * 10) / 10.0);
                    Map<String, Object> up = new LinkedHashMap<>();
                    up.put("deduplicationId", UUID.randomUUID().toString());
                    up.put("time", now);                  // LNS 수신 시각
                    up.put("deviceInfo", info);
                    up.put("devAddr", String.format("%08x", 0x01000000 + (devEui.hashCode() & 0xFFFFFF)));
                    up.put("adr", true);
                    up.put("dr", 3);
                    up.put("fCnt", fcnt[0]++);
                    up.put("fPort", 1);
                    up.put("confirmed", false);
                    up.put("data", Base64.getEncoder().encodeToString(JSON.writeValueAsString(obj).getBytes(StandardCharsets.UTF_8)));
                    up.put("object", obj);                // 디코딩된 값
                    up.put("rxInfo", List.of(rx));
                    up.put("txInfo", Map.of("frequency", 922100000));
                    publish(lnsClient, topic, up, 0);
                    lnsPublished.incrementAndGet();
                } catch (Exception e) {
                    log.warn("LNS uplink 발행 실패 {}: {}", devEui, e.toString());
                }
            }, first, intervalMs, TimeUnit.MILLISECONDS);
        }
    }

    private static List<Field> fields(Map<String, Map<String, Object>> def, long seed, String owner) {
        List<Field> out = new ArrayList<>();
        if (def == null) return out;
        for (Map.Entry<String, Map<String, Object>> e : def.entrySet())
            out.add(new Field(e.getKey(), e.getValue(), seed ^ (owner + "|" + e.getKey()).hashCode() * 0x9E3779B97F4A7C15L));
        return out;
    }

    private static void publish(MqttAsyncClient c, String topic, Object payload, int qos) throws Exception {
        MqttMessage m = new MqttMessage(JSON.writeValueAsBytes(payload));
        m.setQos(qos);
        c.publish(topic, m);
    }

    public Map<String, Object> status() {
        Map<String, Object> a = new LinkedHashMap<>(mqttStatus);
        a.put("connected", mqttClient != null && mqttClient.isConnected());
        a.put("published", mqttPublished.get());
        Map<String, Object> b = new LinkedHashMap<>(lnsStatus);
        b.put("connected", lnsClient != null && lnsClient.isConnected());
        b.put("published", lnsPublished.get());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("mqttDevices", a);
        out.put("lns", b);
        return out;
    }

    @PreDestroy
    void stop() {
        exec.shutdownNow();
        for (MqttAsyncClient c : clients) {
            try {
                if (c.isConnected()) c.disconnectForcibly(500, 500);
                c.close(true);
            } catch (Exception ignore) {
                // 종료 중
            }
        }
    }
}
