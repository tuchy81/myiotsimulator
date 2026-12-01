package com.myiot.kafkaconsole.ops;

import com.myiot.contracts.KafkaTopics;
import com.myiot.kafkaconsole.config.KafkaClients;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.stereotype.Component;

/**
 * 콘솔에서 Kafka 에 쓰는 단 하나의 경로 (스펙 05 §5, §6.6 폐기 엣지의 키 정리).
 * kafka-console-maint 계정으로 `iiot.device.birth.{site}` 에 값이 없는 레코드(빈 값)만 쓴다. 다른 토픽 이름도, 값도 받지 않는다.
 * compact 정리가 돌면 그 key 의 BIRTH 가 지워진다. 이 클래스 밖에는 프로듀서가 없다 (단위 테스트가 소스를 검사한다).
 */
@Component
public class BirthTombstoneWriter {
    /** 지울 key 와 그 key 의 BIRTH 가 있는 파티션. */
    public record KeyAt(String key, int partition) {}

    private final KafkaClients clients;

    public BirthTombstoneWriter(KafkaClients clients) {
        this.clients = clients;
    }

    public List<Map<String, Object>> write(String site, String edge, List<KeyAt> keys) throws Exception {
        String topic = KafkaTopics.birth(site);
        for (KeyAt k : keys) {
            if (!RetireRules.keyOfEdge(k.key(), edge)) throw new IllegalArgumentException("이 엣지의 key 가 아닙니다: " + k.key());
        }
        List<Map<String, Object>> out = new ArrayList<>();
        if (keys.isEmpty()) return out;
        Map<String, Object> p = clients.maintProps("kafka-console-maint-retire");
        p.put("acks", "all");
        p.put("enable.idempotence", true);
        p.put("delivery.timeout.ms", 20_000);
        p.put("request.timeout.ms", 10_000);
        p.put("max.block.ms", 10_000);
        p.put("key.serializer", StringSerializer.class);
        p.put("value.serializer", ByteArraySerializer.class);
        try (KafkaProducer<String, byte[]> producer = new KafkaProducer<>(p)) {
            for (KeyAt k : keys) {
                RecordMetadata md = producer.send(new ProducerRecord<>(topic, k.partition(), k.key(), (byte[]) null)).get(20, TimeUnit.SECONDS);
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("key", k.key());
                m.put("partition", md.partition());
                m.put("offset", md.offset());
                out.add(m);
            }
        }
        return out;
    }
}
