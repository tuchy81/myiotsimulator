package com.myiot.hub.ingest;

import com.myiot.contracts.ContractVersion;
import com.myiot.contracts.Json;
import com.myiot.contracts.KafkaHeaderNames;
import com.myiot.contracts.KafkaTopics;
import com.myiot.contracts.MsgType;
import com.myiot.contracts.payload.StdRecord;
import com.myiot.contracts.sparkplug.SparkplugCodec;
import com.myiot.hub.asset.AssetService;
import com.myiot.hub.common.KafkaHeaders2;
import com.myiot.hub.registry.RegistryService;
import java.util.Map;
import java.util.Optional;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.Header;
import org.eclipse.tahu.protobuf.SparkplugBProto.Payload;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;

/**
 * C09 수집: iiot.raw.{site} → 계약 검증 → alias 해석 → 자산 매핑(C13) → iiot.std.{site}, 실패는 iiot.dlq.{site} (01 §2.1).
 * at-least-once: 레코드 처리 후 배치 커밋.
 */
@Service
public class IngestService {
    private static final Logger log = LoggerFactory.getLogger(IngestService.class);

    public record Outcome(int std, int dlq) {}

    private final KafkaTemplate<String, byte[]> kafka;
    private final BirthStore births;
    private final AssetService assets;
    private final RegistryService registry;
    private final LatestCache latest;
    private final UnmappedTracker unmapped;
    private final IngestStats stats;

    public IngestService(KafkaTemplate<String, byte[]> kafka, BirthStore births, AssetService assets, RegistryService registry,
                         LatestCache latest, UnmappedTracker unmapped, IngestStats stats) {
        this.kafka = kafka;
        this.births = births;
        this.assets = assets;
        this.registry = registry;
        this.latest = latest;
        this.unmapped = unmapped;
        this.stats = stats;
    }

    @KafkaListener(id = "hub-c09-ingest", groupId = "hub-c09-ingest", topicPattern = "iiot\\.raw\\..*")
    public void onRaw(ConsumerRecord<String, byte[]> rec) {
        try {
            process(rec, null);
        } catch (Exception e) {
            // 처리 중 예외가 나도 파티션을 막지 않는다
            log.error("ingest failed {}-{}@{}", rec.topic(), rec.partition(), rec.offset(), e);
            dlq(rec, "E_INTERNAL", e.toString(), null);
        }
    }

    /** onlyMetric이 있으면 그 메트릭만 처리한다 (메트릭 단위 DLQ 재처리). */
    public Outcome process(ConsumerRecord<String, byte[]> rec, String onlyMetric) {
        var h = rec.headers();
        String site = KafkaHeaders2.get(h, KafkaHeaderNames.SITE);
        String edge = KafkaHeaders2.get(h, KafkaHeaderNames.EDGE_NODE_ID);
        String device = KafkaHeaders2.get(h, KafkaHeaderNames.DEVICE_ID);
        String type = KafkaHeaders2.get(h, KafkaHeaderNames.MSG_TYPE);
        String ver = KafkaHeaders2.get(h, KafkaHeaderNames.CONTRACT_VER);
        String topicSite = KafkaTopics.siteOf(rec.topic());
        if (site == null) site = topicSite;
        if (site != null) stats.raw.add(site, 1);
        if (site == null || edge == null || type == null || ver == null) {
            return dlq(rec, "E_CONTRACT", "missing required header (site, edgeNodeId, msgType, contractVer)", null);
        }
        if (!ver.split("\\.")[0].equals(ContractVersion.CURRENT.split("\\.")[0])) {
            return dlq(rec, "E_CONTRACT", "unsupported contractVer " + ver, null);
        }
        MsgType msgType;
        try {
            msgType = MsgType.valueOf(type);
        } catch (IllegalArgumentException e) {
            return dlq(rec, "E_CONTRACT", "unknown msgType " + type, null);
        }
        Payload p;
        try {
            p = SparkplugCodec.decode(rec.value());
        } catch (Exception e) {
            return dlq(rec, "E_DECODE", e.getMessage(), null);
        }
        long recvTs = parseLong(KafkaHeaders2.get(h, KafkaHeaderNames.BROKER_RECV_TS), rec.timestamp());
        switch (msgType) {
            case NBIRTH -> {
                births.store(site, edge, null, p, recvTs);
                return new Outcome(0, 0);
            }
            case DBIRTH -> {
                if (device == null) return dlq(rec, "E_CONTRACT", "DBIRTH without deviceId header", null);
                births.store(site, edge, device, p, recvTs);
                if (!registry.discoverDevice(edge, device)) log.warn("DBIRTH from unregistered edge {}", edge);
                return emit(rec, p, site, edge, device, recvTs, onlyMetric, true);
            }
            case DDATA -> {
                if (device == null) return dlq(rec, "E_CONTRACT", "DDATA without deviceId header", null);
                return emit(rec, p, site, edge, device, recvTs, onlyMetric, false);
            }
            default -> {
                return new Outcome(0, 0);
            }
        }
    }

