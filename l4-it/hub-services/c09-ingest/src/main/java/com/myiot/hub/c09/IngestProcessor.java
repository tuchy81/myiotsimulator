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
 *   <li>계약 검증: 위반만 iiot.dlq.{site} (헤더 dlqReason·dlqDetail·dlqTs·sourceTopic·sourcePartition·sourceOffset). raw 레코드 1건에 DLQ 는 1건이다:
 *       메트릭 단위 위반이 여럿이어도 원본을 한 번만 보내고, 위반 메트릭 이름은 sourceMetric(쉼표), 수는 dlqMetricCount, 메트릭별 사유는 dlqDetail 에 적는다.
 *       dlqReason 은 첫 위반의 사유다. 헤더 contractVer 가 없는 레코드는 통과시킨다 (있는데 지원 밖일 때만 E_CONTRACT_VER).</li>
 *   <li>바인딩은 메트릭 ts 시점의 유효 행 (valid_from ≤ ts &lt; valid_to).</li>
 *   <li>바인딩이 없거나 BIRTH 를 아직 못 본 메트릭은 iiot.unmapped.{site} (이름을 채운 Sparkplug 로 다시 담음, 원본 키·헤더 유지).</li>
 *   <li>나머지는 iiot.std.{site} 에 Protobuf StdRecord, key = asset_id, 헤더 contentType (INTERFACES-v2.2 §6).</li>
 *   <li>is_historical 값은 현재값 캐시를 갱신하지 않는다.</li>
 *   <li>DBIRTH 의 값 없는 메트릭(is_null·값 미설정)은 정의일 뿐이라 std·unmapped 로 내지 않는다 (시계열 첫 값이 null 이 되지 않게).</li>
 *   <li>NO_BIRTH 로 보낸 장치를 기억했다가 그 장치의 DBIRTH 가 오면 알린다 (재처리는 IngestService).</li>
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
        /** DLQ 로 보낸 레코드의 사유 (raw 1건에 많아야 1개). */
        public final List<String> dlqReasons = new ArrayList<>();
        /** 계약을 어긴 메트릭 수 (메트릭 단위 위반). */
        public int dlqMetrics;
        public int unmappedMetrics;
        public String site;
        /** DBIRTH 였고 그 장치의 NO_BIRTH 미매핑이 남아 있으면 그 처음 시각 (재처리 시작점). 아니면 null. */
        public Long noBirthSince;
    }

    /** DLQ 헤더 길이 한도 (메트릭이 아주 많은 레코드). */
    static final int DLQ_HEADER_MAX = 2000;

    private record Violation(String reason, String detail, String metric) {}

    private final AliasTable aliases;
    private final BindingIndex bindings;
    private final LatestCache latest;
    private final LongSupplier clock;
    private final NoBirthTracker noBirth;
    /** birth 토픽에서 장치별로 마지막에 반영한 레코드의 {파티션, 시각}. 파티션 수가 바뀌어 같은 키가 두 파티션에 있을 때 옛것이 새것을 덮지 않게 한다. */
    private final java.util.Map<String, long[]> birthApplied = new java.util.concurrent.ConcurrentHashMap<>();

    public IngestProcessor(AliasTable aliases, BindingIndex bindings, LatestCache latest, LongSupplier clock) {
        this(aliases, bindings, latest, clock, new NoBirthTracker());
    }

    public IngestProcessor(AliasTable aliases, BindingIndex bindings, LatestCache latest, LongSupplier clock, NoBirthTracker noBirth) {
        this.aliases = aliases;
        this.bindings = bindings;
        this.latest = latest;
        this.clock = clock;
        this.noBirth = noBirth;
    }

    public NoBirthTracker noBirth() { return noBirth; }

    public int aliasDevices() { return aliases.devices(); }

    /** iiot.device.birth.{site} 레코드 (compact, key = edge[/device]). 장치 BIRTH 로 alias 표를 바꾼다. 빈 값(폐기 엣지 정리)은 표를 지운다. */
    public void onBirth(String topic, String key, byte[] value) {
        onBirth(topic, 0, 0L, key, value);
    }

    /**
     * birth 토픽 레코드 1건 (파티션·레코드 시각 포함). 같은 파티션 안에서는 오프셋 순서대로 반영한다. 다른 파티션에서 온 것은
     * 레코드 시각이 마지막 반영분보다 오래면 버린다 (파티션 수가 늘어 같은 키가 옛 파티션과 새 파티션에 함께 남은 경우).
     *
     * @return 장치 DBIRTH 를 반영했고 그 장치의 NO_BIRTH 미매핑이 남아 있으면 그 처음 시각 (재처리 시작점), 아니면 null
     */
    public Long onBirth(String topic, int partition, long recordTs, String key, byte[] value) {
        String site = KafkaTopics.siteOf(topic);
        if (site == null || key == null || !key.contains("/")) return null;   // NBIRTH(노드)는 _sys 용이라 쓰지 않는다
        String k = AliasTable.key(site, key);
        long[] last = birthApplied.get(k);
        if (last != null && last[0] != partition && recordTs < last[1]) return null;
        birthApplied.put(k, new long[] {partition, recordTs});
        if (value == null) {
            aliases.remove(site, key);
            return null;
        }
        try {
            aliases.applyBirth(site, key, SparkplugCodec.decode(value));
        } catch (Exception e) {
            return null;   // birth 토픽의 깨진 값은 raw 처리에서 DLQ 로 잡힌다
        }
        return noBirth.take(site, key, clock.getAsLong());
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
        boolean birth = MsgType.DBIRTH.name().equals(msgType);
        if (birth) {
            aliases.applyBirth(site, key, payload);
            res.noBirthSince = this.noBirth.take(site, key, clock.getAsLong());
        }

        List<Metric> unmapped = new ArrayList<>();
        List<Violation> violations = new ArrayList<>();
        boolean noBirth = false;
        for (Metric m : payload.getMetricsList()) {
            // DBIRTH 의 값 없는 메트릭은 정의(이름·alias·형식)만 알린다. 값으로 내지 않는다
            if (birth && (m.getIsNull() || m.getValueCase() == Metric.ValueCase.VALUE_NOT_SET)) continue;
            AliasTable.MetricDef def = m.hasAlias() ? aliases.lookup(site, key, m.getAlias()) : null;
            String name = m.hasName() ? m.getName() : def == null ? null : def.name();
            if (name == null) {                                // BIRTH 를 아직 못 봄 → 재처리 대상
                unmapped.add(m);
                noBirth = true;
                continue;
            }
            if (!IdRules.isMetricName(name)) {
                violations.add(new Violation(E_METRIC_NAME, "메트릭 이름이 규칙(IF-1)에 맞지 않음", name));
                continue;
            }
            Metric eff = m.getDatatype() == 0 && def != null ? m.toBuilder().setDatatype(def.dataType()).build() : m;
            long ts = m.hasTimestamp() ? m.getTimestamp() : payload.hasTimestamp() ? payload.getTimestamp() : -1;
            if (ts < 0) {
                violations.add(new Violation(E_NO_TIMESTAMP, "메트릭·페이로드 시각 없음", name));
                continue;
            }
            Object v = SparkplugCodec.getValue(eff);
            if ((v == null && !eff.getIsNull()) || v instanceof byte[]) {
                violations.add(new Violation(E_VALUE, "값이 없거나 지원하지 않는 형식", name));
                continue;
            }
            String quality;
            try {
                quality = SparkplugCodec.quality(eff).name();
            } catch (RuntimeException e) {
                violations.add(new Violation(E_QUALITY, "Quality 속성이 정수가 아님", name));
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
                violations.add(new Violation(E_TYPE, e.getMessage(), name));
                continue;
            }
            String unit = b.unit() != null ? b.unit() : SparkplugCodec.engUnit(eff) != null ? SparkplugCodec.engUnit(eff) : def == null ? null : def.unit();
            StdRecord r = std(b, ts, typed, quality, unit, eff.getIsHistorical(), site, edge, device, name);
            emitStd(res, site, r, false);
        }
        if (!unmapped.isEmpty()) {
            res.unmappedMetrics += unmapped.size();
            res.out.add(unmappedRecord(site, topic, partition, offset, key, payload, unmapped, headers, noBirth ? NO_BIRTH : NO_BINDING));
            if (noBirth) this.noBirth.seen(site, key, clock.getAsLong());
        }
        if (!violations.isEmpty()) dlqMetrics(res, site, topic, partition, offset, key, value, headers, violations);
        return res;
    }

    /** 메트릭 단위 위반: 위반이 몇 개든 원본 레코드는 DLQ 에 한 번만 보낸다 (B-12). */
    private void dlqMetrics(Result res, String site, String topic, int partition, long offset, String key, byte[] value, Headers headers,
                            List<Violation> violations) {
        List<String> names = new ArrayList<>(), details = new ArrayList<>();
        for (Violation v : violations) {
            names.add(v.metric());
            details.add(v.metric() + ": " + v.reason() + " " + v.detail());
        }
        String detail = violations.size() == 1 ? violations.get(0).detail()
                : "위반 메트릭 " + violations.size() + "개 — " + String.join("; ", details);
        dlq(res, site, topic, partition, offset, key, value, headers, violations.get(0).reason(), cut(detail), cut(String.join(",", names)));
        HubHeaders.put(res.out.get(res.out.size() - 1).headers(), HubHeaders.DLQ_METRIC_COUNT, String.valueOf(violations.size()));
        res.dlqMetrics += violations.size();
    }

    private static String cut(String s) {
        return s.length() <= DLQ_HEADER_MAX ? s : s.substring(0, DLQ_HEADER_MAX) + "…";
    }

    /**
     * BIRTH 가 늦게 온 미매핑의 재처리 (B-09). iiot.unmapped.{site} 레코드 가운데 unmappedReason=NO_BIRTH 이고 key 가 devices
     * ("{site}|{edge}/{device}") 에 드는 것만, 지금의 alias 표로 이름을 풀어 바인딩이 있는 메트릭을 std 로 낸다.
     * 같은 레코드를 다시 돌려도 같은 std(자산·메트릭·시각)가 나오므로 하류 upsert 로 중복이 흡수된다.
     */
    public Result reprocessNoBirth(String topic, String key, byte[] value, Headers headers, java.util.Set<String> devices) {
        String site = topic.startsWith("iiot.unmapped.") ? KafkaTopics.siteOf(topic) : null;
        if (site == null || key == null || !NO_BIRTH.equals(HubHeaders.get(headers, HubHeaders.UNMAPPED_REASON))
                || !devices.contains(NoBirthTracker.key(site, key))) {
            Result res = new Result();
            res.site = site;
            return res;
        }
        return reprocess(topic, key, value, headers, k -> true);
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
