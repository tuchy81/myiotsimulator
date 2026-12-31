package com.myiot.hub.c12;

import static org.junit.jupiter.api.Assertions.*;

import com.myiot.contracts.Json;
import com.myiot.contracts.KafkaTopics;
import com.myiot.contracts.payload.Health;
import com.myiot.contracts.payload.Lifecycle;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** C12 상태 기계 (B09): ONLINE·DEGRADED·OFFLINE·MAINTENANCE, OFFLINE = NDEATH 또는 헬스 180초 무수신. */
class StateMachineTest {
    static final String S = "HHI-D01-P03", E = "WELD-EDGE-012", D = "PLC-03";
    static final long T0 = 1_798_000_000_000L;

    static Lifecycle lc(String type, String dev, Long bdSeq) {
        return new Lifecycle(type, S, E, dev, bdSeq, T0);
    }

    static StateRecord edgeOf(List<StateRecord> l) {
        return l.stream().filter(r -> r.deviceId() == null).findFirst().orElse(null);
    }

    static StateRecord devOf(List<StateRecord> l) {
        return l.stream().filter(r -> D.equals(r.deviceId())).findFirst().orElse(null);
    }

    @Test
    void birthDeathAndStaleDeath() {
        StateMachine sm = new StateMachine(StateMachine.HEALTH_TIMEOUT_MS);
        StateRecord e = edgeOf(sm.onLifecycle(lc("NBIRTH", null, 3L), T0));
        assertEquals(StateRecord.ONLINE, e.state());
        assertEquals("NBIRTH", e.reason());
        assertEquals(S + "/" + E, e.key());
        StateRecord d = devOf(sm.onLifecycle(lc("DBIRTH", D, null), T0));
        assertEquals(StateRecord.ONLINE, d.state());
        assertEquals(S + "/" + E + "/" + D, d.key());
        // 이전 세션(bdSeq 2)의 늦은 NDEATH 는 무시
        assertTrue(sm.onLifecycle(lc("NDEATH", null, 2L), T0 + 10).isEmpty());
        // 현재 bdSeq 의 NDEATH → 엣지·장치 OFFLINE
        List<StateRecord> out = sm.onLifecycle(lc("NDEATH", null, 3L), T0 + 20);
        assertEquals(StateRecord.OFFLINE, edgeOf(out).state());
        assertEquals("NDEATH", edgeOf(out).reason());
        assertEquals(StateRecord.OFFLINE, devOf(out).state());
        // NDEATH 뒤의 헬스는 되살리지 않는다 (NBIRTH 가 와야 ONLINE)
        assertTrue(sm.onHealth(S, new Health(E, T0, Map.of()), T0 + 30).isEmpty());
        assertEquals(StateRecord.ONLINE, edgeOf(sm.onLifecycle(lc("NBIRTH", null, 4L), T0 + 40)).state());
        // 장치는 DBIRTH 가 와야 ONLINE, DDEATH 면 OFFLINE
        assertEquals(StateRecord.ONLINE, devOf(sm.onLifecycle(lc("DBIRTH", D, null), T0 + 50)).state());
        assertEquals(StateRecord.OFFLINE, devOf(sm.onLifecycle(lc("DDEATH", D, null), T0 + 60)).state());
    }

