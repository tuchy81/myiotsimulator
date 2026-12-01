package com.myiot.kafkaconsole.ops;

import com.myiot.contracts.KafkaHeaderNames;
import com.myiot.contracts.KafkaTopics;
import com.myiot.kafkaarea.catalog.ClusterInspector;
import com.myiot.kafkaconsole.common.ApiException;
import com.myiot.kafkaconsole.common.AuditLog;
import com.myiot.kafkaconsole.config.ConsoleProperties;
import com.myiot.kafkaconsole.config.KafkaClients;
import com.myiot.kafkaconsole.records.RecordService;
import com.myiot.kafkaconsole.site.SiteRepository;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.PartitionInfo;
import org.apache.kafka.common.TopicPartition;
import org.springframework.stereotype.Service;

/**
 * 폐기 엣지의 birth 키 정리 (스펙 05 §6.6, admin). 그 엣지의 lifecycle 에 7일 이상 사건이 없을 때만 한다.
 * 조건 확인과 key 찾기는 읽기 전용 계정으로 하고, 빈 값 기록만 kafka-console-maint 계정으로 한다.
 */
@Service
public class RetireService {
    static final long SCAN_DEADLINE_MS = 12_000;

    public record Request(String reason, String confirmToken) {}

    private final KafkaClients clients;
    private final ConsoleProperties props;
    private final SiteRepository sites;
    private final ConfirmTokens tokens;
    private final BirthTombstoneWriter writer;
    private final AuditLog audit;

    public RetireService(KafkaClients clients, ConsoleProperties props, SiteRepository sites, ConfirmTokens tokens,
                         BirthTombstoneWriter writer, AuditLog audit) {
        this.clients = clients;
        this.props = props;
        this.sites = sites;
        this.tokens = tokens;
        this.writer = writer;
        this.audit = audit;
    }

    /** 토픽을 처음부터 끝까지 읽는다. 시간 안에 다 읽었으면 true. */
    private boolean scanAll(String topic, String clientId, Consumer<ConsumerRecord<String, byte[]>> each) {
        try (KafkaConsumer<String, byte[]> c = clients.viewerConsumer(clientId, 500)) {
            List<PartitionInfo> infos = c.partitionsFor(topic, Duration.ofSeconds(10));
            if (infos == null || infos.isEmpty()) throw ApiException.notFound("토픽 " + topic);
            List<TopicPartition> tps = infos.stream().map(p -> new TopicPartition(topic, p.partition())).toList();
            c.assign(tps);
            Map<TopicPartition, Long> begin = c.beginningOffsets(tps), end = c.endOffsets(tps);
            Set<TopicPartition> open = new HashSet<>();
            for (TopicPartition tp : tps) {
                c.seek(tp, begin.get(tp));
                if (end.get(tp) > begin.get(tp)) open.add(tp);
            }
            c.pause(tps.stream().filter(tp -> !open.contains(tp)).toList());
            long deadline = System.currentTimeMillis() + SCAN_DEADLINE_MS;
            while (!open.isEmpty()) {
                if (System.currentTimeMillis() > deadline) return false;
                for (ConsumerRecord<String, byte[]> r : c.poll(Duration.ofMillis(300))) {
                    if (r.offset() < end.get(new TopicPartition(r.topic(), r.partition()))) each.accept(r);
                }
                open.removeIf(tp -> c.position(tp) >= end.get(tp));
            }
            return true;
        }
    }

