package com.myiot.edge.uplink;

import static org.junit.jupiter.api.Assertions.*;

import com.myiot.contracts.Json;
import com.myiot.contracts.SysMetrics;
import com.myiot.contracts.payload.LocalBirth;
import com.myiot.contracts.payload.LocalConn;
import com.myiot.contracts.payload.LocalSys;
import com.myiot.contracts.payload.LocalTagValue;
import com.myiot.contracts.payload.Quality;
import com.myiot.contracts.payload.StatePayload;
import com.myiot.contracts.payload.TagDef;
import com.myiot.contracts.payload.TagType;
import com.myiot.contracts.sparkplug.SparkplugCodec;
import com.myiot.edge.uplink.UplinkEngine.State;
import com.myiot.edge.uplink.journal.Journal;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import org.eclipse.tahu.protobuf.SparkplugBProto.Payload;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 상태 기계(LIVE·HOLD·REPLAY), Sparkplug BIRTH·alias·seq·is_historical, 재전송 속도 제한 (스펙 03 §6, §7.2).
 * data/ack를 보내지 않으므로 모두 커서 방식(N-1 브리지) 동작이다. B02 ack 방식은 AckFlowTest.
 */
class UplinkEngineTest {
    static final String G = "HHI-D01-P03";
    static final String E = "WELD-EDGE-012";
    static final String D = "PLC-03";

    record Msg(String topic, byte[] payload, int qos, boolean retain, Map<String, String> props) {
        Payload sp() {
            try {
                return SparkplugCodec.decode(payload);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }

        String type() {
            return topic.split("/")[2];
        }
    }

    static class FakePub implements Publisher {
        final List<Msg> msgs = new ArrayList<>();

        @Override
        public CompletableFuture<?> publish(String topic, byte[] payload, int qos, boolean retain, Map<String, String> props) {
            msgs.add(new Msg(topic, payload, qos, retain, props));
            return CompletableFuture.completedFuture(null);
        }

        List<Msg> of(String type) {
            return msgs.stream().filter(m -> m.topic.startsWith("spBv1.0/") && m.type().equals(type)).toList();
        }
    }

    @TempDir Path dir;
    FakePub up;
    FakePub local;
    Journal journal;
    AtomicLong clock = new AtomicLong(1_795_400_000_000L);
    UplinkEngine engine;

    @BeforeEach
    void setUp() throws Exception {
        newEngine(UplinkEngine.Config.DEFAULT);
    }

    void newEngine(UplinkEngine.Config cfg) throws Exception {
        if (journal != null) journal.close();
        up = new FakePub();
        local = new FakePub();
        journal = new Journal(dir, clock::get, 72, 0, () -> 0.0);
        engine = new UplinkEngine(G, E, up, local, journal, clock::get, cfg);
    }

    @AfterEach
    void tearDown() {
        journal.close();
    }

    void state(boolean online) {
        engine.onState(Json.write(new StatePayload(online, clock.get())));
    }

    void birth() {
        engine.onLocalBirth(D, Json.write(new LocalBirth(D, "opcua", List.of(
                new TagDef("weld/current", TagType.FLOAT, "A"), new TagDef("run/state", TagType.INT32, null)))));
    }

    void raw(double v) {
        engine.onLocalRaw(D, Json.write(List.of(new LocalTagValue("weld/current", clock.get(), v, Quality.GOOD))));
    }

    void connectOnline() {
        engine.onConnected(engine.nextBdSeq());
        state(true);
    }

    /** 초 단위로 시계를 돌리며 재전송 단계를 부른다. */
    int runReplay(int seconds) {
        int sent = 0;
        for (int i = 0; i < seconds * 10; i++) {
            clock.addAndGet(100);
            sent += engine.replayStep();
        }
        return sent;
    }

    @Test
    void nothingIsPublishedBeforeStateOnline() {
        birth();
        raw(1);
        engine.onConnected(engine.nextBdSeq());
        raw(2);
        assertEquals(State.HOLD, engine.state());
        assertTrue(up.msgs.isEmpty(), "STATE online 전에는 BIRTH·DATA를 보내지 않는다");
        state(false);
        assertTrue(up.msgs.isEmpty());
    }

