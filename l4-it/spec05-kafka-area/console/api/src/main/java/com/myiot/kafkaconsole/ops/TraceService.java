package com.myiot.kafkaconsole.ops;

import com.myiot.contracts.KafkaHeaderNames;
import com.myiot.contracts.KafkaTopics;
import com.myiot.contracts.sparkplug.SparkplugCodec;
import com.myiot.kafkaarea.catalog.ClusterInspector;
import com.myiot.kafkaconsole.common.ApiException;
import com.myiot.kafkaconsole.config.KafkaClients;
import com.myiot.kafkaconsole.records.AliasResolver;
import com.myiot.kafkaconsole.records.BirthCache;
import com.myiot.kafkaconsole.records.RecordDecoder;
import com.myiot.kafkaconsole.records.RecordService;
import com.myiot.kafkaconsole.site.SiteRepository;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.ConsumerGroupListing;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.clients.admin.TopicDescription;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.consumer.OffsetAndTimestamp;
import org.apache.kafka.common.TopicPartition;
import org.springframework.stereotype.Service;

/**
 * 키 흐름 추적 (스펙 05 §6.7). 특정 엣지나 장치의 데이터가 Kafka 의 어디까지 왔는지 본다.
 * 읽기 전용 계정만 쓴다. 메트릭 이름과 값은 보여주지 않는다 (MUST) — 값이 필요하면 레코드 뷰어(K7)를 쓴다.
 */
@Service
public class TraceService {
    static final int MAX_SCAN = 100_000;
    static final long DEADLINE_MS = 6_000;
    static final int TIMEOUT_S = 10;

    private final KafkaClients clients;
    private final BirthCache births;
    private final SiteRepository sites;

    public TraceService(KafkaClients clients, BirthCache births, SiteRepository sites) {
        this.clients = clients;
        this.births = births;
        this.sites = sites;
    }

    /** 파티션 하나를 from 시각부터(없으면 처음부터) 끝까지 읽는다. 다 읽었으면 true. */
    private boolean scan(KafkaConsumer<String, byte[]> c, TopicPartition tp, Long fromTs, int maxScan, long deadlineMs,
                         Consumer<ConsumerRecord<String, byte[]>> each) {
        c.assign(List.of(tp));
        long begin = c.beginningOffsets(List.of(tp)).get(tp), end = c.endOffsets(List.of(tp)).get(tp);
        long start = begin;
        if (fromTs != null) {
            OffsetAndTimestamp at = c.offsetsForTimes(Map.of(tp, fromTs)).get(tp);
            start = at == null ? end : at.offset();
        }
        boolean cut = false;
        if (end - start > maxScan) {      // 너무 많으면 가장 최근 것만 본다
            start = end - maxScan;
            cut = true;
        }
        if (start >= end) return true;
        c.seek(tp, start);
        long deadline = System.currentTimeMillis() + deadlineMs;
        while (c.position(tp) < end) {
            if (System.currentTimeMillis() > deadline) return false;
            for (ConsumerRecord<String, byte[]> r : c.poll(Duration.ofMillis(300))) {
                if (r.offset() < end) each.accept(r);
            }
        }
        return !cut;
    }

