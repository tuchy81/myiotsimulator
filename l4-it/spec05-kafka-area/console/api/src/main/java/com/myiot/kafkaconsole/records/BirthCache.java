package com.myiot.kafkaconsole.records;

import com.myiot.contracts.KafkaTopics;
import com.myiot.contracts.sparkplug.SparkplugCodec;
import com.myiot.kafkaconsole.config.KafkaClients;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.admin.ListOffsetsResult;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.clients.admin.TopicDescription;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.utils.Utils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * `iiot.device.birth.{site}`(compact) 에서 key 별 최신 BIRTH 의 alias 표를 찾아 들고 있는다.
 * 파티션마다 읽은 위치를 기억해 두고, 새 레코드가 생겼을 때만 이어서 읽는다.
 */
@Component
public class BirthCache {
    private static final Logger log = LoggerFactory.getLogger(BirthCache.class);

    private static final class PartState {
        long next = -1;   // 다음에 읽을 오프셋. -1 이면 아직 읽지 않음
        final Map<String, AliasResolver.AliasTable> byKey = new HashMap<>();
    }

    private final KafkaClients clients;
    private final Map<TopicPartition, PartState> state = new ConcurrentHashMap<>();

    public BirthCache(KafkaClients clients) {
        this.clients = clients;
    }

    /** 같은 key 의 최신 BIRTH alias 표. 없으면 null. */
    public AliasResolver.AliasTable lookup(String site, String key) {
        if (site == null || key == null) return null;
        try {
            String topic = KafkaTopics.birth(site);
            TopicDescription td = clients.admin().describeTopics(List.of(topic)).allTopicNames().get(10, TimeUnit.SECONDS).get(topic);
            int n = td.partitions().size();
            // 브리지가 기본 파티셔너를 쓰면 key 의 파티션은 여기다. 먼저 그 파티션만 본다.
            int guess = Utils.toPositive(Utils.murmur2(key.getBytes(StandardCharsets.UTF_8))) % n;
            refresh(List.of(new TopicPartition(topic, guess)));
            AliasResolver.AliasTable t = state.get(new TopicPartition(topic, guess)).byKey.get(key);
            if (t != null) return t;
            List<TopicPartition> others = new ArrayList<>();
            for (int i = 0; i < n; i++) if (i != guess) others.add(new TopicPartition(topic, i));
            refresh(others);
            AliasResolver.AliasTable best = null;
            for (TopicPartition tp : others) {
                AliasResolver.AliasTable x = state.get(tp).byKey.get(key);
                if (x != null && (best == null || x.timestamp() > best.timestamp())) best = x;
            }
            return best;
        } catch (Exception e) {
            log.debug("birth lookup failed for {} {}: {}", site, key, e.toString());
            return null;
        }
    }

    private synchronized void refresh(List<TopicPartition> tps) throws Exception {
        if (tps.isEmpty()) return;
        Map<TopicPartition, OffsetSpec> req = new HashMap<>();
        for (TopicPartition tp : tps) {
            state.computeIfAbsent(tp, k -> new PartState());
            req.put(tp, OffsetSpec.latest());
        }
        Map<TopicPartition, ListOffsetsResult.ListOffsetsResultInfo> end = clients.admin().listOffsets(req).all().get(10, TimeUnit.SECONDS);
        Map<TopicPartition, Long> stop = new HashMap<>();
        for (TopicPartition tp : tps) {
            long e = end.get(tp).offset();
            PartState s = state.get(tp);
            if (s.next > e) {      // 토픽이 다시 만들어진 경우
                s.next = -1;
                s.byKey.clear();
            }
            if (e > Math.max(s.next, 0)) stop.put(tp, e);
            else if (s.next < 0) s.next = 0;
        }
        if (stop.isEmpty()) return;
        try (KafkaConsumer<String, byte[]> c = clients.viewerConsumer("kafka-console-birth", 500)) {
            c.assign(stop.keySet());
            Map<TopicPartition, Long> begin = c.beginningOffsets(stop.keySet());
            for (TopicPartition tp : stop.keySet()) c.seek(tp, Math.max(Math.max(state.get(tp).next, 0), begin.get(tp)));
            long deadline = System.currentTimeMillis() + 8_000;
            while (!stop.isEmpty() && System.currentTimeMillis() < deadline) {
                for (ConsumerRecord<String, byte[]> r : c.poll(Duration.ofMillis(300))) {
                    TopicPartition tp = new TopicPartition(r.topic(), r.partition());
                    PartState s = state.get(tp);
                    s.next = r.offset() + 1;
                    if (r.key() == null) continue;
                    if (r.value() == null) {
                        s.byKey.remove(r.key());
                        continue;
                    }
                    try {
                        s.byKey.put(r.key(), new AliasResolver.AliasTable(AliasResolver.aliasMap(SparkplugCodec.decode(r.value())),
                                r.partition(), r.offset(), r.timestamp()));
                    } catch (Exception e) {
                        // BIRTH 로 읽을 수 없는 레코드는 건너뛴다
                    }
                }
                stop.entrySet().removeIf(e -> c.position(e.getKey()) >= e.getValue());
            }
            for (TopicPartition tp : tps) {
                PartState s = state.get(tp);
                if (s.next < 0) s.next = 0;
            }
        }
    }
}
