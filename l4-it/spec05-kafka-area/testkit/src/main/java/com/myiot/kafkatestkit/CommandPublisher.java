package com.myiot.kafkatestkit;

import com.myiot.contracts.ContractVersion;
import com.myiot.contracts.IdRules;
import com.myiot.contracts.KafkaHeaderNames;
import com.myiot.contracts.KafkaTopics;
import com.myiot.contracts.MsgType;
import com.myiot.contracts.jws.CommandJws;
import com.myiot.contracts.payload.CommandClaims;
import com.myiot.contracts.tls.Pem;
import com.myiot.kafkaarea.catalog.KafkaTls;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.serialization.StringSerializer;

/**
 * 명령 시험 발행기 (스펙 05 §7). 개발 키로 서명한 v1.0 명령 봉투(JWS)를 iiot.cmd.request.{site} 에 쓴다.
 * 개발 환경 전용이다. 운영에서 이 토픽에 쓸 수 있는 것은 C10 뿐이고(아키텍처 §11.3), 운영 카탈로그에는 dev-test 계정이 없다.
 */
final class CommandPublisher {
    private CommandPublisher() {}

    static int run(Args a) throws Exception {
        boolean dev = a.flag("dev");
        String bootstrap = a.get("bootstrap", "KAFKA_BOOTSTRAP", "kafka-d01.hhi.local:9093");
        String cert = a.get("cert", "KAFKA_CERT", "/pki/kafka-clients/dev-test/client.crt");
        String key = a.get("key", "KAFKA_KEY", "/pki/kafka-clients/dev-test/client.key");
        String ca = a.get("ca", "KAFKA_CA", "/pki/ca.crt");
        String site = a.get("site", "HHI-D01-P03"), edge = a.get("edge", "WELD-EDGE-012"), device = a.get("device", "PLC-03");
        String tag = a.get("tag", "weld/current_sp");
        String code = a.get("command-code", "1201");
        String value = a.get("value", "245.0"), valueType = a.get("value-type", "Float"), unit = a.get("unit", "A");
        String risk = a.get("risk", "L2");
        long ttlS = a.longOf("ttl-s", 10);
        String signKey = a.get("sign-key", "CMD_SIGN_KEY", "/pki/cmd-sign/cmd-sign-2026q4.key");
        String kidOpt = a.get("kid", null);
        String commandId = a.get("command-id", UUID.randomUUID().toString());
        String preEquals = a.get("precondition-equals", null);
        String preTol = a.get("precondition-tolerance", "0.5");
        String requester = a.get("requester", "dev-test");
        a.rejectUnknown();
        if (!dev) throw new IllegalArgumentException("명령 시험 발행기는 개발 환경 전용입니다. --dev 를 붙여 실행하세요");
        IdRules.requireNodeId(site, "site");
        IdRules.requireNodeId(edge, "edgeNodeId");
        IdRules.requireNodeId(device, "deviceId");

        String file = Path.of(signKey).getFileName().toString();
        String kid = kidOpt != null ? kidOpt : file.contains(".") ? file.substring(0, file.lastIndexOf('.')) : file;   // kid = 파일 이름
        PrivateKey pk = Pem.ed25519PrivateKey(Path.of(signKey));
        long now = System.currentTimeMillis();
        byte[] nonce = new byte[12];
        new SecureRandom().nextBytes(nonce);
        CommandClaims claims = new CommandClaims("1.0", commandId,
                new CommandClaims.Target(site, edge, device, code == null || code.isBlank() ? null : Integer.valueOf(code), tag),
                typed(value, valueType), valueType, unit,
                preEquals == null ? null : new CommandClaims.Precondition(tag, Double.valueOf(preEquals), Double.valueOf(preTol)),
                risk, new CommandClaims.Requester("user", requester), now, now + ttlS * 1000,
                "b64:" + Base64.getEncoder().encodeToString(nonce));
        String jws = CommandJws.sign(claims, pk, kid);

        Map<String, Object> p = KafkaTls.clientProps(bootstrap, cert, key, ca);
        p.put("client.id", "cmd-test-publisher");
        p.put("acks", "all");
        p.put("enable.idempotence", true);
        p.put("compression.type", "lz4");
        p.put("delivery.timeout.ms", 20_000);
        p.put("request.timeout.ms", 10_000);
        p.put("max.block.ms", 15_000);
        p.put("key.serializer", StringSerializer.class);
        p.put("value.serializer", StringSerializer.class);
        // key = deviceId (아키텍처 §9.1), value = JWS 그대로 (스펙 00 §6.1 하향)
        ProducerRecord<String, String> r = new ProducerRecord<>(KafkaTopics.cmdRequest(site), device, jws);
        h(r, KafkaHeaderNames.SITE, site);
        h(r, KafkaHeaderNames.GROUP_ID, site);
        h(r, KafkaHeaderNames.EDGE_NODE_ID, edge);
        h(r, KafkaHeaderNames.DEVICE_ID, device);
        h(r, KafkaHeaderNames.MSG_TYPE, MsgType.CMD_REQ.name());
        h(r, KafkaHeaderNames.COMMAND_ID, commandId);
        h(r, KafkaHeaderNames.CONTRACT_VER, ContractVersion.CURRENT);
        try (KafkaProducer<String, String> producer = new KafkaProducer<>(p)) {
            RecordMetadata md = producer.send(r).get(20, TimeUnit.SECONDS);
            System.out.printf("cmd-pub: commandId=%s kid=%s → %s-%d@%d (expiresAt=%d)%n", commandId, kid, md.topic(), md.partition(), md.offset(),
                    claims.expiresAt());
            System.out.println(jws);
            return 0;
        } catch (Exception e) {
            System.err.println("cmd-pub: 쓰기 실패: " + com.myiot.kafkaarea.catalog.ClusterInspector.rootMessage(e));
            return 1;
        }
    }

    static Object typed(String value, String type) {
        return switch (type) {
            case "Boolean" -> Boolean.parseBoolean(value);
            case "Int32" -> Integer.parseInt(value);
            case "Int64" -> Long.parseLong(value);
            case "Float", "Double" -> Double.parseDouble(value);
            case "String" -> value;
            default -> throw new IllegalArgumentException("value-type 은 Boolean, Int32, Int64, Float, Double, String 중 하나: " + type);
        };
    }

    private static void h(ProducerRecord<String, String> r, String k, String v) {
        r.headers().add(k, v.getBytes(StandardCharsets.UTF_8));
    }
}
