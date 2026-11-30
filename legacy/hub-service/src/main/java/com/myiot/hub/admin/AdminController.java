package com.myiot.hub.admin;

import com.myiot.contracts.KafkaHeaderNames;
import com.myiot.contracts.KafkaTopics;
import com.myiot.contracts.payload.DeviceState;
import com.myiot.contracts.payload.StdRecord;
import com.myiot.hub.asset.AssetService;
import com.myiot.hub.command.CommandService;
import com.myiot.hub.common.Alerts;
import com.myiot.hub.common.AuditLog;
import com.myiot.hub.common.KafkaHeaders2;
import com.myiot.hub.ingest.IngestService;
import com.myiot.hub.ingest.IngestStats;
import com.myiot.hub.ingest.LatestCache;
import com.myiot.hub.ingest.UnmappedTracker;
import com.myiot.hub.registry.RegistryService;
import com.myiot.hub.registry.TopicProvisioner;
import com.myiot.hub.state.StateService;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.http.MediaType;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** 허브 콘솔 백엔드 (01 §2.6). */
@RestController
@RequestMapping("/api/admin")
public class AdminController {
    private final KafkaAdminService kafka;
    private final RegistryService registry;
    private final IngestService ingest;
    private final IngestStats stats;
    private final LatestCache latest;
    private final UnmappedTracker unmapped;
    private final AssetService assets;
    private final StateService states;
    private final CommandService commands;
    private final Alerts alerts;
    private final AuditLog audit;

    public AdminController(KafkaAdminService kafka, RegistryService registry, IngestService ingest, IngestStats stats, LatestCache latest,
                           UnmappedTracker unmapped, AssetService assets, StateService states, CommandService commands, Alerts alerts, AuditLog audit) {
        this.kafka = kafka;
        this.registry = registry;
        this.ingest = ingest;
        this.stats = stats;
        this.latest = latest;
        this.unmapped = unmapped;
        this.assets = assets;
        this.states = states;
        this.commands = commands;
        this.alerts = alerts;
        this.audit = audit;
    }

    // ---------- Kafka ----------

    @GetMapping("/kafka/cluster")
    public Map<String, Object> cluster() { return kafka.cluster(); }

    @GetMapping("/kafka/topics")
    public Map<String, Object> topics() throws Exception {
        List<Map<String, Object>> list = kafka.topics();
        Set<String> present = new HashSet<>();
        list.forEach(t -> present.add((String) t.get("name")));
        List<String> expected = new ArrayList<>();
        TopicProvisioner.commonTopics().forEach(t -> expected.add(t.name()));
        registry.siteCodes().forEach(s -> TopicProvisioner.siteTopics(s).forEach(t -> expected.add(t.name())));
        return Map.of("topics", list, "missing", expected.stream().filter(n -> !present.contains(n)).toList());
    }

    @GetMapping("/kafka/topics/{name}")
    public Map<String, Object> topic(@PathVariable String name) throws Exception { return kafka.topic(name); }

    @PostMapping("/kafka/topics/provision")
    @PreAuthorize("hasRole('ADMIN')")
    public List<TopicProvisioner.Result> provision(@RequestParam String site) { return registry.provision(site); }

    @GetMapping("/kafka/topics/{name}/messages")
    public List<Map<String, Object>> messages(@PathVariable String name, @RequestParam(required = false) Integer partition,
                                              @RequestParam(required = false) Long offset, @RequestParam(defaultValue = "50") int limit,
                                              @RequestParam(required = false) String decode, @RequestParam(required = false) String key) {
        return kafka.messages(name, partition, offset, limit, decode, key);
    }

