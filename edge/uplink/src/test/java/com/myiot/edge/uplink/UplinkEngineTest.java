package com.myiot.edge.uplink;

import static org.junit.jupiter.api.Assertions.*;

import com.myiot.contracts.Json;
import com.myiot.contracts.payload.*;
import com.myiot.contracts.sparkplug.SparkplugCodec;
import com.myiot.edge.uplink.UplinkEngine.State;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import org.eclipse.tahu.protobuf.SparkplugBProto.Payload;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class UplinkEngineTest {
    static final String G = "HHI-D01-P03";
    static final String E = "WELD-EDGE-012";
    static final String D = "PLC-03";

    record Msg(String topic, byte[] payload, int qos) {
        Payload sp() throws Exception {
            return SparkplugCodec.decode(payload);
        }
    }

    static class FakePub implements Publisher {
        final List<Msg> msgs = new ArrayList<>();
        boolean fail;

        @Override
        public CompletableFuture<?> publish(String topic, byte[] payload, int qos, boolean retain) {
            if (fail) return CompletableFuture.failedFuture(new IllegalStateException("not connected"));
            msgs.add(new Msg(topic, payload, qos));
            return CompletableFuture.completedFuture(null);
        }

        List<Msg> of(String type) {
            return msgs.stream().filter(m -> m.topic.contains("/" + type + "/")).toList();
        }
    }

    @TempDir Path dir;
    FakePub up;
    FakePub local;
    BufferStore buffer;
    AtomicLong clock;
    UplinkEngine engine;

    @BeforeEach
    void setUp() throws Exception {
        up = new FakePub();
        local = new FakePub();
        buffer = new BufferStore(dir, 1_000_000);
        clock = new AtomicLong(1_795_400_000_000L);
        engine = newEngine(0);
    }

    @AfterEach
    void tearDown() throws Exception {
        buffer.close();
    }

    UplinkEngine newEngine(int skip) {
        return new UplinkEngine(G, E, up, local, buffer, clock::get, skip, clock.get() + 365L * 86_400_000L);
    }

    static byte[] state(boolean online, long ts) {
        return Json.write(new StatePayload(online, ts));
    }

    static byte[] birth() {
        return Json.write(new LocalBirth(D, "modbus-tcp", 1, List.of(
                new TagDef("weld/current", TagType.FLOAT, "A"),
                new TagDef("counter/seq", TagType.INT64, null))));
    }

    static byte[] raw(long counter, double current, long ts) {
        return Json.write(List.of(
                new LocalTagValue("weld/current", ts, current, Quality.GOOD),
                new LocalTagValue("counter/seq", ts, counter, Quality.GOOD)));
    }

    void goOnline() {
        engine.onLocalBirth(D, birth());
        engine.onConnected(engine.nextBdSeq());
        engine.onState(state(true, 100));
    }

    @Test
    void waitsForStateBeforeBirth() throws Exception {
        engine.onLocalBirth(D, birth());
        engine.onConnected(engine.nextBdSeq());
        assertEquals(State.WAIT_STATE, engine.state());
        engine.onLocalRaw(D, raw(1, 245, 1));
        assertTrue(up.msgs.isEmpty(), "nothing published before STATE online");
        assertEquals(1, buffer.rows(), "data produced before STATE online is buffered");

        engine.onState(state(true, 100));
        assertEquals("spBv1.0/" + G + "/NBIRTH/" + E, up.msgs.get(0).topic());
        Payload nbirth = up.msgs.get(0).sp();
        assertEquals(0, nbirth.getSeq());
        assertEquals(0L, SparkplugCodec.bdSeq(nbirth));
        Payload dbirth = up.of("DBIRTH").get(0).sp();
        assertEquals(1, dbirth.getSeq());
        assertEquals(2, dbirth.getMetricsCount());
        assertTrue(dbirth.getMetrics(0).hasName() && dbirth.getMetrics(0).hasAlias());
        assertEquals("A", SparkplugCodec.engUnit(dbirth.getMetrics(0)));
        assertEquals(State.REPLAYING, engine.state());
    }

    @Test
    void ddataUsesAliasRbeAndIncrementingSeq() throws Exception {
        goOnline();
        assertEquals(State.ONLINE, engine.state());
        Payload dbirth = up.of("DBIRTH").get(0).sp();
        long aliasCurrent = dbirth.getMetrics(0).getAlias();

        engine.onLocalRaw(D, raw(1, 245, 1000));
        engine.onLocalRaw(D, raw(2, 245, 2000)); // weld/current 불변 → RBE로 counter만
        List<Msg> data = up.of("DDATA");
        assertEquals(2, data.size());
        Payload p1 = data.get(0).sp();
        Payload p2 = data.get(1).sp();
        assertEquals(2, p1.getSeq());
        assertEquals(3, p2.getSeq());
        assertFalse(p1.getMetrics(0).hasName(), "DATA carries alias only");
        assertEquals(aliasCurrent, p1.getMetrics(0).getAlias());
        assertEquals(1, p2.getMetricsCount());
        assertEquals(2L, SparkplugCodec.getValue(p2.getMetrics(0)));
        assertFalse(p2.getMetrics(0).getIsHistorical());
    }

    @Test
    void unknownDeviceIsDropped() {
        goOnline();
        engine.onLocalRaw("PLC-99", raw(1, 1, 1));
        assertTrue(up.of("DDATA").isEmpty());
        assertEquals(1, engine.collectErrors.get());
    }

    @Test
    void hostOfflineBuffersThenReplaysInOrderAsHistorical() throws Exception {
        goOnline();
        engine.onLocalRaw(D, raw(1, 240, 1000));
        engine.onState(state(false, 200));
        assertEquals(State.BUFFERING, engine.state());
        for (int i = 2; i <= 6; i++) engine.onLocalRaw(D, raw(i, 240 + i, i * 1000L));
        assertEquals(5, buffer.rows());
        int before = up.of("DDATA").size();

        engine.onState(state(true, 300));
        assertEquals(State.REPLAYING, engine.state());
        assertEquals(2, up.of("NBIRTH").size(), "rebirth on every STATE online");
        // 재전송 중 들어온 실시간 데이터는 버퍼 뒤에 붙는다
        engine.onLocalRaw(D, raw(7, 250, 7000));
        assertEquals(6, buffer.rows());
        engine.replayStep(4);
        engine.replayStep(4);
        assertEquals(State.ONLINE, engine.state());
        assertEquals(0, buffer.rows());

        List<Msg> replayed = up.of("DDATA").subList(before, up.of("DDATA").size());
        assertEquals(6, replayed.size());
        long expected = 2;
        int lastSeq = -1;
        for (Msg m : replayed) {
            Payload p = m.sp();
            Payload.Metric counter = p.getMetricsList().stream().filter(x -> SparkplugCodec.getValue(x) instanceof Long).findFirst().orElseThrow();
            assertEquals(expected++, counter.getLongValue(), "replay keeps FIFO order");
            assertTrue(counter.getIsHistorical());
            if (lastSeq >= 0) assertEquals((lastSeq + 1) % 256, p.getSeq());
            lastSeq = (int) p.getSeq();
        }
        assertEquals(6, engine.replayed.get());
    }

    @Test
    void failedReplayKeepsRows() {
        goOnline();
        engine.onState(state(false, 200));
        engine.onLocalRaw(D, raw(2, 1, 2000));
        engine.onState(state(true, 300));
        up.fail = true;
        assertEquals(0, engine.replayStep(10));
        assertEquals(1, buffer.rows());
        assertEquals(State.REPLAYING, engine.state());
        up.fail = false;
        engine.replayStep(10);
        assertEquals(0, buffer.rows());
    }

    @Test
    void disconnectBuffersAndBdSeqIncrementsAndPersists() throws Exception {
        goOnline();
        engine.onDisconnected();
        assertEquals(State.DISCONNECTED, engine.state());
        engine.onLocalRaw(D, raw(5, 1, 1));
        assertEquals(1, buffer.rows());

        long bd = engine.nextBdSeq();
        assertEquals(1, bd);
        engine.onConnected(bd);
        engine.onState(state(true, 100)); // 같은 retained STATE를 다시 받음
        Payload nbirth = up.of("NBIRTH").get(1).sp();
        assertEquals(1L, SparkplugCodec.bdSeq(nbirth));
        assertEquals(1L, SparkplugCodec.bdSeq(SparkplugCodec.decode(engine.ndeathPayload(bd))));

        // 재기동: 새 엔진도 bdSeq를 이어 간다
        assertEquals(2, newEngine(0).nextBdSeq());
    }

    @Test
    void definitionsSurviveRestartSoQueuedRawIsNotDropped() {
        engine.onLocalBirth(D, birth());
        UplinkEngine restarted = newEngine(0);
        restarted.onConnected(restarted.nextBdSeq());
        restarted.onLocalRaw(D, raw(9, 1, 1)); // 로컬 버스 큐에서 birth보다 먼저 도착
        assertEquals(0, restarted.collectErrors.get());
        assertEquals(1, buffer.rows());
        restarted.onLocalBirth(D, birth()); // 같은 정의 → 변화 없음
        restarted.onState(state(true, 100));
        restarted.replayStep(10);
        assertEquals(State.ONLINE, restarted.state());
        assertEquals(1, up.of("DBIRTH").size());
    }

    @Test
    void staleStateIgnored() {
        goOnline();
        engine.onState(state(false, 50)); // 이전 세션의 늦은 STATE
        assertEquals(State.ONLINE, engine.state());
    }

    @Test
    void rebirthOnNcmd() throws Exception {
        goOnline();
        engine.onLocalRaw(D, raw(1, 1, 1));
        engine.onNcmd(SparkplugCodec.rebirthCommand(1));
        assertEquals(2, up.of("NBIRTH").size());
        assertEquals(0, up.of("NBIRTH").get(1).sp().getSeq());
        assertEquals(1, up.of("DBIRTH").get(1).sp().getSeq());
        Payload dbirth = up.of("DBIRTH").get(1).sp();
        assertEquals(1L, SparkplugCodec.getValue(dbirth.getMetrics(1)), "DBIRTH carries current values");
        assertEquals(1, engine.rebirths.get());
        assertEquals(State.ONLINE, engine.state());
        int before = up.of("DDATA").size();
        engine.onLocalRaw(D, raw(2, 2, 2));
        assertEquals(before + 1, up.of("DDATA").size(), "data keeps flowing after rebirth");
    }

    @Test
    void connOfflineSendsDdeathAndRebirthsOnReturn() {
        goOnline();
        engine.onLocalConn(D, Json.write(new LocalConn(false, 1, "timeout")));
        assertEquals(1, up.of("DDEATH").size());
        engine.onLocalConn(D, Json.write(new LocalConn(true, 2, null)));
        assertEquals(2, up.of("DBIRTH").size());
    }

    @Test
    void definitionChangeTriggersDbirthWithNewAlias() throws Exception {
        goOnline();
        long a1 = up.of("DBIRTH").get(0).sp().getMetrics(0).getAlias();
        engine.onLocalBirth(D, birth()); // 동일 → 무시
        assertEquals(1, up.of("DBIRTH").size());
        engine.onLocalBirth(D, Json.write(new LocalBirth(D, "modbus-tcp", 2, List.of(new TagDef("weld/current", TagType.DOUBLE, "A")))));
        Payload p = up.of("DBIRTH").get(1).sp();
        assertEquals(1, p.getMetricsCount());
        assertNotEquals(a1, p.getMetrics(0).getAlias());
    }

    @Test
    void cmdReqPassThroughUnchangedAndAckUp() {
        goOnline();
        byte[] jws = "eyJhbGciOiJFZERTQSJ9.e30.sig".getBytes(StandardCharsets.US_ASCII);
        engine.onCmdReq(jws);
        assertEquals("local/v1/cmd/req", local.msgs.get(0).topic());
        assertArrayEquals(jws, local.msgs.get(0).payload());
        assertEquals(1, local.msgs.get(0).qos());

        byte[] ack = "{\"commandId\":\"c1\",\"stage\":\"RECEIVED\"}".getBytes(StandardCharsets.UTF_8);
        engine.onLocalCmdAck(ack);
        Msg m = up.msgs.get(up.msgs.size() - 1);
        assertEquals("iiot/v1/" + G + "/" + E + "/cmd/ack", m.topic());
        assertArrayEquals(ack, m.payload());
        assertEquals(1, m.qos());
    }

    @Test
    void testModeSkipsSeq() throws Exception {
        engine = newEngine(2);
        goOnline();
        for (int i = 1; i <= 4; i++) engine.onLocalRaw(D, raw(i, i, i));
        List<Long> seqs = new ArrayList<>();
        for (Msg m : up.of("DDATA")) seqs.add(m.sp().getSeq());
        assertEquals(List.of(2L, 4L, 5L, 7L), seqs);
    }

    @Test
    void healthNdataByName() throws Exception {
        goOnline();
        engine.publishHealth();
        Payload p = up.of("NDATA").get(0).sp();
        assertTrue(p.getMetricsList().stream().anyMatch(m -> m.getName().equals("_sys/buffer_bytes")));
        assertTrue(p.getMetricsList().stream().anyMatch(m -> m.getName().equals("_sys/plc_conn") && m.getStringValue().equals("1/1")));
        long days = p.getMetricsList().stream().filter(m -> m.getName().equals("_sys/cert_days_left")).findFirst().orElseThrow().getLongValue();
        assertEquals(365, days);
    }

    @Test
    void bufferCapacityDropsOldest() throws Exception {
        try (BufferStore small = new BufferStore(dir.resolve("small"), 500)) {
            for (int i = 0; i < 20; i++) small.append(D, i, new byte[100]);
            assertTrue(small.bytes() <= 500);
            assertTrue(small.dropped() > 0);
            assertTrue(small.peek(1).get(0).createdTs() > 0, "oldest rows were dropped");
        }
    }

    @Test
    void largeDataIsSplit() {
        List<Payload.Metric> ms = new ArrayList<>();
        for (int i = 0; i < 3000; i++) ms.add(Payload.Metric.newBuilder().setAlias(i).setStringValue("x".repeat(200)).build());
        List<List<Payload.Metric>> chunks = UplinkEngine.chunks(ms);
        assertTrue(chunks.size() > 1);
        assertEquals(3000, chunks.stream().mapToInt(List::size).sum());
        for (var c : chunks) {
            assertTrue(Payload.newBuilder().addAllMetrics(c).build().getSerializedSize() <= UplinkEngine.MAX_PAYLOAD);
        }
    }
}
