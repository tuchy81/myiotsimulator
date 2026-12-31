package com.myiot.hub.c09;

import com.myiot.contracts.Json;
import com.myiot.contracts.KafkaHeaderNames;
import com.myiot.contracts.KafkaTopics;
import com.myiot.hub.common.ConsumerLoop;
import com.myiot.hub.common.HubHeaders;
import com.myiot.hub.common.KafkaClients;
import com.myiot.hub.common.RegistryChange;
import com.myiot.hub.common.TopicAssigner;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.PartitionInfo;
import org.apache.kafka.common.TopicPartition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * C09 실행부: Kafka 루프 4개.
 * <ul>
 *   <li>birth: iiot.device.birth.* 의 전 파티션을 그룹 없이 assign 해 처음부터 읽어 alias 표를 만든다 (인스턴스마다 표 전체를 가진다).
 *       15초마다 토픽·파티션을 다시 보고 새 사이트·늘어난 파티션을 더한다. 처음 끝까지 읽기 전에는 raw 를 기다린다.</li>
 *   <li>raw: iiot.raw.* (그룹 c09-ingest). 배치의 출력이 모두 Kafka 에 확인된 뒤 커밋 (at-least-once, 하류 멱등 키 asset+metric+ts).</li>
 *   <li>registry: iiot.registry.change 를 그룹 없이 assign 해 끝부터 읽는다 (컨테이너를 다시 만들어도 그룹이 남지 않는다). 끝 위치를 잡은 직후
 *       C13 REST 로 바인딩 전체를 적재하므로 그 앞의 변경은 빠지지 않는다. 변경이 오면 바인딩을 다시 읽고, metric_binding 등록이면 미매핑 재처리.</li>
 *   <li>reprocess: iiot.unmapped.* 를 그룹 없이 처음부터 그 시점의 끝까지 읽어, 바뀐 원천의 메트릭만 std 로 낸다.</li>
 *   <li>NO_BIRTH 재처리 (B-09): 이 인스턴스가 NO_BIRTH 로 보낸 장치의 DBIRTH 가 오면 (birth 토픽 또는 raw) 그 사이트의 iiot.unmapped 를
 *       NO_BIRTH 를 처음 낸 시각부터 훑어 그 장치의 NO_BIRTH 레코드만 다시 푼다. 한도와 조건은 {@link NoBirthTracker}.</li>
 * </ul>
 */
public class IngestService {
    private static final Logger log = LoggerFactory.getLogger(IngestService.class);
    static final Pattern RAW = Pattern.compile("iiot\\.raw\\..*");
    static final Pattern BIRTH = Pattern.compile("iiot\\.device\\.birth\\..*");
    static final String UNMAPPED_PREFIX = "iiot.unmapped.";
    /** assign 으로 읽는 루프가 토픽·파티션 변화를 다시 보는 간격. */
    static final long REFRESH_MS = 15_000;
    /** DBIRTH 뒤 NO_BIRTH 재처리를 시작하기까지 기다리는 시간 (방금 낸 미매핑 레코드의 기록 확인, 같은 때 온 DBIRTH 묶기). */
    static final long NO_BIRTH_DELAY_MS = 3_000;
    /** NO_BIRTH 재처리 시작점의 여유 (레코드 시각과 처리 시각의 차이). */
    static final long NO_BIRTH_MARGIN_MS = 60_000;

