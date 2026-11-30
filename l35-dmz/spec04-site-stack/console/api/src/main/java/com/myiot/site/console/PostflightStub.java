package com.myiot.site.console;

import com.fasterxml.jackson.databind.JsonNode;
import com.hivemq.client.mqtt.MqttClient;
import com.hivemq.client.mqtt.MqttClientSslConfig;
import com.hivemq.client.mqtt.datatypes.MqttQos;
import com.hivemq.client.mqtt.mqtt5.Mqtt5BlockingClient;
import com.hivemq.client.mqtt.mqtt5.message.publish.Mqtt5Publish;
import com.myiot.contracts.Json;
import com.myiot.contracts.MsgType;
import com.myiot.contracts.SysMetrics;
import com.myiot.contracts.Topics;
import com.myiot.contracts.payload.Quality;
import com.myiot.contracts.sparkplug.SparkplugCodec;
import com.myiot.contracts.tls.CertIdentity;
import com.myiot.contracts.tls.Pem;
import com.myiot.contracts.tls.TlsMaterial;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.bouncycastle.pkcs.jcajce.JcaPKCS10CertificationRequestBuilder;
import org.eclipse.tahu.protobuf.SparkplugBProto.DataType;
import org.eclipse.tahu.protobuf.SparkplugBProto.Payload;
import org.eclipse.tahu.protobuf.SparkplugBProto.Payload.Metric;
import org.springframework.stereotype.Component;

/**
 * 사후 점검용 내장 엣지 스텁 1대 (스펙 04 §3.3 6단계): 등록 → 토큰 → EST 발급 → 브로커 접속 → STATE 확인 → BIRTH·DATA 발행
 * → 브리지가 Kafka 적재(ack)까지 마쳤는지 확인. 실제 엣지와 같은 경로(8443, 8883)를 쓴다.
 */
@Component
public class PostflightStub {
    private final ConsoleProperties props;
    private final Db db;
    private final EdgeService edges;
    private final BridgeClient bridge;

    public PostflightStub(ConsoleProperties props, Db db, EdgeService edges, BridgeClient bridge) {
        this.props = props;
        this.db = db;
        this.edges = edges;
        this.bridge = bridge;
    }

