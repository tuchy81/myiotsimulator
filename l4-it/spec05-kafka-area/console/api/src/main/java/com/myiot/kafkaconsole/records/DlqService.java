package com.myiot.kafkaconsole.records;

import com.myiot.contracts.KafkaHeaderNames;
import com.myiot.contracts.KafkaTopics;
import com.myiot.kafkaconsole.common.ApiException;
import com.myiot.kafkaconsole.config.KafkaClients;
import com.myiot.kafkaconsole.site.SiteRepository;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndTimestamp;
import org.apache.kafka.common.PartitionInfo;
import org.apache.kafka.common.TopicPartition;
import org.springframework.stereotype.Service;

/** K8 DLQ·미매핑: 사유별·엣지별 건수, 추세, 표본 레코드. 조회할 때 최근 구간을 훑어 집계한다 (재처리는 2차). */
@Service
public class DlqService {
    static final int MAX_SCAN = 20_000;
    static final int SAMPLES = 20;
    static final long BUCKET_MS = 5 * 60_000L;
    /** 허브 C09 가 iiot.unmapped.{site} 에 붙이는 헤더: 그 레코드에 담긴 원천 메트릭 이름 목록 (쉼표). hub-common HubHeaders.UNMAPPED_METRICS 와 같은 이름이어야 한다. */
    public static final String UNMAPPED_METRICS = "unmappedMetrics";
    public static final String NO_METRIC = "(메트릭 미상)";
    public static final String NO_REASON = "(사유 없음)";

    /**
     * 레코드 1건을 묶을 이름들. DLQ 는 사유(dlqReason) 하나. 미매핑은 C09 의 unmappedMetrics 헤더에 적힌 메트릭마다 하나씩
     * (레코드 하나에 미매핑 메트릭이 여럿일 수 있다). 헤더가 없는 옛 레코드는 sourceMetric, 그것도 없으면 "(메트릭 미상)".
     */
    public static List<String> groupKeys(String kind, Map<String, String> h) {
        if ("dlq".equals(kind)) return List.of(h.getOrDefault(KafkaHeaderNames.DLQ_REASON, NO_REASON));
        String names = h.get(UNMAPPED_METRICS);
        if (names == null || names.isBlank()) names = h.get(KafkaHeaderNames.SOURCE_METRIC);
        if (names == null || names.isBlank()) return List.of(NO_METRIC);
        List<String> out = new ArrayList<>();
        for (String n : names.split(",")) if (!n.isBlank() && !out.contains(n.trim())) out.add(n.trim());
        return out.isEmpty() ? List.of(NO_METRIC) : out;
    }

    private final KafkaClients clients;
    private final SiteRepository sites;

    public DlqService(KafkaClients clients, SiteRepository sites) {
        this.clients = clients;
        this.sites = sites;
    }

