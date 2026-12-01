package com.myiot.kafkaconsole.ops;

import com.myiot.contracts.KafkaHeaderNames;
import com.myiot.kafkaarea.catalog.ClusterInspector;
import com.myiot.kafkaconsole.common.ApiException;
import com.myiot.kafkaconsole.common.AuditLog;
import com.myiot.kafkaconsole.config.KafkaClients;
import com.myiot.kafkaconsole.records.RecordService;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.admin.RecordsToDelete;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndTimestamp;
import org.apache.kafka.common.PartitionInfo;
import org.apache.kafka.common.TopicPartition;
import org.springframework.stereotype.Service;

/**
 * DLQ·미매핑 레코드 삭제 (스펙 05 §6.6, admin). 지정 시각 이전만 지운다.
 * 지울 범위와 사유별 건수는 읽기 전용 계정으로 세고, 그 건수를 감사 기록에 먼저 남긴 뒤,
 * 삭제는 kafka-console-maint 계정을 그 순간에만 열어서 한다 (그 계정의 삭제 권한은 iiot.dlq.*, iiot.unmapped.* 뿐이다).
 */
@Service
public class PurgeService {
    static final int MAX_SCAN = 200_000;
    static final long SCAN_DEADLINE_MS = 15_000;

    public record Request(String site, Long before, String reason, String confirmToken, String topic) {}

    private final KafkaClients clients;
    private final ConfirmTokens tokens;
    private final AuditLog audit;

    public PurgeService(KafkaClients clients, ConfirmTokens tokens, AuditLog audit) {
        this.clients = clients;
        this.tokens = tokens;
        this.audit = audit;
    }