    @Test
    void birthSequenceAliasesAndSeq() {
        birth();
        connectOnline();
        List<Msg> nb = up.of("NBIRTH");
        List<Msg> db = up.of("DBIRTH");
        assertEquals(1, nb.size());
        assertEquals(1, db.size());
        assertEquals("spBv1.0/" + G + "/NBIRTH/" + E, nb.get(0).topic);
        assertEquals("spBv1.0/" + G + "/DBIRTH/" + E + "/" + D, db.get(0).topic);
        Payload n = nb.get(0).sp();
        assertEquals(0, n.getSeq());
        assertEquals(0L, SparkplugCodec.bdSeq(n));
        assertTrue(n.getMetricsList().stream().anyMatch(m -> m.getName().equals(SparkplugCodec.REBIRTH)));
        assertTrue(n.getMetricsList().stream().anyMatch(m -> m.getName().equals("_sys/" + SysMetrics.JOURNAL_STATE)));
        assertTrue(n.getMetricsList().stream().anyMatch(m -> m.getName().equals("_sys/" + SysMetrics.BUFFER_DROPPED_TOTAL)));
        Payload b = db.get(0).sp();
        assertEquals(1, b.getSeq());
        assertEquals(2, b.getMetricsCount());
        var cur = b.getMetrics(0);
        assertEquals("weld/current", cur.getName());
        assertTrue(cur.hasAlias());
        assertEquals("A", SparkplugCodec.engUnit(cur));
        assertNotEquals(cur.getAlias(), b.getMetrics(1).getAlias());

        raw(245.0);
        Msg dd = up.of("DDATA").get(0);
        Payload d = dd.sp();
        assertEquals(2, d.getSeq());
        assertEquals(0, dd.qos);
        var m = d.getMetrics(0);
        assertFalse(m.hasName(), "DATA는 alias만 싣는다");
        assertEquals(cur.getAlias(), m.getAlias());
        assertEquals(245.0f, m.getFloatValue());
        assertEquals(clock.get(), m.getTimestamp());
        assertFalse(m.getIsHistorical());
        assertEquals(Quality.GOOD, SparkplugCodec.quality(m));
        raw(246.0);
        assertEquals(3, up.of("DDATA").get(1).sp().getSeq());
    }

    @Test
    void seqWrapsAt256AndRebirthResetsToZero() {
        birth();
        connectOnline();
        for (int i = 0; i < 300; i++) raw(i);
        List<Msg> dd = up.of("DDATA");
        assertEquals(255, dd.get(253).sp().getSeq());
        assertEquals(0, dd.get(254).sp().getSeq());
        up.msgs.clear();
        engine.onNcmd(SparkplugCodec.rebirthCommand(clock.get()));
        assertEquals(List.of("NBIRTH", "DBIRTH"), up.msgs.stream().map(Msg::type).toList());
        assertEquals(0, up.msgs.get(0).sp().getSeq());
        assertEquals(1, up.msgs.get(1).sp().getSeq());
        // DBIRTH에는 마지막 값이 실린다
        assertEquals(299f, up.msgs.get(1).sp().getMetrics(0).getFloatValue());
        assertEquals(1, engine.rebirths.get());
    }

    @Test
    void deviceWithoutBirthIsDroppedAndCounted() {
        connectOnline();
        raw(1);
        assertEquals(0, up.of("DDATA").size());
        assertEquals(0, up.of("DBIRTH").size());
        assertEquals(1, engine.errors.get());
    }

    @Test
    void stateOfflineHoldsThenReplaysHistorical() throws Exception {
        birth();
        connectOnline();
        runReplay(5); // birth 기록 소진 → LIVE
        assertEquals(State.LIVE, engine.state());
        raw(1);
        clock.addAndGet(60_000); // 되감기 구간(10초) 밖으로
        state(false);
        assertEquals(State.HOLD, engine.state());
        up.msgs.clear();
        for (int i = 0; i < 30; i++) {
            clock.addAndGet(1000);
            raw(100 + i);
        }
        assertTrue(up.msgs.isEmpty(), "HOLD에서는 발행하지 않는다");
        engine.tickSecond();
        assertTrue(engine.stats().bufferBytes() > 0);
        assertEquals("HOLD", engine.stats().journalState());
        assertTrue(engine.stats().bufferOldestAgeS() >= 29);

        clock.addAndGet(1000);
        state(true);
        assertEquals(State.REPLAY, engine.state());
        assertEquals(List.of("NBIRTH", "DBIRTH"), up.msgs.stream().map(Msg::type).toList());
        // REPLAY 중 새 데이터는 바로, is_historical 없이
        raw(999);
        Msg live = up.of("DDATA").get(0);
        assertFalse(live.sp().getMetrics(0).getIsHistorical());
        assertEquals(999f, live.sp().getMetrics(0).getFloatValue());

        runReplay(60);
        assertEquals(State.LIVE, engine.state());
        List<Float> hist = up.of("DDATA").stream().map(m -> m.sp().getMetrics(0))
                .filter(m -> m.getIsHistorical()).map(m -> m.getFloatValue()).toList();
        List<Float> expected = new ArrayList<>();
        for (int i = 0; i < 30; i++) expected.add(100f + i);
        assertEquals(expected, hist, "밀린 30건이 순서대로, 유실·중복 없이");
        assertEquals(0, engine.stats().bufferBytes());
        assertEquals(0, journal.unsentCount());
        // LIVE로 돌아온 뒤에는 다시 실시간
        raw(5);
        assertFalse(up.of("DDATA").get(up.of("DDATA").size() - 1).sp().getMetrics(0).getIsHistorical());
        // seq는 끊기지 않는다
        int prev = -1;
        for (Msg m : up.msgs) {
            if (!m.topic.startsWith("spBv1.0/")) continue;
            int s = (int) m.sp().getSeq();
            if (prev >= 0) assertEquals((prev + 1) % 256, s);
            prev = s;
        }
    }