    private Outcome emit(ConsumerRecord<String, byte[]> rec, Payload p, String site, String edge, String device, long recvTs, String onlyMetric, boolean birth) {
        int std = 0, dlq = 0;
        for (Payload.Metric m : p.getMetricsList()) {
            BirthStore.Def def = m.hasName() ? births.byName(site, edge, device, m.getName())
                    : m.hasAlias() ? births.byAlias(site, edge, device, m.getAlias()) : null;
            String name = m.hasName() ? m.getName() : def == null ? null : def.name();
            if (name == null) {
                // alias를 해석할 BIRTH가 없다: 메시지 전체를 한 번만 DLQ로
                dlq(rec, "E_NO_BIRTH", "no DBIRTH definition for alias " + m.getAlias(), null);
                return new Outcome(std, dlq + 1);
            }
            if (onlyMetric != null && !onlyMetric.equals(name)) continue;
            if (name.startsWith("_sys/") || name.startsWith("Node Control/")) continue;
            // BIRTH는 정의 전달이 목적이다: 현재값이 담긴 메트릭만 std로 보낸다 (01 §2.1)
            if (birth && (m.getIsNull() || m.getValueCase() == Payload.Metric.ValueCase.VALUE_NOT_SET)) continue;
            Payload.Metric mm = m;
            if (!m.hasDatatype() && def != null && def.datatype() != null) mm = m.toBuilder().setDatatype(def.datatype()).build();
            long ts = m.hasTimestamp() ? m.getTimestamp() : p.hasTimestamp() ? p.getTimestamp() : recvTs;
            Object value = SparkplugCodec.getValue(mm);
            String engUnit = SparkplugCodec.engUnit(m) != null ? SparkplugCodec.engUnit(m) : def == null ? null : def.engUnit();
            Optional<AssetService.Binding> b = assets.forward(edge, device, name, ts);
            if (b.isEmpty()) {
                unmapped.add(site, edge, device, name, value, engUnit);
                dlq(rec, "E_UNMAPPED", "no metric_binding for " + edge + "/" + device + "/" + name, name);
                dlq++;
                continue;
            }
            AssetService.Binding bd = b.get();
            if (value instanceof Number n && (bd.scale() != 1.0 || bd.offset() != 0.0)) value = n.doubleValue() * bd.scale() + bd.offset();
            String unit = assets.metric(bd.metricId()).map(AssetService.Metric::unit).orElse(engUnit);
            StdRecord r = new StdRecord(bd.assetId(), bd.metricId(), ts, value, SparkplugCodec.quality(m), unit, m.getIsHistorical(),
                    site, edge, device, name, ContractVersion.CURRENT);
            kafka.send(KafkaTopics.std(site), r.assetId(), Json.write(r));
            latest.put(r);
            std++;
        }
        if (std > 0) stats.std.add(site, std);
        return new Outcome(std, dlq);
    }

    private Outcome dlq(ConsumerRecord<String, byte[]> rec, String reason, String detail, String sourceMetric) {
        String site = KafkaHeaders2.get(rec.headers(), KafkaHeaderNames.SITE);
        if (site == null) site = KafkaTopics.siteOf(rec.topic());
        if (site == null) {
            log.warn("dropping record without site {}-{}@{}: {}", rec.topic(), rec.partition(), rec.offset(), reason);
            return new Outcome(0, 0);
        }
        ProducerRecord<String, byte[]> out = new ProducerRecord<>(KafkaTopics.dlq(site), rec.key(), rec.value());
        for (Header x : rec.headers()) {
            if (!x.key().startsWith("dlq") && !x.key().startsWith("source")) out.headers().add(x);
        }
        out.headers().add(KafkaHeaderNames.DLQ_REASON, KafkaHeaders2.utf8(reason));
        out.headers().add(KafkaHeaderNames.DLQ_DETAIL, KafkaHeaders2.utf8(detail == null ? "" : detail));
        out.headers().add(KafkaHeaderNames.DLQ_TS, KafkaHeaders2.utf8(System.currentTimeMillis()));
        String srcTopic = KafkaHeaders2.get(rec.headers(), KafkaHeaderNames.SOURCE_TOPIC);
        if (srcTopic != null && rec.topic().startsWith("iiot.dlq.")) {
            // 재처리 중 다시 실패: 최초 원본 위치를 유지
            for (String k : new String[] {KafkaHeaderNames.SOURCE_TOPIC, KafkaHeaderNames.SOURCE_PARTITION, KafkaHeaderNames.SOURCE_OFFSET}) {
                out.headers().add(k, KafkaHeaders2.utf8(KafkaHeaders2.get(rec.headers(), k)));
            }
        } else {
            out.headers().add(KafkaHeaderNames.SOURCE_TOPIC, KafkaHeaders2.utf8(rec.topic()));
            out.headers().add(KafkaHeaderNames.SOURCE_PARTITION, KafkaHeaders2.utf8(rec.partition()));
            out.headers().add(KafkaHeaderNames.SOURCE_OFFSET, KafkaHeaders2.utf8(rec.offset()));
        }
        if (sourceMetric != null) out.headers().add(KafkaHeaderNames.SOURCE_METRIC, KafkaHeaders2.utf8(sourceMetric));
        kafka.send(out);
        stats.dlq.add(site, 1);
        stats.dlq.add(site + "|" + reason, 1);
        return new Outcome(0, 1);
    }

    private static long parseLong(String s, long dflt) {
        try {
            return s == null ? dflt : Long.parseLong(s);
        } catch (NumberFormatException e) {
            return dflt;
        }
    }

    /** DLQ 재처리 결과 요약용. */
    public static Map<String, Object> summary(Outcome o) {
        return Map.of("std", o.std(), "dlq", o.dlq());
    }
}