    public Map<String, Object> trace(String site, String key) throws Exception {
        if (site == null || site.isBlank()) throw ApiException.badRequest("SITE_REQUIRED", "사이트를 지정하세요");
        if (key == null || key.isBlank()) throw ApiException.badRequest("KEY_REQUIRED", "key 를 지정하세요 (엣지 또는 엣지/장치)");
        if (sites.find(site) == null) throw ApiException.notFound("사이트 " + site);
        final String k = key.trim();
        String edge = TraceRules.edgeOf(k), device = TraceRules.deviceOf(k);
        long now = System.currentTimeMillis(), from = now - TraceRules.WINDOW_MS;
        Admin admin = clients.admin();
        String rawTopic = KafkaTopics.raw(site), birthTopic = KafkaTopics.birth(site);
        Map<String, TopicDescription> td = ClusterInspector.describeTopics(admin, List.of(rawTopic, birthTopic, KafkaTopics.LIFECYCLE, KafkaTopics.HEALTH));
        if (!td.containsKey(rawTopic)) throw ApiException.notFound("토픽 " + rawTopic);
        int rawPartitions = td.get(rawTopic).partitions().size();
        int partition = TraceRules.partitionFor(k, rawPartitions);
        TopicPartition rawTp = new TopicPartition(rawTopic, partition);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("site", site);
        out.put("key", k);
        out.put("edgeNodeId", edge);
        out.put("deviceId", device);
        out.put("tracedAt", now);
        Map<String, Object> pm = new LinkedHashMap<>();
        pm.put("topic", rawTopic);
        pm.put("partition", partition);
        pm.put("partitions", rawPartitions);
        pm.put("rule", "murmur2(key) mod 파티션 수 (Kafka 기본 파티셔너)");
        out.put("partition", pm);

        Deque<ConsumerRecord<String, byte[]>> keep = new ArrayDeque<>();
        List<TraceRules.SeqPoint> others = new ArrayList<>();
        List<Map<String, Object>> lifecycle = new ArrayList<>();
        long[] lastHealth = {-1};
        boolean rawComplete;
        try (KafkaConsumer<String, byte[]> c = clients.viewerConsumer("kafka-console-trace", 500)) {
            // 1. iiot.raw.{site}: 최근 1시간에서 이 key 의 마지막 200건 (머리 정보만)
            rawComplete = scan(c, rawTp, from, MAX_SCAN, DEADLINE_MS, r -> {
                if (!k.equals(r.key())) return;
                keep.addLast(r);
                if (keep.size() > TraceRules.MAX_HEADERS) keep.removeFirst();
            });
            // 2. iiot.device.health: 마지막 헬스 시각. 같은 엣지의 seq 를 채우는 데도 쓴다 (헬스는 노드 메시지다)
            if (td.containsKey(KafkaTopics.HEALTH)) {
                int hp = TraceRules.partitionFor(edge, td.get(KafkaTopics.HEALTH).partitions().size());
                scan(c, new TopicPartition(KafkaTopics.HEALTH, hp), from, MAX_SCAN, 3_000, r -> {
                    if (!edge.equals(r.key())) return;
                    lastHealth[0] = Math.max(lastHealth[0], r.timestamp());
                    Integer s = TraceRules.parseSeq(RecordService.headers(r).get(KafkaHeaderNames.SEQ));
                    if (s != null) others.add(new TraceRules.SeqPoint(r.timestamp(), s));
                });
            }
            // 3. iiot.device.lifecycle: 이 key 와 그 엣지의 접속·끊김 사건 (최근 것부터 10건)
            if (td.containsKey(KafkaTopics.LIFECYCLE)) {
                int n = td.get(KafkaTopics.LIFECYCLE).partitions().size();
                Set<Integer> parts = new HashSet<>(List.of(TraceRules.partitionFor(k, n), TraceRules.partitionFor(edge, n)));
                for (int p : parts) {
                    scan(c, new TopicPartition(KafkaTopics.LIFECYCLE, p), null, MAX_SCAN, 3_000, r -> {
                        if (!k.equals(r.key()) && !edge.equals(r.key())) return;
                        Map<String, String> h = RecordService.headers(r);
                        if (h.get(KafkaHeaderNames.SITE) != null && !site.equals(h.get(KafkaHeaderNames.SITE))) return;
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("key", r.key());
                        m.put("type", h.get(KafkaHeaderNames.MSG_TYPE));
                        m.put("timestamp", r.timestamp());
                        m.put("event", String.valueOf(h.get(KafkaHeaderNames.MSG_TYPE)).endsWith("BIRTH") ? "접속" : "끊김");
                        lifecycle.add(m);
                    });
                }
            }
            // 6. 표준·미매핑·DLQ 쪽 도착 여부 (2차부터 의미가 있다)
            List<Map<String, Object>> downstream = new ArrayList<>();
            for (String t : List.of(KafkaTopics.std(site), KafkaTopics.unmapped(site), KafkaTopics.dlq(site))) downstream.add(arrival(c, admin, t, edge, device, from));
            out.put("downstream", downstream);
        }

        // 머리 정보 + seq 건너뜀
        List<ConsumerRecord<String, byte[]>> recs = new ArrayList<>(keep);
        List<TraceRules.SeqPoint> own = new ArrayList<>();
        Set<Integer> restart = new HashSet<>();
        List<Integer> ownIndex = new ArrayList<>();
        List<Map<String, Object>> headers = new ArrayList<>();
        for (int i = 0; i < recs.size(); i++) {
            ConsumerRecord<String, byte[]> r = recs.get(i);
            Map<String, String> h = RecordService.headers(r);
            Long brokerRecvTs = RecordDecoder.parseLong(h.get(KafkaHeaderNames.BROKER_RECV_TS));
            Integer seq = TraceRules.parseSeq(h.get(KafkaHeaderNames.SEQ));
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("partition", r.partition());
            m.put("offset", r.offset());
            m.put("timestamp", r.timestamp());
            m.put("msgType", h.get(KafkaHeaderNames.MSG_TYPE));
            m.put("seq", seq);
            m.put("size", r.value() == null ? 0 : r.value().length);
            m.put("brokerRecvTs", brokerRecvTs);
            m.put("collectDelayMs", collectDelay(r.value(), brokerRecvTs));
            m.put("seqGap", 0);
            headers.add(m);
            if (seq != null) {
                if (String.valueOf(h.get(KafkaHeaderNames.MSG_TYPE)).endsWith("BIRTH")) restart.add(own.size());
                own.add(new TraceRules.SeqPoint(r.timestamp(), seq));
                ownIndex.add(i);
            }
        }
        List<TraceRules.Gap> gaps = TraceRules.seqGaps(own, others, restart);
        List<Map<String, Object>> gapRows = new ArrayList<>();
        for (TraceRules.Gap g : gaps) {
            Map<String, Object> row = headers.get(ownIndex.get(g.index()));
            row.put("seqGap", g.missing());
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("beforeOffset", row.get("offset"));
            m.put("timestamp", row.get("timestamp"));
            m.put("missing", g.missing());
            gapRows.add(m);
        }
        java.util.Collections.reverse(headers);       // 최근 것부터
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("topic", rawTopic);
        raw.put("windowMinutes", TraceRules.WINDOW_MS / 60_000);
        raw.put("count", headers.size());
        raw.put("max", TraceRules.MAX_HEADERS);
        raw.put("scanComplete", rawComplete);
        raw.put("records", headers);
        raw.put("seqGaps", gapRows);
        raw.put("seqGapTotal", gaps.stream().mapToInt(TraceRules.Gap::missing).sum());
        raw.put("seqNote", "seq 는 엣지 노드 단위(0–255)입니다. 같은 엣지의 헬스 메시지는 빼고 셉니다. 장치가 여럿인 엣지는 다른 장치의 메시지 때문에 "
                + "건너뛴 것처럼 보일 수 있습니다. 건너뛴 곳은 브리지 이전 구간의 유실을 찾는 단서입니다");
        out.put("raw", raw);

        // 4. 최신 BIRTH 의 유무와 기록 시각
        Map<String, Object> birth = new LinkedHashMap<>();
        birth.put("topic", birthTopic);
        AliasResolver.AliasTable t = td.containsKey(birthTopic) ? births.lookup(site, k) : null;
        birth.put("present", t != null);
        birth.put("timestamp", t == null ? null : t.timestamp());
        birth.put("partition", t == null ? null : t.partition());
        birth.put("offset", t == null ? null : t.offset());
        out.put("birth", birth);

        lifecycle.sort((a, b) -> Long.compare((Long) b.get("timestamp"), (Long) a.get("timestamp")));
        Map<String, Object> lc = new LinkedHashMap<>();
        lc.put("lastConnect", lifecycle.stream().filter(m -> "접속".equals(m.get("event"))).findFirst().orElse(null));
        lc.put("lastDisconnect", lifecycle.stream().filter(m -> "끊김".equals(m.get("event"))).findFirst().orElse(null));
        lc.put("recent", lifecycle.stream().limit(10).toList());
        out.put("lifecycle", lc);
        Map<String, Object> health = new LinkedHashMap<>();
        health.put("lastAt", lastHealth[0] < 0 ? null : lastHealth[0]);
        health.put("windowMinutes", TraceRules.WINDOW_MS / 60_000);
        out.put("health", health);

        // 5. 그 파티션에서 각 컨슈머 그룹이 읽은 위치와 랙
        out.put("groups", groupPositions(admin, rawTp));
        return out;
    }

