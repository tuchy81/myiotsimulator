package com.myiot.site.bridge;

import static org.junit.jupiter.api.Assertions.*;

import com.myiot.contracts.MsgType;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** seq 연속성과 Rebirth 60초 제한 (스펙 04 §5.2, S4-07). */
class EdgeSessionsTest {
    final AtomicLong now = new AtomicLong(1_000_000);
    final List<String> sent = new ArrayList<>();
    boolean connected = true;
    EdgeSessions sessions;

    @BeforeEach
    void setUp() {
        sessions = new EdgeSessions(60_000, (edge, ts) -> {
            if (!connected) return false;
            sent.add(edge);
            return true;
        }, new BridgeEvents(), new SimpleMeterRegistry(), now::get);
    }

    @Test
    void inOrderSequenceWithWrapCausesNoRebirth() {
        sessions.onMessage(MsgType.NBIRTH, "E1", null, 0L, 3L);
        sessions.onMessage(MsgType.DBIRTH, "E1", "D1", 1L, null);
        for (long s = 2; s < 600; s++) sessions.onMessage(MsgType.DDATA, "E1", "D1", s % 256, null);
        assertEquals(0, sessions.get("E1").gapCount);
        assertTrue(sent.isEmpty());
    }

    @Test
    void gapTriggersOneRebirthPer60Seconds() {
        sessions.onMessage(MsgType.NBIRTH, "E1", null, 0L, 3L);
        sessions.onMessage(MsgType.DBIRTH, "E1", "D1", 1L, null);
        sessions.onMessage(MsgType.DDATA, "E1", "D1", 3L, null); // 2 누락 → Rebirth
        now.addAndGet(30_000);
        sessions.onMessage(MsgType.DDATA, "E1", "D1", 5L, null); // 3,4 누락 — 60초 안이라 보내지 않음
        now.addAndGet(29_999);
        sessions.onMessage(MsgType.DDATA, "E1", "D1", 9L, null); // 아직 59.999초
        assertEquals(3, sessions.get("E1").gapCount);
        assertEquals(List.of("E1"), sent);
        now.addAndGet(1);
        sessions.onMessage(MsgType.DDATA, "E1", "D1", 20L, null); // 60초 경과 → 다시 보냄
        assertEquals(List.of("E1", "E1"), sent);
    }

    @Test
    void limitIsPerEdge() {
        sessions.onMessage(MsgType.DDATA, "E1", "D1", 7L, null); // BIRTH 전 데이터 → Rebirth
        sessions.onMessage(MsgType.DDATA, "E2", "D1", 7L, null);
        sessions.onMessage(MsgType.DDATA, "E1", "D1", 8L, null);
        assertEquals(List.of("E1", "E2"), sent);
    }

    @Test
    void nbirthResetsSeqAndStaleNdeathIsIgnored() {
        sessions.onMessage(MsgType.NBIRTH, "E1", null, 0L, 1L);
        sessions.onMessage(MsgType.DDATA, "E1", "D1", 1L, null);
        sessions.onMessage(MsgType.NBIRTH, "E1", null, 0L, 2L); // 재접속
        sessions.onMessage(MsgType.NDEATH, "E1", null, null, 1L); // 이전 연결의 늦은 Will
        assertTrue(sessions.get("E1").online);
        sessions.onMessage(MsgType.DBIRTH, "E1", "D1", 1L, null);
        assertEquals(0, sessions.get("E1").gapCount);
        sessions.onMessage(MsgType.NDEATH, "E1", null, null, 2L);
        assertFalse(sessions.get("E1").online);
    }

    @Test
    void notSentWhenDisconnectedDoesNotConsumeTheLimit() {
        connected = false;
        assertFalse(sessions.manualRebirth("E1"));
        connected = true;
        assertTrue(sessions.manualRebirth("E1"));
        assertFalse(sessions.manualRebirth("E1"));
    }

    @Test
    void forcedRebirthAfterSessionPurgeIgnoresThe60SecondLimit() {
        sessions.onMessage(MsgType.NBIRTH, "E1", null, 0L, 3L);
        assertTrue(sessions.manualRebirth("E1"));
        assertFalse(sessions.manualRebirth("E1"), "수동 Rebirth는 60초 제한");
        assertTrue(sessions.forcedRebirth("E1"), "세션 큐를 비운 뒤에는 제한 없이 보낸다 (스펙 04 §8.2.1)");
        assertEquals(List.of("E1", "E1"), sent);
        connected = false;
        assertFalse(sessions.forcedRebirth("E1"), "연결이 없으면 보내지 못한다");
    }

    @Test
    void warmCacheLetsStandbyAcceptDataWithoutRebirthAndTakesFirstSeqAsBaseline() {
        sessions.warm(MsgType.NBIRTH, "E1", null, 7L, java.util.Map.of(1L, "_sys/cpu_pct"));
        sessions.warm(MsgType.DBIRTH, "E1", "D1", null, null);
        assertTrue(sessions.hasBirth("E1", "D1"));
        assertFalse(sessions.hasBirth("E1", "D2"));
        sessions.onMessage(MsgType.DDATA, "E1", "D1", 123L, null); // 첫 메시지 = seq 기준 (gap 아님)
        sessions.onMessage(MsgType.DDATA, "E1", "D1", 124L, null);
        assertEquals(0, sessions.get("E1").gapCount);
        assertTrue(sent.isEmpty());
        sessions.onMessage(MsgType.DDATA, "E1", "D1", 126L, null);
        assertEquals(1, sessions.get("E1").gapCount, "기준이 잡힌 뒤에는 gap 검사");
    }

    @Test
    void warmDoesNotOverrideLiveBirthButLeadershipLossAllowsRefresh() {
        sessions.onMessage(MsgType.NBIRTH, "E1", null, 0L, 3L);
        sessions.warm(MsgType.NBIRTH, "E1", null, 9L, null);
        assertEquals(3L, sessions.get("E1").bdSeq, "MQTT로 받은 BIRTH가 우선");
        sessions.onLeadershipLost();
        sessions.warm(MsgType.NBIRTH, "E1", null, 9L, null);
        assertEquals(9L, sessions.get("E1").bdSeq);
        sessions.onMessage(MsgType.DDATA, "E1", "D1", 50L, null);
        assertEquals(0, sessions.get("E1").gapCount, "리더를 잃은 뒤 seq 기준은 비워진다");
    }

    @Test
    void dbirthRequiredPerDeviceAndDdeathClearsIt() {
        sessions.onMessage(MsgType.NBIRTH, "E1", null, 0L, 3L);
        assertTrue(sessions.hasBirth("E1", null));
        assertFalse(sessions.hasBirth("E1", "D1"));
        sessions.onMessage(MsgType.DBIRTH, "E1", "D1", 1L, null);
        assertTrue(sessions.hasBirth("E1", "D1"));
        sessions.onMessage(MsgType.DDEATH, "E1", "D1", 2L, null);
        assertFalse(sessions.hasBirth("E1", "D1"));
        sessions.onMessage(MsgType.NDEATH, "E1", null, null, 3L);
        assertFalse(sessions.hasBirth("E1", null));
    }
}
