package com.myiot.site.testkit.edgestub;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Map;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** 브로커 없이 띄워 본다: 설정 바인딩, CA 발급 모드로 엣지 만들기, 제어 API. 붙지 못하는 동안에는 버퍼에 쌓인다. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class EdgeStubContextTest {
    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) throws Exception {
        Path dir = Files.createTempDirectory("edge-stub-test");
        KeyPair ca = DevCaIssuer.newKeyPair();
        X500Name name = new X500Name("CN=test-ca");
        var b = new JcaX509v3CertificateBuilder(name, BigInteger.ONE, new Date(System.currentTimeMillis() - 1000),
                new Date(System.currentTimeMillis() + 86_400_000L), name, ca.getPublic());
        b.addExtension(Extension.basicConstraints, true, new BasicConstraints(true));
        var cert = new JcaX509CertificateConverter().getCertificate(b.build(new JcaContentSignerBuilder("SHA256withECDSA").build(ca.getPrivate())));
        Base64.Encoder b64 = Base64.getMimeEncoder(64, new byte[] {'\n'});
        Files.writeString(dir.resolve("ca.crt"), "-----BEGIN CERTIFICATE-----\n" + b64.encodeToString(cert.getEncoded()) + "\n-----END CERTIFICATE-----\n");
        Files.writeString(dir.resolve("ca.key"), "-----BEGIN PRIVATE KEY-----\n" + b64.encodeToString(ca.getPrivate().getEncoded()) + "\n-----END PRIVATE KEY-----\n");
        r.add("stub.ca-cert", () -> dir.resolve("ca.crt").toString());
        r.add("stub.ca-key", () -> dir.resolve("ca.key").toString());
        r.add("stub.broker-url", () -> "mqtts://127.0.0.1:1"); // 아무도 듣지 않는 포트
        r.add("stub.autostart", () -> "false");
        r.add("stub.connect-rate", () -> "100");
    }

    @Autowired
    TestRestTemplate rest;

    @Test
    @SuppressWarnings("unchecked")
    void controlApiWithoutBroker() throws Exception {
        Map<String, Object> st = rest.getForObject("/stub/status", Map.class);
        assertThat(st.get("running")).isEqualTo(false);
        assertThat((List<?>) st.get("edges")).isEmpty();

        st = rest.postForObject("/stub/load", Map.of("edges", 3, "devices", 2, "tags", 20, "periodMs", 100), Map.class);
        assertThat(st.get("running")).isEqualTo(true);
        assertThat(((Map<String, Object>) st.get("shape")).get("tags")).isEqualTo(20);
        Thread.sleep(1500);
        st = rest.getForObject("/stub/status", Map.class);
        List<Map<String, Object>> edges = (List<Map<String, Object>>) st.get("edges");
        assertThat(edges).extracting(e -> e.get("edge")).containsExactly("STUB-EDGE-001", "STUB-EDGE-002", "STUB-EDGE-003");
        for (Map<String, Object> e : edges) {
            assertThat(e.get("connected")).isEqualTo(false);
            assertThat(e.get("journalState")).isEqualTo("HOLD");
            assertThat(((Number) e.get("buffered")).intValue()).isGreaterThan(0);
            assertThat(e.get("bdSeq")).isNotNull();                      // 접속을 시도했다 (Will에 bdSeq)
            assertThat(String.valueOf(e.get("lastError"))).contains("disconnected"); // 인증서 발급은 됐고 접속만 실패
        }

        assertThat(rest.postForObject("/stub/edges/STUB-EDGE-002/seq-gap?skip=3", null, Map.class).get("skipped")).isEqualTo(3);
        assertThat(rest.postForEntity("/stub/edges/NOPE/seq-gap", null, Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(rest.postForEntity("/stub/edges/STUB-EDGE-001/probe?kind=bogus", null, Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        Map<String, Object> probe = rest.postForObject("/stub/edges/STUB-EDGE-001/probe?kind=dcmd", null, Map.class);
        assertThat(probe.get("topic")).isEqualTo("spBv1.0/HHI-D01-P03/DCMD/STUB-EDGE-001/DEV-01");
        assertThat(rest.postForObject("/stub/storm", null, Map.class).get("dropped")).isEqualTo(0);
        assertThat(rest.postForEntity("/stub/load", Map.of("edges", 0), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

        st = rest.postForObject("/stub/stop", null, Map.class);
        assertThat(st.get("running")).isEqualTo(false);
        assertThat(rest.getForObject("/actuator/health", Map.class).get("status")).isEqualTo("UP");
    }
}
