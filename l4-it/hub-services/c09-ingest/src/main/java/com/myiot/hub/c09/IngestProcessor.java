package com.myiot.hub.c09;

import com.myiot.contracts.ContractVersion;
import com.myiot.contracts.IdRules;
import com.myiot.contracts.KafkaHeaderNames;
import com.myiot.contracts.KafkaTopics;
import com.myiot.contracts.MsgType;
import com.myiot.contracts.sparkplug.SparkplugCodec;
import com.myiot.contracts.std.StdRecord;
import com.myiot.hub.common.HubHeaders;
import com.myiot.hub.common.StdCodec;
import java.util.ArrayList;
import java.util.List;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.Headers;
import org.eclipse.tahu.protobuf.SparkplugBProto.Payload;
import org.eclipse.tahu.protobuf.SparkplugBProto.Payload.Metric;

/**
 * C09 처리 규칙 (구현 사양서 B09, 아키텍처 §5.1 T3 → T4). Kafka 와 분리해 단위 시험한다.
 * <ol>
 *   <li>alias 는 birth 토픽(과 raw 의 DBIRTH)으로 이름으로 되돌린다.</li>
 *   <li>계약 검증: 위반만 iiot.dlq.{site} (헤더 dlqReason·dlqDetail·dlqTs·sourceTopic·sourcePartition·sourceOffset[·sourceMetric]).</li>
 *   <li>바인딩은 메트릭 ts 시점의 유효 행 (valid_from ≤ ts &lt; valid_to).</li>
 *   <li>바인딩이 없거나 BIRTH 를 아직 못 본 메트릭은 iiot.unmapped.{site} (이름을 채운 Sparkplug 로 다시 담음, 원본 키·헤더 유지).</li>
 *   <li>나머지는 iiot.std.{site} 에 Protobuf StdRecord, key = asset_id, 헤더 contentType (INTERFACES-v2.2 §6).</li>
 *   <li>is_historical 값은 현재값 캐시를 갱신하지 않는다.</li>
 * </ol>
 */
public final class IngestProcessor {
    // DLQ 사유 (계약 위반)
    public static final String E_HEADER = "E_HEADER";
    public static final String E_MSG_TYPE = "E_MSG_TYPE";
    public static final String E_CONTRACT_VER = "E_CONTRACT_VER";
    public static final String E_DECODE = "E_DECODE";
    public static final String E_METRIC_NAME = "E_METRIC_NAME";
    public static final String E_NO_TIMESTAMP = "E_NO_TIMESTAMP";
    public static final String E_VALUE = "E_VALUE";
    public static final String E_TYPE = "E_TYPE";
    public static final String E_QUALITY = "E_QUALITY";
    // 미매핑 사유 (재처리 대상)
    public static final String NO_BINDING = "NO_BINDING";
    public static final String NO_BIRTH = "NO_BIRTH";

    /** 한 레코드 처리 결과. */
    public static final class Result {
        public final List<ProducerRecord<String, byte[]>> out = new ArrayList<>();
        public final List<StdRecord> std = new ArrayList<>();
        public final List<String> dlqReasons = new ArrayList<>();
        public int unmappedMetrics;
        public String site;
    }

    private final AliasTable aliases;
    private final BindingIndex bindings;
    private final LatestCache latest;
    private final LongSupplier clock;

    public IngestProcessor(AliasTable aliases, BindingIndex bindings, LatestCache latest, LongSupplier clock) {
        this.aliases = aliases;
        this.bindings = bindings;
        this.latest = latest;
        this.clock = clock;
    }

    public int aliasDevices() { return aliases.devices(); }

    /** iiot.device.birth.{site} 레코드 (compact, key = edge[/device]). 장치 BIRTH 로 alias 표를 바꾼다. 빈 값(폐기 엣지 정리)은 표를 지운다. */
    public void onBirth(String topic, String key, byte[] value) {
        String site = KafkaTopics.siteOf(topic);
        if (site == null || key == null || !key.contains("/")) return;   // NBIRTH(노드)는 _sys 용이라 쓰지 않는다
        if (value == null) {
            aliases.remove(site, key);
            return;
        }
        try {
            aliases.applyBirth(site, key, SparkplugCodec.decode(value));
        } catch (Exception e) {
            // birth 토픽의 깨진 값은 raw 처리에서 DLQ 로 잡힌다
        }
    }

