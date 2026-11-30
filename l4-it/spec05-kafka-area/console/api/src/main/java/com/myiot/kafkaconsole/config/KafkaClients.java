package com.myiot.kafkaconsole.config;

import com.myiot.kafkaarea.catalog.ClusterInspector;
import com.myiot.kafkaarea.catalog.KafkaTls;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.Map;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.springframework.stereotype.Component;

/**
 * 콘솔의 Kafka 접속. 관리 동작은 super user 인증서(iiot-kafka-admin)의 AdminClient,
 * 레코드 읽기는 kafka-console 인증서의 컨슈머(그룹 없음, 커밋 없음)로 한다.
 * 콘솔에는 프로듀서가 없다. 어떤 토픽에도 쓰지 않는다 (스펙 05 §5: iiot.cmd.request.* 쓰기는 C10 만).
 */
@Component
public class KafkaClients {
    private final ConsoleProperties props;
    private final CatalogHolder catalog;
    private volatile Admin admin;

    public KafkaClients(ConsoleProperties props, CatalogHolder catalog) {
        this.props = props;
        this.catalog = catalog;
    }

    public Admin admin() {
        Admin a = admin;
        if (a == null) {
            synchronized (this) {
                if (admin == null) {
                    try {
                        Map<String, Object> p = KafkaTls.clientProps(catalog.bootstrap(), props.adminCert(), props.adminKey(), props.caCert());
                        p.put("client.id", "kafka-console-admin");
                        p.put("request.timeout.ms", 10_000);
                        p.put("default.api.timeout.ms", 15_000);
                        admin = Admin.create(p);
                    } catch (IOException e) {
                        throw new UncheckedIOException("관리자 인증서를 읽지 못했습니다: " + e.getMessage(), e);
                    }
                }
                a = admin;
            }
        }
        return a;
    }

    public ClusterInspector inspector() {
        return new ClusterInspector(admin());
    }

    /** kafka-console 인증서(super user 아님)의 AdminClient. 설치 점검의 "기본 거부" 확인에만 쓴다. 쓰고 나서 닫는다. */
    public Admin viewerAdmin() {
        try {
            Map<String, Object> p = KafkaTls.clientProps(catalog.bootstrap(), props.viewerCert(), props.viewerKey(), props.caCert());
            p.put("client.id", "kafka-console-probe");
            p.put("request.timeout.ms", 8_000);
            p.put("default.api.timeout.ms", 8_000);
            return Admin.create(p);
        } catch (IOException e) {
            throw new UncheckedIOException("콘솔 인증서를 읽지 못했습니다: " + e.getMessage(), e);
        }
    }

    /** 그룹이 없는 읽기 전용 컨슈머. assign + seek 로만 쓴다. */
    public KafkaConsumer<String, byte[]> viewerConsumer(String clientId, int maxPollRecords) {
        try {
            Map<String, Object> p = KafkaTls.clientProps(catalog.bootstrap(), props.viewerCert(), props.viewerKey(), props.caCert());
            p.put("client.id", clientId);
            p.put("enable.auto.commit", false);
            p.put("auto.offset.reset", "none");
            p.put("max.poll.records", maxPollRecords);
            p.put("fetch.max.bytes", 8 * 1024 * 1024);
            p.put("max.partition.fetch.bytes", 1024 * 1024);
            p.put("request.timeout.ms", 10_000);
            p.put("default.api.timeout.ms", 10_000);
            p.put("key.deserializer", StringDeserializer.class);
            p.put("value.deserializer", ByteArrayDeserializer.class);
            return new KafkaConsumer<>(p);
        } catch (IOException e) {
            throw new UncheckedIOException("콘솔 인증서를 읽지 못했습니다: " + e.getMessage(), e);
        }
    }

    @PreDestroy
    void close() {
        if (admin != null) admin.close(Duration.ofSeconds(2));
    }
}