    /** 수집 지연 = brokerRecvTs − 메트릭 시각 중 가장 이른 값. 페이로드는 시각만 읽고 이름·값은 꺼내지 않는다. */
    private static Long collectDelay(byte[] value, Long brokerRecvTs) {
        if (value == null || brokerRecvTs == null) return null;
        try {
            return AliasResolver.collectDelayMs(SparkplugCodec.decode(value), brokerRecvTs);
        } catch (Exception e) {
            return null;
        }
    }

    private List<Map<String, Object>> groupPositions(Admin admin, TopicPartition tp) throws Exception {
        long end = admin.listOffsets(Map.of(tp, OffsetSpec.latest())).all().get(TIMEOUT_S, TimeUnit.SECONDS).get(tp).offset();
        List<Map<String, Object>> out = new ArrayList<>();
        for (String id : admin.listConsumerGroups().all().get(TIMEOUT_S, TimeUnit.SECONDS).stream().map(ConsumerGroupListing::groupId).sorted().toList()) {
            try {
                OffsetAndMetadata om = admin.listConsumerGroupOffsets(id).partitionsToOffsetAndMetadata().get(TIMEOUT_S, TimeUnit.SECONDS).get(tp);
                if (om == null) continue;
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("groupId", id);
                m.put("committed", om.offset());
                m.put("endOffset", end);
                m.put("lag", Math.max(0, end - om.offset()));
                out.add(m);
            } catch (Exception e) {
                // 조회 중 사라진 그룹
            }
        }
        return out;
    }

