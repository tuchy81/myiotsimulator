package com.myiot.site.extadapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.myiot.contracts.Json;
import com.myiot.contracts.MsgType;
import com.myiot.contracts.Topics;
import com.myiot.contracts.payload.StatePayload;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * C08 본체 (스펙 04 §7): ext/v1/{username}/… 메시지를 소스에 맞춰 매핑하고 그 소스의 가상 엣지로 넘긴다.
 * 수집 전용이다. 하향 토픽은 구독하지도 발행하지도 않는다 (MUST).
 * 단순화: 소스 1개 = 가상 엣지 1개 = 장치 1개. 같은 username이나 가상 엣지를 두 소스가 쓰면 뒤의 것은 거부한다.
 */
@Service
public class AdapterService {
    private static final Logger log = LoggerFactory.getLogger(AdapterService.class);

    /** 소스 이름별 집계. 가상 엣지를 다시 만들어도 이어진다. */
    final class Stats implements VirtualEdge.Listener {
        final Counter received;
        final Counter published;
        final Counter historical;
        final Counter spooled;
        final Counter errors;
        volatile long lastMessageTs;
        volatile String lastError;

        Stats(String source) {
            received = counter("iiot.ext.received", source, "ext/v1 messages received for a known source");
            published = counter("iiot.ext.published", source, "Sparkplug DDATA published (live and historical)");
            historical = counter("iiot.ext.replayed", source, "Sparkplug DDATA published from the spool (is_historical)");
            spooled = counter("iiot.ext.spooled", source, "samples written to the disk spool");
            errors = counter("iiot.ext.errors", source, "bad JSON, unmapped messages, spool and MQTT errors");
        }

        private Counter counter(String name, String source, String help) {
            return Counter.builder(name).description(help).tag("source", source).register(meters);
        }

        @Override
        public void published(boolean hist) {
            published.increment();
            if (hist) historical.increment();
        }

        @Override
        public void spooled() {
            spooled.increment();
        }

        @Override
        public void error(String message) {
            errors.increment();
            lastError = message;
        }
    }

    private record Runtime(ExtSource source, Mapper mapper, VirtualEdge core, VirtualEdgeLink link, Stats stats) {}

    private final ExtProperties props;
    private final MqttSupport mqtt;
    private final MeterRegistry meters;
    private final Counter unknownDropped;
    private final Map<String, Runtime> byUsername = new ConcurrentHashMap<>();
    private final Map<String, Stats> statsByName = new ConcurrentHashMap<>();
    private volatile List<ExtSource> configured = List.of();
    private volatile Map<String, String> rejected = Map.of();
    private volatile boolean stateOnline;
    private volatile Long stateTs;
    private volatile long sourcesLoadedAt;
    private volatile String sourcesError;
    private Path spoolDir;
    private IngestLink ingest;

    public AdapterService(ExtProperties props, MqttSupport mqtt, MeterRegistry meters) {
        this.props = props;
        this.mqtt = mqtt;
        this.meters = meters;
        this.unknownDropped = Counter.builder("iiot.ext.unknown.dropped")
                .description("ext/v1 messages dropped: unknown or disabled source").register(meters);
        meters.gauge("iiot.ext.mqtt.connected", this, s -> s.ingest != null && s.ingest.isConnected() ? 1 : 0);
        meters.gauge("iiot.ext.state.online", this, s -> s.stateOnline ? 1 : 0);
        meters.gauge("iiot.ext.virtual.edges", byUsername, Map::size);
    }

    @PostConstruct
    void start() throws Exception {
        spoolDir = writableDir(props.spoolDir());
        ingest = new IngestLink(props, mqtt, this::onMessage, this::onIngestConnection);
        ingest.start();
        log.info("ext-adapter for site {} → {} (spool {})", props.site(), props.mqttUrl(), spoolDir);
    }

    /** 스풀 디렉터리를 쓸 수 없으면(볼륨이 없고 uid 1001에 권한이 없을 때) 임시 디렉터리로 물러난다. */
    static Path writableDir(String configured) throws IOException {
        Path dir = Path.of(configured);
        try {
            Files.createDirectories(dir);
            Path probe = Files.createTempFile(dir, ".probe", null);
            Files.delete(probe);
            return dir;
        } catch (IOException | SecurityException e) {
            Path tmp = Files.createTempDirectory("ext-spool");
            log.warn("spool dir {} is not writable ({}), using {} — buffered data will not survive a restart", dir, e.toString(), tmp);
            return tmp;
        }
    }