    /** iiot.raw.{site} 레코드 1건. */
    public Result onRaw(String topic, int partition, long offset, String key, byte[] value, Headers headers) {
        Result res = new Result();
        String site = topic.startsWith("iiot.raw.") ? KafkaTopics.siteOf(topic) : null;
        res.site = site;
        if (site == null) return res;
        String edge = HubHeaders.get(headers, KafkaHeaderNames.EDGE_NODE_ID);
        String device = HubHeaders.get(headers, KafkaHeaderNames.DEVICE_ID);
        String msgType = HubHeaders.get(headers, KafkaHeaderNames.MSG_TYPE);
        String cv = HubHeaders.get(headers, KafkaHeaderNames.CONTRACT_VER);
        // --- 레코드 단위 계약 검증 (IF-4: key = edgeNodeId/deviceId, 헤더 edgeNodeId·deviceId·msgType) ---
        if (!IdRules.isNodeId(edge) || !IdRules.isNodeId(device) || msgType == null) {
            return dlq(res, site, topic, partition, offset, key, value, headers, E_HEADER, "edgeNodeId·deviceId·msgType 헤더가 없거나 형식이 틀림", null);
        }
        if (!KafkaTopics.deviceKey(edge, device).equals(key)) {
            return dlq(res, site, topic, partition, offset, key, value, headers, E_HEADER, "key ≠ edgeNodeId/deviceId: " + key, null);
        }
        if (!MsgType.DDATA.name().equals(msgType) && !MsgType.DBIRTH.name().equals(msgType)) {
            return dlq(res, site, topic, partition, offset, key, value, headers, E_MSG_TYPE, "iiot.raw 에는 DBIRTH·DDATA 만: " + msgType, null);
        }
        if (cv != null && !ContractVersion.isSupported(cv)) {
            return dlq(res, site, topic, partition, offset, key, value, headers, E_CONTRACT_VER, "지원하지 않는 계약 버전: " + cv, null);
        }
        Payload payload;
        try {
            if (value == null) throw new IllegalArgumentException("빈 값");
            payload = SparkplugCodec.decode(value);
        } catch (Exception e) {
            return dlq(res, site, topic, partition, offset, key, value, headers, E_DECODE, "Sparkplug B 로 풀 수 없음: " + e.getMessage(), null);
        }
        if (MsgType.DBIRTH.name().equals(msgType)) aliases.applyBirth(site, key, payload);

        List<Metric> unmapped = new ArrayList<>();
        boolean noBirth = false;
        for (Metric m : payload.getMetricsList()) {
            AliasTable.MetricDef def = m.hasAlias() ? aliases.lookup(site, key, m.getAlias()) : null;
            String name = m.hasName() ? m.getName() : def == null ? null : def.name();
            if (name == null) {                                // BIRTH 를 아직 못 봄 → 재처리 대상
                unmapped.add(m);
                noBirth = true;
                continue;
            }
            if (!IdRules.isMetricName(name)) {
                dlq(res, site, topic, partition, offset, key, value, headers, E_METRIC_NAME, "메트릭 이름이 규칙(IF-1)에 맞지 않음", name);
                continue;
            }
            Metric eff = m.getDatatype() == 0 && def != null ? m.toBuilder().setDatatype(def.dataType()).build() : m;
            long ts = m.hasTimestamp() ? m.getTimestamp() : payload.hasTimestamp() ? payload.getTimestamp() : -1;
            if (ts < 0) {
                dlq(res, site, topic, partition, offset, key, value, headers, E_NO_TIMESTAMP, "메트릭·페이로드 시각 없음", name);
                continue;
            }
            Object v = SparkplugCodec.getValue(eff);
            if ((v == null && !eff.getIsNull()) || v instanceof byte[]) {
                dlq(res, site, topic, partition, offset, key, value, headers, E_VALUE, "값이 없거나 지원하지 않는 형식", name);
                continue;
            }
            String quality;
            try {
                quality = SparkplugCodec.quality(eff).name();
            } catch (RuntimeException e) {
                dlq(res, site, topic, partition, offset, key, value, headers, E_QUALITY, "Quality 속성이 정수가 아님", name);
                continue;
            }
            Binding b = bindings.find(site, edge, device, name, ts);
            if (b == null) {
                unmapped.add(withName(m, name, def));
                continue;
            }
            Object typed;
            try {
                typed = coerce(v, b.dataType());
            } catch (IllegalArgumentException e) {
                dlq(res, site, topic, partition, offset, key, value, headers, E_TYPE, e.getMessage(), name);
                continue;
            }
            String unit = b.unit() != null ? b.unit() : SparkplugCodec.engUnit(eff) != null ? SparkplugCodec.engUnit(eff) : def == null ? null : def.unit();
            StdRecord r = std(b, ts, typed, quality, unit, eff.getIsHistorical(), site, edge, device, name);
            emitStd(res, site, r, false);
        }
        if (!unmapped.isEmpty()) {
            res.unmappedMetrics += unmapped.size();
            res.out.add(unmappedRecord(site, topic, partition, offset, key, payload, unmapped, headers, noBirth ? NO_BIRTH : NO_BINDING));
        }
        return res;
    }