    /** 표준·미매핑·DLQ 토픽에 이 엣지(장치)의 레코드가 최근 1시간에 왔는지. 헤더 edgeNodeId·deviceId 로 찾는다. */
    private Map<String, Object> arrival(KafkaConsumer<String, byte[]> c, Admin admin, String topic, String edge, String device, long from) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("topic", topic);
        try {
            TopicDescription d = ClusterInspector.describeTopics(admin, List.of(topic)).get(topic);
            if (d == null) {
                m.put("exists", false);
                return m;
            }
            m.put("exists", true);
            Map<TopicPartition, OffsetSpec> req = new HashMap<>();
            d.partitions().forEach(p -> req.put(new TopicPartition(topic, p.partition()), OffsetSpec.latest()));
            long total = admin.listOffsets(req).all().get(TIMEOUT_S, TimeUnit.SECONDS).values().stream().mapToLong(i -> i.offset()).sum();
            m.put("totalRecords", total);
            long[] matched = {0, -1};
            boolean complete = true;
            if (total > 0) {
                for (TopicPartition tp : req.keySet()) {
                    complete &= scan(c, tp, from, 20_000, 1_500, r -> {
                        Map<String, String> h = RecordService.headers(r);
                        if (!edge.equals(h.get(KafkaHeaderNames.EDGE_NODE_ID))) return;
                        if (device != null && h.get(KafkaHeaderNames.DEVICE_ID) != null && !device.equals(h.get(KafkaHeaderNames.DEVICE_ID))) return;
                        matched[0]++;
                        matched[1] = Math.max(matched[1], r.timestamp());
                    });
                }
            }
            m.put("matchedLastHour", matched[0]);
            m.put("lastMatchedAt", matched[1] < 0 ? null : matched[1]);
            m.put("scanComplete", complete);
            m.put("arrived", matched[0] > 0);
            if (total == 0) m.put("note", "레코드가 없습니다 (1차에는 이 토픽에 쓰는 서비스가 없습니다. 2차부터)");
        } catch (Exception e) {
            m.put("error", ClusterInspector.rootMessage(e));
        }
        return m;
    }
}
