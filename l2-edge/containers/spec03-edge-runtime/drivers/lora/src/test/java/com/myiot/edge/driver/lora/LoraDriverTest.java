package com.myiot.edge.driver.lora;

import static org.junit.jupiter.api.Assertions.*;

import com.myiot.edge.spi.DriverContext;
import com.myiot.edge.spi.DriverException;
import com.myiot.edge.spi.DriverLogger;
import com.myiot.edge.spi.SampleSink;
import com.myiot.edge.spi.TagDescriptor;
import com.myiot.edge.spi.TagSample;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/** LoRa 드라이버 팩 (스펙 03 §5.2): 등록 devEUI만, LNS 시각, RSSI·SNR·배터리 태그, 무수신 감시, 브로커 공유. */
class LoraDriverTest {
    record Ctx(String deviceId, String endpoint, String host, Integer port, Integer unitId, int scanIntervalMs, List<TagConfig> tags,
               Map<String, Object> params, String commandBase, Path workDir, DriverLogger log) implements DriverContext {}

    static final DriverLogger NOLOG = new DriverLogger() {
        public void info(String m) {}

        public void warn(String m, Throwable t) {}

        public void debug(String m) {}
    };

    static final class FakeBroker implements LoraHub.Broker {
        final List<String> filters = new ArrayList<>();
        final Consumer<byte[]> onMessage;
        boolean connected = true;
        boolean closed;

        FakeBroker(Consumer<byte[]> onMessage) {
            this.onMessage = onMessage;
        }

        public void addFilter(String f) { filters.add(f); }

        public boolean connected() { return connected; }

        public void close() { closed = true; }
    }

    final List<FakeBroker> brokers = new ArrayList<>();
    final LoraHub hub = new LoraHub((url, cb) -> {
        FakeBroker b = new FakeBroker(cb);
        brokers.add(b);
        return b;
    });

    static Ctx sensor(String eui, int intervalSec) {
        return new Ctx(eui, null, null, null, null, 1000, List.of(
                new DriverContext.TagConfig("temp", "Float", "degC", null, null, null, "temperature", null, Map.of()),
                new DriverContext.TagConfig("door/open", "Boolean", null, null, null, null, "door.open", null, Map.of())),
                Map.of("brokerUrl", "tcp://lns:1883", "topicFilter", "application/+/device/+/event/up", "devEui", eui.toLowerCase(),
                        "expectedIntervalSec", intervalSec), null, null, NOLOG);
    }

    static final class Sink implements SampleSink {
        final List<TagSample> got = new ArrayList<>();
        String lost;

        public void accept(TagSample s) { got.add(s); }

        public void disconnected(String r) { lost = r; }
    }

    static final String UP = """
            {"deviceInfo":{"devEui":"a84041000181c061"},"time":"2026-11-23T10:13:20.500Z",
             "rxInfo":[{"rssi":-97,"snr":7.5}],"object":{"temperature":21.5,"door":{"open":true},"battery":88}}""";