    public Map<String, Object> retire(String site, String edge, Request req) throws Exception {
        if (sites.find(site) == null) throw ApiException.notFound("사이트 " + site);
        if (edge == null || edge.isBlank() || edge.contains("/")) throw ApiException.badRequest("EDGE_INVALID", "엣지 ID 를 지정하세요 (장치 ID 는 넣지 않습니다)");
        ConfirmTokens.requireReason(req == null ? null : req.reason());
        long now = System.currentTimeMillis(), idleMs = props.retireIdleSeconds() * 1000;

        // 1. 그 엣지의 마지막 lifecycle 사건 (읽기 전용 계정)
        long[] last = {-1};
        String[] lastType = {null};
        boolean complete = scanAll(KafkaTopics.LIFECYCLE, "kafka-console-retire-lifecycle", r -> {
            if (!RetireRules.keyOfEdge(r.key(), edge)) return;
            Map<String, String> h = RecordService.headers(r);
            String s = h.get(KafkaHeaderNames.SITE);
            if (s != null && !s.equals(site)) return;
            if (r.timestamp() > last[0]) {
                last[0] = r.timestamp();
                lastType[0] = h.get(KafkaHeaderNames.MSG_TYPE);
            }
        });
        Long lastTs = last[0] < 0 ? null : last[0];
        String problem = RetireRules.problem(lastTs, complete, now, idleMs);
        if (problem != null) {
            audit.denied("EDGE_RETIRE", site + "/" + edge, req.reason(), Map.of("problem", problem, "lastLifecycleAt", lastTs == null ? "없음" : lastTs));
            throw ApiException.conflict(complete ? "EDGE_ACTIVE" : "SCAN_INCOMPLETE", problem);
        }

        // 2. birth 토픽에 남아 있는 그 엣지의 key (key 별 최신 레코드가 빈 값이 아닌 것)
        Map<String, long[]> latest = new TreeMap<>();     // key → {partition, offset, 값 있음 1/0, 시각}
        boolean birthComplete = scanAll(KafkaTopics.birth(site), "kafka-console-retire-birth", r -> {
            if (RetireRules.keyOfEdge(r.key(), edge)) latest.put(r.key(), new long[] {r.partition(), r.offset(), r.value() == null ? 0 : 1, r.timestamp()});
        });
        if (!birthComplete) throw ApiException.conflict("SCAN_INCOMPLETE", "birth 토픽을 끝까지 읽지 못했습니다. 잠시 뒤 다시 시도하세요");
        List<BirthTombstoneWriter.KeyAt> keys = new ArrayList<>();
        List<Map<String, Object>> keyRows = new ArrayList<>();
        latest.forEach((k, v) -> {
            if (v[2] == 0) return;
            keys.add(new BirthTombstoneWriter.KeyAt(k, (int) v[0]));
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", k);
            m.put("partition", v[0]);
            m.put("birthOffset", v[1]);
            m.put("birthAt", v[3]);
            keyRows.add(m);
        });
        Map<String, Object> impact = new LinkedHashMap<>();
        impact.put("site", site);
        impact.put("edge", edge);
        impact.put("topic", KafkaTopics.birth(site));
        impact.put("lastLifecycleAt", lastTs);
        impact.put("lastLifecycleType", lastType[0]);
        impact.put("idleRequiredSeconds", props.retireIdleSeconds());
        impact.put("keys", keyRows);
        impact.put("warning", "이 key 들에 빈 값을 기록합니다. compact 정리 뒤 BIRTH 가 지워지고, 이 엣지의 옛 raw 레코드는 alias 를 이름으로 풀 수 없게 됩니다");
        String opKey = "EDGE_RETIRE|" + site + "|" + edge;
        if (req.confirmToken() == null || req.confirmToken().isBlank()) {
            throw new ConfirmRequiredException("정리할 key 를 확인한 뒤 confirmToken 을 붙여 다시 요청하세요", impact, tokens.issue(opKey));
        }
        tokens.consume(req.confirmToken(), opKey);

        // 3. 빈 값 기록 (kafka-console-maint 를 이 순간에만 쓴다)
        List<Map<String, Object>> written;
        try {
            written = writer.write(site, edge, keys);
        } catch (Exception e) {
            audit.failed("EDGE_RETIRE", site + "/" + edge, req.reason(), Map.of("error", ClusterInspector.rootMessage(e), "impact", impact));
            throw e;
        }
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("principal", "kafka-console-maint");
        detail.put("lastLifecycleAt", lastTs);
        detail.put("before", keyRows);
        detail.put("after", written);
        audit.ok("EDGE_RETIRE", site + "/" + edge, req.reason(), detail);
        Map<String, Object> out = new LinkedHashMap<>(impact);
        out.put("tombstones", written);
        out.put("applied", true);
        return out;
    }
}