    // ---- 소스 구성 ----

    /** 콘솔(또는 파일)에서 읽은 소스 목록을 적용한다. 바뀐 것만 손댄다. */
    public synchronized void applySources(List<ExtSource> list) {
        long now = System.currentTimeMillis();
        Map<String, String> bad = new LinkedHashMap<>();
        Map<String, ExtSource> desired = new LinkedHashMap<>();
        Set<String> edgesSeen = new HashSet<>();
        Set<String> namesSeen = new HashSet<>();
        for (ExtSource s : list) {
            String problem = s.problem();
            if (problem == null && !namesSeen.add(s.name())) problem = "duplicate name";
            if (problem == null && s.isEnabled()) {
                if (desired.containsKey(s.username())) problem = "username already used by " + desired.get(s.username()).name();
                else if (!edgesSeen.add(s.virtualEdge())) problem = "virtualEdge already used by another source";
            }
            if (problem != null) {
                bad.put(String.valueOf(s.name()), problem);
                continue;
            }
            if (s.isEnabled()) desired.put(s.username(), s);
        }
        // 꺼지거나 지워진 소스, 가상 엣지가 바뀐 소스: NDEATH (스펙 04 §7)
        for (Runtime rt : List.copyOf(byUsername.values())) {
            ExtSource want = desired.get(rt.source().username());
            if (want == null || !want.virtualEdge().equals(rt.source().virtualEdge()) || !want.name().equals(rt.source().name())) {
                byUsername.remove(rt.source().username());
                rt.link().stop();
                log.info("source {} removed or disabled: virtual edge {} goes offline (NDEATH)", rt.source().name(), rt.source().virtualEdge());
            }
        }
        for (ExtSource s : desired.values()) {
            Runtime rt = byUsername.get(s.username());
            try {
                if (rt == null) {
                    byUsername.put(s.username(), create(s, now));
                    log.info("source {} ({}) → virtual edge {}/{} with {} tags", s.name(), s.username(), s.virtualEdge(), s.device(), s.mappings().size());
                } else if (!rt.source().equals(s)) {
                    rt.core().updateSource(s, now); // 매핑이 바뀌면 다시 BIRTH
                    byUsername.put(s.username(), new Runtime(s, new Mapper(s.mappings()), rt.core(), rt.link(), rt.stats()));
                    log.info("source {} mapping updated ({} tags)", s.name(), s.mappings().size());
                }
            } catch (Exception e) {
                bad.put(s.name(), "cannot start: " + e.getMessage());
                log.warn("source {} cannot start: {}", s.name(), e.toString());
            }
        }
        configured = List.copyOf(list);
        rejected = bad;
        sourcesLoadedAt = now;
        sourcesError = null;
    }

    public void sourcesFailed(String error) {
        sourcesError = error;
    }

    private Runtime create(ExtSource s, long now) throws Exception {
        Stats stats = statsByName.computeIfAbsent(s.name(), Stats::new);
        Spool spool = new Spool(spoolDir, s.virtualEdge(), props.spoolMaxBytes(), props.spoolMaxAgeMs());
        VirtualEdgeLink link = new VirtualEdgeLink(mqtt, props.clientId() + "-" + s.virtualEdge(), stats::error);
        VirtualEdge core = new VirtualEdge(props.group(), s, link, spool, stats);
        Long ts = stateTs;
        if (ts != null) core.onState(stateOnline, ts, now);
        link.start(core);
        return new Runtime(s, new Mapper(s.mappings()), core, link, stats);
    }

    // ---- 수신 (ext-in 단일 스레드) ----

