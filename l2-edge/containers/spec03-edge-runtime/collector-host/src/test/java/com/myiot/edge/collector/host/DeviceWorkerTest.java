package com.myiot.edge.collector.host;

import static org.junit.jupiter.api.Assertions.*;

import com.myiot.contracts.Json;
import com.myiot.contracts.Yaml;
import com.myiot.contracts.edgeconfig.EdgeConfig;
import com.myiot.contracts.payload.LocalBirth;
import com.myiot.contracts.payload.LocalConn;
import com.myiot.contracts.payload.LocalTagValue;
import com.myiot.contracts.payload.Quality;
import com.myiot.contracts.payload.TagType;
import com.myiot.edge.common.CollectorApi;
import com.myiot.edge.spi.CollectorDriver;
import com.myiot.edge.spi.DriverException;
import com.myiot.edge.spi.DriverHealth;
import com.myiot.edge.spi.SampleSink;
import com.myiot.edge.spi.TagDescriptor;
import com.myiot.edge.spi.TagSample;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** 수집 호스트의 장치 루프 (스펙 03 §5.1, B05): birth → conn → 변경분 raw, 구독형, 끊김·백오프, 장치별 통계. */
class DeviceWorkerTest {
    record Pub(String topic, byte[] payload, boolean retain) {}

    static final EdgeConfig.Device CFG = Yaml.read("""
            deviceId: PLC-03
            connector: xgt
            scanIntervalMs: 100
            tags:
              - { tag: weld/current,    addr: '%DW100', type: Float, engUnit: A }
              - { tag: weld/current_sp, addr: '%DW104', type: Float, engUnit: A }
            """, EdgeConfig.Device.class);

    static final List<TagDescriptor> DESC = List.of(new TagDescriptor("weld/current", "Float", "A"),
            new TagDescriptor("weld/current_sp", "Float", "A"));

    abstract static class Base implements CollectorDriver {
        public void connect() throws DriverException {}

        public List<TagDescriptor> describe() { return DESC; }

        public DriverHealth health() { return new DriverHealth(true, null, 0, "1"); }

        public void close() {}
    }

    static List<String> topics(List<Pub> pubs) {
        return new ArrayList<>(pubs).stream().map(Pub::topic).toList();
    }

