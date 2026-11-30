package com.myiot.kafkaarea.catalog;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/** mTLS 클라이언트 설정. 개발 PKI 의 PEM(PKCS#8 키) 을 Kafka 의 PEM 키스토어 형식으로 그대로 쓴다. */
public final class KafkaTls {
    private KafkaTls() {}

    /** cert·key·ca 는 PEM 파일 경로. cert 가 null 이면 PLAINTEXT (개발용 리스너). */
    public static Map<String, Object> clientProps(String bootstrap, String cert, String key, String ca) throws IOException {
        Map<String, Object> p = new HashMap<>();
        p.put("bootstrap.servers", bootstrap);
        if (cert == null || cert.isBlank()) {
            p.put("security.protocol", "PLAINTEXT");
            return p;
        }
        p.put("security.protocol", "SSL");
        p.put("ssl.keystore.type", "PEM");
        p.put("ssl.keystore.certificate.chain", Files.readString(Path.of(cert)));
        p.put("ssl.keystore.key", Files.readString(Path.of(key)));
        p.put("ssl.truststore.type", "PEM");
        p.put("ssl.truststore.certificates", Files.readString(Path.of(ca)));
        return p;
    }
}
