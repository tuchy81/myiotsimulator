package com.myiot.site.bridge;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.myiot.contracts.Json;
import com.myiot.contracts.payload.JidRanges;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * data/ack 병합·발행 (B02): 1초 주기 또는 엣지별 1,000건, 범위 병합, 발행 실패 시 버림,
 * 조각(같은 jid의 DDATA 여러 개)은 모든 조각이 Kafka에 성공하고 병합 창(1초) 동안 더 오지 않아야 ack.
 */
class DataAckAggregatorTest {
    record Sent(String topic, JsonNode body) {}

    final AtomicLong now = new AtomicLong(1_000_000);
    final List<Sent> sent = new ArrayList<>();
    final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    boolean connected = true;
    DataAckAggregator acks;

    @BeforeEach
    void setUp() {
        BackfillGovernor gov = new BackfillGovernor(BridgeProperties.Uplink.defaults(), now::get, meters);
        acks = new DataAckAggregator("HHI-D01-P03", 1000, 1000, (topic, payload) -> {
            if (!connected) return false;
            try {
                sent.add(new Sent(topic, Json.MAPPER.readTree(payload)));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            return true;
        }, gov, now::get, meters);
    }

    /** 조각 1개짜리 jid를 보내고 Kafka 성공까지. */
    void okOne(String edge, String jid) {
        acks.begin(edge, jid, JidRanges.parse(jid));
        acks.complete(edge, jid);
    }

    void afterWindow() {
        now.addAndGet(1000);
        acks.flush();
    }

    @Test
    void mergesAdjacentAndOverlappingRangesPerEdgeOnFlush() {
        okOne("E1", "1001-1050");
        okOne("E1", "1051-1060");   // 이어짐
        okOne("E1", "1063");
        okOne("E1", "1055-1064");   // 겹침
        okOne("E2", "5-9");
        acks.flush();
        assertTrue(sent.isEmpty(), "병합 창(1초) 전에는 보내지 않는다");
        afterWindow();
        assertEquals(2, sent.size());
        Sent e1 = sent.stream().filter(s -> s.topic().equals("iiot/v1/HHI-D01-P03/E1/data/ack")).findFirst().orElseThrow();
        assertEquals(1, e1.body().get("v").asInt());
        assertEquals("E1", e1.body().get("edgeNodeId").asText());
        assertEquals("[[1001,1064]]", e1.body().get("ranges").toString());
        assertEquals(1_001_000, e1.body().get("bridgeTs").asLong());
        assertFalse(e1.body().get("backfill").get("allowed").asBoolean(), "백필이 필요 없는 엣지는 허가 없음");
        afterWindow();
        assertEquals(2, sent.size(), "보낸 뒤 집합은 비워진다");
        assertEquals(2.0, meters.get("iiot.bridge.data.ack.sent").counter().count());
    }

    @Test
    void publishesAt1000ReadyEntriesWithoutWaitingForTimer() {
        okOne("E1", "1-600");
        now.addAndGet(1000);
        okOne("E1", "601-999");
        assertTrue(sent.isEmpty(), "창이 지난 것은 600건뿐");
        now.addAndGet(1000);
        okOne("E1", "1000");       // 1-999가 확인 가능해져 999건 + 방금 것(창 안) → 아직
        assertTrue(sent.isEmpty());
        now.addAndGet(1000);
        okOne("E1", "1001");       // 1-1000 = 1,000건 확인 가능 → 즉시
        assertEquals(1, sent.size(), "1,000건이면 주기를 기다리지 않는다");
        assertEquals("[[1,1000]]", sent.get(0).body().get("ranges").toString());
        afterWindow();
        assertEquals("[[1001,1001]]", sent.get(1).body().get("ranges").toString());
    }

    @Test
    void chunkedRowIsAckedOnlyAfterAllChunksSucceed() {
        // 한 저널 행 jid 77이 DDATA 3조각으로 나뉘었다
        acks.begin("E1", "77", JidRanges.parse("77"));
        acks.begin("E1", "77", JidRanges.parse("77"));
        acks.complete("E1", "77");                 // 1조각 성공
        afterWindow();
        assertTrue(sent.isEmpty(), "2조각이 아직 Kafka 응답 전");
        acks.begin("E1", "77", JidRanges.parse("77")); // 3조각 도착
        acks.complete("E1", "77");
        acks.complete("E1", "77");
        acks.flush();
        assertTrue(sent.isEmpty(), "마지막 조각을 본 뒤 병합 창이 지나야 한다");
        now.addAndGet(999);
        acks.flush();
        assertTrue(sent.isEmpty());
        now.addAndGet(1);
        acks.flush();
        assertEquals(1, sent.size());
        assertEquals("[[77,77]]", sent.get(0).body().get("ranges").toString());
    }

    @Test
    void poisonedJidIsNeverAckedEvenIfOtherChunksSucceed() {
        acks.begin("E1", "88", JidRanges.parse("88"));
        acks.poison("E1", "88");                   // 다른 조각은 BIRTH 없음으로 버려짐
        acks.complete("E1", "88");
        okOne("E1", "89");
        afterWindow();
        assertEquals("[[89,89]]", sent.get(0).body().get("ranges").toString());
        // 늦게 온 같은 jid 조각도 ack하지 않는다 (poison을 기억)
        acks.begin("E1", "88", JidRanges.parse("88"));
        acks.complete("E1", "88");
        afterWindow();
        assertEquals(1, sent.size());
        assertEquals(1L, acks.stats().get("jidPoisoned"));
    }

    @Test
    void gapsStaySeparateRanges() {
        okOne("E1", "1-3");
        okOne("E1", "7");
        okOne("E1", "5");
        afterWindow();
        assertEquals("[[1,3],[5,5],[7,7]]", sent.get(0).body().get("ranges").toString());
    }

    @Test
    void failedPublishIsDiscardedNotRetried() {
        connected = false;
        okOne("E1", "1-10");
        afterWindow();
        assertTrue(sent.isEmpty());
        assertEquals(10L, acks.stats().get("jidDiscarded"));
        connected = true;
        afterWindow();
        assertTrue(sent.isEmpty(), "엣지가 ackTimeout 뒤 다시 보낸다 — 브리지는 다시 보내지 않는다");
    }

    @Test
    void clearDropsPendingOnLeadershipLoss() {
        acks.begin("E1", "1-10", JidRanges.parse("1-10"));
        acks.clear();
        acks.complete("E1", "1-10");               // clear 뒤에 끝난 조각
        afterWindow();
        assertTrue(sent.isEmpty());
    }
}
