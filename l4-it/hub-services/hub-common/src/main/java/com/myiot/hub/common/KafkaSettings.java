package com.myiot.hub.common;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 허브 서비스의 Kafka 접속 설정 (hub.kafka.*). 주체 = 인증서 CN (개발 PKI kafka-clients/{c09-ingest,c11-registry,…}).
 *
 * @param bootstrap 주소 (기본 kafka-d01.hhi.local:9093)
 * @param auth      mtls | plaintext (plaintext 는 개발용 리스너만)
 * @param cert      클라이언트 인증서 PEM 경로
 * @param key       PKCS#8 키 PEM 경로
 * @param ca        CA PEM 경로
 */
@ConfigurationProperties("hub.kafka")
public record KafkaSettings(String bootstrap, String auth, String cert, String key, String ca) {
    public KafkaSettings {
        if (bootstrap == null || bootstrap.isBlank()) bootstrap = "kafka-d01.hhi.local:9093";
        if (auth == null || auth.isBlank()) auth = "mtls";
        if (cert == null) cert = "/certs/client.crt";
        if (key == null) key = "/certs/client.key";
        if (ca == null) ca = "/certs/ca.crt";
    }
}
