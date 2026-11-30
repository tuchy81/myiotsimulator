package com.myiot.kafkaconsole.monitor;

import com.myiot.kafkaarea.catalog.ClusterInspector;
import com.myiot.kafkaconsole.config.KafkaClients;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.ConsumerGroupDescription;
import org.apache.kafka.clients.admin.ConsumerGroupListing;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * 컨슈머 그룹과 랙 (K6). 랙은 건수와 초 두 가지로 본다.
 * 초 단위 랙 = 지금 − (그룹이 다음에 읽을 레코드의 시각). 밀린 파티션에서 그 레코드 한 건을 읽어 시각을 얻는다.
 */
@Service
public class GroupService {
    private static final Logger log = LoggerFactory.getLogger(GroupService.class);
    private static final int TIMEOUT_S = 10;
    /** 한 그룹에서 초 단위 랙을 재는 파티션 수 상한 (랙이 큰 순서). */
    private static final int MAX_PROBE = 24;
    private static final int TREND_KEEP = 240;   // 30초 × 240 = 2시간

    private final KafkaClients clients;
    private volatile List<Map<String, Object>> cache = List.of();
    private volatile long cacheTs;
    private volatile String cacheError;
    /** 그룹별 추세: {ts, lag, lagSeconds}. */
    private final Map<String, Deque<long[]>> trend = new ConcurrentHashMap<>();

    public GroupService(KafkaClients clients) {
        this.clients = clients;
    }

    /** 30초마다 모든 그룹의 랙을 재고 추세에 쌓는다 (경보 평가에도 쓴다). */
    @Scheduled(fixedDelay = 30_000, initialDelay = 10_000)
    public void sample() {
        try {
            List<Map<String, Object>> list = compute();
            long now = System.currentTimeMillis();
            for (Map<String, Object> g : list) {
                Deque<long[]> q = trend.computeIfAbsent((String) g.get("groupId"), k -> new ArrayDeque<>());
                synchronized (q) {
                    Number sec = (Number) g.get("lagSeconds");
                    q.addLast(new long[] {now, ((Number) g.get("totalLag")).longValue(), sec == null ? -1 : sec.longValue()});
                    while (q.size() > TREND_KEEP) q.removeFirst();
                }
            }
            trend.keySet().retainAll(list.stream().map(g -> (String) g.get("groupId")).toList());
            cache = list;
            cacheTs = now;
            cacheError = null;
        } catch (Exception e) {
            cacheError = ClusterInspector.rootMessage(e);
            log.debug("group sample failed: {}", cacheError);
        }
    }

    public List<Map<String, Object>> groups(boolean fresh) throws Exception {
        if (fresh || System.currentTimeMillis() - cacheTs > 45_000) {
            cache = compute();
            cacheTs = System.currentTimeMillis();
        }
        return cache;
    }

    /** 가장 최근 표본 (경보·대시보드용, Kafka 를 다시 부르지 않는다). */
    public List<Map<String, Object>> cached() {
        return cache;
    }

