package com.myiot.site.bridge;

import com.myiot.contracts.payload.DataAck;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 백필 허가 (B02, 아키텍처 §9.3). 사이트 단위로 동시에 백필하는 엣지 수와 엣지별 속도를 정해 data/ack의 backfill에 실어 보낸다.
 * <ul>
 *   <li>동시 허가는 사이트에서 maxEdges(10)대까지. 엣지당 baseKBps(256KB/s).</li>
 *   <li>Kafka 발행 지연(send → acks=all 응답) p95가 boostBelowMs(200ms) 미만이면 boostKBps(1MB/s)까지 올린다.</li>
 *   <li>실시간 지연(브로커 수신 → Kafka 적재, tier=live) p95가 stopAtMs(1초) 이상이면 새 허가를 내지 않는다(이미 낸 허가는 기본 속도로 유지).</li>
 * </ul>
 * "백필이 필요한 엣지"는 ① 헬스 _sys/journal_unsent > 0 을 최근 2분 안에 보고했거나 ② 최근 30초 안에 tier=backfill DDATA를 보낸 엣지다.
 * 둘 다 아니게 되면 허가를 거둔다. 지연은 최근 30초 창으로 잰다.
 */
@Component
public class BackfillGovernor {
    static final long BACKFILL_ACTIVE_MS = 30_000;
    static final long HEALTH_VALID_MS = 120_000;
    static final long WINDOW_MS = 30_000;

    private final BridgeProperties.Uplink cfg;
    private final LongSupplier clock;
    private final LatencyWindow produce = new LatencyWindow(WINDOW_MS, 4096);
    private final LatencyWindow realtime = new LatencyWindow(WINDOW_MS, 4096);
    private final Map<String, EdgeNeed> needs = new ConcurrentHashMap<>();
    /** 허가 받은 엣지 → 허가 시각 (삽입 순서 유지). */
    private final Map<String, Long> granted = new LinkedHashMap<>();

    private static final class EdgeNeed {
        volatile long lastBackfillTs;
        volatile long backfillBytes;
        volatile long journalUnsent;
        volatile long healthTs;
    }

    @Autowired
    public BackfillGovernor(BridgeProperties props, KafkaUplink kafka, MeterRegistry meters) {
        this(props.uplink(), System::currentTimeMillis, meters);
        kafka.onProduceLatency(ms -> recordProduceLatency(ms));
    }

    BackfillGovernor(BridgeProperties.Uplink cfg, LongSupplier clock, MeterRegistry meters) {
        this.cfg = cfg;
        this.clock = clock;
        meters.gauge("iiot.bridge.backfill.granted.edges", this, g -> g.grantedCount());
    }

    /** DDATA 수신 (tier 프로퍼티가 있을 때). */
    public void onDdata(String edge, String tier, int bytes) {
        if (!"backfill".equals(tier)) return;
        EdgeNeed n = needs.computeIfAbsent(edge, k -> new EdgeNeed());
        n.lastBackfillTs = clock.getAsLong();
        n.backfillBytes += bytes;
    }

    /** 헬스(NBIRTH·NDATA _sys)의 journal_unsent. */
    public void onHealth(String edge, long journalUnsent) {
        EdgeNeed n = needs.computeIfAbsent(edge, k -> new EdgeNeed());
        n.journalUnsent = journalUnsent;
        n.healthTs = clock.getAsLong();
    }

    public void recordProduceLatency(long ms) {
        produce.record(ms, clock.getAsLong());
    }

    public void recordRealtimeLatency(long ms) {
        realtime.record(ms, clock.getAsLong());
    }

    boolean wants(String edge, long now) {
        EdgeNeed n = needs.get(edge);
        if (n == null) return false;
        boolean recentBackfill = n.lastBackfillTs != 0 && now - n.lastBackfillTs <= BACKFILL_ACTIVE_MS;
        boolean journal = n.healthTs != 0 && now - n.healthTs <= HEALTH_VALID_MS && n.journalUnsent > 0;
        return recentBackfill || journal;
    }

    /** 이 엣지에 보낼 허가. data/ack를 만들 때마다 부른다. */
    public synchronized DataAck.Backfill grantFor(String edge) {
        long now = clock.getAsLong();
        expire(now);
        if (granted.containsKey(edge)) return new DataAck.Backfill(true, currentKBps(now));
        if (wants(edge, now) && granted.size() < cfg.backfillMaxEdges() && !realtimeCongested(now)) {
            granted.put(edge, now);
            return new DataAck.Backfill(true, currentKBps(now));
        }
        return new DataAck.Backfill(false, 0);
    }

    /** 리더를 잃으면 허가를 모두 거둔다 (확인 집합과 마찬가지로 넘기지 않는다). */
    public synchronized void reset() {
        granted.clear();
    }

    private void expire(long now) {
        granted.keySet().removeIf(e -> !wants(e, now));
    }

    int currentKBps(long now) {
        if (realtimeCongested(now)) return cfg.backfillBaseKBps();
        long p95 = produce.percentile(0.95, now);
        return p95 >= 0 && p95 < cfg.backfillBoostBelowMs() ? cfg.backfillBoostKBps() : cfg.backfillBaseKBps();
    }

    boolean realtimeCongested(long now) {
        long p95 = realtime.percentile(0.95, now);
        return p95 >= cfg.backfillStopAtMs();
    }

    public synchronized int grantedCount() {
        expire(clock.getAsLong());
        return granted.size();
    }

    public synchronized Map<String, Object> stats() {
        long now = clock.getAsLong();
        expire(now);
        return BridgeEvents.map(
                "grantedEdges", new ArrayList<>(granted.keySet()),
                "maxEdges", cfg.backfillMaxEdges(),
                "currentKBps", currentKBps(now),
                "produceLatencyP95Ms", nullIfNeg(produce.percentile(0.95, now)),
                "realtimeLatencyP95Ms", nullIfNeg(realtime.percentile(0.95, now)),
                "newGrantsStopped", realtimeCongested(now),
                "waiting", waiting(now));
    }

    private List<String> waiting(long now) {
        List<String> out = new ArrayList<>();
        needs.keySet().stream().sorted().forEach(e -> {
            if (!granted.containsKey(e) && wants(e, now)) out.add(e);
        });
        return out;
    }

    private static Long nullIfNeg(long v) {
        return v < 0 ? null : v;
    }
}
