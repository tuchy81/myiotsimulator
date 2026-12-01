package com.myiot.site.bridge;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.eclipse.tahu.protobuf.SparkplugBProto.Payload;
import org.junit.jupiter.api.Test;

/** 메시지 흐름 추적 (스펙 04 §8.2.2, S4-22): 최근 200건, 최대 5대, 30분 뒤 자동 중지, 머리 정보만. */
class MessageTraceTest {
    final AtomicLong now = new AtomicLong(1_000_000);
    final MessageTrace trace = new MessageTrace(30 * 60_000, now::get);

    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> entries(Map<String, Object> view) {
        return (List<Map<String, Object>>) view.get("entries");
    }

    @Test
    void offByDefaultAndRecordsOnlyTracedEdge() {
        assertNull(trace.record("E1", "DDATA", "D1", 1L, 100, false));
        assertEquals(false, trace.view("E1").get("active"));
        trace.start("E1");
        assertNotNull(trace.record("E1", "DDATA", "D1", 1L, 100, false));
        assertNull(trace.record("E2", "DDATA", "D1", 1L, 100, false));
        assertEquals(1, entries(trace.view("E1")).size());
        assertTrue(entries(trace.view("E2")).isEmpty());
    }

    @Test
    void ringKeepsLast200NewestFirst() {
        trace.start("E1");
        for (long i = 0; i < 250; i++) {
            now.incrementAndGet();
            trace.record("E1", "DDATA", "D1", i % 256, 10, false);
        }
        List<Map<String, Object>> e = entries(trace.view("E1"));
        assertEquals(MessageTrace.RING_SIZE, e.size());
        assertEquals(249L, e.get(0).get("seq"));
        assertEquals(50L, e.get(199).get("seq"));
    }

    @Test
    void sixthEdgeIsRejectedUntilOneStops() {
        for (int i = 1; i <= 5; i++) trace.start("E" + i);
        assertThrows(MessageTrace.LimitExceeded.class, () -> trace.start("E6"));
        // 이미 추적 중인 엣지를 다시 켜는 것은 된다 (끝나는 시각만 다시 잡는다)
        assertEquals(true, trace.start("E3").get("active"));
        assertTrue(trace.stop("E1"));
        assertFalse(trace.stop("E1"));
        assertEquals(true, trace.start("E6").get("active"));
        assertEquals(5, trace.active().size());
    }

    @Test
    void stopsItselfAfterTtlAndDropsEntries() {
        trace.start("E1");
        trace.record("E1", "NDATA", null, 1L, 10, false);
        now.addAndGet(30 * 60_000 - 1);
        assertTrue(trace.isActive("E1"));
        now.addAndGet(1);
        assertFalse(trace.isActive("E1"));
        assertNull(trace.record("E1", "NDATA", null, 2L, 10, false));
        Map<String, Object> v = trace.view("E1");
        assertEquals(false, v.get("active"));
        assertTrue(entries(v).isEmpty());
        // 만료된 자리는 다른 엣지가 쓸 수 있다
        for (int i = 2; i <= 6; i++) trace.start("E" + i);
        assertEquals(5, trace.active().size());
    }

    @Test
    void entryHoldsHeaderFieldsOnlyAndKafkaResult() {
        trace.start("E1");
        MessageTrace.Entry e = trace.record("E1", "DDATA", "PLC-03", 7L, 1234, true);
        Map<String, Object> m = entries(trace.view("E1")).get(0);
        assertEquals(Set.of("ts", "msgType", "deviceId", "seq", "size", "isHistorical", "kafka", "kafkaLatencyMs"), m.keySet());
        assertEquals(MessageTrace.PENDING, m.get("kafka"));
        e.kafka(MessageTrace.OK, 12L);
        m = entries(trace.view("E1")).get(0);
        assertEquals("OK", m.get("kafka"));
        assertEquals(12L, m.get("kafkaLatencyMs"));
        assertEquals(true, m.get("isHistorical"));
        assertEquals(1234, m.get("size"));
    }

    @Test
    void historicalFlagIsReadWithoutValues() {
        assertNull(UplinkRouter.historical(null));
        Payload live = Payload.newBuilder().addMetrics(Payload.Metric.newBuilder().setName("a").setIntValue(1)).build();
        Payload replay = Payload.newBuilder().addMetrics(Payload.Metric.newBuilder().setName("a").setIntValue(1))
                .addMetrics(Payload.Metric.newBuilder().setName("b").setIsHistorical(true).setIntValue(2)).build();
        assertEquals(false, UplinkRouter.historical(live));
        assertEquals(true, UplinkRouter.historical(replay));
    }
}
