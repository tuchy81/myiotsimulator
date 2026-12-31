package com.myiot.hub.c13;

import com.myiot.contracts.Json;
import com.myiot.contracts.KafkaTopics;
import com.myiot.hub.common.RegistryChange;
import com.myiot.hub.c13.Model.Change;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** change_log(아웃박스) → iiot.registry.change. key = "테이블:PK" (아키텍처 §8.2). 보낸 뒤에만 published_at 을 채운다. */
public class ChangePublisher {
    private static final Logger log = LoggerFactory.getLogger(ChangePublisher.class);
    private final RegistryStore store;
    private final Counter published;

    public ChangePublisher(RegistryStore store, MeterRegistry meters) {
        this.store = store;
        this.published = Counter.builder("iiot.c13.registry.change.published").description("iiot.registry.change 로 낸 변경 수").register(meters);
    }

    static RegistryChange toEvent(Change c) {
        @SuppressWarnings("unchecked")
        Map<String, Object> data = Json.read(c.data().getBytes(java.nio.charset.StandardCharsets.UTF_8), Map.class);
        return new RegistryChange(c.id(), c.table(), c.op(), c.pk(), c.ts(), c.actor(), data);
    }

    /** 한 번 돌기. 낸 건수. Kafka 실패 시 예외 (다음 주기에 다시). */
    public int publishOnce(Producer<String, byte[]> producer, long now) throws Exception {
        List<Change> pending = store.unpublishedChanges(500);
        if (pending.isEmpty()) return 0;
        List<Long> done = new ArrayList<>();
        for (Change c : pending) {
            RegistryChange e = toEvent(c);
            producer.send(new ProducerRecord<>(KafkaTopics.REGISTRY_CHANGE, e.key(), Json.write(e))).get(15, TimeUnit.SECONDS);
            done.add(c.id());
        }
        store.markPublished(done, now);
        published.increment(done.size());
        log.info("iiot.registry.change {}건 발행 (마지막 #{})", done.size(), done.get(done.size() - 1));
        return done.size();
    }
}