    public List<Check> run(String actor) {
        List<Check> checks = new ArrayList<>();
        String edge = props.postflightEdge();
        String site = props.site();
        try {
            // 1. 등록 + 토큰 (이전 점검의 인증서는 폐기해 409를 피한다)
            long now = System.currentTimeMillis();
            if (db.row("select 1 from edge where edge_node_id = ?", edge) == null) edges.register(edge, "ring-5", "postflight", "사후 점검용 스텁", actor);
            db.update("update edge set status = 'REGISTERED' where edge_node_id = ?", edge);
            db.update("update cert set revoked_at = ?, revoke_reason = 'postflight re-run' where edge_node_id = ? and revoked_at is null", now, edge);
            String token = (String) edges.issueToken(edge, actor).get("token");
            checks.add(Check.pass("엣지 등록·토큰 발급", edge));

            // 2. EST 최초 발급 (CSR에는 CN만 넣는다 — C15와 같다)
            KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
            g.initialize(new ECGenParameterSpec("secp256r1"));
            KeyPair kp = g.generateKeyPair();
            byte[] csr = new JcaPKCS10CertificationRequestBuilder(new X500Name("CN=" + edge), kp.getPublic())
                    .build(new JcaContentSignerBuilder("SHA256withECDSA").build(kp.getPrivate())).getEncoded();
            TrustManagerFactory tmf = TlsMaterial.trustManagerFactory(Path.of(props.mqtt().ca()));
            SSLContext ssl = SSLContext.getInstance("TLS");
            ssl.init(null, tmf.getTrustManagers(), null);
            HttpClient http = HttpClient.newBuilder().sslContext(ssl).connectTimeout(Duration.ofSeconds(5)).build();
            HttpResponse<byte[]> res = http.send(HttpRequest.newBuilder(URI.create(props.est().url() + "/.well-known/est/simpleenroll"))
                    .timeout(Duration.ofSeconds(20)).header("Authorization", "Bearer " + token).header("Content-Type", "application/pkcs10")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(Base64.getEncoder().encode(csr))).build(), HttpResponse.BodyHandlers.ofByteArray());
            if (res.statusCode() != 200) {
                checks.add(Check.fail("EST 최초 발급", "HTTP " + res.statusCode() + " " + new String(res.body())));
                return checks;
            }
            X509Certificate cert = null;
            for (Certificate c : CertificateFactory.getInstance("X.509").generateCertificates(new ByteArrayInputStream(Base64.getMimeDecoder().decode(res.body())))) {
                if (c.getPublicKey().equals(kp.getPublic())) cert = (X509Certificate) c;
            }
            if (cert == null) {
                checks.add(Check.fail("EST 최초 발급", "응답 PKCS#7에 요청한 키의 인증서가 없습니다"));
                return checks;
            }
            CertIdentity id = CertIdentity.from(cert);
            if (!site.equals(id.group()) || !edge.equals(id.id())) {
                checks.add(Check.fail("EST 최초 발급", "인증서 프로파일 불일치: " + cert.getSubjectX500Principal()));
                return checks;
            }
            checks.add(Check.pass("EST 최초 발급", cert.getSubjectX500Principal().getName() + ", 만료 " + cert.getNotAfter().toInstant()));

            // 3. 브로커 접속 (edge 리스너) → STATE online 확인
            KeyStore ks = KeyStore.getInstance("PKCS12");
            ks.load(null, null);
            ks.setKeyEntry("edge", kp.getPrivate(), new char[0], new Certificate[] {cert, Pem.certificate(Path.of(props.mqtt().ca()))});
            KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(ks, new char[0]);
            URI uri = URI.create(props.mqtt().edgeUrl());
            Mqtt5BlockingClient mqtt = MqttClient.builder().useMqttVersion5().identifier("edge-" + edge)
                    .serverHost(uri.getHost()).serverPort(uri.getPort() > 0 ? uri.getPort() : 8883)
                    .sslConfig(MqttClientSslConfig.builder().keyManagerFactory(kmf).trustManagerFactory(tmf).handshakeTimeout(10, TimeUnit.SECONDS).build())
                    .buildBlocking();
            long bdSeq = now % 256;
            try {
                mqtt.connectWith().cleanStart(true).keepAlive(30)
                        .willPublish().topic(Topics.Sparkplug.node(site, MsgType.NDEATH, edge)).qos(MqttQos.AT_LEAST_ONCE)
                        .payload(Payload.newBuilder().setTimestamp(now).addMetrics(SparkplugCodec.bdSeqMetric(bdSeq, now)).build().toByteArray()).applyWillPublish()
                        .send();
            } catch (Exception e) {
                checks.add(Check.fail("브로커 접속 (8883, mTLS)", String.valueOf(e.getMessage())));
                return checks;
            }
            checks.add(Check.pass("브로커 접속 (8883, mTLS)", props.mqtt().edgeUrl()));
            try (Mqtt5BlockingClient.Mqtt5Publishes in = mqtt.publishes(com.hivemq.client.mqtt.MqttGlobalPublishFilter.ALL)) {
                mqtt.subscribeWith().topicFilter(Topics.Sparkplug.state(props.bridgeId())).qos(MqttQos.AT_LEAST_ONCE).send();
                boolean online = false;
                long until = System.currentTimeMillis() + 15_000;
                while (!online && System.currentTimeMillis() < until) {
                    Optional<Mqtt5Publish> p = in.receive(1, TimeUnit.SECONDS);
                    if (p.isPresent()) online = Json.MAPPER.readTree(p.get().getPayloadAsBytes()).path("online").asBoolean();
                }
                if (!online) {
                    checks.add(Check.fail("STATE online 확인", "15초 안에 STATE online을 받지 못했습니다 (브리지·Kafka 상태를 확인)"));
                    return checks;
                }
                checks.add(Check.pass("STATE online 확인", Topics.Sparkplug.state(props.bridgeId())));

                // 4. NBIRTH → DBIRTH → DDATA
                long before = acked(edge);
                String device = "CHK-01";
                long ts = System.currentTimeMillis();
                Metric.Builder rebirth = Metric.newBuilder().setName(SparkplugCodec.REBIRTH).setTimestamp(ts);
                SparkplugCodec.setValue(rebirth, DataType.Boolean, false);
                Metric.Builder js = Metric.newBuilder().setName(SysMetrics.sparkplugName(SysMetrics.JOURNAL_STATE)).setTimestamp(ts);
                SparkplugCodec.setValue(js, DataType.String, "LIVE");
                publish(mqtt, Topics.Sparkplug.node(site, MsgType.NBIRTH, edge), Payload.newBuilder().setTimestamp(ts).setSeq(0)
                        .addMetrics(SparkplugCodec.bdSeqMetric(bdSeq, ts)).addMetrics(rebirth).addMetrics(js).build());
                Metric.Builder def = Metric.newBuilder().setName("check/value").setAlias(1).setTimestamp(ts)
                        .setProperties(SparkplugCodec.properties(Quality.GOOD, "1"));
                SparkplugCodec.setValue(def, DataType.Float, 1.0f);
                publish(mqtt, Topics.Sparkplug.device(site, MsgType.DBIRTH, edge, device), Payload.newBuilder().setTimestamp(ts).setSeq(1).addMetrics(def).build());
                Metric.Builder val = Metric.newBuilder().setAlias(1).setTimestamp(ts).setProperties(SparkplugCodec.properties(Quality.GOOD, null));
                SparkplugCodec.setValue(val, DataType.Float, 2.0f);
                publish(mqtt, Topics.Sparkplug.device(site, MsgType.DDATA, edge, device), Payload.newBuilder().setTimestamp(ts).setSeq(2).addMetrics(val).build());
                checks.add(Check.pass("BIRTH·DATA 발행", "NBIRTH, DBIRTH, DDATA (ACL 허용)"));

                // 5. 브리지가 iiot.raw·birth·lifecycle에 적재(Kafka ack)했는지: NBIRTH 2건 + DBIRTH 3건 + DDATA 1건
                long got = 0;
                until = System.currentTimeMillis() + 20_000;
                while (System.currentTimeMillis() < until && (got = acked(edge) - before) < 6) Thread.sleep(500);
                JsonNode d = bridge.edgeOrNull(edge);
                if (got >= 6 && d != null && d.path("birthReceived").asBoolean())
                    checks.add(Check.pass("iiot.raw 도착", "브리지가 Kafka ack " + got + "건 확인 (iiot.raw, iiot.device.birth, iiot.device.lifecycle)"));
                else checks.add(Check.fail("iiot.raw 도착", "20초 안에 Kafka 적재가 확인되지 않았습니다 (ack " + got + "/6)"));
            } finally {
                try {
                    // 정상 종료: NDEATH를 직접 보내고 끊는다
                    mqtt.publishWith().topic(Topics.Sparkplug.node(site, MsgType.NDEATH, edge)).qos(MqttQos.AT_LEAST_ONCE)
                            .payload(Payload.newBuilder().setTimestamp(System.currentTimeMillis()).addMetrics(SparkplugCodec.bdSeqMetric(bdSeq, now)).build().toByteArray()).send();
                    mqtt.disconnect();
                } catch (Exception ignored) {
                    // 이미 끊김
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            checks.add(Check.fail("사후 점검", "중단됨"));
        } catch (Exception e) {
            checks.add(Check.fail("사후 점검", e.getClass().getSimpleName() + ": " + e.getMessage()));
        }
        return checks;
    }

    private void publish(Mqtt5BlockingClient mqtt, String topic, Payload p) {
        // QoS 1로 보내 ACL 거부(PUBACK 135)를 예외로 받는다. 실제 엣지는 QoS 0이다(스펙 00 §5.2)
        mqtt.publishWith().topic(topic).qos(MqttQos.AT_LEAST_ONCE).payload(p.toByteArray()).send();
    }

    private long acked(String edge) {
        JsonNode d = bridge.edgeOrNull(edge);
        return d == null ? 0 : d.path("kafkaAcked").asLong(0);
    }
}
