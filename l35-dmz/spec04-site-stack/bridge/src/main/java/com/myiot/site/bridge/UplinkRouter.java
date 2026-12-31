package com.myiot.site.bridge;

import com.hivemq.client.mqtt.mqtt5.message.publish.Mqtt5Publish;
import com.myiot.contracts.MsgType;
import com.myiot.contracts.Topics;
import com.myiot.contracts.payload.Health;
import com.myiot.contracts.sparkplug.SparkplugCodec;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import com.hivemq.client.mqtt.mqtt5.datatypes.Mqtt5UserProperty;
import com.myiot.contracts.SysMetrics;
import com.myiot.contracts.payload.JidRanges;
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
 * 추적 중인 엣지(스펙 04 §8.2.2)는 메시지마다 머리 정보만 MessageTrace에 남긴다(값과 봉투 내용은 넘기지 않는다).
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
    private final MessageTrace trace;
    private final Map<String, RateCounter> routeCounters = new LinkedHashMap<>();
    private final Map<String, RateCounter> routeFailures = new LinkedHashMap<>();
    private final RateCounter received = new RateCounter();
    private final DataAckAggregator acks;
    private final BridgeEvents events;
    private final BackfillGovernor backfill;
    private final Counter ddataWithoutBirth;

    public UplinkRouter(BridgeProperties props, KafkaUplink kafka, EdgeSessions sessions, MeterRegistry meters, MessageTrace trace,
                        DataAckAggregator acks, BackfillGovernor backfill, BridgeEvents events) {
        this.events = events;
        this.props = props;
        this.kafka = kafka;
        this.sessions = sessions;
        this.meters = meters;
        this.trace = trace;
        this.acks = acks;
        this.backfill = backfill;
        this.ddataWithoutBirth = Counter.builder("iiot.bridge.ddata.without.birth").register(meters);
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
                // 추적: 타입과 크기만. 명령 봉투(ack·shadow)의 내용은 남기지 않는다
                MessageTrace.Entry te = trace.record(it.get().edgeNodeId(), key, null, null, payload.length, null);
                enqueue(p, key, null, routing.iiot(it.get(), payload, recv), recv, te);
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
            if (t.type() != MsgType.STATE && props.group().equals(t.group()) && trace.isActive(t.edgeNodeId())) {
                MessageTrace.Entry te = trace.record(t.edgeNodeId(), t.type().name(), t.deviceId(), null, payload.length, null);
                if (te != null) te.kafka(MessageTrace.IGNORED, null);
            }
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
                if (h.metrics().get(SysMetrics.JOURNAL_UNSENT) instanceof Number n) backfill.onHealth(t.edgeNodeId(), n.longValue());
            }
        }
        MessageTrace.Entry te = trace.isActive(t.edgeNodeId())
                ? trace.record(t.edgeNodeId(), t.type().name(), t.deviceId(), seq, payload.length, historical(decoded)) : null;
        if (t.type() != MsgType.DDATA) {
            enqueue(p, t.type().name(), s, routing.sparkplug(t, payload, decoded, recv, s.nodeAliases), recv, te);
            return;
        }
        // ---- DDATA (B02): User Property jid·tier, BIRTH 확인, ack ----
        String jidProp = userProperty(p, "jid");
        String tier = userProperty(p, "tier");
        List<long[]> jids = null;
        if (jidProp != null) {
            try {
                jids = JidRanges.parse(jidProp);
                if (jids.isEmpty()) jids = null;
            } catch (RuntimeException e) {
                // 형식이 틀린 jid는 없는 것으로 본다(ack하지 않음). 엣지는 시간 초과 뒤 다시 보낸다
                events("BAD_JID", t.edgeNodeId(), "invalid jid user property '" + jidProp + "': " + e.getMessage());
                jidProp = null;
            }
        }
        if (!sessions.hasBirth(t.edgeNodeId(), t.deviceId())) {
            ddataWithoutBirth.increment();
            s.ddataWithoutBirth++;
            if (jids != null) {
                // BIRTH 없는 DDATA는 발행도 ack도 하지 않는다 (alias를 풀 수 없다). Rebirth는 EdgeSessions가 재정렬 대기 뒤 요청한다.
                // 같은 jid의 다른 조각이 이미 Kafka에 갔더라도 그 jid는 ack하지 않는다 (poison)
                acks.poison(t.edgeNodeId(), jidProp);
                fail("DDATA");
                if (te != null) te.kafka(MessageTrace.DROPPED, null);
                p.acknowledge();
                return;
            }
            // jid 없는 DDATA(저널을 쓰지 않는 송신자): 그대로 보낸다 (버리면 유실). ack은 하지 않는다.
            // 계약 2.0에는 N-1(1.x) 엣지가 없다 — 2.0 엣지는 늘 jid를 붙인다. 이 길은 예외 어댑터의 가상 엣지(EXT-*)와 jid를 끈 시험 스텁이 탄다
        }
        if (tier != null) backfill.onDdata(t.edgeNodeId(), tier, payload.length);
        final boolean live = !"backfill".equals(tier);
        final String edge = t.edgeNodeId();
        final String jidKey = jids != null ? jidProp : null;
        // 한 저널 행이 여러 DDATA 조각으로 나뉘면 조각마다 같은 jid가 붙는다: 송신 전에 "진행 중"으로 세고,
        // 그 jid를 단 모든 조각의 Kafka 콜백이 성공하고 병합 창(1초) 동안 같은 jid가 더 오지 않아야 ack한다
        if (jidKey != null) acks.begin(edge, jidKey, jids);
        boolean queued = enqueue(p, "DDATA", s, routing.sparkplug(t, payload, decoded, recv, s.nodeAliases, jidProp, tier), recv, te, () -> {
            if (live) backfill.recordRealtimeLatency(Math.max(0, System.currentTimeMillis() - recv));
            if (jidKey != null) acks.complete(edge, jidKey);
        });
        if (!queued && jidKey != null) acks.poison(edge, jidKey);
    }

    static String userProperty(Mqtt5Publish p, String name) {
        for (Mqtt5UserProperty up : p.getUserProperties().asList()) {
            if (up.getName().toString().equals(name)) return up.getValue().toString();
        }
        return null;
    }

    private void events(String type, String edge, String msg) {
        events.emit(type, edge, msg);
    }

    /** 재전송분인가: 메트릭 가운데 is_historical이 하나라도 있으면 true. 디코드하지 못했으면 null. 값은 읽지 않는다. */
    static Boolean historical(Payload decoded) {
        if (decoded == null) return null;
        for (Metric m : decoded.getMetricsList()) if (m.hasIsHistorical() && m.getIsHistorical()) return true;
        return false;
    }

    private void enqueue(Mqtt5Publish p, String route, EdgeSession s, List<ProducerRecord<String, byte[]>> recs, long recv, MessageTrace.Entry te) {
        enqueue(p, route, s, recs, recv, te, null);
    }

    /** afterKafka: Kafka 송신 콜백이 모두 성공한 뒤(PUBACK 직전) 실행한다. ack 집합·지연 기록용. */
    /** @return false면 내부 큐가 가득 차 버려졌다. */
    private boolean enqueue(Mqtt5Publish p, String route, EdgeSession s, List<ProducerRecord<String, byte[]>> recs, long recv,
                            MessageTrace.Entry te, Runnable afterKafka) {
        count(route);
        if (recs.isEmpty()) {
            if (te != null) te.kafka(MessageTrace.NONE, null);
            p.acknowledge();
            return false;
        }
        Runnable done = () -> {
            if (s != null) {
                s.kafkaAcked += recs.size();
                s.lastKafkaAckTs = System.currentTimeMillis();
            }
            if (te != null) te.kafka(MessageTrace.OK, Math.max(0, System.currentTimeMillis() - recv));
            if (afterKafka != null) afterKafka.run();
            p.acknowledge();
        };
        if (!kafka.offer(new KafkaUplink.Pending(recs, recv, done))) {
            routeFailures.get(route).inc();
            if (te != null) te.kafka(MessageTrace.DROPPED, null);
            p.acknowledge();
            return false;
        }
        return true;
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
