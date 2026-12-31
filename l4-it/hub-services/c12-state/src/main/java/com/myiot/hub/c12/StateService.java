package com.myiot.hub.c12;

import com.myiot.contracts.Json;
import com.myiot.contracts.KafkaHeaderNames;
import com.myiot.contracts.KafkaTopics;
import com.myiot.contracts.payload.Health;
import com.myiot.contracts.payload.Lifecycle;
import com.myiot.hub.common.ConsumerLoop;
import com.myiot.hub.common.HubHeaders;
import com.myiot.hub.common.KafkaClients;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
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
 * C12 실행부. 기동 때 iiot.device.state(compact)를 끝까지 읽어 상태를 되살린 뒤, iiot.device.lifecycle·health(그룹 c12-state)를 읽는다.
 * 바뀐 상태만 iiot.device.state 에 쓰고 (key = {site}/{E}[/{D}]), 쓴 것이 확인된 뒤 커밋한다. 5초마다 180초 무수신을 판정한다.
 */
public class StateService {
    private static final Logger log = LoggerFactory.getLogger(StateService.class);
    private final KafkaClients clients;
    private final StateMachine sm;
    private final MeterRegistry meters;
    private final LongSupplier clock;
    private KafkaProducer<String, byte[]> producer;
    private ConsumerLoop loop;
    private volatile boolean running = true;
    final AtomicLong lifecycle = new AtomicLong(), health = new AtomicLong(), changes = new AtomicLong(), parseErrors = new AtomicLong();

    public StateService(KafkaClients clients, StateMachine sm, MeterRegistry meters, LongSupplier clock) {
        this.clients = clients;
        this.sm = sm;
        this.meters = meters;
        this.clock = clock;
        for (String s : List.of(StateRecord.ONLINE, StateRecord.DEGRADED, StateRecord.OFFLINE, StateRecord.MAINTENANCE)) {
            Gauge.builder("iiot.c12.edges", sm, m -> m.snapshot().stream().filter(r -> r.deviceId() == null && r.state().equals(s)).count())
                    .tag("state", s).description("상태별 엣지 수").register(meters);
        }
    }

    public void start() {
        Thread t = new Thread(this::startBlocking, "c12-start");
        t.setDaemon(true);
        t.start();
    }

    void startBlocking() {
        while (running) {
            try {
                restore();
                break;
            } catch (Exception e) {
                log.warn("iiot.device.state 복원 실패: {} — 5초 뒤 다시", e.toString());
                ConsumerLoop.sleep(5000);
            }
        }
        producer = clients.producer();
        loop = new ConsumerLoop("c12-state", () -> clients.consumer("c12-state"),
                c -> c.subscribe(List.of(KafkaTopics.LIFECYCLE, KafkaTopics.HEALTH)), batch -> {
            List<StateRecord> out = new ArrayList<>();
            for (ConsumerRecord<String, byte[]> r : batch) out.addAll(apply(r.topic(), r.value(), HubHeaders.get(r.headers(), KafkaHeaderNames.SITE)));
            publish(out);
        }, true).start();
        Thread ticker = new Thread(() -> {
            while (running) {
                ConsumerLoop.sleep(5000);
                try {
                    publish(sm.tick(clock.getAsLong()));
                } catch (Exception e) {
                    log.warn("무수신 판정 결과를 쓰지 못함: {}", e.toString());
                }
            }
        }, "c12-ticker");
        ticker.setDaemon(true);
        ticker.start();
    }

    /** 레코드 1건 → 바뀐 상태 (단위 시험용으로 분리). 헬스의 사이트는 헤더 site (헬스 JSON 에는 사이트가 없다). */
    List<StateRecord> apply(String topic, byte[] value, String siteHeader) {
        long now = clock.getAsLong();
        try {
            if (KafkaTopics.LIFECYCLE.equals(topic)) {
                lifecycle.incrementAndGet();
                Lifecycle l = Json.read(value, Lifecycle.class);
                if (l.site() == null && siteHeader != null) l = new Lifecycle(l.type(), siteHeader, l.edgeNodeId(), l.deviceId(), l.bdSeq(), l.ts());
                return sm.onLifecycle(l, now);
            }
            if (KafkaTopics.HEALTH.equals(topic)) {
                health.incrementAndGet();
                return sm.onHealth(siteHeader, Json.read(value, Health.class), now);
            }
        } catch (RuntimeException e) {
            parseErrors.incrementAndGet();
            Counter.builder("iiot.c12.parse.errors").tag("topic", topic).register(meters).increment();
        }
        return List.of();
    }

    synchronized void publish(List<StateRecord> out) throws Exception {
        if (out == null || out.isEmpty() || producer == null) return;
        List<Future<RecordMetadata>> acks = new ArrayList<>();
        for (StateRecord s : out) {
            acks.add(producer.send(new ProducerRecord<>(KafkaTopics.DEVICE_STATE, s.key(), Json.write(s))));
            Counter.builder("iiot.c12.state.changes").tag("state", s.state()).tag("site", s.site()).register(meters).increment();
        }
        for (Future<RecordMetadata> f : acks) f.get(30, TimeUnit.SECONDS);
        changes.addAndGet(out.size());
    }

    /** 점검 표시 (REST). */
    public List<StateRecord> maintenance(String site, String edge, boolean on, String reason) throws Exception {
        List<StateRecord> out = sm.setMaintenance(site, edge, on, reason, clock.getAsLong());
        if (out != null) publish(out);
        return out;
    }

    private void restore() {
        int n = 0;
        try (KafkaConsumer<String, byte[]> c = clients.standalone("c12-restore")) {
            List<TopicPartition> tps = new ArrayList<>();
            List<PartitionInfo> infos = c.partitionsFor(KafkaTopics.DEVICE_STATE, Duration.ofSeconds(15));
            if (infos == null) return;
            for (PartitionInfo pi : infos) tps.add(new TopicPartition(KafkaTopics.DEVICE_STATE, pi.partition()));
            c.assign(tps);
            c.seekToBeginning(tps);
            Map<TopicPartition, Long> end = new HashMap<>(c.endOffsets(tps, Duration.ofSeconds(15)));
            end.entrySet().removeIf(x -> x.getValue() == 0);
            int idle = 0;
            while (!end.isEmpty() && idle < 20) {
                var batch = c.poll(Duration.ofMillis(500));
                idle = batch.isEmpty() ? idle + 1 : 0;
                for (ConsumerRecord<String, byte[]> r : batch) {
                    if (r.value() == null) continue;
                    try {
                        sm.restore(Json.read(r.value(), StateRecord.class));
                        n++;
                    } catch (RuntimeException e) {
                        // 다른 형식(1차 DeviceState)은 건너뛴다
                    }
                }
                for (TopicPartition tp : new ArrayList<>(end.keySet())) if (c.position(tp) >= end.get(tp)) end.remove(tp);
            }
        }
        sm.graceAfterRestore(clock.getAsLong());
        log.info("iiot.device.state 에서 상태 {}건 복원", n);
    }

    public Map<String, Object> overview() {
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("lifecycleConsumed", lifecycle.get());
        m.put("healthConsumed", health.get());
        m.put("stateChanges", changes.get());
        m.put("parseErrors", parseErrors.get());
        m.put("kafkaConnected", loop != null && loop.connected());
        m.put("healthTimeoutSec", StateMachine.HEALTH_TIMEOUT_MS / 1000);
        return m;
    }

    public void stop() {
        running = false;
        if (loop != null) loop.close();
        if (producer != null) producer.close(Duration.ofSeconds(5));
    }
}
