package com.myiot.site.bridge;

import static org.junit.jupiter.api.Assertions.*;

import com.myiot.contracts.payload.ConnectionPackage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 접속 패키지 (스펙 00 §6.5) 검증과 클라이언트 설정, 프로듀서 설정 (§6.4). */
class KafkaConnectionTest {
    static final String SITE = "HHI-D01-P03";

    static ConnectionPackage pkg(String auth, String ca) {
        return new ConnectionPackage(SITE, "kafka-d01.hhi.local:9093", "bridge-" + SITE, auth, ConnectionPackage.bridgeTopics(SITE), ca, "2.0");
    }

    @Test
    void validPackagesPass() {
        assertEquals(List.of(), KafkaConnection.validate(pkg("mtls", "-----BEGIN CERTIFICATE-----\nx\n-----END CERTIFICATE-----"), SITE, "bridge-" + SITE));
        assertEquals(List.of(), KafkaConnection.validate(pkg("plaintext", null), SITE, "bridge-" + SITE));
    }

    @Test
    void wrongSiteMissingTopicAndMissingCaAreReported() {
        var noBirth = new ConnectionPackage("HHI-D01-P99", "k:9093", "bridge-X", "mtls",
                new ConnectionPackage.TopicSet(List.of("iiot.raw.HHI-D01-P03"), List.of()), null, "1.1");   // 계약 메이저가 다르다 (2.0과 호환 안 됨)
        List<String> e = KafkaConnection.validate(noBirth, SITE, "bridge-" + SITE);
        assertTrue(e.stream().anyMatch(s -> s.startsWith("site ")));
        assertTrue(e.stream().anyMatch(s -> s.contains("caCert")));
        assertTrue(e.stream().anyMatch(s -> s.contains("iiot.device.birth.HHI-D01-P03")));
        assertTrue(e.stream().anyMatch(s -> s.contains("contractVer")));
        assertTrue(e.stream().anyMatch(s -> s.contains("principal")));
    }

    @Test
    void mtlsUsesPemStoresAndProducerSettingsFollowTheContract(@TempDir Path dir) throws Exception {
        Path cert = Files.writeString(dir.resolve("c.crt"), "CERT");
        Path key = Files.writeString(dir.resolve("c.key"), "KEY");
        Properties c = KafkaConnection.clientProps(pkg("mtls", "CA"), cert, key);
        assertEquals("SSL", c.get("security.protocol"));
        assertEquals("PEM", c.get("ssl.keystore.type"));
        assertEquals("CERT", c.get("ssl.keystore.certificate.chain"));
        assertEquals("KEY", c.get("ssl.keystore.key"));
        assertEquals("CA", c.get("ssl.truststore.certificates"));
        assertNull(KafkaConnection.clientProps(pkg("plaintext", null), cert, key).get("security.protocol"));
        Properties p = KafkaUplink.producerProps(c, "x");
        assertEquals("all", p.get("acks"));
        assertEquals(true, p.get("enable.idempotence"));
        assertEquals("lz4", p.get("compression.type"));
        assertEquals(20, p.get("linger.ms"));
        assertEquals(256 * 1024, p.get("batch.size"));
    }
}
