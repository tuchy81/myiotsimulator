package com.myiot.hub.common;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;

/** Kafka 클라이언트 생성. mtls 면 개발 PKI 의 PEM 을 그대로 쓴다 (아키텍처 §8.1: 모두 SSL + mTLS). */
public class KafkaClients {
    private final KafkaSettings s;
    private final String clientIdPrefix;

    public KafkaClients(KafkaSettings settings, String clientIdPrefix) {
        this.s = settings;
        this.clientIdPrefix = clientIdPrefix;
    }

    public Properties base() {
        Properties p = new Properties();
        p.put("bootstrap.servers", s.bootstrap());
        if ("mtls".equalsIgnoreCase(s.auth())) {
            try {
                p.put("security.protocol", "SSL");
                p.put("ssl.keystore.type", "PEM");
                p.put("ssl.keystore.certificate.chain", Files.readString(Path.of(s.cert())));
                p.put("ssl.keystore.key", Files.readString(Path.of(s.key())));
                p.put("ssl.truststore.type", "PEM");
                p.put("ssl.truststore.certificates", Files.readString(Path.of(s.ca())));
            } catch (Exception e) {
                throw new IllegalStateException("Kafka PEM 파일을 읽을 수 없습니다: " + e.getMessage(), e);
            }
        }
        return p;
    }

    /** 그룹 컨슈머. 커밋은 처리 뒤 직접 한다 (at-least-once, 하류는 멱등 키로 중복을 흡수). */
    public KafkaConsumer<String, byte[]> consumer(String groupId) {
        Properties p = base();
        p.put("group.id", groupId);
        p.put("client.id", clientIdPrefix + "-" + groupId);
        p.put("enable.auto.commit", "false");
        p.put("auto.offset.reset", "earliest");
        p.put("metadata.max.age.ms", "15000"); // 새 사이트 토픽을 빨리 잡는다 (사이트 추가 시 허브 변경 0, 아키텍처 §8.4)
        p.put("max.poll.records", "500");
        return new KafkaConsumer<>(p, new StringDeserializer(), new ByteArrayDeserializer());
    }

    /** 그룹 없는 컨슈머 (assign 으로 표처럼 읽을 때: birth·state·unmapped 재처리·registry.change). */
    public KafkaConsumer<String, byte[]> standalone(String name) {
        Properties p = base();
        p.put("client.id", clientIdPrefix + "-" + name);
        p.put("enable.auto.commit", "false");
        p.put("auto.offset.reset", "earliest");
        p.put("max.poll.records", "1000");
        return new KafkaConsumer<>(p, new StringDeserializer(), new ByteArrayDeserializer());
    }

    /** 프로듀서 공통: acks=all, idempotence, lz4 (아키텍처 §8.1). */
    public KafkaProducer<String, byte[]> producer() {
        Properties p = base();
        p.put("client.id", clientIdPrefix + "-producer");
        p.put("acks", "all");
        p.put("enable.idempotence", "true");
        p.put("compression.type", "lz4");
        p.put("linger.ms", "10");
        return new KafkaProducer<>(p, new StringSerializer(), new ByteArraySerializer());
    }
}
