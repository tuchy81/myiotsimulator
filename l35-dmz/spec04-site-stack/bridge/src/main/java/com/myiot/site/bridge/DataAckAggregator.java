package com.myiot.site.bridge;

import com.hivemq.client.mqtt.datatypes.MqttQos;
import com.myiot.contracts.Json;
import com.myiot.contracts.Topics;
import com.myiot.contracts.payload.DataAck;
import com.myiot.contracts.payload.JidRanges;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 데이터 ack 생성 (B02). 엣지별 확인 집합을 모아 1초(ackFlushMs)마다, 또는 한 엣지에 확인 가능한 jid가 1,000건(ackMaxEntries)
 * 이상이면 바로 병합해 iiot/v1/{G}/{E}/data/ack (QoS 1, retain 안 함)로 보낸다. 페이로드는 계약 DataAck이고,
 * backfill에는 BackfillGovernor의 그 엣지 허가를 싣는다.
 *
 * <p>조각 처리: 한 저널 행이 여러 DDATA 조각으로 나뉘면 조각마다 같은 jid가 붙고, 브리지는 조각이 몇 개인지 모른다. 그래서
 * jid 프로퍼티 값(문자열)마다 "진행 중 조각 수"와 "마지막으로 본 시각"을 둔다.
 * <ul>
 *   <li>{@link #begin}: DDATA를 Kafka 큐에 넣기 직전. 진행 중 +1, 마지막 본 시각 갱신.</li>
 *   <li>{@link #complete}: 그 조각의 Kafka 송신 콜백이 모두 성공. 진행 중 −1.</li>
 *   <li>{@link #poison}: 같은 jid의 조각을 하나라도 버렸다(BIRTH 없음, 내부 큐 가득). 그 jid는 ack하지 않는다.</li>
 *   <li>ack 대상 = 진행 중 0, 버린 조각 없음, 마지막 조각을 본 뒤 병합 창(ackFlushMs, 1초)이 지남.</li>
 * </ul>
 * 발행에 실패하면(연결 없음, 리더 아님) 그 집합은 버린다: 엣지는 ackTimeout 뒤 다시 보낸다(중복만 생긴다).
 * 리더가 바뀌어도 확인 집합은 넘기지 않는다 (B02 "리더 전환").
 * 같은 jid 값이 다른 문자열로(예: "5-7"과 "7") 나뉘어 오는 경우는 따로 센다 — 엣지(uplink)는 조각마다 같은 문자열을 붙인다.
 */
@Component
public class DataAckAggregator {
    /** 발행 통로. 보냈으면(보내기 시작했으면) true. */
    public interface Publisher {
        boolean publish(String topic, byte[] payload);
    }

    /** 진행 중 조각이 이 시간 넘게 끝나지 않으면 버린다 (안전망. Kafka 송신은 성공할 때까지 다시 보내므로 정상이면 오지 않는다). */
    static final long STALE_MS = 10 * 60_000L;
    /** poison된 jid를 기억하는 시간. */
    static final long POISON_KEEP_MS = 60_000L;

    private static final class Entry {
        final List<long[]> ranges;
        final long count;
        int outstanding;
        boolean poisoned;
        boolean succeeded;
        long lastSeen;

        Entry(List<long[]> ranges) {
            this.ranges = ranges;
            this.count = JidRanges.count(ranges);
        }
    }

    private final String group;
    private final int maxEntries;
    private final long windowMs;
    private final Publisher publisher;
    private final BackfillGovernor backfill;
    private final LongSupplier clock;
    private final Counter sentCounter;
    /** edge → (jid 문자열 → 상태), 삽입 순서 유지. */
    private final Map<String, Map<String, Entry>> pending = new HashMap<>();
    private long discarded;
    private long poisonedTotal;
    private long sent;

    @Autowired
    public DataAckAggregator(BridgeProperties props, MqttLink mqtt, LeaderElector leader, BackfillGovernor backfill, MeterRegistry meters) {
        this(props.group(), props.uplink().ackMaxEntries(), props.uplink().ackFlushMs(), (topic, payload) -> {
            if (!leader.isLeader() || !mqtt.isConnected()) return false;
            mqtt.publish(topic, payload, MqttQos.AT_LEAST_ONCE, false);
            return true;
        }, backfill, System::currentTimeMillis, meters);
    }

    DataAckAggregator(String group, int maxEntries, long windowMs, Publisher publisher, BackfillGovernor backfill, LongSupplier clock,
                      MeterRegistry meters) {
        this.group = group;
        this.maxEntries = maxEntries;
        this.windowMs = windowMs;
        this.publisher = publisher;
        this.backfill = backfill;
        this.clock = clock;
        this.sentCounter = Counter.builder("iiot.bridge.data.ack.sent").register(meters);
    }

    /** jid를 단 DDATA 조각 하나를 Kafka로 보내기 직전. */
    public synchronized void begin(String edge, String jidKey, List<long[]> ranges) {
        Entry e = pending.computeIfAbsent(edge, k -> new LinkedHashMap<>()).computeIfAbsent(jidKey, k -> new Entry(ranges));
        e.outstanding++;
        e.lastSeen = clock.getAsLong();
    }

    /** 그 조각의 Kafka 송신 콜백이 모두 성공했다. 확인 가능한 jid가 maxEntries 이상 모이면 그 엣지를 바로 보낸다. */
    public void complete(String edge, String jidKey) {
        List<long[]> flushNow = null;
        synchronized (this) {
            Map<String, Entry> m = pending.get(edge);
            Entry e = m == null ? null : m.get(jidKey);
            if (e == null) return; // clear() 뒤에 끝난 조각
            e.outstanding = Math.max(0, e.outstanding - 1);
            e.succeeded = true;
            if (readyCount(m, clock.getAsLong()) >= maxEntries) flushNow = takeReady(m, clock.getAsLong());
        }
        if (flushNow != null && !flushNow.isEmpty()) publish(edge, flushNow);
    }

    /** 같은 jid의 조각을 버렸다: 그 jid는 ack하지 않는다(엣지가 시간 초과 뒤 행 전체를 다시 보낸다). */
    public synchronized void poison(String edge, String jidKey) {
        Entry e = pending.computeIfAbsent(edge, k -> new LinkedHashMap<>()).computeIfAbsent(jidKey, k -> new Entry(JidRanges.parse(k)));
        if (!e.poisoned) poisonedTotal += e.count;
        e.poisoned = true;
        e.lastSeen = clock.getAsLong();
    }

    private boolean ready(Entry e, long now) {
        return e.succeeded && e.outstanding == 0 && !e.poisoned && now - e.lastSeen >= windowMs;
    }

    private long readyCount(Map<String, Entry> m, long now) {
        long n = 0;
        for (Entry e : m.values()) if (ready(e, now)) n += e.count;
        return n;
    }

    /** 확인 가능한 것을 꺼내고, 창이 지난 poison·오래된 항목은 지운다. */
    private List<long[]> takeReady(Map<String, Entry> m, long now) {
        List<long[]> out = new ArrayList<>();
        for (Iterator<Entry> it = m.values().iterator(); it.hasNext(); ) {
            Entry e = it.next();
            if (ready(e, now)) {
                out.addAll(e.ranges);
                it.remove();
            } else if (e.outstanding == 0 && e.poisoned && now - e.lastSeen >= Math.max(windowMs, POISON_KEEP_MS)) {
                // 버린 jid는 한동안 기억한다: 늦게 온 같은 jid의 조각만 ack되는 일을 막는다
                it.remove();
            } else if (now - e.lastSeen >= STALE_MS) {
                discarded += e.count;
                it.remove();
            }
        }
        return out;
    }

    /** 주기 발행 (1초). */
    @Scheduled(fixedRateString = "${bridge.uplink.ack-flush-ms:1000}")
    public void flush() {
        Map<String, List<long[]>> batch = new LinkedHashMap<>();
        synchronized (this) {
            long now = clock.getAsLong();
            for (Iterator<Map.Entry<String, Map<String, Entry>>> it = pending.entrySet().iterator(); it.hasNext(); ) {
                Map.Entry<String, Map<String, Entry>> me = it.next();
                List<long[]> r = takeReady(me.getValue(), now);
                if (!r.isEmpty()) batch.put(me.getKey(), r);
                if (me.getValue().isEmpty()) it.remove();
            }
        }
        batch.forEach(this::publish);
    }

    /** 리더를 잃었을 때: 모은 것을 버린다. */
    public synchronized void clear() {
        pending.values().forEach(m -> m.values().forEach(e -> discarded += e.count));
        pending.clear();
    }

    private void publish(String edge, List<long[]> ranges) {
        List<long[]> merged = JidRanges.merge(ranges);
        DataAck ack = new DataAck(DataAck.VERSION, edge, merged, clock.getAsLong(), backfill.grantFor(edge));
        if (publisher.publish(Topics.Iiot.dataAck(group, edge), Json.write(ack))) {
            sentCounter.increment();
            synchronized (this) {
                sent++;
            }
        } else {
            synchronized (this) {
                discarded += JidRanges.count(merged);
            }
        }
    }

    public synchronized Map<String, Object> stats() {
        long waiting = 0;
        for (Map<String, Entry> m : pending.values()) for (Entry e : m.values()) waiting += e.count;
        return BridgeEvents.map("acksSent", sent, "jidPending", waiting, "jidDiscarded", discarded, "jidPoisoned", poisonedTotal,
                "maxEntries", maxEntries, "mergeWindowMs", windowMs);
    }
}
