package com.myiot.site.extadapter;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.spec.ECGenParameterSpec;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Map;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** 브로커 없이 띄워 본다: 설정 바인딩, 소스 파일 읽기, 꺼진 동안의 스풀, 관리 API, 지표 이름. */
@AutoConfigureObservability(tracing = false)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ExtAdapterContextTest {
    private static Path dir;

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) throws Exception {
        dir = Files.createTempDirectory("ext-adapter-test");
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair kp = g.generateKeyPair();
        X500Name name = new X500Name("CN=ext-adapter-HHI-D01-P03,OU=HHI-D01-P03");
        var cert = new JcaX509CertificateConverter().getCertificate(new JcaX509v3CertificateBuilder(name, BigInteger.ONE,
                new Date(System.currentTimeMillis() - 1000), new Date(System.currentTimeMillis() + 86_400_000L), name, kp.getPublic())
                .build(new JcaContentSignerBuilder("SHA256withECDSA").build(kp.getPrivate())));
        Base64.Encoder b64 = Base64.getMimeEncoder(64, new byte[] {'\n'});
        Files.writeString(dir.resolve("client.crt"), "-----BEGIN CERTIFICATE-----\n" + b64.encodeToString(cert.getEncoded()) + "\n-----END CERTIFICATE-----\n");
        Files.writeString(dir.resolve("client.key"), "-----BEGIN PRIVATE KEY-----\n" + b64.encodeToString(kp.getPrivate().getEncoded()) + "\n-----END PRIVATE KEY-----\n");
        Files.writeString(dir.resolve("sources.json"), """
                [{"name":"lora01","username":"ext-lora01","virtualEdge":"EXT-LORA01-01","deviceId":"DEV-01","enabled":true,
                  "mapping":[{"path":"$.temp","tag":"env/temp","type":"Float","engUnit":"C"}]},
                 {"name":"off01","username":"ext-off01","virtualEdge":"EXT-OFF01-01","enabled":false,"mapping":[]},
                 {"name":"bad01","username":"ext-bad01","virtualEdge":"NOT-EXT-01","mapping":[]}]
                """);
        r.add("ext.cert", () -> dir.resolve("client.crt").toString());
        r.add("ext.key", () -> dir.resolve("client.key").toString());
        r.add("ext.ca", () -> dir.resolve("client.crt").toString());
        r.add("ext.mqtt-url", () -> "mqtts://127.0.0.1:1"); // 아무도 듣지 않는 포트
        r.add("ext.sources-file", () -> dir.resolve("sources.json").toString());
        r.add("ext.spool-dir", () -> dir.resolve("spool").toString());
    }

    @Autowired
    TestRestTemplate rest;
    @Autowired
    AdapterService adapter;
    @Autowired
    SourceLoader loader;

    @Test
    @SuppressWarnings("unchecked")
    void statusAndMetricsWithoutBroker() {
        loader.poll();
        adapter.onMessage("ext/v1/ext-lora01/up", "{\"temp\":21.5}".getBytes());
        adapter.onMessage("ext/v1/ext-lora01/up", "not json".getBytes());
        adapter.onMessage("ext/v1/ext-lora01/up", "{\"other\":1}".getBytes());
        adapter.onMessage("ext/v1/ext-off01/up", "{\"temp\":1}".getBytes());
        adapter.onMessage("ext/v1/ext-nobody/up", "{\"temp\":1}".getBytes());

        Map<String, Object> st = rest.getForObject("/admin/status", Map.class);
        assertThat(st.get("mqttConnected")).isEqualTo(false);
        assertThat(st.get("stateOnline")).isEqualTo(false);
        assertThat(((Number) st.get("unknownDropped")).intValue()).isEqualTo(2);
        List<Map<String, Object>> sources = (List<Map<String, Object>>) st.get("sources");
        assertThat(sources).hasSize(3);
        Map<String, Object> lora = sources.get(0);
        assertThat(lora.get("name")).isEqualTo("lora01");
        assertThat(lora.get("virtualEdge")).isEqualTo("EXT-LORA01-01");
        assertThat(((Number) lora.get("received")).intValue()).isEqualTo(3);
        assertThat(((Number) lora.get("published")).intValue()).isZero();
        assertThat(((Number) lora.get("spooled")).intValue()).isEqualTo(1); // 브로커가 없으니 스풀로
        assertThat(((Number) lora.get("errors")).intValue()).isGreaterThanOrEqualTo(2);
        assertThat(lora.get("lastMessageTs")).isNotNull();
        assertThat(lora.get("journalState")).isEqualTo("HOLD");
        assertThat(sources.get(1).get("enabled")).isEqualTo(false);
        assertThat(String.valueOf(sources.get(2).get("rejected"))).contains("virtualEdge");
        assertThat(Files.exists(dir.resolve("spool").resolve("EXT-LORA01-01.spool"))).isTrue();

        assertThat(rest.getForObject("/actuator/health", Map.class).get("status")).isEqualTo("UP");
        String prom = rest.getForObject("/actuator/prometheus", String.class);
        assertThat(prom).contains("iiot_ext_received_total{source=\"lora01\"").contains("iiot_ext_published_total")
                .contains("iiot_ext_spooled_total").contains("iiot_ext_unknown_dropped_total").contains("iiot_ext_state_online");
    }
}
