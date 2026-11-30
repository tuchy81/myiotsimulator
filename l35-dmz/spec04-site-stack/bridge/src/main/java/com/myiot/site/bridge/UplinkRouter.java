package com.myiot.site.bridge;

import com.hivemq.client.mqtt.mqtt5.message.publish.Mqtt5Publish;
import com.myiot.contracts.MsgType;
import com.myiot.contracts.Topics;
import com.myiot.contracts.payload.Health;
import com.myiot.contracts.sparkplug.SparkplugCodec;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.eclipse.tahu.protobuf.SparkplugBProto.Payload;
import org.eclipse.tahu.protobuf.SparkplugBProto.Payload.Metric;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 상향 중계 (스펙 04 §5, 스펙 00 §6.1). 메트릭 값은 해석하지 않는다. seq·메시지 타입과 노드 수준 메시지(lifecycle, health)만 읽는다.
 * 디코드에 실패해도 raw·birth는 원본 그대로 중계한다.
 */
@Component
public class UplinkRouter {
    private static final Logger log = LoggerFactory.getLogger(UplinkRouter.class);

    /** 라우팅 규칙 — 콘솔 D6 표. */
    public record Route(String key, String input, String output) {}

    public static final List<Route> ROUTES = List.of(
            new Route("DBIRTH", "spBv1.0/{G}/DBIRTH/{E}/{D}", "iiot.raw.{site} + iiot.device.birth.{site} + iiot.device.lifecycle"),
            new Route("DDATA", "spBv1.0/{G}/DDATA/{E}/{D}", "iiot.raw.{site}"),
            new Route("NBIRTH", "spBv1.0/{G}/NBIRTH/{E}", "iiot.device.birth.{site} + iiot.device.lifecycle"),
            new Route("NDEATH", "spBv1.0/{G}/NDEATH/{E}", "iiot.device.lifecycle"),
            new Route("DDEATH", "spBv1.0/{G}/DDEATH/{E}/{D}", "iiot.device.lifecycle"),
            new Route("NDATA", "spBv1.0/{G}/NDATA/{E}", "iiot.device.health"),
            new Route("CMD_ACK", "iiot/v1/{G}/{E}/cmd/ack", "iiot.cmd.result"),
            new Route("SHADOW_REPORTED", "iiot/v1/{G}/{E}/shadow/reported", "iiot.device.shadow.reported"),
            new Route("IGNORED", "STATE, NCMD, 그 외", "무시"),
            new Route("DOWN_CMD", "iiot.cmd.request.{site}", "iiot/v1/{G}/{E}/cmd/req (QoS 1)"),
            new Route("DOWN_SHADOW", "iiot.device.shadow.desired.{site}", "iiot/v1/{G}/{E}/shadow/desired (QoS 1, retain)"),
            new Route("DOWN_REBIRTH", "seq 누락 감지", "spBv1.0/{G}/NCMD/{E} Rebirth"));

    private final BridgeProperties props;
    private final KafkaUplink kafka;
    private final EdgeSessions sessions;
    private final MeterRegistry meters;
    private final Routing routing;
    private final Map<String, RateCounter> routeCounters = new LinkedHashMap<>();
    private final Map<String, RateCounter> routeFailures = new LinkedHashMap<>();
    private final RateCounter received = new RateCounter();

    public UplinkRouter(BridgeProperties props, KafkaUplink kafka, EdgeSessions sessions, MeterRegistry meters) {
        this.props = props;
        this.kafka = kafka;
        this.sessions = sessions;
        this.meters = meters;
        this.routing = new Routing(props.site(), props.hostId());
        ROUTES.forEach(r -> {
            routeCounters.put(r.key(), new RateCounter());
            routeFailures.put(r.key(), new RateCounter());
        });
    }

    /** MQTT 수신 콜백 (단일 스레드). QoS 1 메시지는 Kafka 성공 뒤 PUBACK. */
    public void handle(Mqtt5Publish p) {
        String topic = p.getTopic().toString();
        byte[] payload = p.getPayloadAsBytes();
        long recv = System.currentTimeMillis();
        received.inc();
        try {
            Optional<Topics.SparkplugTopic> sp = Topics.Sparkplug.parse(topic);
            if (sp.isPresent()) {
                handleSparkplug(p, sp.get(), payload, recv);
                return;
            }
            Optional<Topics.IiotTopic> it = Topics.Iiot.parse(topic);
            if (it.isPresent() && props.group().equals(it.get().group())
                    && (it.get().type() == MsgType.CMD_ACK || it.get().type() == MsgType.SHADOW_REPORTED)) {
                meters.counter("iiot.bridge.mqtt.received", "msgType", it.get().type().name()).increment();
                String key = it.get().type().name();
                enqueue(p, key, null, routing.iiot(it.get(), payload, recv), recv);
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
        meters.counter("iiot.bridge.mqtt.received", "msgType", t.type().name()).increment();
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
        Long seq = t.type() != MsgType.NDEATH && decoded != null && decoded.hasSeq() ? decoded.getSeq() : null;
        Long bdSeq = decoded != null && (t.type() == MsgType.NBIRTH || t.type() == MsgType.NDEATH) ? SparkplugCodec.bdSeq(decoded) : null;
        sessions.onMessage(t.type(), t.edgeNodeId(), t.deviceId(), seq, bdSeq);
        EdgeSession s = sessions.session(t.edgeNodeId());
        if (decoded != null && t.type() == MsgType.NBIRTH) {
            Map<Long, String> aliases = new HashMap<>();
            for (Metric m : decoded.getMetricsList()) if (m.hasAlias() && m.hasName()) aliases.put(m.getAlias(), m.getName());
            s.nodeAliases = aliases;
        }
        if (decoded != null && (t.type() == MsgType.NBIRTH || t.type() == MsgType.NDATA)) {
            // 관리 API용 최근 헬스 값 (스펙 04 §5.3). NBIRTH의 초기값과 NDATA의 변경분을 합친다.
            Health h = Routing.health(t.edgeNodeId(), decoded, recv, s.nodeAliases);
            if (h != null) {
                Map<String, Object> merged = new LinkedHashMap<>(s.health);
                merged.putAll(h.metrics());
                s.setHealth(h.ts(), merged);
            }
        }
        enqueue(p, t.type().name(), s, routing.sparkplug(t, payload, decoded, recv, s.nodeAliases), recv);
    }

    private void enqueue(Mqtt5Publish p, String route, EdgeSession s, List<ProducerRecord<String, byte[]>> recs, long recv) {
        count(route);
        if (recs.isEmpty()) {
            p.acknowledge();
            return;
        }
        Runnable done = () -> {
            if (s != null) {
                s.kafkaAcked += recs.size();
                s.lastKafkaAckTs = System.currentTimeMillis();
            }
            p.acknowledge();
        };
        if (!kafka.offer(new KafkaUplink.Pending(recs, recv, done))) {
            routeFailures.get(route).inc();
            p.acknowledge();
        }
    }

    void count(String route) {
        RateCounter c = routeCounters.get(route);
        if (c != null) c.inc();
    }

    void fail(String route) {
        RateCounter c = routeFailures.get(route);
        if (c != null) c.inc();
    }

    public double mqttPerSecond() {
        return received.perSecond();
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