    @Test
    void reconnectResendsLastTenSecondsAsHistorical() {
        birth();
        connectOnline();
        runReplay(5); // birth 기록 소진 → LIVE
        for (int i = 0; i < 30; i++) {
            clock.addAndGet(1000);
            raw(i);
        }
        assertEquals(State.LIVE, engine.state());
        engine.onDisconnected();
        assertEquals(State.HOLD, engine.state());
        up.msgs.clear();
        clock.addAndGet(500);
        connectOnline();
        assertEquals(State.REPLAY, engine.state());
        runReplay(30);
        assertEquals(State.LIVE, engine.state());
        List<Float> hist = up.of("DDATA").stream().map(m -> m.sp().getMetrics(0))
                .filter(m -> m.getIsHistorical()).map(m -> m.getFloatValue()).toList();
        // 마지막 기록 시각 − 10초 이후의 기록: 19..29 (11건)
        assertEquals(11, hist.size());
        assertEquals(19f, hist.get(0));
        assertEquals(29f, hist.get(10));
    }

    @Test
    void replayRateIsLimitedToFactorTimesInflow() throws Exception {
        newEngine(new UplinkEngine.Config(0, 5, 1, 0));
        birth();
        for (int i = 0; i < 2000; i++) raw(i); // HOLD에서 쌓인 2000건 (같은 시각)
        clock.addAndGet(60_000);               // 유입률 창(10초)을 비운다
        connectOnline();
        assertEquals(State.REPLAY, engine.state());
        // 실시간 유입 2건/초 → 재전송은 10건/초 이하
        int replayed = 0;
        for (int s = 0; s < 20; s++) {
            for (int k = 0; k < 10; k++) {
                clock.addAndGet(100);
                if (k % 5 == 0) raw(-1);
                replayed += engine.replayStep();
            }
        }
        double perSec = replayed / 20.0;
        assertTrue(perSec <= 10.0 + 0.5, "replay " + perSec + "/s must be <= 5 x 2/s");
        assertTrue(perSec >= 5.0, "replay " + perSec + "/s should make progress");
        assertEquals(State.REPLAY, engine.state());
        engine.tickSecond();
        assertTrue(engine.stats().replayRate() > 0);
        // 실시간 메시지는 재전송과 무관하게 바로 나간다
        long live = up.of("DDATA").stream().filter(m -> !m.sp().getMetrics(0).getIsHistorical()).count();
        assertEquals(40, live);
    }

    @Test
    void connLossSendsDdeathAndReturnSendsDbirth() {
        birth();
        connectOnline();
        up.msgs.clear();
        engine.onLocalConn(D, Json.write(new LocalConn(D, false, clock.get(), "timeout")));
        assertEquals(List.of("DDEATH"), up.msgs.stream().map(Msg::type).toList());
        engine.onLocalConn(D, Json.write(new LocalConn(D, false, clock.get(), "timeout")));
        assertEquals(1, up.of("DDEATH").size());
        birth(); // 커넥터 재연결: birth → conn(true)
        engine.onLocalConn(D, Json.write(new LocalConn(D, true, clock.get(), null)));
        assertEquals(List.of("DDEATH", "DBIRTH"), up.msgs.stream().map(Msg::type).toList());
    }

