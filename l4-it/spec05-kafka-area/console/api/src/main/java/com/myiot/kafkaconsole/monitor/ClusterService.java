package com.myiot.kafkaconsole.monitor;

import com.myiot.kafkaarea.catalog.ClusterInspector;
import com.myiot.kafkaconsole.config.CatalogHolder;
import com.myiot.kafkaconsole.config.KafkaClients;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.Config;
import org.apache.kafka.clients.admin.DescribeClusterResult;
import org.apache.kafka.clients.admin.LogDirDescription;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.clients.admin.TopicDescription;
import org.apache.kafka.common.Node;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.TopicPartitionInfo;
import org.apache.kafka.common.config.ConfigResource;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/** 클러스터 상태 표본 (K2 대시보드의 원천). 15초마다 읽기 전용 계정(kafka-console)의 AdminClient 로 읽는다. JMX 수집기 없이도 동작한다. */
@Service
public class ClusterService {
    private static final int TIMEOUT_S = 10;
    /** 유입량·비율 계산용 표본 보관 시간. */
    private static final long SAMPLE_KEEP_MS = 6 * 60_000L;

    public record Broker(int id, String host, int port, boolean controller, Long logDirTotalBytes, Long logDirUsableBytes,
                         Double diskUsedPct, long logBytes) {}

    public record Snapshot(boolean ok, String error, long ts, String clusterId, Integer controllerId, List<Broker> brokers,
                           int expectedBrokers, int topics, int partitions, int underReplicated, int offline,
                           List<String> underReplicatedPartitions, Map<String, Long> topicBytes, Map<String, Long> topicEndOffsets,
                           Map<String, TopicDescription> descriptions, boolean unauthorized) {}

    private final KafkaClients clients;
    private final CatalogHolder catalog;
    private volatile Snapshot snapshot;
    /** 토픽별 (시각, end offset 합, 바이트) 표본. */
    private final Map<String, Deque<long[]>> samples = new ConcurrentHashMap<>();

    public ClusterService(KafkaClients clients, CatalogHolder catalog) {
        this.clients = clients;
        this.catalog = catalog;
    }

    public Snapshot snapshot() {
        Snapshot s = snapshot;
        if (s == null || !s.ok() || System.currentTimeMillis() - s.ts() > 20_000) s = refresh();
        return s;
    }

