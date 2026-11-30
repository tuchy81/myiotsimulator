package com.myiot.hub.stub;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.stereotype.Component;

/** Kafka 클라이언트 생성. mtls면 PEM 파일을 그대로 쓴다 (주체 = 인증서 CN, 예: c09-ingest). */
@Component
public class KafkaClients {
    private final StubProperties props;

    public KafkaClients(StubProperties props) { this.props = props; }

    private Properties base() {
        Properties p = new Properties();
        p.put("bootstrap.servers", props.bootstrap());
        if ("mtls".equalsIgnoreCase(props.auth())) {
            try {
                p.put("security.protocol", "SSL");
                p.put("ssl.keystore.type", "PEM");
                p.put("ssl.keystore.certificate.chain", Files.readString(Path.of(props.cert())));
                p.put("ssl.keystore.key", Files.readString(Path.of(props.key())));
                p.put("ssl.truststore.type", "PEM");
                p.put("ssl.truststore.certificates", Files.readString(Path.of(props.ca())));
            } catch (Exception e) {
                throw new IllegalStateException("cannot read Kafka PEM files: " + e.getMessage(), e);
            }
        }
        return p;
    }

    public KafkaConsumer<String, byte[]> consumer(String groupId) {
        Properties p = base();
        p.put("group.id", groupId);
        p.put("enable.auto.commit", "true");
        p.put("auto.offset.reset", "earliest");
        p.put("metadata.max.age.ms", "15000"); // 새 사이트 토픽을 빨리 잡는다
        p.put("max.poll.records", "500");
        return new KafkaConsumer<>(p, new StringDeserializer(), new ByteArrayDeserializer());
    }

    public KafkaProducer<String, byte[]> producer() {
        Properties p = base();
        p.put("acks", "all");
        p.put("enable.idempotence", "true");
        p.put("compression.type", "lz4");
        p.put("linger.ms", "20");
        return new KafkaProducer<>(p, new StringSerializer(), new ByteArraySerializer());
    }
}