    @Test
    void changedTagSetRebirthsDevice() {
        birth();
        connectOnline();
        up.msgs.clear();
        birth(); // 같은 정의, 이미 DBIRTH를 보냈다
        assertEquals(0, up.of("DBIRTH").size());
        engine.onLocalBirth(D, Json.write(new LocalBirth(D, "opcua", List.of(new TagDef("weld/current", TagType.FLOAT, "A"),
                new TagDef("weld/voltage", TagType.FLOAT, "V")))));
        assertEquals(1, up.of("DBIRTH").size());
        assertEquals(2, up.of("DBIRTH").get(0).sp().getMetricsCount());
    }

    @Test
    void sysBecomesNdataAndUnknownNameTriggersRebirth() {
        birth();
        connectOnline();
        up.msgs.clear();
        engine.onLocalSys(Json.write(new LocalSys(clock.get(), Map.of(SysMetrics.CPU_PCT, 12.5, SysMetrics.JOURNAL_STATE, "LIVE"))));
        assertEquals(List.of("NDATA"), up.msgs.stream().map(Msg::type).toList());
        var m = up.of("NDATA").get(0).sp().getMetricsList();
        assertTrue(m.stream().anyMatch(x -> x.getName().equals("_sys/cpu_pct") && x.getFloatValue() == 12.5f));
        up.msgs.clear();
        engine.onLocalSys(Json.write(new LocalSys(clock.get(), Map.of(SysMetrics.plcConn(D), true))));
        assertEquals(List.of("NBIRTH", "DBIRTH", "NDATA"), up.msgs.stream().map(Msg::type).toList());
        assertTrue(up.msgs.get(0).sp().getMetricsList().stream().anyMatch(x -> x.getName().equals("_sys/plc_conn/" + D)));
    }

    @Test
    void commandsAndAcksBypassJournal() throws Exception {
        connectOnline();
        long before = journal.rowCount();
        engine.onCmdReq("a.b.c".getBytes());
        assertEquals("local/v1/cmd/req", local.msgs.get(0).topic);
        assertArrayEquals("a.b.c".getBytes(), local.msgs.get(0).payload);
        engine.onLocalCmdAck("{}".getBytes());
        Msg ack = up.msgs.get(up.msgs.size() - 1);
        assertEquals("iiot/v1/" + G + "/" + E + "/cmd/ack", ack.topic);
        assertEquals(1, ack.qos);
        engine.onShadowDesired("{}".getBytes());
        assertEquals("local/v1/shadow/desired", local.msgs.get(1).topic);
        assertEquals(before, journal.rowCount());
        // 끊긴 동안의 ACK는 접속하면 보낸다
        engine.onDisconnected();
        up.msgs.clear();
        engine.onLocalCmdAck("{\"x\":1}".getBytes());
        assertTrue(up.msgs.isEmpty());
        engine.onConnected(engine.nextBdSeq());
        assertEquals(1, up.msgs.stream().filter(m -> m.topic.endsWith("/cmd/ack")).count());
    }

    @Test
    void restartKeepsDefinitionsCursorAndBdSeq() throws Exception {
        birth();
        connectOnline();
        runReplay(5);
        raw(1);
        engine.tickSecond();
        long bd = engine.status().bdSeq();
        newEngine(UplinkEngine.Config.DEFAULT); // 재기동
        raw(2); // birth보다 raw가 먼저 와도 버리지 않는다
        assertEquals(0, engine.errors.get());
        long next = engine.nextBdSeq();
        assertEquals((bd + 1) % 256, next);
        engine.onConnected(next);
        state(true);
        assertEquals(1, up.of("DBIRTH").size());
        runReplay(10);
        assertTrue(up.of("DDATA").stream().anyMatch(m -> m.sp().getMetrics(0).getFloatValue() == 2f));
    }

    @Test
    void largeCycleIsSplitUnder256KB() {
        List<TagDef> defs = new ArrayList<>();
        List<LocalTagValue> vals = new ArrayList<>();
        String big = "x".repeat(1000);
        for (int i = 0; i < 400; i++) {
            defs.add(new TagDef("t/s" + i, TagType.STRING, null));
            vals.add(new LocalTagValue("t/s" + i, clock.get(), big, Quality.GOOD));
        }
        engine.onLocalBirth(D, Json.write(new LocalBirth(D, "opcua", defs)));
        connectOnline();
        up.msgs.clear();
        engine.onLocalRaw(D, Json.write(vals));
        List<Msg> dd = up.of("DDATA");
        assertTrue(dd.size() >= 2);
        dd.forEach(m -> assertTrue(m.payload.length <= UplinkEngine.MAX_PAYLOAD));
        assertEquals(400, dd.stream().mapToInt(m -> m.sp().getMetricsCount()).sum());
    }
}