    @Scheduled(fixedDelay = 15_000, initialDelay = 3_000)
    public synchronized Snapshot refresh() {
        long now = System.currentTimeMillis();
        int expected = catalog.area().cluster().brokers();
        try {
            Admin admin = clients.admin();
            DescribeClusterResult c = admin.describeCluster();
            Collection<Node> nodes = c.nodes().get(TIMEOUT_S, TimeUnit.SECONDS);
            Node ctrl = c.controller().get(TIMEOUT_S, TimeUnit.SECONDS);
            String clusterId = c.clusterId().get(TIMEOUT_S, TimeUnit.SECONDS);
            Set<String> names = admin.listTopics().names().get(TIMEOUT_S, TimeUnit.SECONDS);
            Map<String, TopicDescription> d = ClusterInspector.describeTopics(admin, names);
            int partitions = 0, urp = 0, offline = 0;
            List<String> urpList = new ArrayList<>();
            Map<TopicPartition, OffsetSpec> req = new HashMap<>();
            for (TopicDescription td : d.values()) {
                for (TopicPartitionInfo p : td.partitions()) {
                    partitions++;
                    if (p.leader() == null) offline++;
                    if (p.isr().size() < p.replicas().size()) {
                        urp++;
                        if (urpList.size() < 50) urpList.add(td.name() + "-" + p.partition());
                    }
                    if (p.leader() != null) req.put(new TopicPartition(td.name(), p.partition()), OffsetSpec.latest());
                }
            }
            Map<String, Long> ends = new HashMap<>();
            boolean offsetsOk = true;
            if (!req.isEmpty()) {
                try {
                    admin.listOffsets(req).all().get(TIMEOUT_S, TimeUnit.SECONDS).forEach((tp, r) -> ends.merge(tp.topic(), r.offset(), Long::sum));
                } catch (java.util.concurrent.ExecutionException e) {
                    // 리더 선출 중이거나 방금 만든 토픽이 아직 전파되지 않은 경우. 이번 주기의 유입 표본만 건너뛴다
                    if (!(e.getCause() instanceof org.apache.kafka.common.errors.RetriableException)) throw e;
                    offsetsOk = false;
                    ends.clear();
                    if (snapshot != null) ends.putAll(snapshot.topicEndOffsets());
                }
            }
            // 디스크: 브로커의 로그 디렉터리 크기와 볼륨 사용률 (KIP-827)
            Map<String, Long> topicBytes = new HashMap<>();
            Map<Integer, long[]> disk = new HashMap<>();   // id → {total, usable, logBytes}
            try {
                Set<Integer> ids = new HashSet<>();
                nodes.forEach(n -> ids.add(n.id()));
                Map<Integer, Map<String, LogDirDescription>> dirs = admin.describeLogDirs(ids).allDescriptions().get(TIMEOUT_S, TimeUnit.SECONDS);
                dirs.forEach((id, m) -> {
                    long total = 0, usable = 0, bytes = 0;
                    boolean known = false;
                    for (LogDirDescription ld : m.values()) {
                        if (ld.totalBytes().isPresent() && ld.usableBytes().isPresent()) {
                            total += ld.totalBytes().getAsLong();
                            usable += ld.usableBytes().getAsLong();
                            known = true;
                        }
                        for (var e : ld.replicaInfos().entrySet()) {
                            bytes += e.getValue().size();
                            topicBytes.merge(e.getKey().topic(), e.getValue().size(), Long::sum);
                        }
                    }
                    disk.put(id, new long[] {known ? total : -1, known ? usable : -1, bytes});
                });
            } catch (Exception ignored) {
                // 디스크 정보는 참고 값이다
            }
            List<Broker> brokers = new ArrayList<>();
            for (Node n : nodes) {
                long[] dk = disk.get(n.id());
                Long total = dk == null || dk[0] < 0 ? null : dk[0], usable = dk == null || dk[1] < 0 ? null : dk[1];
                Double pct = total == null || total == 0 ? null : Math.round((total - usable) * 1000.0 / total) / 10.0;
                brokers.add(new Broker(n.id(), n.host(), n.port(), ctrl != null && ctrl.id() == n.id(), total, usable, pct, dk == null ? 0 : dk[2]));
            }
            brokers.sort(java.util.Comparator.comparingInt(Broker::id));
            if (offsetsOk) {
                ends.forEach((t, sum) -> {
                    Deque<long[]> q = samples.computeIfAbsent(t, k -> new ArrayDeque<>());
                    synchronized (q) {
                        q.addLast(new long[] {now, sum, topicBytes.getOrDefault(t, 0L)});
                        while (q.size() > 2 && now - q.peekFirst()[0] > SAMPLE_KEEP_MS) q.removeFirst();
                    }
                });
                samples.keySet().retainAll(ends.keySet());
            }
            snapshot = new Snapshot(true, null, now, clusterId, ctrl == null ? null : ctrl.id(), brokers, expected, d.size(), partitions,
                    urp, offline, urpList, topicBytes, ends, d, false);
        } catch (Exception e) {
            Snapshot prev = snapshot;
            snapshot = new Snapshot(false, ClusterInspector.rootMessage(e), now, prev == null ? null : prev.clusterId(), null, List.of(),
                    expected, 0, 0, 0, 0, List.of(), Map.of(), Map.of(), Map.of(), KafkaClients.isUnauthorized(e));
        }
        return snapshot;
    }

    /** 최근 windowMs 동안의 초당 레코드 수. 표본이 모자라면 null. */
    public Double recordsPerSec(String topic, long windowMs) {
        long[] d = delta(topic, windowMs);
        return d == null ? null : Math.round(d[1] * 10_000.0 / d[0]) / 10.0;
    }

    /** 최근 windowMs 동안의 초당 바이트 (로그 크기 증가분. 보존 삭제가 끼면 0 으로 본다). */
    public Double bytesPerSec(String topic, long windowMs) {
        long[] d = delta(topic, windowMs);
        return d == null ? null : Math.max(0, Math.round(d[2] * 10_000.0 / d[0]) / 10.0);
    }

    /** {경과 ms, 레코드 증가, 바이트 증가}. */
    public long[] delta(String topic, long windowMs) {
        Deque<long[]> q = samples.get(topic);
        if (q == null) return null;
        synchronized (q) {
            if (q.size() < 2) return null;
            long[] last = q.peekLast(), first = null;
            for (long[] s : q) {
                if (last[0] - s[0] <= windowMs) {
                    first = s;
                    break;
                }
            }
            if (first == null || first == last) return null;
            return new long[] {last[0] - first[0], last[1] - first[1], last[2] - first[2]};
        }
    }