    /**
     * 미매핑 재처리 (B09 "바인딩 등록 이벤트로 unmapped 자동 재처리"). iiot.unmapped.{site} 레코드 1건 중
     * filter 에 맞고 지금 바인딩이 있는 메트릭만 std 로 낸다. 그 밖의 메트릭은 그대로 둔다 (토픽 보존 30일).
     */
    public Result reprocess(String topic, String key, byte[] value, Headers headers, Predicate<String> sourceFilter) {
        Result res = new Result();
        String site = topic.startsWith("iiot.unmapped.") ? KafkaTopics.siteOf(topic) : null;
        res.site = site;
        String edge = HubHeaders.get(headers, KafkaHeaderNames.EDGE_NODE_ID);
        String device = HubHeaders.get(headers, KafkaHeaderNames.DEVICE_ID);
        if (site == null || edge == null || device == null || value == null) return res;
        Payload payload;
        try {
            payload = SparkplugCodec.decode(value);
        } catch (Exception e) {
            return res;
        }
        for (Metric m : payload.getMetricsList()) {
            AliasTable.MetricDef def = m.hasAlias() ? aliases.lookup(site, key, m.getAlias()) : null;
            String name = m.hasName() ? m.getName() : def == null ? null : def.name();
            if (name == null || !IdRules.isMetricName(name)) continue;
            if (!sourceFilter.test(BindingIndex.key(site, edge, device, name))) continue;
            long ts = m.hasTimestamp() ? m.getTimestamp() : payload.hasTimestamp() ? payload.getTimestamp() : -1;
            if (ts < 0) continue;
            Binding b = bindings.find(site, edge, device, name, ts);
            if (b == null) continue;
            Metric eff = m.getDatatype() == 0 && def != null ? m.toBuilder().setDatatype(def.dataType()).build() : m;
            Object v = SparkplugCodec.getValue(eff);
            if ((v == null && !eff.getIsNull()) || v instanceof byte[]) continue;
            Object typed;
            String quality;
            try {
                typed = coerce(v, b.dataType());
                quality = SparkplugCodec.quality(eff).name();
            } catch (RuntimeException e) {
                continue;
            }
            String unit = b.unit() != null ? b.unit() : SparkplugCodec.engUnit(eff);
            emitStd(res, site, std(b, ts, typed, quality, unit, eff.getIsHistorical(), site, edge, device, name), true);
        }
        return res;
    }

    private void emitStd(Result res, String site, StdRecord r, boolean reprocessed) {
        ProducerRecord<String, byte[]> pr = new ProducerRecord<>(KafkaTopics.std(site), r.getAssetId(), StdCodec.encode(r));
        HubHeaders.put(pr.headers(), HubHeaders.CONTENT_TYPE, HubHeaders.STD_PROTOBUF);
        HubHeaders.put(pr.headers(), KafkaHeaderNames.SITE, site);
        HubHeaders.put(pr.headers(), KafkaHeaderNames.EDGE_NODE_ID, r.getEdgeNodeId());
        HubHeaders.put(pr.headers(), KafkaHeaderNames.DEVICE_ID, r.getDeviceId());
        HubHeaders.put(pr.headers(), KafkaHeaderNames.CONTRACT_VER, ContractVersion.CURRENT);
        if (reprocessed) HubHeaders.put(pr.headers(), HubHeaders.REPROCESSED, "true");
        res.out.add(pr);
        res.std.add(r);
        if (latest != null) latest.offer(r);
    }