    @Test
    void healthTimeoutAt180Seconds() {
        StateMachine sm = new StateMachine(StateMachine.HEALTH_TIMEOUT_MS);
        sm.onLifecycle(lc("NBIRTH", null, 1L), T0);
        sm.onLifecycle(lc("DBIRTH", D, null), T0);
        sm.onHealth(S, new Health(E, T0, Map.of("cpu_pct", 10)), T0 + 60_000);
        // 마지막 헬스(T0+60s)에서 180초까지는 그대로
        assertTrue(sm.tick(T0 + 60_000 + 180_000).isEmpty(), "정확히 180초는 아직 ONLINE");
        List<StateRecord> out = sm.tick(T0 + 60_000 + 180_001);
        assertEquals(StateRecord.OFFLINE, edgeOf(out).state());
        assertEquals("HEALTH_TIMEOUT", edgeOf(out).reason());
        assertEquals(StateRecord.OFFLINE, devOf(out).state(), "엣지가 끊기면 장치도 OFFLINE");
        assertTrue(sm.tick(T0 + 999_999).isEmpty(), "한 번만 낸다");
        // 헬스가 다시 오면 ONLINE (장치도)
        List<StateRecord> back = sm.onHealth(S, new Health(E, T0, Map.of()), T0 + 1_000_000);
        assertEquals(StateRecord.ONLINE, edgeOf(back).state());
        assertEquals(StateRecord.ONLINE, devOf(back).state());
    }

    @Test
    void degradedFromHealthMetrics() {
        StateMachine sm = new StateMachine(StateMachine.HEALTH_TIMEOUT_MS);
        sm.onLifecycle(lc("NBIRTH", null, 1L), T0);
        StateRecord e = edgeOf(sm.onHealth(S, new Health(E, T0, Map.of("plc_conn/PLC-03", false, "journal_state", "LIVE")), T0 + 1));
        assertEquals(StateRecord.DEGRADED, e.state());
        assertTrue(e.reason().contains("plc_conn/PLC-03=false"), e.reason());
        assertEquals(StateRecord.DEGRADED, edgeOf(sm.onHealth(S, new Health(E, T0, Map.of("journal_state", "CONGESTED")), T0 + 2)).state());
        assertEquals(StateRecord.DEGRADED, edgeOf(sm.onHealth(S, new Health(E, T0, Map.of("uplink_mode", "S2")), T0 + 3)).state());
        assertEquals(StateRecord.DEGRADED, edgeOf(sm.onHealth(S, new Health(E, T0, Map.of("cert_days_left", 3)), T0 + 4)).state());
        assertEquals(StateRecord.DEGRADED, edgeOf(sm.onHealth(S, new Health(E, T0, Map.of("unhealthy_cnt", 1)), T0 + 5)).state());
        StateRecord ok = edgeOf(sm.onHealth(S, new Health(E, T0, Map.of("plc_conn/PLC-03", true, "uplink_mode", "S0", "cert_days_left", 90)), T0 + 6));
        assertEquals(StateRecord.ONLINE, ok.state());
        assertTrue(sm.onHealth(S, new Health(E, T0, Map.of("uplink_mode", "S0")), T0 + 7).isEmpty(), "바뀐 게 없으면 내지 않는다");
    }

    @Test
    void maintenanceOverridesAndRestores() {
        StateMachine sm = new StateMachine(StateMachine.HEALTH_TIMEOUT_MS);
        assertNull(sm.setMaintenance(S, E, true, "x", T0), "모르는 엣지");
        sm.onLifecycle(lc("NBIRTH", null, 1L), T0);
        sm.onLifecycle(lc("DBIRTH", D, null), T0);
        List<StateRecord> m = sm.setMaintenance(S, E, true, "용접기 교체", T0 + 1);
        assertEquals(StateRecord.MAINTENANCE, edgeOf(m).state());
        assertEquals(StateRecord.ONLINE, edgeOf(m).baseState());
        assertEquals(StateRecord.MAINTENANCE, devOf(m).state());
        // 점검 중 NDEATH: 실효는 MAINTENANCE 그대로, 바탕은 OFFLINE 으로 계산
        sm.onLifecycle(lc("NDEATH", null, 1L), T0 + 2);
        StateRecord snap = sm.snapshot().stream().filter(r -> r.deviceId() == null).findFirst().orElseThrow();
        assertEquals(StateRecord.MAINTENANCE, snap.state());
        assertEquals(StateRecord.OFFLINE, snap.baseState());
        // 끄면 바탕 상태로
        List<StateRecord> off = sm.setMaintenance(S, E, false, null, T0 + 3);
        assertEquals(StateRecord.OFFLINE, edgeOf(off).state());
        assertEquals("NDEATH", edgeOf(off).reason());
    }

