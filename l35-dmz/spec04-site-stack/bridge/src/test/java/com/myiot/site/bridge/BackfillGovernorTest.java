package com.myiot.site.bridge;

import static org.junit.jupiter.api.Assertions.*;

import com.myiot.contracts.payload.DataAck;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** 백필 허가 (B02): 사이트 동시 10대, 256KB/s, 발행 지연 p95 < 200ms면 1MB/s, 실시간 지연 p95 ≥ 1초면 신규 허가 중단. */
class BackfillGovernorTest {
    final AtomicLong now = new AtomicLong(10_000_000);
    final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    BackfillGovernor gov;

    @BeforeEach
    void setUp() {
        gov = new BackfillGovernor(BridgeProperties.Uplink.defaults(), now::get, meters);
    }

    @Test
    void edgeWithoutBacklogGetsNoGrant() {
        DataAck.Backfill b = gov.grantFor("E1");
        assertFalse(b.allowed());
        assertEquals(0, b.maxKBps());
        gov.onHealth("E1", 0);
        assertFalse(gov.grantFor("E1").allowed());
    }

    @Test
    void atMostTenConcurrentGrantsPerSite() {
        for (int i = 0; i < 12; i++) gov.onHealth("E" + i, 500);
        int allowed = 0;
        for (int i = 0; i < 12; i++) if (gov.grantFor("E" + i).allowed()) allowed++;
        assertEquals(10, allowed);
        assertFalse(gov.grantFor("E10").allowed());
        assertEquals(10.0, meters.get("iiot.bridge.backfill.granted.edges").gauge().value());
        // 한 대가 다 보내면(journal_unsent 0, 백필 DDATA 없음) 자리가 난다
        gov.onHealth("E0", 0);
        assertTrue(gov.grantFor("E10").allowed());
        assertEquals(10, gov.grantedCount());
    }

    @Test
    void grantKeptWhileBackfillTrafficContinuesAndReleasedAfterIdle() {
        gov.onHealth("E1", 100);
        assertTrue(gov.grantFor("E1").allowed());
        gov.onHealth("E1", 0);
        gov.onDdata("E1", "backfill", 1000);
        assertTrue(gov.grantFor("E1").allowed(), "최근 30초 안에 백필 DDATA가 있으면 유지");
        now.addAndGet(BackfillGovernor.BACKFILL_ACTIVE_MS + 1);
        assertFalse(gov.grantFor("E1").allowed(), "백필이 멈추고 저널도 비었으면 거둔다");
        assertEquals(0, gov.grantedCount());
    }

    @Test
    void liveDdataDoesNotCountAsBacklog() {
        gov.onDdata("E1", "live", 1000);
        assertFalse(gov.grantFor("E1").allowed());
    }

    @Test
    void staleHealthDoesNotKeepAskingForBackfill() {
        gov.onHealth("E1", 100);
        now.addAndGet(BackfillGovernor.HEALTH_VALID_MS + 1);
        assertFalse(gov.grantFor("E1").allowed());
    }

    @Test
    void rateIs256ByDefaultAnd1MBWhenProduceLatencyLow() {
        gov.onHealth("E1", 100);
        assertEquals(256, gov.grantFor("E1").maxKBps(), "지연 표본이 없으면 기본 속도");
        for (int i = 0; i < 100; i++) gov.recordProduceLatency(50);
        assertEquals(1024, gov.grantFor("E1").maxKBps(), "p95 < 200ms → 1MB/s");
        for (int i = 0; i < 10; i++) gov.recordProduceLatency(300); // 10% 가 300ms → p95 = 300
        assertEquals(256, gov.grantFor("E1").maxKBps());
        now.addAndGet(BackfillGovernor.WINDOW_MS + 1);
        assertEquals(256, gov.grantFor("E1").maxKBps(), "창이 지나면 표본 없음 → 기본");
    }

    @Test
    void realtimeLatencyP95AboveOneSecondStopsNewGrantsButKeepsExisting() {
        gov.onHealth("E1", 100);
        assertTrue(gov.grantFor("E1").allowed());
        for (int i = 0; i < 100; i++) gov.recordProduceLatency(10);
        for (int i = 0; i < 100; i++) gov.recordRealtimeLatency(i < 90 ? 100 : 1500);
        gov.onHealth("E2", 100);
        assertFalse(gov.grantFor("E2").allowed(), "실시간 지연 p95 ≥ 1초 → 신규 허가 중단");
        DataAck.Backfill e1 = gov.grantFor("E1");
        assertTrue(e1.allowed(), "이미 받은 허가는 유지");
        assertEquals(256, e1.maxKBps(), "혼잡 중에는 기본 속도로 낮춘다");
        assertEquals(true, gov.stats().get("newGrantsStopped"));
        now.addAndGet(BackfillGovernor.WINDOW_MS + 1);
        gov.onHealth("E2", 100);
        assertTrue(gov.grantFor("E2").allowed(), "지연이 풀리면 다시 허가");
    }

    @Test
    void resetDropsAllGrants() {
        gov.onHealth("E1", 100);
        assertTrue(gov.grantFor("E1").allowed());
        gov.reset();
        assertEquals(0, gov.grantedCount());
    }
}
