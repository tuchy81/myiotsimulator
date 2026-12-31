package com.myiot.edge.uplink;

import static org.junit.jupiter.api.Assertions.*;

import com.myiot.contracts.Json;
import com.myiot.contracts.SysMetrics;
import com.myiot.contracts.payload.DataAck;
import com.myiot.contracts.payload.JidRanges;
import com.myiot.contracts.payload.LocalBirth;
import com.myiot.contracts.payload.LocalSys;
import com.myiot.contracts.payload.LocalTagValue;
import com.myiot.contracts.payload.Quality;
import com.myiot.contracts.payload.StatePayload;
import com.myiot.contracts.payload.TagDef;
import com.myiot.contracts.payload.TagType;
import com.myiot.edge.uplink.UplinkEngine.State;
import com.myiot.edge.uplink.UplinkEngineTest.FakePub;
import com.myiot.edge.uplink.UplinkEngineTest.Msg;
import com.myiot.edge.uplink.flow.StageController;
import com.myiot.edge.uplink.journal.Journal;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * B02 업링크 신뢰성: jid·tier User Property, data/ack → 확인·삭제, ack 시간 초과 재전송, 송신 윈도우·혼잡 단계,
 * 브리지 허가 속도, is_historical 규칙, N-1(ack 없음) 커서 방식, 로컬 버스 PUBACK 커밋 후 전송(F14).
 */
class AckFlowTest {
    static final String G = UplinkEngineTest.G;
    static final String E = UplinkEngineTest.E;
    static final String D = UplinkEngineTest.D;

