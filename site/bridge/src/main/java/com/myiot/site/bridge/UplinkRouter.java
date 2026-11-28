package com.myiot.site.bridge;

import com.hivemq.client.mqtt.mqtt5.message.publish.Mqtt5Publish;
import com.myiot.contracts.ContractVersion;
import com.myiot.contracts.Json;
import com.myiot.contracts.KafkaHeaderNames;
import com.myiot.contracts.KafkaTopics;
import com.myiot.contracts.MsgType;
import com.myiot.contracts.Topics;
import com.myiot.contracts.sparkplug.SparkplugCodec;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.eclipse.tahu.protobuf.SparkplugBProto.Payload;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 상향 라우팅 (02 문서 §2.3). 페이로드는 바꾸지 않고 Kafka 헤더만 붙인다.
 * seq·bdSeq를 읽기 위해서만 Sparkplug를 디코드한다. 디코드에 실패해도 원본은 중계한다(허브가 DLQ 처리).
 */
@Component
public class UplinkRouter {
    private static final Logger log = LoggerFactory.getLogger(UplinkRouter.class);

    /** 라우팅 규칙 — 콘솔 S4 표와 같은 구조. */
    public record Route(String key, String input, String output) {}

    public static final List<Route> ROUTES = List.of(
            new Route("DBIRTH", "spBv1.0/{G}/DBIRTH/{E}/{D}", "iiot.raw.{site} + iiot.device.lifecycle"),
            new Route("DDATA", "spBv1.0/{G}/DDATA/{E}/{D}", "iiot.raw.{site}"),
            new Route("NBIRTH", "spBv1.0/{G}/NBIRTH/{E}", "iiot.device.lifecycle + iiot.raw.{site}"),
            new Route("NDEATH", "spBv1.0/{G}/NDEATH/{E}", "iiot.device.lifecycle"),
            new Route("DDEATH", "spBv1.0/{G}/DDEATH/{E}/{D}", "iiot.device.lifecycle"),
            new Route("NDATA", "spBv1.0/{G}/NDATA/{E}", "iiot.device.health"),
            new Route("CMD_ACK", "iiot/v1/{G}/{E}/cmd/ack", "iiot.cmd.result"),
            new Route("SHADOW_REPORTED", "iiot/v1/{G}/{E}/shadow/reported", "(2차) 카운트만"),
            new Route("IGNORED", "STATE, NCMD, 그 외", "무시"),
            new Route("DOWN_CMD", "iiot.cmd.request.{site}", "iiot/v1/{G}/{E}/cmd/req (QoS 1)"),
            new Route("DOWN_REBIRTH", "seq 누락 감지", "spBv1.0/{G}/NCMD/{E} Rebirth"));

    private final BridgeProperties props;
    private final KafkaUplink kafka;
    private final EdgeSessions sessions;
    private final MeterRegistry meters;
    private final Map<String, RateCounter> routeCounters = new LinkedHashMap<>();
    private final Map<String, RateCounter> routeFailures = new LinkedHashMap<>();
    private final String bridgeId;

    public UplinkRouter(BridgeProperties props, KafkaUplink kafka, EdgeSessions sessions, MeterRegistry meters) {
        this.props = props;
        this.kafka = kafka;
        this.sessions = sessions;
        this.meters = meters;
        ROUTES.forEach(r -> {
            routeCounters.put(r.key(), new RateCounter());
            routeFailures.put(r.key(), new RateCounter());
        });
        String host;
        try {
            host = InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            host = "1";
        }
        this.bridgeId = props.hostId() + "#" + host;
    }

    /** MQTT 수신 콜백 (단일 스레드). Kafka 성공 후 PUBACK. */
    public void handle(Mqtt5Publish p) {
        String topic = p.getTopic().toString();
        byte[] payload = p.getPayloadAsBytes();
        long recv = System.currentTimeMillis();
        try {
            Optional<Topics.SparkplugTopic> sp = Topics.Sparkplug.parse(topic);
            if (sp.isPresent()) {
                handleSparkplug(p, sp.get(), payload, recv);
                return;
            }
            Optional<Topics.IiotTopic> it = Topics.Iiot.parse(topic);
            if (it.isPresent() && props.group().equals(it.get().group())) {
                handleIiot(p, it.get(), payload, recv);
                return;
            }
            count("IGNORED");
            p.acknowledge();
        } catch (RuntimeException e) {
            log.error("routing failed for {}", topic, e);
            routeFailures.get("IGNORED").inc();
            p.acknowledge();
        }
    }