    public List<Map<String, Object>> trend(String groupId) {
        Deque<long[]> q = trend.get(groupId);
        List<Map<String, Object>> out = new ArrayList<>();
        if (q == null) return out;
        synchronized (q) {
            for (long[] s : q) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("ts", s[0]);
                m.put("lag", s[1]);
                m.put("lagSeconds", s[2] < 0 ? null : s[2]);
                out.add(m);
            }
        }
        return out;
    }

    private List<Map<String, Object>> compute() throws Exception {
        Admin admin = clients.admin();
        List<String> ids = admin.listConsumerGroups().all().get(TIMEOUT_S, TimeUnit.SECONDS).stream()
                .map(ConsumerGroupListing::groupId).sorted().toList();
        List<Map<String, Object>> out = new ArrayList<>();
        for (String id : ids) out.add(describe(id, false));
        return out;
    }

    /** 그룹 하나의 랙 (파티션별 포함). */
    public Map<String, Object> lag(String id) throws Exception {
        Map<String, Object> m = describe(id, true);
        m.put("trend", trend(id));
        return m;
    }

    private Map<String, Object> describe(String id, boolean withPartitions) throws Exception {
        Admin admin = clients.admin();
        ConsumerGroupDescription d = admin.describeConsumerGroups(List.of(id)).all().get(TIMEOUT_S, TimeUnit.SECONDS).get(id);
        Map<TopicPartition, OffsetAndMetadata> committed = admin.listConsumerGroupOffsets(id).partitionsToOffsetAndMetadata()
                .get(TIMEOUT_S, TimeUnit.SECONDS);
        Map<TopicPartition, OffsetSpec> req = new HashMap<>();
        committed.forEach((tp, om) -> {
            if (om != null) req.put(tp, OffsetSpec.latest());
        });
        Map<TopicPartition, Long> end = new HashMap<>();
        if (!req.isEmpty()) {
            try {
                admin.listOffsets(req).all().get(TIMEOUT_S, TimeUnit.SECONDS).forEach((tp, r) -> end.put(tp, r.offset()));
            } catch (Exception e) {
                // 지워진 토픽의 커밋이 남아 있으면 실패할 수 있다. 랙 0 으로 본다
            }
        }
        Map<TopicPartition, String> owner = new HashMap<>();
        d.members().forEach(mem -> mem.assignment().topicPartitions().forEach(tp -> owner.put(tp, mem.clientId())));
        Map<TopicPartition, Long> lagging = new HashMap<>();
        long total = 0;
        List<Map<String, Object>> parts = new ArrayList<>();
        List<TopicPartition> keys = new ArrayList<>(req.keySet());
        keys.sort(Comparator.comparing(TopicPartition::topic).thenComparingInt(TopicPartition::partition));
        Map<TopicPartition, Map<String, Object>> partMap = new HashMap<>();
        for (TopicPartition tp : keys) {
            long c = committed.get(tp).offset();
            long e = end.getOrDefault(tp, c);
            long lag = Math.max(0, e - c);
            total += lag;
            if (lag > 0) lagging.put(tp, c);
            Map<String, Object> pm = new LinkedHashMap<>();
            pm.put("topic", tp.topic());
            pm.put("partition", tp.partition());
            pm.put("committed", c);
            pm.put("endOffset", e);
            pm.put("lag", lag);
            pm.put("lagSeconds", lag > 0 ? null : 0L);
            pm.put("owner", owner.get(tp));
            parts.add(pm);
            partMap.put(tp, pm);
        }
        // 초 단위 랙: 랙이 큰 파티션부터 MAX_PROBE 개
        Long lagSeconds = lagging.isEmpty() ? 0L : null;
        if (!lagging.isEmpty()) {
            List<TopicPartition> probe = lagging.keySet().stream()
                    .sorted(Comparator.comparingLong((TopicPartition tp) -> end.getOrDefault(tp, 0L) - lagging.get(tp)).reversed())
                    .limit(MAX_PROBE).toList();
            Map<TopicPartition, Long> at = new HashMap<>();
            probe.forEach(tp -> at.put(tp, lagging.get(tp)));
            long now = System.currentTimeMillis();
            for (var e : timestampsAt(at).entrySet()) {
                long sec = Math.max(0, (now - e.getValue()) / 1000);
                partMap.get(e.getKey()).put("lagSeconds", sec);
                if (lagSeconds == null || sec > lagSeconds) lagSeconds = sec;
            }
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("groupId", id);
        m.put("state", String.valueOf(d.state()));
        m.put("members", d.members().size());
        m.put("memberList", d.members().stream().map(x -> {
            Map<String, Object> mm = new LinkedHashMap<>();
            mm.put("clientId", x.clientId());
            mm.put("consumerId", x.consumerId());
            mm.put("host", x.host());
            mm.put("partitions", x.assignment().topicPartitions().size());
            return mm;
        }).toList());
        m.put("topics", keys.stream().map(TopicPartition::topic).distinct().toList());
        m.put("totalLag", total);
        m.put("lagSeconds", lagSeconds);
        if (withPartitions) m.put("partitions", parts);
        return m;
    }

    /** 주어진 오프셋에 있는 레코드의 시각. 읽지 못한 파티션은 결과에 없다. */
    private Map<TopicPartition, Long> timestampsAt(Map<TopicPartition, Long> offsets) {
        Map<TopicPartition, Long> out = new HashMap<>();
        if (offsets.isEmpty()) return out;
        try (KafkaConsumer<String, byte[]> c = clients.viewerConsumer("kafka-console-lag", 50)) {
            c.assign(offsets.keySet());
            Map<TopicPartition, Long> begin = c.beginningOffsets(offsets.keySet());
            offsets.forEach((tp, o) -> c.seek(tp, Math.max(o, begin.getOrDefault(tp, 0L))));
            long deadline = System.currentTimeMillis() + 3_000;
            while (out.size() < offsets.size() && System.currentTimeMillis() < deadline) {
                List<TopicPartition> got = new ArrayList<>();
                for (ConsumerRecord<String, byte[]> r : c.poll(Duration.ofMillis(250))) {
                    TopicPartition tp = new TopicPartition(r.topic(), r.partition());
                    if (out.putIfAbsent(tp, r.timestamp()) == null) got.add(tp);
                }
                if (!got.isEmpty()) c.pause(got);
            }
        } catch (Exception e) {
            log.debug("lag timestamp probe failed: {}", ClusterInspector.rootMessage(e));
        }
        return out;
    }
}