    @TempDir Path dir;
    FakePub up;
    FakePub local;
    Journal journal;
    AtomicLong clock = new AtomicLong(1_795_399_200_000L + 600_000); // 정각 + 10분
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
        if (journal != null) journal.close();
    }

    static UplinkEngine.Config small(int windowRows) {
        return new UplinkEngine.Config(10_000, 5, 1, 0, new UplinkEngine.Flow(windowRows, 8L << 20, 0.2, 30_000, 300_000, 600_000, 5_000,
                new StageController.Thresholds(windowRows / 2, windowRows * 3 / 4, 2000, 5000, 10_000, 30_000), 50));
    }

    void birth() {
        engine.onLocalBirth(D, Json.write(new LocalBirth(D, "opcua", List.of(
                new TagDef("weld/current", TagType.FLOAT, "A"), new TagDef("run/on", TagType.BOOL, null)))));
    }

    void raw(double v) {
        rawAt(v, clock.get());
    }

    void rawAt(double v, long ts) {
        engine.onLocalRaw(D, Json.write(List.of(new LocalTagValue("weld/current", ts, v, Quality.GOOD))));
    }

    void connectOnline() {
        engine.onConnected(engine.nextBdSeq());
        engine.onState(Json.write(new StatePayload(true, clock.get())));
    }

    void ack(long from, long to) {
        ack(List.of(new long[] {from, to}), null);
    }

    void ack(List<long[]> ranges, DataAck.Backfill bf) {
        engine.onDataAck(Json.write(new DataAck(1, E, ranges, clock.get(), bf)));
    }

    List<Msg> ddata() {
        return up.of("DDATA");
    }

    static long jid(Msg m) {
        List<long[]> r = JidRanges.parse(m.props().get("jid"));
        assertEquals(1, r.size());
        return r.get(0)[0];
    }

    int runReplay(int seconds) {
        int sent = 0;
        for (int i = 0; i < seconds * 10; i++) {
            clock.addAndGet(100);
            sent += engine.replayStep();
        }
        return sent;
    }

    void tick(int seconds) {
        for (int i = 0; i < seconds; i++) {
            clock.addAndGet(1000);
            engine.tickSecond();
        }
    }

    // ---------------------------------------------------------------- User Property

    @Test
    void ddataCarriesJidAndTierButBirthsAndNdataDoNot() throws Exception {
        birth();
        connectOnline();
        raw(1);
        raw(2);
        engine.onLocalSys(Json.write(new LocalSys(clock.get(), Map.of(SysMetrics.CPU_PCT, 1.0))));
        assertTrue(up.of("NBIRTH").get(0).props().isEmpty());
        assertTrue(up.of("DBIRTH").get(0).props().isEmpty());
        assertTrue(up.of("NDATA").get(0).props().isEmpty());
        List<Msg> dd = ddata();
        assertEquals("live", dd.get(0).props().get("tier"));
        long j1 = jid(dd.get(0));
        assertEquals(j1 + 1, jid(dd.get(1)));
        assertEquals(Journal.DONE, journal.stateOf(j1), "ack가 없으면(N-1) 보낸 행은 바로 완료");
        // B02 지표가 _sys/*로 나간다
        var names = up.of("NDATA").get(0).sp().getMetricsList().stream().map(m -> m.getName()).toList();
        for (String k : List.of(SysMetrics.UPLINK_MODE, SysMetrics.SAMPLING_DIVISOR, SysMetrics.JOURNAL_UNACKED, SysMetrics.JOURNAL_UNSENT,
                SysMetrics.JOURNAL_COMPLETE_UNTIL_TS, SysMetrics.JOURNAL_RESENT, SysMetrics.ACK_RTT_P95_MS, SysMetrics.LOCALBUS_DROPPED,
                SysMetrics.BUFFER_FULL_WARN)) {
            assertTrue(names.contains("_sys/" + k), k);
        }
        assertEquals(1, up.of("NDATA").size(), "B02 이름은 NBIRTH에 정의돼 있어 재BIRTH가 없다");
    }

    @Test
    void subscribesDataAckAndHonoursSubscribeCmd() {
        assertTrue(engine.uplinkSubscriptions().contains("iiot/v1/" + G + "/" + E + "/data/ack"));
        assertTrue(engine.uplinkSubscriptions().contains("iiot/v1/" + G + "/" + E + "/cmd/req"));
        engine.applySettings(new com.myiot.contracts.edgeconfig.EdgeConfig.Uplink(false, null));
        assertFalse(engine.uplinkSubscriptions().contains("iiot/v1/" + G + "/" + E + "/cmd/req"));
        assertTrue(engine.uplinkSubscriptions().contains("iiot/v1/" + G + "/" + E + "/data/ack"));
    }

    // ---------------------------------------------------------------- N-1

    @Test
    void withoutAnyDataAckBehavesLikeCursorModel() throws Exception {
        birth();
        connectOnline();
        for (int i = 0; i < 5; i++) raw(i);
        tick(400); // ackTimeout 상한(300초)을 넘겨도
        assertFalse(engine.ackMode());
        assertEquals(0, engine.stats().journalResent(), "ack를 기다리지 않으니 재전송도 없다");
        assertEquals(0, engine.stats().journalUnacked());
        assertEquals(State.LIVE, engine.state());
        assertEquals("S0", engine.stats().uplinkMode());
        assertEquals(5, ddata().size());
        // 확인 기반 삭제를 하지 않는다 (보존 시간까지 둔다)
        clock.addAndGet(3_600_000);
        raw(9);
        engine.maintain();
        assertEquals(2, journal.segments().size());
    }

    // ---------------------------------------------------------------- ack → 확인 · 삭제

    @Test
    void dataAckSwitchesToAckModeMarksRowsAndDeletesCompletedSegment() throws Exception {
        birth();
        connectOnline();
        ack(List.of(), null); // 브리지 1.1이 보낸 첫 ack (빈 범위)
        assertTrue(engine.ackMode());
        clock.addAndGet(100);
        raw(1);
        raw(2);
        long j1 = jid(ddata().get(0));
        long j2 = jid(ddata().get(1));
        assertEquals(Journal.SENT, journal.stateOf(j1));
        assertEquals(2, engine.unacked());
        clock.addAndGet(250);
        ack(j1, j2);
        assertEquals(Journal.ACKED, journal.stateOf(j1));
        assertEquals(Journal.ACKED, journal.stateOf(j2));
        assertEquals(0, engine.unacked());
        engine.tickSecond();
        assertEquals(250, engine.stats().ackRttP95Ms());
        assertEquals(0, engine.stats().journalUnacked());
        String oldSeg = journal.segments().get(0);
        // 다음 시간 세그먼트로 넘어간 뒤 정리: 모든 행이 확인된 세그먼트는 보존 시간 전에 지운다
        clock.addAndGet(3_600_000);
        raw(3);
        engine.maintain();
        assertFalse(journal.segments().contains(oldSeg));
        assertEquals(0, journal.droppedTotal());
        assertTrue(engine.stats().journalCompleteUntilTs() > 0);
    }

    @Test
    void ackForOtherEdgeIsIgnored() {
        engine.onDataAck(Json.write(new DataAck(1, "OTHER-EDGE", List.of(), clock.get(), null)));
        assertFalse(engine.ackMode());
    }

    @Test
    void ackModeSurvivesRestartAndUnackedRowsAreResent() throws Exception {
        birth();
        connectOnline();
        ack(List.of(), null);
        raw(1);
        long j1 = jid(ddata().get(0));
        engine.tickSecond();
        newEngine(UplinkEngine.Config.DEFAULT); // 재기동: 송신·미확인 → 미송신
        assertTrue(engine.ackMode());
        assertEquals(Journal.UNSENT, journal.stateOf(j1));
        connectOnline();
        assertEquals(State.REPLAY, engine.state());
        runReplay(5);
        Msg again = ddata().stream().filter(m -> jid(m) == j1).findFirst().orElseThrow();
        assertEquals("backfill", again.props().get("tier"));
        assertTrue(again.sp().getMetrics(0).getIsHistorical());
    }

    // ---------------------------------------------------------------- 재전송

    @Test
    void unackedRowsAreResentAfterAckTimeout() throws Exception {
        birth();
        connectOnline();
        ack(List.of(), null);
        raw(1);
        raw(2);
        raw(3);
        List<Long> jids = ddata().stream().map(AckFlowTest::jid).toList();
        assertEquals(30_000, engine.ackTimeoutMs(), "표본이 없으면 하한 30초");
        tick(29);
        assertEquals(0, engine.stats().journalResent());
        assertEquals(3, engine.unacked());
        tick(1);
        assertEquals(3, engine.stats().journalResent());
        assertEquals(3, engine.stats().journalUnsent());
        assertEquals(State.REPLAY, engine.state());
        up.msgs.clear();
        runReplay(5);
        List<Msg> re = ddata();
        assertEquals(jids, re.stream().map(AckFlowTest::jid).toList(), "같은 jid로 다시 (중복만)");
        re.forEach(m -> {
            assertEquals("backfill", m.props().get("tier"));
            assertTrue(m.sp().getMetrics(0).getIsHistorical());
        });
        ack(jids.get(0), jids.get(2));
        assertEquals(0, engine.unacked());
        assertEquals(0, journal.unsentCount());
        engine.tickSecond();
        // 백필 ack 왕복이 수 초였으므로 p95 ≥ 2초 → S1 (CONGESTED)일 수 있다. 미송신·미확인은 0
        assertEquals(0, engine.stats().journalUnsent());
        assertEquals(0, engine.stats().journalUnacked());
    }

    @Test
    void ackTimeoutFollowsP95Times3WithinBounds() {
        birth();
        connectOnline();
        ack(List.of(), null);
        for (int i = 0; i < 20; i++) {
            raw(i);
            long j = jid(ddata().get(ddata().size() - 1));
            clock.addAndGet(20_000); // 왕복 20초
            ack(j, j);
        }
        assertEquals(60_000, engine.ackTimeoutMs());
        for (int i = 0; i < 20; i++) {
            raw(i);
            long j = jid(ddata().get(ddata().size() - 1));
            clock.addAndGet(200_000);
            ack(j, j);
        }
        assertEquals(300_000, engine.ackTimeoutMs(), "상한 300초");
    }

    @Test
    void reconnectInAckModeResendsUnackedImmediately() {
        birth();
        connectOnline();
        ack(List.of(), null);
        raw(1);
        raw(2);
        engine.onDisconnected();
        assertEquals(State.HOLD, engine.state());
        raw(3); // HOLD 중 기록만
        up.msgs.clear();
        clock.addAndGet(1000);
        connectOnline();
        assertEquals(State.REPLAY, engine.state());
        assertEquals(2, engine.resent.get());
        runReplay(5);
        assertEquals(3, ddata().size());
        assertTrue(ddata().stream().allMatch(m -> "backfill".equals(m.props().get("tier"))));
    }

    @Test
    void noAckForTenMinutesFallsBackToCursorMode() {
        birth();
        connectOnline();
        ack(List.of(), null);
        raw(1);
        tick(601);
        assertFalse(engine.ackMode(), "브리지가 ack를 멈췄다(하향) → 커서 방식");
        runReplay(5);
        raw(2);
        assertEquals(0, engine.unacked());
    }

    // ---------------------------------------------------------------- 윈도우 · 혼잡

    @Test
    void fullWindowCongestsSamplesAndRecoversOneStepAtATime() throws Exception {
        newEngine(small(10));
        birth();
        connectOnline();
        ack(List.of(), null);
        for (int i = 0; i < 15; i++) raw(i);
        assertEquals(10, ddata().size(), "미확인 10건(윈도우)에서 멈춘다");
        assertEquals(State.CONGESTED, engine.state());
        assertEquals(5, journal.unsentCount());
        engine.tickSecond();
        assertEquals(2, engine.stage(), "미확인 ≥ 3/4 → S2 (즉시)");
        // 즉시 예외(Boolean 변화)는 윈도우와 무관하게 jid 없이 나간다
        engine.onLocalRaw(D, Json.write(List.of(new LocalTagValue("run/on", clock.get(), false, Quality.GOOD))));
        engine.onLocalRaw(D, Json.write(List.of(new LocalTagValue("run/on", clock.get(), true, Quality.GOOD))));
        Msg ex = ddata().get(ddata().size() - 1);
        assertNull(ex.props().get("jid"));
        assertEquals("live", ex.props().get("tier"));
        // 포화 10초 → S3
        tick(10);
        assertEquals(3, engine.stage());
        assertEquals(60, engine.stats().samplingDivisor());
        assertEquals("S3", engine.stats().uplinkMode());
        // ack가 오면 윈도우가 비고 백필이 돈다 (실시간 예약 20% → 백필은 8건까지)
        List<Long> sent = ddata().stream().filter(m -> m.props().containsKey("jid")).map(AckFlowTest::jid).toList();
        ack(sent.get(0), sent.get(sent.size() - 1));
        up.msgs.clear();
        runReplay(10);
        assertTrue(ddata().size() <= 8 && ddata().size() > 0, "backfill " + ddata().size());
        // 단계는 한 단계씩, 바뀐 뒤 30초 이상 지나야 내려간다 (왕복 p95는 최근 60초 표본만 본다)
        long lastChange = clock.get();
        int prev = engine.stage();
        for (int i = 0; i < 300 && engine.stage() > 0; i++) {
            List<Long> open = ddata().stream().filter(m -> m.props().containsKey("jid")).map(AckFlowTest::jid).toList();
            if (!open.isEmpty()) ack(open.get(0), open.get(open.size() - 1));
            up.msgs.clear();
            clock.addAndGet(1000);
            engine.replayStep();
            engine.tickSecond();
            if (engine.stage() != prev) {
                assertEquals(prev - 1, engine.stage(), "한 단계씩");
                assertTrue(clock.get() - lastChange >= 30_000, "30초 유지 뒤");
                lastChange = clock.get();
                prev = engine.stage();
            }
        }
        assertEquals(0, engine.stage());
        List<Long> open = ddata().stream().filter(m -> m.props().containsKey("jid")).map(AckFlowTest::jid).toList();
        if (!open.isEmpty()) ack(open.get(0), open.get(open.size() - 1));
        runReplay(5);
        open = ddata().stream().filter(m -> m.props().containsKey("jid")).map(AckFlowTest::jid).toList();
        if (!open.isEmpty()) ack(open.get(0), open.get(open.size() - 1));
        engine.tickSecond();
        assertEquals(0, journal.unsentCount());
        assertEquals(State.LIVE, engine.state());
    }

    @Test
    void samplingAtS1SendsOneInFiveLiveAndBackfillsTheRest() throws Exception {
        newEngine(small(10)); // S1: 미확인 ≥ 5
        birth();
        connectOnline();
        ack(List.of(), null);
        for (int i = 0; i < 6; i++) raw(i);
        engine.tickSecond();
        assertEquals(1, engine.stage());
        List<Long> first = ddata().stream().map(AckFlowTest::jid).toList();
        ack(first.get(0), first.get(first.size() - 1)); // 윈도우 비움, 단계는 30초 유지
        up.msgs.clear();
        for (int i = 0; i < 10; i++) raw(100 + i);
        List<Msg> live = ddata().stream().filter(m -> "live".equals(m.props().get("tier"))).toList();
        assertEquals(2, live.size(), "1/5");
        assertEquals(8, journal.unsentCount(), "나머지는 백필 대상");
    }

    // ---------------------------------------------------------------- 백필 속도 · is_historical

    @Test
    void backfillRateObeysBridgeGrant() throws Exception {
        birth();
        for (int i = 0; i < 300; i++) raw(i); // HOLD에서 쌓임
        connectOnline();
        ack(List.of(), new DataAck.Backfill(false, 0));
        assertEquals(0, runReplay(5), "허가 없음 → 백필하지 않는다");
        int rowBytes = journal.readUnsent(0, 1).get(0).payload().length;
        ack(List.of(), new DataAck.Backfill(true, 1)); // 1KB/s
        int sent = 0;
        for (int s = 0; s < 10; s++) {
            sent += runReplay(1);
            List<Long> open = ddata().stream().filter(m -> "backfill".equals(m.props().get("tier"))).map(AckFlowTest::jid).toList();
            if (!open.isEmpty()) ack(List.of(new long[] {open.get(0), open.get(open.size() - 1)}), new DataAck.Backfill(true, 1));
        }
        long maxRows = (1024L * 11) / rowBytes + 1; // 10초 + 1초분 몰아 보내기
        assertTrue(sent <= maxRows && sent > 0, "sent " + sent + " rows of " + rowBytes + "B, max " + maxRows);
    }

    @Test
    void cursorModeBackfillUsesFiveTimesInflow() {
        birth();
        for (int i = 0; i < 200; i++) raw(i);
        clock.addAndGet(60_000);
        connectOnline();
        int replayed = 0;
        for (int s = 0; s < 10; s++) {
            for (int k = 0; k < 10; k++) {
                clock.addAndGet(100);
                if (k % 5 == 0) raw(-1); // 2건/초
                replayed += engine.replayStep();
            }
        }
        assertTrue(replayed / 10.0 <= 10.5, "replay " + replayed);
    }

    @Test
    void liveRowOlderThanFiveSecondsIsHistorical() {
        birth();
        connectOnline();
        rawAt(1, clock.get() - 6_000);
        rawAt(2, clock.get() - 1_000);
        assertTrue(ddata().get(0).sp().getMetrics(0).getIsHistorical());
        assertFalse(ddata().get(1).sp().getMetrics(0).getIsHistorical());
        assertEquals("live", ddata().get(0).props().get("tier"));
    }

    // ---------------------------------------------------------------- PUBACK 커밋 후 (F14)

    long dataRowsOnDisk() throws Exception {
        long n = 0;
        for (String seg : journal.segments()) {
            try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + dir.resolve(seg + ".db"));
                 Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM msg WHERE kind = 1")) {
                rs.next();
                n += rs.getLong(1);
            }
        }
        return n;
    }

    Runnable rawMsg(UplinkEngine e, double v) {
        byte[] p = Json.write(List.of(new LocalTagValue("weld/current", clock.get(), v, Quality.GOOD)));
        return () -> e.onLocalRaw(D, p);
    }

    @Test
    void localPubackIsSentOnlyAfterJournalCommit() throws Exception {
        birth();
        engine.tickSecond(); // 정의 기록 커밋
        List<Long> seenOnDiskAtAck = new ArrayList<>();
        AtomicInteger acked = new AtomicInteger();
        for (int i = 0; i < 3; i++) {
            engine.localReceived(() -> {
                acked.incrementAndGet();
                try {
                    seenOnDiskAtAck.add(dataRowsOnDisk());
                } catch (Exception ex) {
                    throw new IllegalStateException(ex);
                }
            }, rawMsg(engine, i));
        }
        assertEquals(0, acked.get(), "커밋 전에는 PUBACK을 보내지 않는다");
        assertEquals(3, engine.pendingLocalAcks());
        engine.flushLocalAcks(); // 100ms 주기
        assertEquals(3, acked.get());
        assertEquals(List.of(3L, 3L, 3L), seenOnDiskAtAck, "PUBACK 시점에 행이 이미 디스크(다른 연결)에서 보인다");
        // 저널에 쓰지 않는 메시지(명령 ACK)는 커밋 대기가 없으면 바로
        engine.localReceived(acked::incrementAndGet, () -> engine.onLocalCmdAck("{}".getBytes()));
        assertEquals(4, acked.get());
        // 대기 50건에 닿으면 1초를 기다리지 않고 커밋
        AtomicInteger batch = new AtomicInteger();
        for (int i = 0; i < 50; i++) engine.localReceived(batch::incrementAndGet, rawMsg(engine, i));
        assertEquals(50, batch.get());
    }

    /** 점검 B-05: journal.commitMs(IIOT_JOURNAL_COMMIT_MS)가 커밋 간격이 된다. 1초 주기 일(tickSecond(false))은 커밋하지 않는다. */
    @Test
    void commitIntervalComesFromJournalCommitMs() throws Exception {
        assertEquals(1000, UplinkRuntime.commitInterval(1000));
        assertEquals(250, UplinkRuntime.commitInterval(250));
        assertEquals(100, UplinkRuntime.commitInterval(0), "계약 하한(100ms)보다 작으면 100");
        birth();
        engine.tickSecond();
        AtomicInteger acked = new AtomicInteger();
        engine.localReceived(acked::incrementAndGet, rawMsg(engine, 1));
        engine.tickSecond(false);
        assertEquals(0, acked.get(), "실행부는 커밋을 commitTick(commitMs 간격)에 맡긴다");
        engine.commitTick();
        assertEquals(1, acked.get(), "commitTick이 커밋하고 PUBACK을 내보낸다");
    }

    @Test
    void killBeforeCommitLosesNothingBecauseLocalBusRedelivers() throws Exception {
        birth();
        engine.tickSecond();
        long before = dataRowsOnDisk();
        AtomicInteger acked = new AtomicInteger();
        List<byte[]> inFlight = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            byte[] p = Json.write(List.of(new LocalTagValue("weld/current", clock.get(), 10.0 + i, Quality.GOOD)));
            inFlight.add(p);
            engine.localReceived(acked::incrementAndGet, () -> engine.onLocalRaw(D, p));
        }
        // kill -9: 커밋하지 않고 사라진다
        journal.abandon();
        journal = null;
        assertEquals(0, acked.get(), "PUBACK을 못 받은 메시지는 Mosquitto가 다시 보낸다");
        newEngine(UplinkEngine.Config.DEFAULT);
        assertEquals(before, dataRowsOnDisk(), "커밋 안 된 행은 없다");
        // 재접속 후 재전달
        AtomicInteger acked2 = new AtomicInteger();
        for (byte[] p : inFlight) engine.localReceived(acked2::incrementAndGet, () -> engine.onLocalRaw(D, p));
        engine.tickSecond();
        assertEquals(3, acked2.get());
        assertEquals(before + 3, dataRowsOnDisk(), "유실 0");
        assertEquals(0, engine.errors.get(), "정의는 cursor.db에서 되살아나 birth 없이도 받는다");
    }
}
