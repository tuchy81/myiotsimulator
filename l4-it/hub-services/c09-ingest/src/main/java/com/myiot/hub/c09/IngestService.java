package com.myiot.hub.c09;

import com.myiot.contracts.Json;
import com.myiot.contracts.KafkaHeaderNames;
import com.myiot.contracts.KafkaTopics;
import com.myiot.hub.common.ConsumerLoop;
import com.myiot.hub.common.HubHeaders;
import com.myiot.hub.common.KafkaClients;
import com.myiot.hub.common.RegistryChange;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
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
import org.apache.kafka.clients.consumer.ConsumerRebalanceListener;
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
 *   <li>birth: iiot.device.birth.* 를 처음부터 읽어 alias 표를 만든다 (그룹 c09-ingest-birth, 커밋 안 함). 처음 끝까지 읽기 전에는 raw 를 기다린다.</li>
 *   <li>raw: iiot.raw.* (그룹 c09-ingest). 배치의 출력이 모두 Kafka 에 확인된 뒤 커밋 (at-least-once, 하류 멱등 키 asset+metric+ts).</li>
 *   <li>registry: iiot.registry.change (그룹 c09-ingest-registry-{instance}, 끝부터). 바인딩을 다시 읽고, metric_binding 등록이면 미매핑 재처리.</li>
 *   <li>reprocess: iiot.unmapped.* 를 그룹 없이 처음부터 그 시점의 끝까지 읽어, 바뀐 원천의 메트릭만 std 로 낸다.</li>
 * </ul>
 */
public class IngestService {
    private static final Logger log = LoggerFactory.getLogger(IngestService.class);
    static final Pattern RAW = Pattern.compile("iiot\\.raw\\..*");
    static final Pattern BIRTH = Pattern.compile("iiot\\.device\\.birth\\..*");
    static final String UNMAPPED_PREFIX = "iiot.unmapped.";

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
        loops.add(new ConsumerLoop("c09-birth", () -> clients.consumer("c09-ingest-birth"), c -> c.subscribe(BIRTH, new ConsumerRebalanceListener() {
            @Override public void onPartitionsRevoked(Collection<TopicPartition> p) {}
            @Override public void onPartitionsAssigned(Collection<TopicPartition> p) {
                c.seekToBeginning(p);
                if (!birthReady && birthEnd == null) {
                    birthEnd = new HashMap<>(c.endOffsets(p));
                    if (birthEnd.values().stream().allMatch(v -> v == 0)) birthReady = true;
                }
            }
        }), batch -> {
            for (ConsumerRecord<String, byte[]> r : batch) {
                proc.onBirth(r.topic(), r.key(), r.value());
                birthSeen.merge(new TopicPartition(r.topic(), r.partition()), r.offset(), Math::max);
            }
            checkBirthReady();
        }, false).start());
        loops.add(new ConsumerLoop("c09-registry", () -> clients.consumer("c09-ingest-registry-" + instance),
                c -> c.subscribe(List.of(KafkaTopics.REGISTRY_CHANGE), new ConsumerRebalanceListener() {
                    @Override public void onPartitionsRevoked(Collection<TopicPartition> p) {}
                    @Override public void onPartitionsAssigned(Collection<TopicPartition> p) { c.seekToEnd(p); }
                }), batch -> {
            List<RegistryChange> changes = new ArrayList<>();
            for (ConsumerRecord<String, byte[]> r : batch) {
                try {
                    changes.add(Json.read(r.value(), RegistryChange.class));
                } catch (RuntimeException e) {
                    log.warn("iiot.registry.change 를 읽을 수 없음: {}", e.getMessage());
                }
            }
            onRegistryChanges(changes);
        }, true).start());
        loops.add(new ConsumerLoop("c09-raw", () -> {
            waitBirthReady();
            return clients.consumer("c09-ingest");
        }, c -> c.subscribe(RAW), batch -> {
            List<Future<RecordMetadata>> acks = new ArrayList<>();
            List<long[]> recvTs = new ArrayList<>();
            for (ConsumerRecord<String, byte[]> r : batch) {
                rawConsumed.incrementAndGet();
                IngestProcessor.Result res = proc.onRaw(r.topic(), r.partition(), r.offset(), r.key(), r.value(), r.headers());
                count(res, false);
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
        for (String reason : res.dlqReasons) {
            dlqProduced.incrementAndGet();
            Counter.builder("iiot.c09.dlq.records").tag("site", site).tag("reason", reason).register(meters).increment();
        }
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
        long t0 = System.currentTimeMillis();
        long scanned = 0, before = reprocessed.get();
        try (KafkaConsumer<String, byte[]> c = clients.standalone("c09-reprocess")) {
            List<TopicPartition> tps = new ArrayList<>();
            for (Map.Entry<String, List<PartitionInfo>> e : c.listTopics(Duration.ofSeconds(15)).entrySet()) {
                if (!e.getKey().startsWith(UNMAPPED_PREFIX)) continue;
                for (PartitionInfo pi : e.getValue()) tps.add(new TopicPartition(e.getKey(), pi.partition()));
            }
            if (tps.isEmpty()) return;
            c.assign(tps);
            c.seekToBeginning(tps);
            Map<TopicPartition, Long> end = new HashMap<>(c.endOffsets(tps, Duration.ofSeconds(15)));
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
                    IngestProcessor.Result res = proc.reprocess(r.topic(), r.key(), r.value(), r.headers(), filter);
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
        m.put("kafkaConnected", loops.stream().allMatch(ConsumerLoop::connected));
        return m;
    }

    public void stop() {
        loops.forEach(ConsumerLoop::close);
        reprocessor.shutdownNow();
        if (producer != null) producer.close(Duration.ofSeconds(5));
    }
}