    @Test
    void restoreFromCompactedStateAndGrace() {
        StateMachine a = new StateMachine(StateMachine.HEALTH_TIMEOUT_MS);
        a.onLifecycle(lc("NBIRTH", null, 9L), T0);
        a.onLifecycle(lc("DBIRTH", D, null), T0);
        a.setMaintenance(S, E, true, "점검", T0);
        StateMachine b = new StateMachine(StateMachine.HEALTH_TIMEOUT_MS);
        for (StateRecord r : a.snapshot()) b.restore(Json.read(Json.write(r), StateRecord.class));
        b.graceAfterRestore(T0 + 3_600_000);
        assertTrue(b.tick(T0 + 3_600_000 + 1000).isEmpty(), "재기동 직후 곧바로 OFFLINE 을 쏟지 않는다");
        assertEquals(StateRecord.MAINTENANCE, b.snapshot().get(0).state());
        // 복원된 bdSeq 로 늦은 NDEATH 판정
        assertTrue(b.onLifecycle(lc("NDEATH", null, 8L), T0 + 3_600_000 + 2000).isEmpty());
    }

    /** B-11: 엣지가 DEGRADED 로 돌아와도 무수신(HEALTH_TIMEOUT)으로 내렸던 장치는 되살린다. */
    @Test
    void deviceLeavesHealthTimeoutEvenWhenEdgeReturnsDegraded() {
        StateMachine sm = new StateMachine(StateMachine.HEALTH_TIMEOUT_MS);
        sm.onLifecycle(lc("NBIRTH", null, 1L), T0);
        sm.onLifecycle(lc("DBIRTH", D, null), T0);
        sm.onLifecycle(lc("DBIRTH", "PLC-04", null), T0);
        sm.onLifecycle(lc("DDEATH", "PLC-04", null), T0 + 1);
        List<StateRecord> off = sm.tick(T0 + 1 + 180_001);
        assertEquals("HEALTH_TIMEOUT", devOf(off).reason());
        // 헬스가 다시 왔는데 경고가 있다 → 엣지는 DEGRADED, 장치는 OFFLINE 에 머물지 않고 ONLINE
        List<StateRecord> back = sm.onHealth(S, new Health(E, T0, Map.of("uplink_mode", "S2")), T0 + 400_000);
        assertEquals(StateRecord.DEGRADED, edgeOf(back).state());
        assertEquals(StateRecord.ONLINE, devOf(back).state());
        assertEquals("HEALTH", devOf(back).reason());
        // DDEATH 로 내려간 장치는 헬스로 되살리지 않는다 (DBIRTH 가 와야 한다)
        StateRecord dead = sm.snapshot().stream().filter(r -> "PLC-04".equals(r.deviceId())).findFirst().orElseThrow();
        assertEquals(StateRecord.OFFLINE, dead.state());
        assertEquals("DDEATH", dead.reason());
    }