    private void handleSparkplug(Mqtt5Publish p, Topics.SparkplugTopic t, byte[] payload, long recv) {
        meters.counter("bridge_mqtt_in_total", "msgType", t.type().name()).increment();
        if (t.type() == MsgType.STATE || t.type() == MsgType.NCMD || t.type() == MsgType.DCMD || !props.group().equals(t.group())) {
            count("IGNORED");
            p.acknowledge();
            return;
        }
        Payload decoded = null;
        try {
            decoded = SparkplugCodec.decode(payload);
        } catch (Exception e) {
            routeFailures.get(t.type().name()).inc();
            log.warn("Sparkplug decode failed for {} {}: {}", t.type(), t.edgeNodeId(), e.getMessage());
        }
        Long seq = decoded != null && decoded.hasSeq() ? decoded.getSeq() : null;
        Long bdSeq = decoded != null && (t.type() == MsgType.NBIRTH || t.type() == MsgType.NDEATH) ? SparkplugCodec.bdSeq(decoded) : null;
        if (t.type() == MsgType.NDEATH) seq = null; // NDEATH에는 seq가 없다
        sessions.onMessage(t.type(), t.edgeNodeId(), t.deviceId(), seq, bdSeq);

        String site = props.site();
        String e = t.edgeNodeId();
        String d = t.deviceId();
        RecordHeaders h = headers(t.type(), e, d, seq, bdSeq, recv);
        String rawKey = d == null ? e : e + "/" + d;
        String nodeKey = site + "/" + e;
        List<ProducerRecord<String, byte[]>> recs = new ArrayList<>(2);
        switch (t.type()) {
            case DBIRTH -> {
                recs.add(rec(KafkaTopics.raw(site), rawKey, payload, h));
                recs.add(rec(KafkaTopics.LIFECYCLE, nodeKey, payload, h));
            }
            case DDATA -> recs.add(rec(KafkaTopics.raw(site), rawKey, payload, h));
            case NBIRTH -> {
                recs.add(rec(KafkaTopics.LIFECYCLE, nodeKey, payload, h));
                recs.add(rec(KafkaTopics.raw(site), e, payload, h));
            }
            case NDEATH, DDEATH -> recs.add(rec(KafkaTopics.LIFECYCLE, nodeKey, payload, h));
            case NDATA -> recs.add(rec(KafkaTopics.HEALTH, nodeKey, payload, h));
            default -> {
                count("IGNORED");
                p.acknowledge();
                return;
            }
        }
        count(t.type().name());
        if (!kafka.offer(new KafkaUplink.Pending(recs, p::acknowledge))) {
            routeFailures.get(t.type().name()).inc();
            p.acknowledge(); // 큐 포화: STATE offline으로 엣지 버퍼링이 유도됨
        }
    }

    private void handleIiot(Mqtt5Publish p, Topics.IiotTopic t, byte[] payload, long recv) {
        meters.counter("bridge_mqtt_in_total", "msgType", t.type().name()).increment();
        if (t.type() == MsgType.CMD_ACK) {
            String commandId = null;
            try {
                commandId = Json.MAPPER.readTree(payload).path("commandId").asText(null);
            } catch (Exception e) {
                routeFailures.get("CMD_ACK").inc();
                log.warn("cmd/ack from {} is not JSON: {}", t.edgeNodeId(), e.getMessage());
            }
            RecordHeaders h = headers(MsgType.CMD_ACK, t.edgeNodeId(), null, null, null, recv);
            if (commandId != null) h.add(KafkaHeaderNames.COMMAND_ID, commandId.getBytes(StandardCharsets.UTF_8));
            count("CMD_ACK");
            if (!kafka.offer(new KafkaUplink.Pending(List.of(rec(KafkaTopics.CMD_RESULT, commandId, payload, h)), p::acknowledge))) {
                routeFailures.get("CMD_ACK").inc();
                p.acknowledge();
            }
            return;
        }
        count(t.type() == MsgType.SHADOW_REPORTED ? "SHADOW_REPORTED" : "IGNORED");
        p.acknowledge();
    }

    private RecordHeaders headers(MsgType type, String edge, String device, Long seq, Long bdSeq, long recv) {
        RecordHeaders h = new RecordHeaders();
        put(h, KafkaHeaderNames.SITE, props.site());
        put(h, KafkaHeaderNames.GROUP_ID, props.group());
        put(h, KafkaHeaderNames.EDGE_NODE_ID, edge);
        put(h, KafkaHeaderNames.DEVICE_ID, device);
        put(h, KafkaHeaderNames.MSG_TYPE, type.name());
        put(h, KafkaHeaderNames.SEQ, seq == null ? null : seq.toString());
        put(h, KafkaHeaderNames.BD_SEQ, bdSeq == null ? null : bdSeq.toString());
        put(h, KafkaHeaderNames.BROKER_RECV_TS, Long.toString(recv));
        put(h, KafkaHeaderNames.BRIDGE_ID, bridgeId);
        put(h, KafkaHeaderNames.CONTRACT_VER, ContractVersion.CURRENT);
        return h;
    }

    private static void put(RecordHeaders h, String k, String v) {
        if (v != null) h.add(k, v.getBytes(StandardCharsets.UTF_8));
    }

    private static ProducerRecord<String, byte[]> rec(String topic, String key, byte[] value, RecordHeaders h) {
        return new ProducerRecord<>(topic, null, key, value, new RecordHeaders(h.toArray()));
    }

    void count(String route) {
        routeCounters.get(route).inc();
    }

    void fail(String route) {
        routeFailures.get(route).inc();
    }

    public List<Map<String, Object>> stats() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Route r : ROUTES) {
            RateCounter c = r.key().equals("DOWN_REBIRTH") ? sessions.rebirths : routeCounters.get(r.key());
            out.add(BridgeEvents.map("key", r.key(), "input", r.input(), "output", r.output(),
                    "total", c.total(), "lastMinute", c.lastMinute(),
                    "failed", routeFailures.get(r.key()).total()));
        }
        return out;
    }
}