    public Set<String> sampledTopics() {
        return samples.keySet();
    }

    /** 토픽 목록 (K3 의 실제 상태, K7 의 토픽 선택). */
    public List<Map<String, Object>> topics() throws Exception {
        Snapshot s = snapshot();
        if (!s.ok()) throw new org.apache.kafka.common.KafkaException(s.error());
        List<String> names = s.descriptions().keySet().stream().filter(n -> !n.startsWith("__")).sorted().toList();
        Map<String, Config> cfg = new HashMap<>();
        if (!names.isEmpty()) {
            // 표본을 뜬 뒤에 지워진 토픽(사이트 폐기, 카탈로그 밖 토픽 삭제)이 있을 수 있다. 그런 토픽은 빼고 돌려준다
            for (var e : clients.admin().describeConfigs(names.stream().map(n -> new ConfigResource(ConfigResource.Type.TOPIC, n)).toList()).values().entrySet()) {
                try {
                    cfg.put(e.getKey().name(), e.getValue().get(TIMEOUT_S, TimeUnit.SECONDS));
                } catch (java.util.concurrent.ExecutionException ex) {
                    if (!(ex.getCause() instanceof org.apache.kafka.common.errors.UnknownTopicOrPartitionException)) throw ex;
                }
            }
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (String n : names) {
            if (!cfg.containsKey(n)) continue;
            TopicDescription td = s.descriptions().get(n);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", n);
            m.put("partitions", td.partitions().size());
            m.put("replicationFactor", td.partitions().isEmpty() ? 0 : td.partitions().get(0).replicas().size());
            Config c = cfg.get(n);
            m.put("cleanupPolicy", c == null || c.get("cleanup.policy") == null ? null : c.get("cleanup.policy").value());
            m.put("retentionMs", c == null || c.get("retention.ms") == null ? null : Long.parseLong(c.get("retention.ms").value()));
            m.put("endOffsetSum", s.topicEndOffsets().getOrDefault(n, 0L));
            m.put("sizeBytes", s.topicBytes().getOrDefault(n, 0L));
            m.put("recordsPerSec", recordsPerSec(n, 60_000));
            m.put("underReplicated", td.partitions().stream().filter(p -> p.isr().size() < p.replicas().size()).count());
            out.add(m);
        }
        return out;
    }

    public Map<String, Object> topic(String name) throws Exception {
        Admin admin = clients.admin();
        TopicDescription td = admin.describeTopics(List.of(name)).allTopicNames().get(TIMEOUT_S, TimeUnit.SECONDS).get(name);
        Map<TopicPartition, OffsetSpec> latest = new HashMap<>(), earliest = new HashMap<>();
        for (TopicPartitionInfo p : td.partitions()) {
            if (p.leader() == null) continue;
            latest.put(new TopicPartition(name, p.partition()), OffsetSpec.latest());
            earliest.put(new TopicPartition(name, p.partition()), OffsetSpec.earliest());
        }
        var end = admin.listOffsets(latest).all().get(TIMEOUT_S, TimeUnit.SECONDS);
        var begin = admin.listOffsets(earliest).all().get(TIMEOUT_S, TimeUnit.SECONDS);
        List<Map<String, Object>> parts = new ArrayList<>();
        for (TopicPartitionInfo p : td.partitions()) {
            TopicPartition tp = new TopicPartition(name, p.partition());
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("partition", p.partition());
            m.put("leader", p.leader() == null ? null : p.leader().id());
            m.put("replicas", p.replicas().stream().map(Node::id).toList());
            m.put("isr", p.isr().stream().map(Node::id).toList());
            m.put("beginOffset", begin.get(tp) == null ? null : begin.get(tp).offset());
            m.put("endOffset", end.get(tp) == null ? null : end.get(tp).offset());
            parts.add(m);
        }
        Config c = admin.describeConfigs(List.of(new ConfigResource(ConfigResource.Type.TOPIC, name))).all()
                .get(TIMEOUT_S, TimeUnit.SECONDS).values().iterator().next();
        Map<String, String> conf = new TreeMap<>();
        c.entries().stream().filter(e -> !e.isDefault()).forEach(e -> conf.put(e.name(), e.value()));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", name);
        out.put("partitions", parts);
        out.put("configs", conf);
        return out;
    }
}