    @GetMapping(path = "/kafka/topics/{name}/tail", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter tail(@PathVariable String name, @RequestParam(required = false) String decode) {
        SseEmitter em = new SseEmitter(30 * 60_000L);
        AtomicBoolean stop = new AtomicBoolean();
        em.onCompletion(() -> stop.set(true));
        em.onTimeout(() -> stop.set(true));
        em.onError(e -> stop.set(true));
        Thread.ofVirtual().name("tail-" + name).start(() -> {
            try {
                kafka.tail(name, decode, m -> {
                    try {
                        em.send(SseEmitter.event().data(m, MediaType.APPLICATION_JSON));
                    } catch (IOException | IllegalStateException e) {
                        stop.set(true);
                    }
                }, v -> stop.get());
                em.complete();
            } catch (Exception e) {
                em.completeWithError(e);
            }
        });
        return em;
    }

    @GetMapping("/kafka/groups")
    public List<Map<String, Object>> groups() throws Exception { return kafka.groups(); }

    @GetMapping("/kafka/groups/{id}")
    public Map<String, Object> group(@PathVariable String id) throws Exception { return kafka.group(id, true); }

    // ---------- DLQ ----------

    @GetMapping("/dlq/{site}")
    public Map<String, Object> dlq(@PathVariable String site, @RequestParam(defaultValue = "200") int limit,
                                   @RequestParam(required = false) String reason) {
        List<Map<String, Object>> recs = kafka.messages(KafkaTopics.dlq(site), null, null, limit, null, null);
        if (reason != null && !reason.isBlank()) {
            recs = recs.stream().filter(r -> reason.equals(((Map<?, ?>) r.get("headers")).get(KafkaHeaderNames.DLQ_REASON))).toList();
        }
        Map<String, Long> byReason = new TreeMap<>();
        for (String k : stats.dlq.keys()) {
            if (k.startsWith(site + "|")) byReason.put(k.substring(site.length() + 1), stats.dlq.sum(k, 60));
        }
        return Map.of("records", recs, "byReasonLastHour", byReason, "series", stats.dlq.series(site));
    }

    public record ReplayItem(int partition, long offset) {}

    public record ReplayReq(List<ReplayItem> items) {}

    @PostMapping("/dlq/{site}/replay")
    @PreAuthorize("hasRole('OPERATOR')")
    public Map<String, Object> replay(@PathVariable String site, @RequestBody ReplayReq req) {
        List<long[]> po = req.items().stream().map(i -> new long[] {i.partition(), i.offset()}).toList();
        List<Map<String, Object>> results = new ArrayList<>();
        int ok = 0;
        for (ConsumerRecord<String, byte[]> r : kafka.fetch(KafkaTopics.dlq(site), po)) {
            String metric = KafkaHeaders2.get(r.headers(), KafkaHeaderNames.SOURCE_METRIC);
            IngestService.Outcome o = ingest.process(r, metric);
            if (o.std() > 0 && o.dlq() == 0) {
                ok++;
                if (metric != null) {
                    unmapped.remove(site, KafkaHeaders2.get(r.headers(), KafkaHeaderNames.EDGE_NODE_ID),
                            KafkaHeaders2.get(r.headers(), KafkaHeaderNames.DEVICE_ID), metric);
                }
            }
            results.add(Map.of("partition", r.partition(), "offset", r.offset(), "std", o.std(), "dlq", o.dlq()));
        }
        audit.record("DLQ_REPLAY", site, Map.of("requested", req.items().size(), "succeeded", ok));
        return Map.of("requested", req.items().size(), "found", results.size(), "succeeded", ok, "results", results);
    }

    /** 미매핑 태그 (H6). 현재 바인딩이 생긴 항목은 제외한다. */
    @GetMapping("/unmapped")
    public List<Map<String, Object>> unmapped(@RequestParam(required = false) String site) {
        long now = System.currentTimeMillis();
        List<Map<String, Object>> out = new ArrayList<>();
        for (UnmappedTracker.Item i : unmapped.all()) {
            if (site != null && !site.equals(i.site)) continue;
            if (assets.forward(i.edgeNodeId, i.deviceId, i.sourceMetric, now).isPresent()) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("site", i.site);
            m.put("edgeNodeId", i.edgeNodeId);
            m.put("deviceId", i.deviceId);
            m.put("sourceMetric", i.sourceMetric);
            m.put("count", i.count);
            m.put("firstSeen", i.firstSeen);
            m.put("lastSeen", i.lastSeen);
            m.put("lastValue", i.lastValue);
            m.put("unit", i.unit);
            out.add(m);
        }
        out.sort(Comparator.comparing((Map<String, Object> m) -> (String) m.get("edgeNodeId")).thenComparing(m -> (String) m.get("sourceMetric")));
        return out;
    }

    // ---------- 최신값 (H8) ----------

    @GetMapping("/std/latest")
    public List<StdRecord> stdLatest(@RequestParam(required = false) String site, @RequestParam(required = false) String assetId) {
        return latest.latest(site, assetId);
    }

    @GetMapping("/std/history")
    public List<StdRecord> stdHistory(@RequestParam String assetId, @RequestParam String metricId) {
        return latest.history(assetId, metricId);
    }

    // ---------- 대시보드 (H1) ----------

    @GetMapping("/overview")
    public Map<String, Object> overview(@RequestParam(required = false) String site) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("kafka", kafka.cluster());
        List<Map<String, Object>> sites = new ArrayList<>();
        long std60 = 0, dlq60 = 0;
        for (String s : registry.siteCodes()) {
            if (site != null && !site.equals(s)) continue;
            Map<String, Object> x = new LinkedHashMap<>();
            x.put("site", s);
            x.put("rawPerMin", stats.raw.sum(s, 1));
            x.put("stdPerMin", stats.std.sum(s, 1));
            x.put("dlqPerMin", stats.dlq.sum(s, 1));
            x.put("stdSeries", stats.std.series(s));
            x.put("dlqSeries", stats.dlq.series(s));
            std60 += stats.std.sum(s, 60);
            dlq60 += stats.dlq.sum(s, 60);
            sites.add(x);
        }
        m.put("sites", sites);
        List<DeviceState> st = states.all(site);
        Map<String, Long> edges = new LinkedHashMap<>();
        edges.put("online", st.stream().filter(s -> s.kind() == DeviceState.Kind.EDGE && s.state() == DeviceState.State.ONLINE).count());
        edges.put("offline", st.stream().filter(s -> s.kind() == DeviceState.Kind.EDGE && s.state() == DeviceState.State.OFFLINE).count());
        edges.put("buffering", st.stream().filter(s -> s.kind() == DeviceState.Kind.EDGE && s.buffering()).count());
        edges.put("devicesOnline", st.stream().filter(s -> s.kind() == DeviceState.Kind.DEVICE && s.state() == DeviceState.State.ONLINE).count());
        edges.put("devicesStale", st.stream().filter(s -> s.kind() == DeviceState.Kind.DEVICE && s.state() == DeviceState.State.STALE).count());
        edges.put("devicesOffline", st.stream().filter(s -> s.kind() == DeviceState.Kind.DEVICE && s.state() == DeviceState.State.OFFLINE).count());
        m.put("edges", edges);
        m.put("dlqRatio", std60 + dlq60 == 0 ? 0.0 : (double) dlq60 / (std60 + dlq60));
        Map<String, Object> cmd = commands.stats24h();
        long total = cmd.values().stream().mapToLong(v -> ((Number) v).longValue()).sum();
        long okCount = cmd.containsKey("VERIFIED") ? ((Number) cmd.get("VERIFIED")).longValue() : 0;
        m.put("commands", Map.of("byStatus", cmd, "total", total, "successRate", total == 0 ? 0.0 : (double) okCount / total));
        m.put("alerts", alerts.recent(10).stream().map(alerts::asMap).toList());
        return m;
    }
}