    private final KafkaClients clients;
    private final IngestProcessor proc;
    private final BindingIndex bindings;
    private final BindingLoader loader;
    private final MeterRegistry meters;
    private final String instance;
    private final List<ConsumerLoop> loops = new ArrayList<>();
    private final ExecutorService reprocessor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "c09-reprocess");
        t.setDaemon(true);
        return t;
    });
    private volatile boolean birthReady;
    private volatile Map<TopicPartition, Long> birthEnd;
    private final Map<TopicPartition, Long> birthSeen = new java.util.concurrent.ConcurrentHashMap<>();
    private KafkaProducer<String, byte[]> producer;
    final AtomicLong rawConsumed = new AtomicLong(), stdProduced = new AtomicLong(), unmappedMetrics = new AtomicLong(),
            dlqProduced = new AtomicLong(), reprocessed = new AtomicLong(), reprocessRuns = new AtomicLong();
    private volatile String lastReprocess = "";
    final AtomicLong noBirthRuns = new AtomicLong();
    /** NO_BIRTH 재처리 대기: "{site}|{edge}/{device}" → 훑기 시작할 시각. */
    private final Map<String, Long> noBirthPending = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicBoolean noBirthScheduled = new java.util.concurrent.atomic.AtomicBoolean();
    private volatile boolean running = true;
    private final Timer latency;

    public IngestService(KafkaClients clients, IngestProcessor proc, BindingIndex bindings, BindingLoader loader, MeterRegistry meters,
                         String instance) {
        this.clients = clients;
        this.proc = proc;
        this.bindings = bindings;
        this.loader = loader;
        this.meters = meters;
        this.instance = instance;
        // iiot.raw → iiot.std 지연 (브로커 수신 시각 → std 기록 확인). 수용 기준 p95 500ms
        this.latency = Timer.builder("iiot.c09.raw.to.std.latency").description("brokerRecvTs → iiot.std 기록 확인")
                .publishPercentiles(0.5, 0.95, 0.99).publishPercentileHistogram(false).register(meters);
        Gauge.builder("iiot.c09.bindings", bindings, BindingIndex::size).register(meters);
    }

    /** 바인딩을 읽은 뒤 루프를 띄운다 (C13 이 늦게 떠도 앱 기동은 막지 않는다). */
    public void start() {
        Thread t = new Thread(this::startBlocking, "c09-start");
        t.setDaemon(true);
        t.start();
    }

    void startBlocking() {
        reloadBindingsUntilOk();
        producer = clients.producer();
        // birth: 그룹 없이 전 파티션 (B-07). 인스턴스가 여럿이어도 저마다 alias 표 전체를 만든다
        java.util.concurrent.atomic.AtomicReference<TopicAssigner> birthAssigner = new java.util.concurrent.atomic.AtomicReference<>();
        loops.add(new ConsumerLoop("c09-birth", () -> clients.standalone("c09-birth"), c -> {
            TopicAssigner a = new TopicAssigner(t -> BIRTH.matcher(t).matches(), TopicAssigner.Start.BEGINNING);
            birthAssigner.set(a);
            Set<TopicPartition> tps = a.refresh(c);
            if (!birthReady && birthEnd == null) {
                Map<TopicPartition, Long> end = tps.isEmpty() ? Map.of() : new HashMap<>(c.endOffsets(tps));
                birthEnd = end;
                if (end.values().stream().allMatch(v -> v == 0)) birthReady = true;
            }
        }, batch -> {
            for (ConsumerRecord<String, byte[]> r : batch) {
                onBirthRecord(r.topic(), r.partition(), r.timestamp(), r.key(), r.value());
                birthSeen.merge(new TopicPartition(r.topic(), r.partition()), r.offset(), Math::max);
            }
            checkBirthReady();
        }, false).refreshEvery(REFRESH_MS, c -> {
            Set<TopicPartition> added = birthAssigner.get().refresh(c);
            if (!added.isEmpty()) log.info("birth 토픽 파티션 {}개를 더 읽습니다 (새 사이트 또는 파티션 증가): {}", added.size(), added);
        }).start());
        // registry.change: 그룹 없이 끝부터 (B-08). 끝 위치를 잡은 뒤 C13 에서 전체를 다시 적재해 (다시 연결한 사이의) 변경을 덮는다
        java.util.concurrent.atomic.AtomicReference<TopicAssigner> regAssigner = new java.util.concurrent.atomic.AtomicReference<>();
        loops.add(new ConsumerLoop("c09-registry", () -> clients.standalone("c09-registry"), c -> {
            TopicAssigner a = new TopicAssigner(KafkaTopics.REGISTRY_CHANGE::equals, TopicAssigner.Start.END);
            regAssigner.set(a);
            a.refresh(c);
            try {
                reloadBindings();
            } catch (Exception e) {
                throw new IllegalStateException("C13 바인딩 적재 실패: " + e, e);
            }
        }, batch -> {
            List<RegistryChange> changes = new ArrayList<>();
            for (ConsumerRecord<String, byte[]> r : batch) {
                try {
                    changes.add(Json.read(r.value(), RegistryChange.class));
                } catch (RuntimeException e) {
                    log.warn("iiot.registry.change 를 읽을 수 없음: {}", e.getMessage());
                }
            }
            // 커밋할 그룹이 없으므로 여기서 될 때까지 다시 한다 (C13 이 잠깐 내려가도 재처리 계기를 잃지 않는다)
            while (running) {
                try {
                    onRegistryChanges(changes);
                    break;
                } catch (Exception e) {
                    log.warn("등록 변경 {}건 처리 실패: {} — 5초 뒤 다시", changes.size(), e.toString());
                    ConsumerLoop.sleep(5000);
                }
            }
        }, false).refreshEvery(REFRESH_MS, c -> regAssigner.get().refresh(c)).start());
        loops.add(new ConsumerLoop("c09-raw", () -> {
            waitBirthReady();
            return clients.consumer("c09-ingest");
        }, c -> c.subscribe(RAW), batch -> {
            List<Future<RecordMetadata>> acks = new ArrayList<>();
            List<long[]> recvTs = new ArrayList<>();
            Map<String, Long> births = new HashMap<>();
            for (ConsumerRecord<String, byte[]> r : batch) {
                rawConsumed.incrementAndGet();
                IngestProcessor.Result res = proc.onRaw(r.topic(), r.partition(), r.offset(), r.key(), r.value(), r.headers());
                count(res, false);
                if (res.noBirthSince != null) births.merge(NoBirthTracker.key(res.site, r.key()), res.noBirthSince, Math::min);
                for (ProducerRecord<String, byte[]> o : res.out) acks.add(producer.send(o));
                String recv = HubHeaders.get(r.headers(), KafkaHeaderNames.BROKER_RECV_TS);
                if (recv != null && !res.std.isEmpty()) {
                    try {
                        recvTs.add(new long[] {Long.parseLong(recv)});
                    } catch (NumberFormatException e) {
                        // 무시
                    }
                }
            }
            for (Future<RecordMetadata> f : acks) f.get(30, TimeUnit.SECONDS);   // 출력 확인 뒤에만 커밋
            births.forEach(this::scheduleNoBirthReprocess);                       // 미매핑이 기록된 뒤에 훑는다
            long now = System.currentTimeMillis();
            for (long[] t : recvTs) if (now >= t[0]) latency.record(Duration.ofMillis(now - t[0]));
        }, true).start());
    }

    private void count(IngestProcessor.Result res, boolean re) {
        String site = res.site == null ? "-" : res.site;
        if (!res.std.isEmpty()) {
            stdProduced.addAndGet(res.std.size());
            Counter.builder("iiot.c09.std.records").tag("site", site).register(meters).increment(res.std.size());
            if (re) {
                reprocessed.addAndGet(res.std.size());
                Counter.builder("iiot.c09.reprocessed.records").tag("site", site).register(meters).increment(res.std.size());
            }
        }
        if (res.unmappedMetrics > 0) {
            unmappedMetrics.addAndGet(res.unmappedMetrics);
            Counter.builder("iiot.c09.unmapped.metrics").tag("site", site).register(meters).increment(res.unmappedMetrics);
        }
        for (String reason : res.dlqReasons) {   // raw 레코드 1건에 DLQ 1건 (B-12)
            dlqProduced.incrementAndGet();
            Counter.builder("iiot.c09.dlq.records").tag("site", site).tag("reason", reason).register(meters).increment();
        }
        if (res.dlqMetrics > 0) Counter.builder("iiot.c09.dlq.metrics").tag("site", site).register(meters).increment(res.dlqMetrics);
    }

    /** birth 토픽 레코드 1건: alias 표를 바꾸고, 그 장치의 NO_BIRTH 미매핑이 남아 있으면 재처리를 건다. */
    void onBirthRecord(String topic, int partition, long recordTs, String key, byte[] value) {
        Long since = proc.onBirth(topic, partition, recordTs, key, value);
        if (since != null) scheduleNoBirthReprocess(NoBirthTracker.key(KafkaTopics.siteOf(topic), key), since);
    }

    /**
     * NO_BIRTH 재처리를 건다 (B-09). 여러 장치의 DBIRTH 가 잇달아 와도 {@link #NO_BIRTH_DELAY_MS} 뒤 한 번에 묶어 훑는다.
     *
     * @param device "{site}|{edge}/{device}"
     * @param since  그 장치의 NO_BIRTH 를 처음 낸 시각
     */
    protected void scheduleNoBirthReprocess(String device, long since) {
        noBirthPending.merge(device, since, Math::min);
        if (!noBirthScheduled.compareAndSet(false, true)) return;
        reprocessor.submit(() -> {
            ConsumerLoop.sleep(NO_BIRTH_DELAY_MS);
            noBirthScheduled.set(false);
            Map<String, Long> devices = drainNoBirth();
            if (devices.isEmpty() || !running) return;
            try {
                reprocessNoBirth(devices);
            } catch (Exception e) {
                log.warn("NO_BIRTH 미매핑 재처리 실패 ({}): {}", devices.keySet(), e.toString());
            }
        });
    }

    Map<String, Long> drainNoBirth() {
        Map<String, Long> out = new HashMap<>();
        for (String k : new ArrayList<>(noBirthPending.keySet())) {
            Long v = noBirthPending.remove(k);
            if (v != null) out.put(k, v);
        }
        return out;
    }

    /** 그 장치들의 사이트 미매핑 토픽을, NO_BIRTH 를 처음 낸 시각(여유 60초)부터 시작 시점의 끝까지 훑는다. 시간 창보다 앞은 보지 않는다. */
    void reprocessNoBirth(Map<String, Long> devices) throws Exception {
        long now = System.currentTimeMillis();
        long from = Math.max(java.util.Collections.min(devices.values()) - NO_BIRTH_MARGIN_MS, now - proc.noBirth().windowMs() - NO_BIRTH_MARGIN_MS);
        Set<String> topics = new HashSet<>();
        for (String d : devices.keySet()) topics.add(UNMAPPED_PREFIX + d.substring(0, d.indexOf('|')));
        scanUnmapped(topics::contains, from, r -> proc.reprocessNoBirth(r.topic(), r.key(), r.value(), r.headers(), devices.keySet()),
                "DBIRTH 수신 " + devices.keySet());
        noBirthRuns.incrementAndGet();
    }

    /** 처음 배정 때의 끝 오프셋까지 모두 읽었으면 raw 처리를 시작한다. */
    private void checkBirthReady() {
        Map<TopicPartition, Long> end = birthEnd;
        if (birthReady || end == null) return;
        for (Map.Entry<TopicPartition, Long> e : end.entrySet()) {
            if (e.getValue() == 0) continue;
            Long seen = birthSeen.get(e.getKey());
            if (seen == null || seen + 1 < e.getValue()) return;
        }
        birthReady = true;
        log.info("birth 토픽을 끝까지 읽었습니다: 장치 {}개의 alias 표", proc.aliasDevices());
    }

    private void waitBirthReady() {
        long until = System.currentTimeMillis() + 30_000;
        while (!birthReady && System.currentTimeMillis() < until) ConsumerLoop.sleep(500);
        if (!birthReady) log.info("birth 토픽을 끝까지 읽기 전에 raw 처리를 시작합니다 (30초 경과). 모르는 alias 는 unmapped(NO_BIRTH)");
        birthReady = true;
    }

    private void reloadBindingsUntilOk() {
        while (true) {
            try {
                reloadBindings();
                return;
            } catch (Exception e) {
                log.warn("C13 바인딩을 읽지 못했습니다: {} — 5초 뒤 다시 (읽기 전에는 raw 를 처리하지 않는다)", e.toString());
                ConsumerLoop.sleep(5000);
            }
        }
    }

    public synchronized int reloadBindings() throws Exception {
        List<Binding> all = loader.load();
        bindings.replace(all, System.currentTimeMillis());
        log.info("바인딩 {}건 읽음 (C13)", all.size());
        return all.size();
    }

    /** 등록 이벤트 → 바인딩 다시 읽기 → metric_binding 등록·변경이면 그 원천의 unmapped 재처리. */
    void onRegistryChanges(List<RegistryChange> changes) throws Exception {
        if (changes.isEmpty()) return;
        reloadBindings();
        Set<String> sources = new HashSet<>();
        for (RegistryChange c : changes) {
            if (RegistryChange.METRIC_BINDING.equals(c.table()) && RegistryChange.UPSERT.equals(c.op())) {
                sources.add(BindingIndex.key(c.str("site"), c.str("edgeNodeId"), c.str("deviceId"), c.str("sourceMetric")));
            }
        }
        if (!sources.isEmpty()) triggerReprocess(sources::contains, "바인딩 등록 " + sources);
    }

    public Future<?> triggerReprocess(Predicate<String> filter, String why) {
        return reprocessor.submit(() -> {
            try {
                reprocessUnmapped(filter, why);
            } catch (Exception e) {
                log.warn("미매핑 재처리 실패 ({}): {}", why, e.toString());
            }
        });
    }

    /** iiot.unmapped.* 전체를 처음부터 시작 시점의 끝까지 읽는다 (그룹 없음). */
    void reprocessUnmapped(Predicate<String> filter, String why) throws Exception {
        scanUnmapped(t -> true, 0, r -> proc.reprocess(r.topic(), r.key(), r.value(), r.headers(), filter), why);
    }

    interface RecordReprocessor {
        IngestProcessor.Result apply(ConsumerRecord<String, byte[]> r);
    }

    /**
     * 미매핑 토픽을 그룹 없이 훑는다. fromTs 가 0 이면 처음부터, 아니면 그 시각 이후의 레코드부터. 끝은 시작 시점의 끝 오프셋.
     */
    void scanUnmapped(Predicate<String> topicFilter, long fromTs, RecordReprocessor each, String why) throws Exception {
        long t0 = System.currentTimeMillis();
        long scanned = 0, before = reprocessed.get();
        try (KafkaConsumer<String, byte[]> c = clients.standalone("c09-reprocess")) {
            List<TopicPartition> tps = new ArrayList<>();
            for (Map.Entry<String, List<PartitionInfo>> e : c.listTopics(Duration.ofSeconds(15)).entrySet()) {
                if (!e.getKey().startsWith(UNMAPPED_PREFIX) || !topicFilter.test(e.getKey())) continue;
                for (PartitionInfo pi : e.getValue()) tps.add(new TopicPartition(e.getKey(), pi.partition()));
            }
            if (tps.isEmpty()) return;
            c.assign(tps);
            Map<TopicPartition, Long> end = new HashMap<>(c.endOffsets(tps, Duration.ofSeconds(15)));
            if (fromTs <= 0) {
                c.seekToBeginning(tps);
            } else {
                Map<TopicPartition, Long> q = new HashMap<>();
                for (TopicPartition tp : tps) q.put(tp, fromTs);
                var at = c.offsetsForTimes(q, Duration.ofSeconds(15));
                for (TopicPartition tp : tps) {
                    if (at.get(tp) == null) {                        // 그 시각 이후 레코드 없음: 읽지 않는다
                        end.remove(tp);
                        c.seekToEnd(List.of(tp));
                    } else {
                        c.seek(tp, at.get(tp).offset());
                    }
                }
            }
            end.entrySet().removeIf(x -> x.getValue() == 0);
            int idle = 0;
            List<Future<RecordMetadata>> acks = new ArrayList<>();
            while (!end.isEmpty() && idle < 20) {
                var batch = c.poll(Duration.ofMillis(500));
                idle = batch.isEmpty() ? idle + 1 : 0;
                for (ConsumerRecord<String, byte[]> r : batch) {
                    Long stop = end.get(new TopicPartition(r.topic(), r.partition()));
                    if (stop == null || r.offset() >= stop) continue;
                    scanned++;
                    IngestProcessor.Result res = each.apply(r);
                    count(res, true);
                    for (ProducerRecord<String, byte[]> o : res.out) acks.add(producer.send(o));
                }
                for (TopicPartition tp : new ArrayList<>(end.keySet())) if (c.position(tp) >= end.get(tp)) end.remove(tp);
            }
            for (Future<RecordMetadata> f : acks) f.get(30, TimeUnit.SECONDS);
        }
        reprocessRuns.incrementAndGet();
        lastReprocess = String.format("%s: 미매핑 %d건 훑음 → std %d건 (%dms)", why, scanned, reprocessed.get() - before, System.currentTimeMillis() - t0);
        log.info("미매핑 재처리 {}", lastReprocess);
    }

    public Map<String, Object> overview() {
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("bindings", bindings.size());
        m.put("bindingsLoadedAt", bindings.loadedAt());
        m.put("birthReady", birthReady);
        m.put("rawConsumed", rawConsumed.get());
        m.put("stdProduced", stdProduced.get());
        m.put("unmappedMetrics", unmappedMetrics.get());
        m.put("dlqProduced", dlqProduced.get());
        m.put("reprocessedStd", reprocessed.get());
        m.put("reprocessRuns", reprocessRuns.get());
        m.put("lastReprocess", lastReprocess);
        m.put("noBirthDevices", proc.noBirth().size());
        m.put("noBirthReprocessRuns", noBirthRuns.get());
        m.put("kafkaConnected", loops.stream().allMatch(ConsumerLoop::connected));
        return m;
    }

    public void stop() {
        running = false;
        loops.forEach(ConsumerLoop::close);
        reprocessor.shutdownNow();
        if (producer != null) producer.close(Duration.ofSeconds(5));
    }
}
