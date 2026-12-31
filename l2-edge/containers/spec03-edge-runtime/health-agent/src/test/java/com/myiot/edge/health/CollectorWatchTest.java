package com.myiot.edge.health;

import static org.junit.jupiter.api.Assertions.*;

import com.myiot.contracts.payload.LocalConn;
import com.myiot.edge.common.CollectorApi;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** 죽은 수집 서비스의 conn 대신 내리기 (점검 B-03): /internal/stats 무응답 3회 → conn(false, "collector unreachable"), 복귀하면 멈춘다. */
class CollectorWatchTest {
    static final List<String> OPCUA = List.of("PLC-03", "PLC-04");

    /** 로컬 버스의 retained conn (C05는 자기가 낸 것도 구독으로 다시 받는다). */
    final Map<String, LocalConn> bus = new HashMap<>();

    static CollectorApi.Stats stats(String driver, CollectorApi.Device... devs) {
        return new CollectorApi.Stats("collector-" + driver, driver, "2.0.0", "3.0.0", 0, List.of(devs));
    }

    static CollectorApi.Device dev(String id, boolean connected, String reason) {
        return new CollectorApi.Device(id, connected, reason, null, 4, 4, 0, 0, 1000);
    }

    List<LocalConn> poll(CollectorWatch w, String driver, List<String> ids, CollectorApi.Stats s, long now) {
        List<LocalConn> out = w.observe(driver, ids, s, bus::get, now);
        out.forEach(c -> bus.put(c.deviceId(), c));
        return out;
    }

    @Test
    void threeConsecutiveFailedPollsPublishUnreachableForThatDriversDevicesOnly() {
        CollectorWatch w = new CollectorWatch();
        bus.put("PLC-03", new LocalConn("PLC-03", true, 1, null));
        bus.put("PLC-04", new LocalConn("PLC-04", true, 1, null));
        bus.put("MB-01", new LocalConn("MB-01", true, 1, null));
        assertEquals(List.of(), poll(w, "opcua", OPCUA, null, 5_000));
        assertEquals(List.of(), poll(w, "modbus", List.of("MB-01"), stats("modbus", dev("MB-01", true, null)), 5_000));
        assertEquals(List.of(), poll(w, "opcua", OPCUA, null, 10_000), "2회까지는 내지 않는다 (재기동 중일 수 있다)");
        List<LocalConn> out = poll(w, "opcua", OPCUA, null, 15_000);
        assertEquals(List.of(new LocalConn("PLC-03", false, 15_000, "collector unreachable"),
                new LocalConn("PLC-04", false, 15_000, "collector unreachable")), out, "3회째(15초)에 그 드라이버의 장치 모두");
        assertEquals(Set.of("opcua"), w.unreachable());
        assertTrue(bus.get("MB-01").connected(), "답하는 다른 드라이버의 장치는 건드리지 않는다");
        // 계속 답이 없어도 다시 내지 않는다 (retained 한 번이면 된다)
        assertEquals(List.of(), poll(w, "opcua", OPCUA, null, 20_000));
        assertEquals(List.of(), poll(w, "opcua", OPCUA, null, 25_000));
    }

    @Test
    void anAnswerResetsTheCount() {
        CollectorWatch w = new CollectorWatch();
        poll(w, "opcua", OPCUA, null, 5_000);
        poll(w, "opcua", OPCUA, null, 10_000);
        assertEquals(2, w.failures("opcua"));
        assertEquals(List.of(), poll(w, "opcua", OPCUA, stats("opcua", dev("PLC-03", true, null), dev("PLC-04", true, null)), 15_000));
        assertEquals(0, w.failures("opcua"));
        assertEquals(List.of(), poll(w, "opcua", OPCUA, null, 20_000), "연속 3회가 아니면 내지 않는다");
        assertEquals(List.of(), poll(w, "opcua", OPCUA, null, 25_000));
        assertEquals(2, poll(w, "opcua", OPCUA, null, 30_000).size());
    }

    @Test
    void restartedCollectorSpeaksForItselfAndOverridingStops() {
        CollectorWatch w = new CollectorWatch();
        for (long t = 5_000; t <= 15_000; t += 5_000) poll(w, "opcua", OPCUA, null, t);
        assertFalse(bus.get("PLC-03").connected());
        // 수집 서비스가 다시 떠서 스스로 conn을 냈다 (PLC-03 연결, PLC-04 실패)
        bus.put("PLC-03", new LocalConn("PLC-03", true, 16_000, null));
        bus.put("PLC-04", new LocalConn("PLC-04", false, 16_000, "connection refused"));
        List<LocalConn> out = poll(w, "opcua", OPCUA, stats("opcua", dev("PLC-03", true, null), dev("PLC-04", false, "connection refused")), 20_000);
        assertEquals(List.of(), out, "수집 서비스가 낸 값이 있으면 C05는 아무것도 내지 않는다");
        assertEquals(Set.of(), w.unreachable());
        assertTrue(bus.get("PLC-03").connected());
        assertEquals("connection refused", bus.get("PLC-04").reason());
        // 그 뒤로는 평소처럼: 답하는 동안 내지 않는다
        assertEquals(List.of(), poll(w, "opcua", OPCUA, stats("opcua", dev("PLC-03", true, null), dev("PLC-04", false, "connection refused")), 25_000));
    }

    @Test
    void collectorThatOnlyStoppedAnsweringGetsItsStateRestored() {
        CollectorWatch w = new CollectorWatch();
        bus.put("PLC-03", new LocalConn("PLC-03", true, 1, null));
        for (long t = 5_000; t <= 15_000; t += 5_000) poll(w, "opcua", OPCUA, null, t);
        assertEquals("collector unreachable", bus.get("PLC-03").reason());
        // 죽지 않고 응답만 끊겼다가 돌아왔다: 수집 서비스는 conn을 다시 내지 않으므로 버스에는 C05가 낸 값이 남아 있다
        List<LocalConn> out = poll(w, "opcua", OPCUA, stats("opcua", dev("PLC-03", true, null), dev("PLC-04", false, "timeout")), 20_000);
        assertEquals(List.of(new LocalConn("PLC-03", true, 20_000, null), new LocalConn("PLC-04", false, 20_000, "timeout")), out,
                "남아 있는 collector unreachable을 응답의 장치 상태로 되돌린다");
        assertEquals(List.of(), poll(w, "opcua", OPCUA, stats("opcua", dev("PLC-03", true, null), dev("PLC-04", false, "timeout")), 25_000),
                "한 번 되돌린 뒤에는 대신 내지 않는다");
    }

    @Test
    void driversRemovedFromConfigAreForgotten() {
        CollectorWatch w = new CollectorWatch();
        for (long t = 5_000; t <= 15_000; t += 5_000) poll(w, "opcua", OPCUA, null, t);
        w.retain(Set.of("modbus"));
        assertEquals(Set.of(), w.unreachable());
        assertEquals(0, w.failures("opcua"));
    }
}
