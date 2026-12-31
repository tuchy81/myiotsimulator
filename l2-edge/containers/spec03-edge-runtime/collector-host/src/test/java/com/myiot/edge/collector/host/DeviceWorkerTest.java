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
        CollectorApi.Device st = w.stat(System.currentTimeMillis());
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
        CollectorApi.Device st = w.stat(System.currentTimeMillis());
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

    // ---------------------------------------------------------------- 점검 B-03: 종료 때 conn(false, "collector stopped")

    static List<LocalConn> conns(List<Pub> pubs) {
        return new ArrayList<>(pubs).stream().filter(p -> p.topic().startsWith("local/v1/conn/")).map(p -> Json.read(p.payload(), LocalConn.class)).toList();
    }

    @Test
    void shutdownAnnouncesStoppedForEveryDeviceWithoutWaitingForWorkers() throws Exception {
        List<Pub> pubs = Collections.synchronizedList(new ArrayList<>());
        // PLC-03: 연결됨, 주기 대기 중(10초 주기). PLC-04: 이미 끊김(백오프 중). PLC-05: connect()에 걸려 있다가 종료 뒤에야 성공
        EdgeConfig.Device slow = Yaml.read("""
                deviceId: PLC-03
                connector: xgt
                scanIntervalMs: 10000
                tags: [ { tag: weld/current, addr: '%DW100', type: Float } ]
                """, EdgeConfig.Device.class);
        EdgeConfig.Device down = Yaml.read("""
                deviceId: PLC-04
                connector: xgt
                scanIntervalMs: 100
                tags: [ { tag: weld/current, addr: '%DW100', type: Float } ]
                """, EdgeConfig.Device.class);
        EdgeConfig.Device hung = Yaml.read("""
                deviceId: PLC-05
                connector: xgt
                scanIntervalMs: 100
                tags: [ { tag: weld/current, addr: '%DW100', type: Float } ]
                """, EdgeConfig.Device.class);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(1);
        BusPublisher bus = (t, p, r) -> pubs.add(new Pub(t, p, r));
        DeviceWorker w3 = new DeviceWorker(slow, bus, ms -> new Base() {
            public Mode mode() { return Mode.POLL; }
        }, new AtomicLong());
        DeviceWorker w4 = new DeviceWorker(down, bus, ms -> new Base() {
            public void connect() throws DriverException { throw new DriverException("connect", "connection refused"); }

            public Mode mode() { return Mode.POLL; }
        }, new AtomicLong());
        DeviceWorker w5 = new DeviceWorker(hung, bus, ms -> new Base() {
            public void connect() {
                entered.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }

            public Mode mode() { return Mode.POLL; }
        }, new AtomicLong());
        List<Thread> threads = new ArrayList<>();
        for (DeviceWorker w : List.of(w3, w4, w5)) {
            Thread th = new Thread(w);
            th.setDaemon(true);
            th.start();
            threads.add(th);
        }
        waitFor(() -> conns(pubs).stream().anyMatch(c -> c.deviceId().equals("PLC-03") && c.connected())
                && conns(pubs).stream().anyMatch(c -> c.deviceId().equals("PLC-04") && !c.connected()));
        assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS));
        int before = pubs.size();

        // 종료 훅: 워커가 끝나기를 기다리지 않고 바로 낸다. 발행이 끝난 장치 수를 돌려준다
        long t0 = System.currentTimeMillis();
        int n = HostRuntime.announceStopped(List.of(w3, w4, w5), (t, p, r) -> {
            pubs.add(new Pub(t, p, r));
            return java.util.concurrent.CompletableFuture.completedFuture(null);
        }, 3000);
        assertTrue(System.currentTimeMillis() - t0 < 1000, "수집 주기(10초)·백오프·connect()를 기다리지 않는다");
        assertEquals(3, n);
        List<Pub> stop = new ArrayList<>(pubs).subList(before, before + 3);
        assertEquals(List.of("local/v1/conn/PLC-03", "local/v1/conn/PLC-04", "local/v1/conn/PLC-05"), stop.stream().map(Pub::topic).toList());
        for (Pub p : stop) {
            LocalConn c = Json.read(p.payload(), LocalConn.class);
            assertFalse(c.connected());
            assertEquals("collector stopped", c.reason(), "이미 끊긴 장치(PLC-04)도 종료 사유로 다시 낸다");
            assertTrue(p.retain(), "retained라 뒤에 붙는 구독자도 본다");
        }
        assertFalse(w3.stat(System.currentTimeMillis()).connected());
        assertEquals("collector stopped", w3.stat(System.currentTimeMillis()).reason());

        // 종료 뒤에 늦게 끝난 connect()가 conn(true)를 내지 않는다. 워커 자신의 종료 발행도 겹치지 않는다
        release.countDown();
        for (Thread th : threads) {
            th.interrupt();
            th.join(3000);
            assertFalse(th.isAlive());
        }
        List<LocalConn> after = conns(new ArrayList<>(pubs).subList(before + 3, pubs.size()));
        assertEquals(List.of(), after, "종료 발행 뒤에는 conn을 더 내지 않는다");
    }

    @Test
    void shutdownCountsOnlyDeliveredAnnouncementsWhenTheBusIsDown() {
        DeviceWorker w = new DeviceWorker(CFG, (t, p, r) -> { }, ms -> null, new AtomicLong());
        long t0 = System.currentTimeMillis();
        int n = HostRuntime.announceStopped(List.of(w), (t, p, r) -> new java.util.concurrent.CompletableFuture<>(), 200);
        assertEquals(0, n, "브로커가 받지 못했으면 세지 않는다 (C05가 무응답 3회로 대신 낸다)");
        assertTrue(System.currentTimeMillis() - t0 < 2000, "끝없이 기다리지 않는다");
        assertEquals(0, HostRuntime.announceStopped(List.of(w), (t, p, r) -> { throw new IllegalStateException("not connected"); }, 200));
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
