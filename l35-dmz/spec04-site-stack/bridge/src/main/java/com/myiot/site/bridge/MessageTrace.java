package com.myiot.site.bridge;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 메시지 흐름 추적 (스펙 04 §5.3, §8.2.2). 평소에는 꺼져 있고, 엣지를 지정해 켜면 그 엣지의 최근 200건 머리 정보만 메모리에 둔다.
 * 남기는 것: 수신 시각, 메시지 타입, 장치 ID, seq, 크기, is_historical 여부, Kafka 기록 결과와 지연.
 * 남기지 않는 것: 메트릭 이름과 값, 명령 봉투의 내용 (이 클래스는 페이로드를 받지 않는다). 디스크에도 쓰지 않는다.
 * 동시에 5대까지, 켠 뒤 30분(traceTtlMs)이 지나면 스스로 꺼지고 모은 것도 버린다.
 */
@Component
public class MessageTrace {
    public static final int RING_SIZE = 200;
    public static final int MAX_EDGES = 5;

    /** Kafka 기록 결과. PENDING → OK | DROPPED, 보낼 레코드가 없으면 NONE, 브리지가 중계하지 않는 타입이면 IGNORED. */
    public static final String PENDING = "PENDING", OK = "OK", DROPPED = "DROPPED", NONE = "NONE", IGNORED = "IGNORED";

    /** 6번째 엣지를 켜려 할 때. */
    public static class LimitExceeded extends RuntimeException {
        public LimitExceeded(String m) { super(m); }
    }

    /** 메시지 한 건의 머리 정보. Kafka 결과는 나중에(Kafka 스레드에서) 채워진다. */
    public static final class Entry {
        final long ts;
        final String msgType;
        final String deviceId;
        final Long seq;
        final int size;
        final Boolean historical;
        private volatile String kafka = PENDING;
        private volatile Long kafkaLatencyMs;

        Entry(long ts, String msgType, String deviceId, Long seq, int size, Boolean historical) {
            this.ts = ts;
            this.msgType = msgType;
            this.deviceId = deviceId;
            this.seq = seq;
            this.size = size;
            this.historical = historical;
        }

        public void kafka(String result, Long latencyMs) {
            this.kafka = result;
            this.kafkaLatencyMs = latencyMs;
        }

        Map<String, Object> toMap() {
            return BridgeEvents.map("ts", ts, "msgType", msgType, "deviceId", deviceId, "seq", seq, "size", size,
                    "isHistorical", historical, "kafka", kafka, "kafkaLatencyMs", kafkaLatencyMs);
        }
    }

    private static final class Ring {
        final long startedAt;
        volatile long expiresAt;
        final Deque<Entry> entries = new ArrayDeque<>(RING_SIZE);

        Ring(long startedAt, long expiresAt) {
            this.startedAt = startedAt;
            this.expiresAt = expiresAt;
        }
    }

    private final Map<String, Ring> rings = new ConcurrentHashMap<>();
    private final long ttlMs;
    private final LongSupplier clock;

    @Autowired
    public MessageTrace(@Value("${bridge.trace-ttl-ms:1800000}") long ttlMs) {
        this(ttlMs, System::currentTimeMillis);
    }

    MessageTrace(long ttlMs, LongSupplier clock) {
        this.ttlMs = ttlMs <= 0 ? 1_800_000 : ttlMs;
        this.clock = clock;
    }

    private void expire(long now) {
        rings.values().removeIf(r -> now >= r.expiresAt);
    }

    /** 추적 시작. 이미 켜져 있으면 끝나는 시각만 다시 잡는다. 다른 엣지 5대가 켜져 있으면 LimitExceeded. */
    public synchronized Map<String, Object> start(String edge) {
        long now = clock.getAsLong();
        expire(now);
        Ring r = rings.get(edge);
        if (r != null) r.expiresAt = now + ttlMs;
        else {
            if (rings.size() >= MAX_EDGES) {
                throw new LimitExceeded("동시에 추적할 수 있는 엣지는 " + MAX_EDGES + "대까지입니다 (추적 중: " + String.join(", ", active()) + ")");
            }
            rings.put(edge, new Ring(now, now + ttlMs));
        }
        return view(edge);
    }

    /** 추적 중지. 모은 머리 정보도 버린다. 켜져 있었으면 true. */
    public synchronized boolean stop(String edge) {
        return rings.remove(edge) != null;
    }

    public boolean isActive(String edge) {
        if (rings.isEmpty()) return false;
        Ring r = rings.get(edge);
        return r != null && clock.getAsLong() < r.expiresAt;
    }

    /** 추적 중인 엣지의 메시지 한 건을 남긴다. 추적 중이 아니면 null (평소 경로: 맵 조회 한 번). */
    public Entry record(String edge, String msgType, String deviceId, Long seq, int size, Boolean historical) {
        if (rings.isEmpty() || edge == null) return null;
        Ring r = rings.get(edge);
        if (r == null) return null;
        long now = clock.getAsLong();
        if (now >= r.expiresAt) {
            rings.remove(edge, r);
            return null;
        }
        Entry e = new Entry(now, msgType, deviceId, seq, size, historical);
        synchronized (r) {
            if (r.entries.size() >= RING_SIZE) r.entries.removeFirst();
            r.entries.addLast(e);
        }
        return e;
    }

    public List<String> active() {
        expire(clock.getAsLong());
        return rings.keySet().stream().sorted().toList();
    }

    /** 최근 것부터. 추적 중이 아니면 active=false와 빈 목록. */
    public Map<String, Object> view(String edge) {
        long now = clock.getAsLong();
        expire(now);
        Ring r = rings.get(edge);
        List<Map<String, Object>> out = new ArrayList<>();
        if (r != null) {
            synchronized (r) {
                r.entries.descendingIterator().forEachRemaining(e -> out.add(e.toMap()));
            }
        }
        return BridgeEvents.map("edgeNodeId", edge, "active", r != null, "startedAt", r == null ? null : r.startedAt,
                "expiresAt", r == null ? null : r.expiresAt, "ringSize", RING_SIZE, "maxEdges", MAX_EDGES,
                "tracing", rings.keySet().stream().sorted().toList(), "count", out.size(), "entries", out);
    }
}