    static void waitFor(java.util.function.BooleanSupplier c) throws InterruptedException {
        long until = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < until && !c.getAsBoolean()) Thread.sleep(20);
    }

    @Test
    void pollDriverPublishesBirthThenConnThenOnlyChanges() throws Exception {
        List<Pub> pubs = Collections.synchronizedList(new ArrayList<>());
        AtomicLong errors = new AtomicLong();
        List<List<TagSample>> cycles = List.of(
                List.of(TagSample.good("weld/current", 200.0), TagSample.good("weld/current_sp", 240)),
                List.of(TagSample.good("weld/current", 201.0), TagSample.good("weld/current_sp", 240)),
                List.of(TagSample.good("weld/current", 201.0), TagSample.good("weld/current_sp", 240), TagSample.good("not/declared", 1)),
                List.of(TagSample.bad("weld/current")));
        CollectorDriver fake = new Base() {
            int n;

            public Mode mode() { return Mode.POLL; }

            public List<TagSample> poll() throws DriverException {
                if (n >= cycles.size()) throw new DriverException("io", "connection reset");
                return cycles.get(n++);
            }
        };
        DeviceWorker w = new DeviceWorker(CFG, (t, p, r) -> pubs.add(new Pub(t, p, r)), ms -> fake, errors);
        Thread th = new Thread(w);
        th.start();
        waitFor(() -> List.copyOf(pubs).stream().filter(p -> p.topic.contains("/conn/")).count() >= 2);
        CollectorApi.Device st = w.stat(false, System.currentTimeMillis());
        w.stop();
        th.interrupt();
        th.join(2000);
        assertEquals(List.of("local/v1/birth/PLC-03", "local/v1/conn/PLC-03", "local/v1/raw/PLC-03", "local/v1/raw/PLC-03",
                "local/v1/raw/PLC-03", "local/v1/conn/PLC-03"), topics(pubs).subList(0, 6));
        LocalBirth birth = Json.read(pubs.get(0).payload, LocalBirth.class);
        assertEquals("xgt", birth.connector());
        assertEquals(TagType.FLOAT, birth.tags().get(0).type());
        assertTrue(pubs.get(0).retain && pubs.get(1).retain);
        assertTrue(Json.read(pubs.get(1).payload, LocalConn.class).connected());
        List<LocalTagValue> first = Json.readList(pubs.get(2).payload, LocalTagValue.class);
        assertEquals(2, first.size());
        assertEquals(240.0f, ((Number) first.get(1).value()).floatValue(), "Int 원시값을 선언 타입(Float)으로 맞춘다");
        List<LocalTagValue> second = Json.readList(pubs.get(3).payload, LocalTagValue.class);
        assertEquals(1, second.size(), "변경된 태그만");
        assertEquals("weld/current", second.get(0).tag());
        assertEquals(Quality.BAD, Json.readList(pubs.get(4).payload, LocalTagValue.class).get(0).quality());
        LocalConn off = Json.read(pubs.get(5).payload, LocalConn.class);
        assertFalse(off.connected());
        assertEquals("connection reset", off.reason());
        assertTrue(errors.get() >= 2); // BAD 1 + 끊김 1
        assertEquals("PLC-03", st.deviceId());
        assertEquals(2, st.tags());
    }

    @Test
    void subscribeDriverIsDrainedEveryCycleAndReconnectsOnLoss() throws Exception {
        List<Pub> pubs = Collections.synchronizedList(new ArrayList<>());
        List<SampleSink> sinks = Collections.synchronizedList(new ArrayList<>());
        AtomicLong created = new AtomicLong();
        DeviceWorker w = new DeviceWorker(CFG, (t, p, r) -> pubs.add(new Pub(t, p, r)), ms -> {
            created.incrementAndGet();
            return new Base() {
                public Mode mode() { return Mode.SUBSCRIBE; }

                public void subscribe(SampleSink s) { sinks.add(s); }
            };
        }, new AtomicLong());
        Thread th = new Thread(w);
        th.start();
        waitFor(() -> !List.copyOf(sinks).isEmpty());
        long lnsTs = 1_798_000_000_000L;
        sinks.get(0).accept(new TagSample("weld/current", 199.5, "GOOD", lnsTs));
        sinks.get(0).accept(new TagSample("weld/current_sp", 240.0, "UNCERTAIN", lnsTs));
        waitFor(() -> topics(pubs).contains("local/v1/raw/PLC-03"));
        List<LocalTagValue> v = Json.readList(pubs.get(topics(pubs).indexOf("local/v1/raw/PLC-03")).payload, LocalTagValue.class);
        assertEquals(2, v.size(), "한 주기에 들어온 값을 raw 1건으로");
        assertEquals(lnsTs, v.get(0).ts(), "드라이버가 준 수집 시각을 쓴다");
        assertEquals(Quality.UNCERTAIN, v.get(1).quality());
        CollectorApi.Device st = w.stat(false, System.currentTimeMillis());
        assertEquals(1, st.tagsGood());
        assertEquals(0.2, st.ratePerSec(), 1e-9, "최근 10초 동안 값 2개");
        sinks.get(0).disconnected("session lost");
        waitFor(() -> topics(pubs).stream().filter(t -> t.contains("/conn/")).count() >= 2);
        LocalConn off = Json.read(pubs.get(topics(pubs).lastIndexOf("local/v1/conn/PLC-03")).payload, LocalConn.class);
        assertFalse(off.connected());
        assertEquals("session lost", off.reason());
        waitFor(() -> created.get() >= 2); // 1초 백오프 뒤 다시 만든다
        w.stop();
        th.interrupt();
        th.join(2000);
        assertTrue(created.get() >= 2);
    }

    @Test
    void driverBugsOnlyAffectTheirDevice() throws Exception {
        List<Pub> pubs = Collections.synchronizedList(new ArrayList<>());
        DeviceWorker w = new DeviceWorker(CFG, (t, p, r) -> pubs.add(new Pub(t, p, r)), ms -> new Base() {
            public void connect() { throw new NoClassDefFoundError("com/myiot/contracts/Json"); }

            public Mode mode() { return Mode.POLL; }
        }, new AtomicLong());
        Thread th = new Thread(w);
        th.start();
        waitFor(() -> !List.copyOf(pubs).isEmpty());
        w.stop();
        th.interrupt();
        th.join(2000);
        LocalConn off = Json.read(pubs.get(0).payload, LocalConn.class);
        assertFalse(off.connected());
        assertTrue(off.reason().contains("com/myiot/contracts/Json"));
        assertFalse(th.isAlive());
    }

    @Test
    void typeNamesMapToLocalJsonTypes() {
        assertEquals(TagType.INT32, Values.type("UInt16"));
        assertEquals(TagType.INT64, Values.type("UInt32"));
        assertEquals(TagType.INT32, Values.type("Int16"));
        assertEquals(TagType.FLOAT, Values.type("Float"));
        assertEquals(TagType.STRING, Values.type("Weird"));
        assertEquals(Quality.BAD, Values.quality("nonsense"));
        LocalTagValue a = new LocalTagValue("t", 1, 1.5f, Quality.GOOD);
        assertFalse(Values.changed(a, new LocalTagValue("t", 2, 1.5f, Quality.GOOD)), "시각만 달라진 것은 변경이 아니다");
        assertTrue(Values.changed(a, new LocalTagValue("t", 2, 1.5f, Quality.UNCERTAIN)));
    }
}
