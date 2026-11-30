package com.myiot.hub.admin;

import com.myiot.contracts.Json;
import com.myiot.contracts.KafkaHeaderNames;
import com.myiot.contracts.MsgType;
import com.myiot.contracts.jws.CommandJws;
import com.myiot.contracts.sparkplug.SparkplugCodec;
import com.myiot.hub.common.KafkaHeaders2;
import com.myiot.hub.common.SparkplugJson;
import jakarta.annotation.PreDestroy;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Predicate;
import org.apache.kafka.clients.admin.*;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.Node;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.TopicPartitionInfo;
import org.apache.kafka.common.config.ConfigResource;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.springframework.boot.autoconfigure.kafka.KafkaProperties;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/** Kafka 관리 조회 (H2·H3·H4). 메시지 조회는 커밋하지 않는 임시 컨슈머(assign + seek). */
@Service
public class KafkaAdminService {
    private static final int TIMEOUT_S = 10;
    private final KafkaAdmin kafkaAdmin;
    private final KafkaProperties kafkaProps;
    private volatile AdminClient admin;
    /** 토픽별 (시각, end offset 합) 샘플 — 최근 1분 유입량 계산용. */
    private final Map<String, Deque<long[]>> samples = new ConcurrentHashMap<>();
    private volatile Map<String, Object> clusterCache;
    private volatile long clusterCacheTs;

    public KafkaAdminService(KafkaAdmin kafkaAdmin, KafkaProperties kafkaProps) {
        this.kafkaAdmin = kafkaAdmin;
        this.kafkaProps = kafkaProps;
    }

    AdminClient admin() {
        if (admin == null) {
            synchronized (this) {
                if (admin == null) admin = AdminClient.create(kafkaAdmin.getConfigurationProperties());
            }
        }
        return admin;
    }

    @PreDestroy
    void close() {
        if (admin != null) admin.close(Duration.ofSeconds(2));
    }

