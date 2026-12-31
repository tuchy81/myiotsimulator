package com.myiot.site.bridge;

import com.myiot.contracts.ContractVersion;
import com.myiot.contracts.Json;
import com.myiot.contracts.KafkaHeaderNames;
import com.myiot.contracts.KafkaTopics;
import com.myiot.contracts.MsgType;
import com.myiot.contracts.SysMetrics;
import com.myiot.contracts.Topics;
import com.myiot.contracts.payload.Health;
import com.myiot.contracts.payload.Lifecycle;
import com.myiot.contracts.sparkplug.SparkplugCodec;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.eclipse.tahu.protobuf.SparkplugBProto.Payload;
import org.eclipse.tahu.protobuf.SparkplugBProto.Payload.Metric;

/**
 * 상향 라우팅 표 (스펙 00 §6.1–6.3). 상태가 없는 순수 함수다.
 * raw·birth는 Sparkplug 바이트 그대로, lifecycle·health는 JSON, cmd/ack·shadow/reported는 JSON 그대로.
 */
public final class Routing {
    private final String site;
    private final String bridgeId;

    public Routing(String site, String bridgeId) {
        this.site = site;
        this.bridgeId = bridgeId;
    }

    /**
     * @param decoded     디코드 실패면 null (raw·birth는 그래도 중계한다)
     * @param nodeAliases NBIRTH에서 얻은 노드 메트릭 alias → 이름 (NDATA 해석용). null 가능
     */
    public List<ProducerRecord<String, byte[]>> sparkplug(Topics.SparkplugTopic t, byte[] payload, Payload decoded,
                                                          long recvTs, Map<Long, String> nodeAliases) {
        return sparkplug(t, payload, decoded, recvTs, nodeAliases, null, null);
    }

    /**
     * @param jid  DDATA의 MQTT 5 User Property jid (B02). 있으면 iiot.raw 레코드에 Kafka 헤더 jid로 그대로 붙인다. null 가능
     * @param tier DDATA의 User Property tier (live|backfill). 있으면 헤더 tier. null 가능
     */
    public List<ProducerRecord<String, byte[]>> sparkplug(Topics.SparkplugTopic t, byte[] payload, Payload decoded,
                                                          long recvTs, Map<Long, String> nodeAliases, String jid, String tier) {
        MsgType type = t.type();
        String e = t.edgeNodeId();
        String d = t.deviceId();
        Long seq = type != MsgType.NDEATH && decoded != null && decoded.hasSeq() ? decoded.getSeq() : null;
        RecordHeaders h = headers(type, e, d, seq, recvTs);
        if (type == MsgType.DDATA) {
            put(h, KafkaHeaderNames.JID, jid);
            put(h, KafkaHeaderNames.TIER, tier);
        }
        String key = KafkaTopics.deviceKey(e, d);
        List<ProducerRecord<String, byte[]>> out = new ArrayList<>(3);
        switch (type) {
            case DBIRTH -> {
                out.add(rec(KafkaTopics.raw(site), key, payload, h));
                out.add(rec(KafkaTopics.birth(site), key, payload, h));
                out.add(rec(KafkaTopics.LIFECYCLE, key, lifecycle(type, e, d, decoded, recvTs), h));
            }
            case DDATA -> out.add(rec(KafkaTopics.raw(site), key, payload, h));
            case NBIRTH -> {
                out.add(rec(KafkaTopics.birth(site), key, payload, h));
                out.add(rec(KafkaTopics.LIFECYCLE, key, lifecycle(type, e, null, decoded, recvTs), h));
            }
            case NDEATH, DDEATH -> out.add(rec(KafkaTopics.LIFECYCLE, key, lifecycle(type, e, d, decoded, recvTs), h));
            case NDATA -> {
                Health health = health(e, decoded, recvTs, nodeAliases);
                if (health != null) out.add(rec(KafkaTopics.HEALTH, e, Json.write(health), h));
            }
            default -> { }
        }
        return out;
    }

    /** cmd/ack → iiot.cmd.result (key commandId), shadow/reported → iiot.device.shadow.reported (key edgeNodeId). */
    public List<ProducerRecord<String, byte[]>> iiot(Topics.IiotTopic t, byte[] payload, long recvTs) {
        RecordHeaders h = headers(t.type(), t.edgeNodeId(), null, null, recvTs);
        if (t.type() == MsgType.CMD_ACK) {
            String commandId = null;
            try {
                commandId = Json.MAPPER.readTree(payload).path("commandId").asText(null);
            } catch (Exception ignored) {
                // JSON이 아니어도 그대로 넘긴다 (key 없음)
            }
            if (commandId != null) h.add(KafkaHeaderNames.COMMAND_ID, commandId.getBytes(StandardCharsets.UTF_8));
            return List.of(rec(KafkaTopics.CMD_RESULT, commandId, payload, h));
        }
        if (t.type() == MsgType.SHADOW_REPORTED) {
            return List.of(rec(KafkaTopics.SHADOW_REPORTED, t.edgeNodeId(), payload, h));
        }
        return List.of();
    }

    byte[] lifecycle(MsgType type, String edge, String device, Payload decoded, long recvTs) {
        Long bdSeq = decoded != null && (type == MsgType.NBIRTH || type == MsgType.NDEATH) ? SparkplugCodec.bdSeq(decoded) : null;
        long ts = decoded != null && decoded.hasTimestamp() && decoded.getTimestamp() > 0 ? decoded.getTimestamp() : recvTs;
        return Json.write(new Lifecycle(type.name(), site, edge, device, bdSeq, ts));
    }

    /** NDATA·NBIRTH의 `_sys/*` 메트릭 → Health. `_sys` 메트릭이 하나도 없으면 null. */
    public static Health health(String edge, Payload decoded, long recvTs, Map<Long, String> nodeAliases) {
        if (decoded == null) return null;
        Map<String, Object> metrics = new LinkedHashMap<>();
        for (Metric m : decoded.getMetricsList()) {
            String name = m.hasName() && !m.getName().isEmpty() ? m.getName()
                    : (m.hasAlias() && nodeAliases != null ? nodeAliases.get(m.getAlias()) : null);
            if (name == null || !name.startsWith(SysMetrics.PREFIX)) continue;
            Object v = SparkplugCodec.getValue(m);
            if (v instanceof byte[]) continue;
            metrics.put(name.substring(SysMetrics.PREFIX.length()), v);
        }
        if (metrics.isEmpty()) return null;
        long ts = decoded.hasTimestamp() && decoded.getTimestamp() > 0 ? decoded.getTimestamp() : recvTs;
        return new Health(edge, ts, metrics);
    }

    /** 헤더 (스펙 00 §6.2). deviceId는 장치 메시지에만, seq는 있을 때만. */
    RecordHeaders headers(MsgType type, String edge, String device, Long seq, long recvTs) {
        RecordHeaders h = new RecordHeaders();
        put(h, KafkaHeaderNames.SITE, site);
        put(h, KafkaHeaderNames.GROUP_ID, site);
        put(h, KafkaHeaderNames.EDGE_NODE_ID, edge);
        put(h, KafkaHeaderNames.DEVICE_ID, device);
        put(h, KafkaHeaderNames.MSG_TYPE, type.name());
        put(h, KafkaHeaderNames.SEQ, seq == null ? null : seq.toString());
        put(h, KafkaHeaderNames.BROKER_RECV_TS, Long.toString(recvTs));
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
}