    /** kind = dlq | unmapped. site 가 null 이면 등록된 모든 사이트. minutes 는 1–1440. */
    public Map<String, Object> summary(String kind, String site, int minutes) {
        if (minutes < 1 || minutes > 1440) throw ApiException.badRequest("RANGE_INVALID", "minutes 는 1–1440 사이여야 합니다");
        List<String> targets = site == null || site.isBlank() ? sites.allCodes() : List.of(site);
        long from = System.currentTimeMillis() - minutes * 60_000L;
        Map<String, Long> byReason = new TreeMap<>(), byEdge = new TreeMap<>(), bySite = new TreeMap<>();
        Map<Long, Long> trend = new TreeMap<>();
        List<Map<String, Object>> samples = new ArrayList<>();
        long total = 0;
        boolean truncated = false;
        List<String> errors = new ArrayList<>();
        try (KafkaConsumer<String, byte[]> c = clients.viewerConsumer("kafka-console-dlq", 500)) {
            for (String s : targets) {
                String topic = "dlq".equals(kind) ? KafkaTopics.dlq(s) : KafkaTopics.unmapped(s);
                try {
                    List<PartitionInfo> infos = c.partitionsFor(topic, Duration.ofSeconds(10));
                    if (infos == null || infos.isEmpty()) continue;
                    List<TopicPartition> tps = infos.stream().map(p -> new TopicPartition(topic, p.partition())).toList();
                    c.assign(tps);
                    Map<TopicPartition, Long> q = new HashMap<>();
                    tps.forEach(tp -> q.put(tp, from));
                    Map<TopicPartition, OffsetAndTimestamp> at = c.offsetsForTimes(q);
                    Map<TopicPartition, Long> end = c.endOffsets(tps);
                    Set<TopicPartition> open = new HashSet<>();
                    for (TopicPartition tp : tps) {
                        long start = at.get(tp) == null ? end.get(tp) : at.get(tp).offset();
                        c.seek(tp, start);
                        if (start < end.get(tp)) open.add(tp);
                    }
                    long deadline = System.currentTimeMillis() + 6_000;
                    while (!open.isEmpty()) {
                        if (System.currentTimeMillis() > deadline || total >= MAX_SCAN) {
                            truncated = true;
                            break;
                        }
                        for (ConsumerRecord<String, byte[]> r : c.poll(Duration.ofMillis(300))) {
                            if (r.offset() >= end.get(new TopicPartition(r.topic(), r.partition()))) continue;
                            total++;
                            Map<String, String> h = RecordService.headers(r);
                            String edge = h.get(KafkaHeaderNames.EDGE_NODE_ID);
                            if (edge == null && r.key() != null) edge = r.key().split("/")[0];
                            for (String g : groupKeys(kind, h)) byReason.merge(g, 1L, Long::sum);   // 미매핑은 메트릭별 (합이 total 보다 클 수 있다)
                            byEdge.merge(edge == null ? "(엣지 미상)" : edge, 1L, Long::sum);
                            bySite.merge(s, 1L, Long::sum);
                            trend.merge(r.timestamp() / BUCKET_MS * BUCKET_MS, 1L, Long::sum);
                            samples.add(RecordService.toMap(r, null));
                            if (samples.size() > SAMPLES * 2) trim(samples);
                        }
                        open.removeIf(tp -> c.position(tp) >= end.get(tp));
                    }
                } catch (ApiException e) {
                    throw e;
                } catch (Exception e) {
                    errors.add(topic + ": " + com.myiot.kafkaarea.catalog.ClusterInspector.rootMessage(e));
                }
            }
        }
        trim(samples);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("kind", kind);
        out.put("sites", targets);
        out.put("minutes", minutes);
        out.put("total", total);
        out.put("truncated", truncated);
        out.put("byReason", rows(byReason, "dlq".equals(kind) ? "reason" : "metric"));
        out.put("byEdge", rows(byEdge, "edgeNodeId"));
        out.put("bySite", rows(bySite, "site"));
        List<Map<String, Object>> tr = new ArrayList<>();
        trend.forEach((ts, n) -> tr.add(Map.of("ts", ts, "count", n)));
        out.put("trend", tr);
        out.put("bucketMs", BUCKET_MS);
        out.put("samples", samples);
        out.put("errors", errors);
        return out;
    }

    private static void trim(List<Map<String, Object>> samples) {
        samples.sort((a, b) -> Long.compare((Long) b.get("timestamp"), (Long) a.get("timestamp")));
        while (samples.size() > SAMPLES) samples.remove(samples.size() - 1);
    }

    private static List<Map<String, Object>> rows(Map<String, Long> m, String keyName) {
        List<Map<String, Object>> out = new ArrayList<>();
        m.forEach((k, v) -> {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put(keyName, k);
            r.put("count", v);
            out.add(r);
        });
        out.sort((a, b) -> Long.compare((Long) b.get("count"), (Long) a.get("count")));
        return out;
    }
}