    void onMessage(String topic, byte[] payload) {
        try {
            if (topic.startsWith(ExtTopics.PREFIX)) {
                onExt(topic, payload);
                return;
            }
            var t = Topics.Sparkplug.parse(topic).orElse(null);
            if (t != null && t.type() == MsgType.STATE) {
                StatePayload s = Json.read(payload, StatePayload.class);
                long now = System.currentTimeMillis();
                Long prev = stateTs;
                if (prev != null && s.timestamp() < prev) return;
                if (stateOnline != s.online()) log.info("STATE {} (timestamp {})", s.online() ? "online" : "offline", s.timestamp());
                stateTs = s.timestamp();
                stateOnline = s.online();
                for (Runtime rt : byUsername.values()) rt.core().onState(s.online(), s.timestamp(), now);
            }
        } catch (RuntimeException e) {
            log.warn("failed to handle message on {}: {}", topic, e.toString());
        }
    }

    private void onExt(String topic, byte[] payload) {
        String username = ExtTopics.username(topic);
        Runtime rt = username == null ? null : byUsername.get(username);
        if (rt == null) {
            unknownDropped.increment(); // 모르는 소스이거나 꺼진 소스
            return;
        }
        long now = System.currentTimeMillis();
        rt.stats().received.increment();
        rt.stats().lastMessageTs = now;
        JsonNode root;
        try {
            root = Json.MAPPER.readTree(payload);
        } catch (IOException e) {
            rt.stats().error("invalid JSON on " + topic);
            return;
        }
        if (root == null) {
            rt.stats().error("empty payload on " + topic);
            return;
        }
        Sample s = rt.mapper().map(root, now);
        if (s.values().isEmpty()) {
            rt.stats().error("no mapped path in message on " + topic);
            return;
        }
        rt.core().onSample(s, now);
    }

    private void onIngestConnection(boolean connected) {
        if (connected) return; // retained STATE가 곧 다시 온다
        stateOnline = false;
        stateTs = null;
        for (Runtime rt : byUsername.values()) rt.core().onStateUnknown();
    }

    // ---- 주기 작업 ----

    /** 스풀 재전송: 가상 엣지마다 초당 EXT_REPLAY_PER_SEC건 이하. */
    @Scheduled(fixedDelay = 200)
    void drain() {
        long now = System.currentTimeMillis();
        int budget = Math.max(1, props.replayPerSec() / 5);
        for (Runtime rt : byUsername.values()) rt.core().drain(now, budget);
    }

    @Scheduled(fixedDelayString = "${ext.health-period-ms}", initialDelayString = "${ext.health-period-ms}")
    void health() {
        long now = System.currentTimeMillis();
        for (Runtime rt : byUsername.values()) rt.core().healthTick(now);
    }

    @PreDestroy
    void stop() {
        for (Runtime rt : byUsername.values()) rt.link().stop();
        if (ingest != null) ingest.stop();
    }

    // ---- 상태 ----

    public Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("site", props.site());
        m.put("mqttConnected", ingest != null && ingest.isConnected());
        m.put("stateOnline", stateOnline);
        List<Map<String, Object>> sources = new ArrayList<>();
        Map<String, String> bad = rejected;
        for (ExtSource s : configured) {
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("name", s.name());
            o.put("username", s.username());
            o.put("virtualEdge", s.virtualEdge());
            o.put("deviceId", s.device());
            o.put("enabled", s.isEnabled());
            Stats st = s.name() == null ? null : statsByName.get(s.name());
            o.put("lastMessageTs", st == null || st.lastMessageTs == 0 ? null : st.lastMessageTs);
            o.put("received", st == null ? 0 : (long) st.received.count());
            o.put("published", st == null ? 0 : (long) st.published.count());
            o.put("replayed", st == null ? 0 : (long) st.historical.count());
            o.put("spooled", st == null ? 0 : (long) st.spooled.count());
            o.put("errors", st == null ? 0 : (long) st.errors.count());
            o.put("lastError", st == null ? null : st.lastError);
            Runtime rt = s.username() == null ? null : byUsername.get(s.username());
            if (rt != null && rt.source().name().equals(s.name())) o.putAll(rt.core().status());
            if (s.name() != null && bad.containsKey(s.name())) o.put("rejected", bad.get(s.name()));
            sources.add(o);
        }
        m.put("sources", sources);
        m.put("unknownDropped", (long) unknownDropped.count());
        m.put("sourcesLoadedAt", sourcesLoadedAt == 0 ? null : sourcesLoadedAt);
        m.put("sourcesError", sourcesError);
        m.put("ingestError", ingest == null ? null : ingest.lastError());
        m.put("spoolDir", String.valueOf(spoolDir));
        return m;
    }
}