    KafkaConsumer<String, byte[]> tempConsumer() {
        Map<String, Object> cfg = new HashMap<>(kafkaProps.buildConsumerProperties(null));
        cfg.remove(ConsumerConfig.GROUP_ID_CONFIG);
        cfg.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        cfg.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        cfg.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class);
        cfg.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, 500);
        return new KafkaConsumer<>(cfg);
    }

    // ---------- 클러스터 ----------

    public Map<String, Object> cluster() {
        if (clusterCache != null && System.currentTimeMillis() - clusterCacheTs < 10_000) return clusterCache;
        Map<String, Object> m = new LinkedHashMap<>();
        try {
            DescribeClusterResult c = admin().describeCluster();
            Collection<Node> nodes = c.nodes().get(TIMEOUT_S, TimeUnit.SECONDS);
            Node ctrl = c.controller().get(TIMEOUT_S, TimeUnit.SECONDS);
            m.put("ok", true);
            m.put("clusterId", c.clusterId().get(TIMEOUT_S, TimeUnit.SECONDS));
            m.put("controller", ctrl == null ? null : ctrl.id());
            m.put("brokers", nodes.stream().map(n -> Map.of("id", n.id(), "host", n.host(), "port", n.port())).toList());
            int urp = 0, partitions = 0;
            for (TopicDescription td : describeAll().values()) {
                for (TopicPartitionInfo p : td.partitions()) {
                    partitions++;
                    if (p.isr().size() < p.replicas().size()) urp++;
                }
            }
            m.put("partitions", partitions);
            m.put("underReplicatedPartitions", urp);
        } catch (Exception e) {
            m.put("ok", false);
            m.put("error", e.toString());
        }
        clusterCache = m;
        clusterCacheTs = System.currentTimeMillis();
        return m;
    }

    private Map<String, TopicDescription> describeAll() throws Exception {
        Set<String> names = admin().listTopics().names().get(TIMEOUT_S, TimeUnit.SECONDS);
        return admin().describeTopics(names).allTopicNames().get(TIMEOUT_S, TimeUnit.SECONDS);
    }

    // ---------- 토픽 ----------

    public List<Map<String, Object>> topics() throws Exception {
        Map<String, TopicDescription> d = describeAll();
        List<String> names = d.keySet().stream().filter(n -> !n.startsWith("__")).sorted().toList();
        Map<String, Config> cfg = configs(names);
        Map<TopicPartition, Long> end = offsets(d, names, OffsetSpec.latest());
        Map<TopicPartition, Long> begin = offsets(d, names, OffsetSpec.earliest());
        Map<String, Long> sizes = sizes(names);
        List<Map<String, Object>> out = new ArrayList<>();
        for (String n : names) {
            TopicDescription td = d.get(n);
            long endSum = 0, msgs = 0;
            for (TopicPartitionInfo p : td.partitions()) {
                TopicPartition tp = new TopicPartition(n, p.partition());
                endSum += end.getOrDefault(tp, 0L);
                msgs += end.getOrDefault(tp, 0L) - begin.getOrDefault(tp, 0L);
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", n);
            m.put("partitions", td.partitions().size());
            m.put("replicationFactor", td.partitions().isEmpty() ? 0 : td.partitions().get(0).replicas().size());
            Config c = cfg.get(n);
            m.put("retentionMs", c == null || c.get("retention.ms") == null ? null : Long.parseLong(c.get("retention.ms").value()));
            m.put("cleanupPolicy", c == null || c.get("cleanup.policy") == null ? null : c.get("cleanup.policy").value());
            m.put("endOffsetSum", endSum);
            m.put("messages", msgs);
            m.put("sizeBytes", sizes.getOrDefault(n, 0L));
            m.put("ratePerMin", rate(n));
            out.add(m);
        }
        return out;
    }

    public Map<String, Object> topic(String name) throws Exception {
        TopicDescription td = admin().describeTopics(List.of(name)).allTopicNames().get(TIMEOUT_S, TimeUnit.SECONDS).get(name);
        Map<String, TopicDescription> d = Map.of(name, td);
        Map<TopicPartition, Long> end = offsets(d, List.of(name), OffsetSpec.latest());
        Map<TopicPartition, Long> begin = offsets(d, List.of(name), OffsetSpec.earliest());
        List<Map<String, Object>> parts = new ArrayList<>();
        for (TopicPartitionInfo p : td.partitions()) {
            TopicPartition tp = new TopicPartition(name, p.partition());
            parts.add(Map.of("partition", p.partition(), "leader", p.leader() == null ? -1 : p.leader().id(),
                    "replicas", p.replicas().stream().map(Node::id).toList(), "isr", p.isr().stream().map(Node::id).toList(),
                    "beginOffset", begin.getOrDefault(tp, 0L), "endOffset", end.getOrDefault(tp, 0L)));
        }
        Config c = configs(List.of(name)).get(name);
        Map<String, String> conf = new TreeMap<>();
        if (c != null) c.entries().stream().filter(e -> !e.isDefault()).forEach(e -> conf.put(e.name(), e.value()));
        return Map.of("name", name, "partitions", parts, "configs", conf);
    }

    private Map<String, Config> configs(List<String> names) throws Exception {
        List<ConfigResource> res = names.stream().map(n -> new ConfigResource(ConfigResource.Type.TOPIC, n)).toList();
        Map<String, Config> out = new HashMap<>();
        admin().describeConfigs(res).all().get(TIMEOUT_S, TimeUnit.SECONDS).forEach((r, c) -> out.put(r.name(), c));
        return out;
    }

    Map<TopicPartition, Long> offsets(Map<String, TopicDescription> d, Collection<String> names, OffsetSpec spec) throws Exception {
        Map<TopicPartition, OffsetSpec> req = new HashMap<>();
        for (String n : names) {
            TopicDescription td = d.get(n);
            if (td == null) continue;
            for (TopicPartitionInfo p : td.partitions()) req.put(new TopicPartition(n, p.partition()), spec);
        }
        Map<TopicPartition, Long> out = new HashMap<>();
        if (req.isEmpty()) return out;
        admin().listOffsets(req).all().get(TIMEOUT_S, TimeUnit.SECONDS).forEach((tp, r) -> out.put(tp, r.offset()));
        return out;
    }

    private Map<String, Long> sizes(List<String> names) {
        Map<String, Long> out = new HashMap<>();
        try {
            Set<Integer> brokers = new HashSet<>();
            for (Node n : admin().describeCluster().nodes().get(TIMEOUT_S, TimeUnit.SECONDS)) brokers.add(n.id());
            admin().describeLogDirs(brokers).allDescriptions().get(TIMEOUT_S, TimeUnit.SECONDS).values().forEach(dirs ->
                    dirs.values().forEach(dir -> dir.replicaInfos().forEach((tp, info) -> out.merge(tp.topic(), info.size(), Long::sum))));
        } catch (Exception ignored) {
            // 크기는 참고 정보
        }
        out.keySet().retainAll(names);
        return out;
    }

    /** 15초마다 토픽 end offset 합을 기록해 최근 1분 유입량을 계산한다. */
    @Scheduled(fixedDelay = 15_000, initialDelay = 5_000)
    public void sample() {
        try {
            Map<String, TopicDescription> d = describeAll();
            Map<TopicPartition, Long> end = offsets(d, d.keySet(), OffsetSpec.latest());
            long now = System.currentTimeMillis();
            Map<String, Long> sums = new HashMap<>();
            end.forEach((tp, o) -> sums.merge(tp.topic(), o, Long::sum));
            sums.forEach((t, s) -> {
                Deque<long[]> q = samples.computeIfAbsent(t, k -> new ArrayDeque<>());
                synchronized (q) {
                    q.addLast(new long[] {now, s});
                    while (q.size() > 2 && now - q.peekFirst()[0] > 75_000) q.removeFirst();
                }
            });
        } catch (Exception ignored) {
            // 다음 주기에 재시도
        }
    }

    public Double rate(String topic) {
        Deque<long[]> q = samples.get(topic);
        if (q == null) return null;
        synchronized (q) {
            if (q.size() < 2) return null;
            long[] a = q.peekFirst(), b = q.peekLast();
            double sec = (b[0] - a[0]) / 1000.0;
            return sec <= 0 ? null : Math.round((b[1] - a[1]) / sec * 60 * 10) / 10.0;
        }
    }

    // ---------- 메시지 ----------

    /** offset이 null이면 각 파티션의 끝에서 limit건 전부터 읽는다. 최신순으로 돌려준다. */
    public List<Map<String, Object>> messages(String topic, Integer partition, Long offset, int limit, String decode, String keyFilter) {
        limit = Math.min(Math.max(limit, 1), 500);
        List<Map<String, Object>> out = new ArrayList<>();
        try (KafkaConsumer<String, byte[]> c = tempConsumer()) {
            List<TopicPartition> tps = c.partitionsFor(topic, Duration.ofSeconds(TIMEOUT_S)).stream()
                    .filter(p -> partition == null || p.partition() == partition)
                    .map(p -> new TopicPartition(topic, p.partition())).toList();
            if (tps.isEmpty()) return out;
            c.assign(tps);
            Map<TopicPartition, Long> begin = c.beginningOffsets(tps), end = c.endOffsets(tps);
            Map<TopicPartition, Long> stop = new HashMap<>();
            for (TopicPartition tp : tps) {
                long b = begin.get(tp), e = end.get(tp);
                long start = offset != null ? Math.max(b, Math.min(offset, e)) : Math.max(b, e - limit);
                long st = offset != null ? Math.min(e, start + limit) : e;
                c.seek(tp, start);
                stop.put(tp, st);
            }
            long deadline = System.currentTimeMillis() + 5_000;
            Set<TopicPartition> done = new HashSet<>();
            for (TopicPartition tp : tps) if (c.position(tp) >= stop.get(tp)) done.add(tp);
            while (done.size() < tps.size() && System.currentTimeMillis() < deadline) {
                for (ConsumerRecord<String, byte[]> r : c.poll(Duration.ofMillis(300))) {
                    TopicPartition tp = new TopicPartition(r.topic(), r.partition());
                    if (r.offset() >= stop.get(tp)) {
                        done.add(tp);
                        continue;
                    }
                    if (keyFilter != null && !keyFilter.isBlank() && (r.key() == null || !r.key().contains(keyFilter))) continue;
                    out.add(toMap(r, decode));
                }
                for (TopicPartition tp : tps) if (c.position(tp) >= stop.get(tp)) done.add(tp);
            }
        }
        out.sort(Comparator.<Map<String, Object>, Long>comparing(m -> (Long) m.get("timestamp")).reversed());
        return out.size() > limit ? out.subList(0, limit) : out;
    }

    /** 특정 레코드들을 읽는다 (DLQ 재처리). */
    public List<ConsumerRecord<String, byte[]>> fetch(String topic, Collection<long[]> partitionOffsets) {
        List<ConsumerRecord<String, byte[]>> out = new ArrayList<>();
        try (KafkaConsumer<String, byte[]> c = tempConsumer()) {
            for (long[] po : partitionOffsets) {
                TopicPartition tp = new TopicPartition(topic, (int) po[0]);
                c.assign(List.of(tp));
                c.seek(tp, po[1]);
                long deadline = System.currentTimeMillis() + 3_000;
                outer:
                while (System.currentTimeMillis() < deadline) {
                    for (ConsumerRecord<String, byte[]> r : c.poll(Duration.ofMillis(300))) {
                        if (r.offset() == po[1]) {
                            out.add(r);
                            break outer;
                        }
                        if (r.offset() > po[1]) break outer;
                    }
                }
            }
        }
        return out;
    }

    /** 실시간 tail. stop이 true를 돌려줄 때까지 끝에서부터 읽는다. */
    public void tail(String topic, String decode, Consumer<Map<String, Object>> sink, Predicate<Void> stop) {
        try (KafkaConsumer<String, byte[]> c = tempConsumer()) {
            List<TopicPartition> tps = c.partitionsFor(topic, Duration.ofSeconds(TIMEOUT_S)).stream()
                    .map(p -> new TopicPartition(topic, p.partition())).toList();
            c.assign(tps);
            c.seekToEnd(tps);
            tps.forEach(c::position);
            while (!stop.test(null)) {
                int n = 0;
                for (ConsumerRecord<String, byte[]> r : c.poll(Duration.ofMillis(500))) {
                    if (n++ >= 100) break; // 폭주 방지: 한 번에 100건까지 전달
                    sink.accept(toMap(r, decode));
                }
            }
        }
    }

    public Map<String, Object> toMap(ConsumerRecord<String, byte[]> r, String decode) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("topic", r.topic());
        m.put("partition", r.partition());
        m.put("offset", r.offset());
        m.put("timestamp", r.timestamp());
        m.put("key", r.key());
        m.put("headers", KafkaHeaders2.toMap(r.headers()));
        m.put("size", r.value() == null ? 0 : r.value().length);
        m.putAll(decode(r, decode));
        return m;
    }

    /** decode: sparkplug | json | raw | auto(기본). 결과 {format, value}. */
    static Map<String, Object> decode(ConsumerRecord<String, byte[]> r, String mode) {
        byte[] v = r.value();
        if (v == null) return Map.of("format", "tombstone");
        String m = mode == null || mode.isBlank() ? "auto" : mode;
        String msgType = KafkaHeaders2.get(r.headers(), KafkaHeaderNames.MSG_TYPE);
        boolean sparkplug = m.equals("sparkplug") || (m.equals("auto") && isSparkplugType(msgType));
        if (sparkplug) {
            try {
                return Map.of("format", "sparkplug", "value", SparkplugJson.toMap(SparkplugCodec.decode(v)));
            } catch (Exception e) {
                if (!m.equals("auto")) return Map.of("format", "error", "value", "sparkplug decode failed: " + e.getMessage());
            }
        }
        if (m.equals("auto") || m.equals("json")) {
            String s = new String(v, StandardCharsets.UTF_8);
            if (r.topic().startsWith("iiot.cmd.request.") && s.chars().filter(ch -> ch == '.').count() == 2) {
                return Map.of("format", "jws", "value", CommandJws.decodeUnverified(s));
            }
            try {
                return Map.of("format", "json", "value", Json.MAPPER.readTree(v));
            } catch (Exception e) {
                if (m.equals("json")) return Map.of("format", "error", "value", "not JSON");
            }
        }
        String s = new String(v, StandardCharsets.UTF_8);
        boolean printable = s.chars().allMatch(ch -> ch >= 0x20 || ch == '\n' || ch == '\r' || ch == '\t') && !s.contains("�");
        return printable ? Map.of("format", "text", "value", s) : Map.of("format", "base64", "value", Base64.getEncoder().encodeToString(v));
    }

    private static boolean isSparkplugType(String t) {
        if (t == null) return false;
        try {
            MsgType x = MsgType.valueOf(t);
            return x.isSparkplug() && x != MsgType.STATE;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    // ---------- 컨슈머 그룹 ----------

    public List<Map<String, Object>> groups() throws Exception {
        List<String> ids = admin().listConsumerGroups().all().get(TIMEOUT_S, TimeUnit.SECONDS).stream().map(ConsumerGroupListing::groupId).sorted().toList();
        List<Map<String, Object>> out = new ArrayList<>();
        for (String id : ids) out.add(group(id, false));
        return out;
    }

    public Map<String, Object> group(String id, boolean partitions) throws Exception {
        ConsumerGroupDescription d = admin().describeConsumerGroups(List.of(id)).all().get(TIMEOUT_S, TimeUnit.SECONDS).get(id);
        Map<TopicPartition, OffsetAndMetadata> committed = admin().listConsumerGroupOffsets(id).partitionsToOffsetAndMetadata().get(TIMEOUT_S, TimeUnit.SECONDS);
        Map<TopicPartition, OffsetSpec> req = new HashMap<>();
        committed.keySet().forEach(tp -> req.put(tp, OffsetSpec.latest()));
        Map<TopicPartition, Long> end = new HashMap<>();
        if (!req.isEmpty()) admin().listOffsets(req).all().get(TIMEOUT_S, TimeUnit.SECONDS).forEach((tp, r) -> end.put(tp, r.offset()));
        Map<TopicPartition, String> owner = new HashMap<>();
        d.members().forEach(mem -> mem.assignment().topicPartitions().forEach(tp -> owner.put(tp, mem.clientId())));
        long totalLag = 0;
        List<Map<String, Object>> parts = new ArrayList<>();
        List<TopicPartition> keys = new ArrayList<>(committed.keySet());
        keys.sort(Comparator.comparing(TopicPartition::topic).thenComparingInt(TopicPartition::partition));
        for (TopicPartition tp : keys) {
            OffsetAndMetadata om = committed.get(tp);
            long c = om == null ? 0 : om.offset();
            long lag = Math.max(0, end.getOrDefault(tp, c) - c);
            totalLag += lag;
            Map<String, Object> pm = new LinkedHashMap<>();
            pm.put("topic", tp.topic());
            pm.put("partition", tp.partition());
            pm.put("committed", c);
            pm.put("endOffset", end.getOrDefault(tp, c));
            pm.put("lag", lag);
            pm.put("owner", owner.get(tp));
            parts.add(pm);
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("groupId", id);
        m.put("state", d.state().toString());
        m.put("members", d.members().size());
        m.put("memberList", d.members().stream().map(x -> Map.of("clientId", x.clientId(), "host", x.host(),
                "partitions", x.assignment().topicPartitions().size())).toList());
        m.put("topics", committed.keySet().stream().map(TopicPartition::topic).distinct().sorted().toList());
        m.put("totalLag", totalLag);
        if (partitions) m.put("partitions", parts);
        return m;
    }
}