    public Map<String, Object> purge(String kind, Request req) throws Exception {
        if (req == null) throw ApiException.badRequest("BAD_REQUEST", "site, before, reason 을 지정하세요");
        String topic = PurgeRules.topicFor(kind, req.site(), req.topic());
        String problem = PurgeRules.problem(kind, req.site(), req.topic(), req.before(), System.currentTimeMillis());
        if (problem != null) {
            audit.denied("RECORDS_PURGE", String.valueOf(topic), req.reason(), Map.of("problem", problem));
            throw ApiException.badRequest("PURGE_NOT_ALLOWED", problem);
        }
        ConfirmTokens.requireReason(req.reason());

        // 1. 지울 범위와 사유별 건수 (읽기 전용 계정)
        Map<TopicPartition, Long> begin, target = new HashMap<>();
        Map<String, Long> byReason = new TreeMap<>();
        long counted = 0;
        boolean truncated = false;
        try (KafkaConsumer<String, byte[]> c = clients.viewerConsumer("kafka-console-purge-count", 500)) {
            List<PartitionInfo> infos = c.partitionsFor(topic, Duration.ofSeconds(10));
            if (infos == null || infos.isEmpty()) throw ApiException.notFound("토픽 " + topic);
            List<TopicPartition> tps = infos.stream().map(p -> new TopicPartition(topic, p.partition())).toList();
            c.assign(tps);
            begin = c.beginningOffsets(tps);
            Map<TopicPartition, Long> end = c.endOffsets(tps);
            Map<TopicPartition, Long> q = new HashMap<>();
            tps.forEach(tp -> q.put(tp, req.before()));
            Map<TopicPartition, OffsetAndTimestamp> at = c.offsetsForTimes(q);
            Set<TopicPartition> open = new HashSet<>();
            for (TopicPartition tp : tps) {
                // before 이후의 첫 레코드 앞까지 지운다. 그런 레코드가 없으면 끝까지
                long t = at.get(tp) == null ? end.get(tp) : at.get(tp).offset();
                target.put(tp, t);
                c.seek(tp, begin.get(tp));
                if (t > begin.get(tp)) open.add(tp);
            }
            c.pause(tps.stream().filter(tp -> !open.contains(tp)).toList());
            long deadline = System.currentTimeMillis() + SCAN_DEADLINE_MS;
            while (!open.isEmpty()) {
                if (System.currentTimeMillis() > deadline || counted >= MAX_SCAN) {
                    truncated = true;
                    break;
                }
                for (ConsumerRecord<String, byte[]> r : c.poll(Duration.ofMillis(300))) {
                    TopicPartition tp = new TopicPartition(r.topic(), r.partition());
                    if (!open.contains(tp) || r.offset() >= target.get(tp)) continue;
                    counted++;
                    Map<String, String> h = RecordService.headers(r);
                    byReason.merge("dlq".equals(kind) ? h.getOrDefault(KafkaHeaderNames.DLQ_REASON, "(사유 없음)")
                            : h.getOrDefault(KafkaHeaderNames.SOURCE_METRIC, "(메트릭 미상)"), 1L, Long::sum);
                }
                open.removeIf(tp -> c.position(tp) >= target.get(tp));
            }
        }
        long total = 0;
        List<Map<String, Object>> parts = new ArrayList<>();
        List<Map.Entry<TopicPartition, Long>> sorted = new ArrayList<>(target.entrySet());
        sorted.sort(java.util.Comparator.comparingInt(x -> x.getKey().partition()));
        for (var e : sorted) {
            long b = begin.get(e.getKey()), t = e.getValue();
            long n = Math.max(0, t - b);
            total += n;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("partition", e.getKey().partition());
            m.put("beginOffset", b);
            m.put("deleteBeforeOffset", t);
            m.put("records", n);
            parts.add(m);
        }
        Map<String, Object> impact = new LinkedHashMap<>();
        impact.put("topic", topic);
        impact.put("before", req.before());
        impact.put("records", total);
        impact.put(("dlq".equals(kind) ? "byReason" : "byMetric"), byReason);
        impact.put("counted", counted);
        impact.put("countsTruncated", truncated);
        impact.put("partitions", parts);
        impact.put("warning", "지운 레코드는 되돌릴 수 없습니다. 사유별 건수는 삭제 전에 감사 기록에 남깁니다");
        String opKey = "RECORDS_PURGE|" + topic + "|" + req.before();
        if (req.confirmToken() == null || req.confirmToken().isBlank()) {
            throw new ConfirmRequiredException("삭제 영향을 확인한 뒤 confirmToken 을 붙여 다시 요청하세요", impact, tokens.issue(opKey));
        }
        tokens.consume(req.confirmToken(), opKey);

        // 2. 삭제 전에 사유별 건수를 감사 기록에 보관한다 (MUST)
        audit.ok("RECORDS_PURGE_COUNTS", topic, req.reason(), impact);

        // 3. 삭제 (kafka-console-maint 를 이 순간에만 연다)
        Map<TopicPartition, RecordsToDelete> del = new HashMap<>();
        target.forEach((tp, t) -> {
            if (t > begin.get(tp)) del.put(tp, RecordsToDelete.beforeOffset(t));
        });
        Map<Integer, Long> lowWatermarks = new TreeMap<>();
        try {
            if (!del.isEmpty()) {
                clients.withMaint("RECORDS_PURGE", m -> {
                    for (var e : m.deleteRecords(del).lowWatermarks().entrySet()) {
                        lowWatermarks.put(e.getKey().partition(), e.getValue().get(20, TimeUnit.SECONDS).lowWatermark());
                    }
                    return null;
                });
            }
        } catch (Exception e) {
            audit.failed("RECORDS_PURGE", topic, req.reason(), Map.of("error", ClusterInspector.rootMessage(e), "impact", impact));
            throw e;
        }
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("principal", "kafka-console-maint");
        detail.put("before", Map.of("records", total, "partitions", parts));
        detail.put("after", Map.of("lowWatermarks", lowWatermarks));
        detail.put("deleteBefore", req.before());
        detail.put("deleted", total);
        detail.put("countsBy", byReason);
        audit.ok("RECORDS_PURGE", topic, req.reason(), detail);
        Map<String, Object> out = new LinkedHashMap<>(impact);
        out.put("deleted", total);
        out.put("lowWatermarks", lowWatermarks);
        out.put("applied", true);
        return out;
    }
}