    /** B-10: 발행이 실패하면 변경이 사라지지 않고 다음 판정(또는 다시 받은 배치)에서 다시 나온다. */
    @Test
    void stateChangeSurvivesPublishFailure() throws Exception {
        AtomicLong now = new AtomicLong(T0);
        StateMachine sm = new StateMachine(StateMachine.HEALTH_TIMEOUT_MS);
        StateService svc = new StateService(null, sm, new SimpleMeterRegistry(), now::get);
        List<List<StateRecord>> sent = new java.util.ArrayList<>();
        boolean[] broken = {false};
        svc.sender = out -> {
            if (broken[0]) throw new java.util.concurrent.TimeoutException("Kafka 없음");
            sent.add(List.copyOf(out));
        };
        svc.publish(svc.apply(KafkaTopics.LIFECYCLE, Json.write(lc("NBIRTH", null, 1L)), S));
        assertEquals(1, sent.size());
        assertEquals(1, svc.changes.get());

        // Kafka 가 멈춘 동안 DEGRADED 로 바뀜 → 발행 실패
        broken[0] = true;
        byte[] degraded = Json.write(new Health(E, T0, Map.of("buffer_full_warn", true)));
        List<StateRecord> out = svc.apply(KafkaTopics.HEALTH, degraded, S);
        assertEquals(StateRecord.DEGRADED, out.get(0).state());
        assertThrows(java.util.concurrent.TimeoutException.class, () -> svc.publish(out));
        assertEquals(1, svc.changes.get(), "확인되지 않은 것은 세지 않는다");
        // 커밋되지 않은 배치를 다시 받으면 같은 변경이 다시 나온다 (예전에는 '이미 냈다'고 보고 버렸다)
        List<StateRecord> again = svc.apply(KafkaTopics.HEALTH, degraded, S);
        assertEquals(1, again.size());
        assertEquals(StateRecord.DEGRADED, again.get(0).state());
        assertThrows(java.util.concurrent.TimeoutException.class, () -> svc.publish(again));
        assertThrows(java.util.concurrent.TimeoutException.class, svc::tick, "5초 판정도 다시 시도한다");

        // Kafka 복구 → 다음 판정에서 밀린 변경이 나가고, 그 뒤로는 다시 내지 않는다
        broken[0] = false;
        now.set(T0 + 5000);
        svc.tick();
        assertEquals(2, sent.size());
        assertEquals(StateRecord.DEGRADED, sent.get(1).get(0).state());
        assertEquals(2, svc.changes.get());
        svc.tick();
        assertEquals(2, sent.size(), "확인된 뒤에는 한 번만");
        assertTrue(svc.apply(KafkaTopics.HEALTH, degraded, S).isEmpty());
    }

    @Test
    void confirmAndRollbackKeepSinceOfTheConfirmedState() {
        StateMachine sm = new StateMachine(StateMachine.HEALTH_TIMEOUT_MS);
        List<StateRecord> birth = sm.onLifecycle(lc("NBIRTH", null, 1L), T0);
        sm.confirm(birth);
        List<StateRecord> a = sm.onHealth(S, new Health(E, T0, Map.of("cert_days_left", 1)), T0 + 10);
        sm.rollback(a);                                             // DEGRADED 발행 실패
        List<StateRecord> b = sm.onHealth(S, new Health(E, T0, Map.of()), T0 + 20);   // 그 사이 다시 정상
        // 확인된 상태(ONLINE·NBIRTH)와 사유만 다르다 → 상태가 안 바뀌었으므로 since 는 처음 그대로
        assertEquals(StateRecord.ONLINE, edgeOf(b).state());
        assertEquals(T0, edgeOf(b).since());
    }

    @Test
    void serviceAppliesKafkaRecords() {
        AtomicLong now = new AtomicLong(T0);
        StateService svc = new StateService(null, new StateMachine(StateMachine.HEALTH_TIMEOUT_MS), new SimpleMeterRegistry(), now::get);
        List<StateRecord> out = svc.apply(KafkaTopics.LIFECYCLE, Json.write(lc("NBIRTH", null, 1L)), S);
        assertEquals(StateRecord.ONLINE, out.get(0).state());
        // 헬스의 사이트는 헤더에서
        out = svc.apply(KafkaTopics.HEALTH, Json.write(new Health(E, T0, Map.of("buffer_full_warn", true))), S);
        assertEquals(StateRecord.DEGRADED, out.get(0).state());
        assertTrue(svc.apply(KafkaTopics.HEALTH, "not json".getBytes(), S).isEmpty());
        assertEquals(1, svc.parseErrors.get());
    }
}