    @Test
    void acceptsOnlyRegisteredDevEuiAndUsesLnsTime() throws Exception {
        LoraDriver d = new LoraDriver(sensor("A84041000181C061", 300), hub);
        d.connect();
        assertEquals(List.of("temp", "door/open", "rssi", "snr", "battery"), d.describe().stream().map(TagDescriptor::tag).toList());
        Sink s = new Sink();
        d.subscribe(s);
        brokers.get(0).onMessage.accept(UP.getBytes());
        assertEquals(List.of("temp", "door/open", "rssi", "snr", "battery"), s.got.stream().map(TagSample::tag).toList());
        assertEquals(Instant.parse("2026-11-23T10:13:20.500Z").toEpochMilli(), s.got.get(0).ts(), "ts는 LNS 수신 시각");
        assertEquals(21.5, ((Number) s.got.get(0).value()).doubleValue(), 1e-6);
        assertEquals(true, s.got.get(1).value());
        assertEquals(-97, ((Number) s.got.get(2).value()).intValue());
        // 등록되지 않은 devEUI와 형식이 틀린 메시지는 받지 않는다
        brokers.get(0).onMessage.accept(UP.replace("a84041000181c061", "ffffffffffffffff").getBytes());
        brokers.get(0).onMessage.accept("{}".getBytes());
        assertEquals(5, s.got.size());
        assertEquals(1, hub.unregistered.get());
        assertEquals(1, hub.errors.get());
        // v3 표기
        brokers.get(0).onMessage.accept("{\"devEUI\":\"A84041000181C061\",\"rxInfo\":[{\"rssi\":-90,\"loRaSNR\":5}],\"objectJSON\":\"{\\\"temperature\\\":20}\"}".getBytes());
        assertEquals(20.0, ((Number) s.got.get(5).value()).doubleValue(), 1e-6);
        assertEquals("BAD", s.got.get(6).quality(), "없는 필드는 BAD");
        d.close();
        assertTrue(brokers.get(0).closed, "마지막 센서가 내려가면 브로커 접속을 닫는다");
        assertEquals(0, hub.attachedCount());
    }

    @Test
    void silentSensorIsReportedOnceAndBrokerIsShared() throws Exception {
        LoraDriver a = new LoraDriver(sensor("A84041000181C061", 300), hub);
        LoraDriver b = new LoraDriver(sensor("A84041000181C062", 300), hub);
        a.connect();
        b.connect();
        assertEquals(1, brokers.size(), "같은 brokerUrl은 접속 하나");
        Sink sa = new Sink();
        Sink sb = new Sink();
        a.subscribe(sa);
        b.subscribe(sb);
        long t0 = System.currentTimeMillis();
        hub.onUplink(UP.getBytes(), t0 + 600_000);
        hub.watchdog(t0 + 901_000); // 3 × 300초를 넘김: C062는 한 번도 보내지 않았다
        assertNull(sa.lost);
        assertNotNull(sb.lost);
        assertTrue(sb.lost.startsWith("no uplink for"));
        sb.lost = null;
        hub.watchdog(t0 + 903_000);
        assertNull(sb.lost, "한 번만 알린다");
        assertFalse(b.health().connected());
        // 호스트가 b를 닫고 다시 연결한다: 다음 uplink까지 connect()가 기다리고, 오면 그 값부터 낸다
        b.close();
        assertFalse(brokers.get(0).closed, "a가 아직 쓴다");
        LoraDriver b2 = new LoraDriver(sensor("A84041000181C062", 300), hub);
        Thread up = new Thread(() -> {
            try {
                Thread.sleep(200);
            } catch (InterruptedException ignored) {
                // 시험
            }
            hub.onUplink(UP.replace("c061", "c062").getBytes(), System.currentTimeMillis());
        });
        up.start();
        b2.connect();
        Sink sb2 = new Sink();
        b2.subscribe(sb2);
        assertEquals(5, sb2.got.size(), "기다리는 동안 온 uplink를 낸다");
        a.close();
        b2.close();
        assertTrue(brokers.get(0).closed);
    }

    @Test
    void unreachableBrokerFailsWithDriverException() {
        LoraHub h = new LoraHub((url, cb) -> {
            FakeBroker f = new FakeBroker(cb);
            f.connected = false;
            brokers.add(f);
            return f;
        });
        LoraDriver d = new LoraDriver(sensor("A84041000181C061", 60), h);
        DriverException e = assertThrows(DriverException.class, d::connect);
        assertEquals("lns-unreachable", e.reason());
        assertTrue(brokers.get(0).closed);
        DriverException cfg = assertThrows(DriverException.class, () -> new LoraDriver(new Ctx("A84041000181C061", null, null, null, null,
                1000, List.of(), Map.of(), null, null, NOLOG), h).connect());
        assertEquals("config", cfg.reason());
    }
}