    static StdRecord std(Binding b, long ts, Object value, String quality, String unit, boolean historical, String site, String edge,
                         String device, String sourceMetric) {
        StdRecord.Builder sb = StdRecord.newBuilder().setAssetId(b.assetId()).setMetricId(b.metricId()).setTsMs(ts)
                .setQuality(quality).setUnit(unit == null ? "" : unit).setIsHistorical(historical).setSite(site).setEdgeNodeId(edge)
                .setDeviceId(device).setSourceMetric(sourceMetric).setContractVer(ContractVersion.CURRENT);
        StdCodec.setValue(sb, value);
        return sb.build();
    }

    /** 표준 메트릭 data_type 에 맞춘다. Double ← 모든 수, Int64 ← 정수, Boolean ← 참거짓, String ← 아무 값. null 은 그대로. */
    static Object coerce(Object v, String dataType) {
        if (v == null || dataType == null) return v;
        return switch (dataType) {
            case "Double" -> {
                if (v instanceof Number n) yield n.doubleValue();
                throw new IllegalArgumentException("Double 메트릭에 " + v.getClass().getSimpleName() + " 값");
            }
            case "Int64" -> {
                if (v instanceof Integer || v instanceof Long || v instanceof Short || v instanceof Byte) yield ((Number) v).longValue();
                throw new IllegalArgumentException("Int64 메트릭에 " + v.getClass().getSimpleName() + " 값");
            }
            case "Boolean" -> {
                if (v instanceof Boolean) yield v;
                throw new IllegalArgumentException("Boolean 메트릭에 " + v.getClass().getSimpleName() + " 값");
            }
            case "String" -> String.valueOf(v);
            default -> v;
        };
    }

    private static Metric withName(Metric m, String name, AliasTable.MetricDef def) {
        Metric.Builder b = m.toBuilder().setName(name);
        if (m.getDatatype() == 0 && def != null) b.setDatatype(def.dataType());
        return b.build();
    }

    private ProducerRecord<String, byte[]> unmappedRecord(String site, String topic, int partition, long offset, String key, Payload src,
                                                          List<Metric> metrics, Headers headers, String reason) {
        Payload.Builder p = Payload.newBuilder();
        if (src.hasTimestamp()) p.setTimestamp(src.getTimestamp());
        if (src.hasSeq()) p.setSeq(src.getSeq());
        p.addAllMetrics(metrics);
        ProducerRecord<String, byte[]> r = new ProducerRecord<>(KafkaTopics.unmapped(site), key, p.build().toByteArray());
        copyHeaders(headers, r);
        HubHeaders.put(r.headers(), HubHeaders.UNMAPPED_REASON, reason);
        List<String> names = new ArrayList<>();
        for (Metric m : metrics) names.add(m.hasName() ? m.getName() : "alias:" + m.getAlias());
        HubHeaders.put(r.headers(), HubHeaders.UNMAPPED_METRICS, String.join(",", names));
        source(r, topic, partition, offset);
        return r;
    }

    private Result dlq(Result res, String site, String topic, int partition, long offset, String key, byte[] value, Headers headers,
                       String reason, String detail, String metric) {
        ProducerRecord<String, byte[]> r = new ProducerRecord<>(KafkaTopics.dlq(site), key, value);
        copyHeaders(headers, r);
        HubHeaders.put(r.headers(), KafkaHeaderNames.DLQ_REASON, reason);
        HubHeaders.put(r.headers(), KafkaHeaderNames.DLQ_DETAIL, detail);
        HubHeaders.put(r.headers(), KafkaHeaderNames.DLQ_TS, String.valueOf(clock.getAsLong()));
        HubHeaders.put(r.headers(), KafkaHeaderNames.SOURCE_METRIC, metric);
        source(r, topic, partition, offset);
        res.out.add(r);
        res.dlqReasons.add(reason);
        return res;
    }

    private static void source(ProducerRecord<String, byte[]> r, String topic, int partition, long offset) {
        HubHeaders.put(r.headers(), KafkaHeaderNames.SOURCE_TOPIC, topic);
        HubHeaders.put(r.headers(), KafkaHeaderNames.SOURCE_PARTITION, String.valueOf(partition));
        HubHeaders.put(r.headers(), KafkaHeaderNames.SOURCE_OFFSET, String.valueOf(offset));
    }

    private static void copyHeaders(Headers from, ProducerRecord<String, byte[]> to) {
        if (from == null) return;
        for (Header h : from) to.headers().add(h.key(), h.value());
    }
}
