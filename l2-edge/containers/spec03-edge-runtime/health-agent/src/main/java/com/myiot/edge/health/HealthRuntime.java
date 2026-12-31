package com.myiot.edge.health;

import com.fasterxml.jackson.databind.JsonNode;
import com.myiot.contracts.BundleSpec;
import com.myiot.contracts.Json;
import com.myiot.contracts.Topics;
import com.myiot.contracts.edgeconfig.EdgeConfig;
import com.myiot.contracts.payload.EdgeStatus;
import com.myiot.contracts.payload.HostMetrics;
import com.myiot.contracts.payload.LocalConn;
import com.myiot.contracts.payload.LocalSys;
import com.myiot.edge.common.CollectorApi;
import com.myiot.edge.common.ConnectorFiles;
import com.myiot.edge.common.EdgeVersion;
import com.myiot.edge.common.InternalApi;
import com.myiot.edge.common.LocalBus;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.lang.management.ManagementFactory;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.boot.logging.LogLevel;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.stereotype.Component;

/**
 * C05 실행부 (스펙 03 §9). 60초마다 local/v1/sys를 내고, shadow/desired의 허용 항목만 적용해 shadow/reported를 낸다.
 * 5초마다 상태 파일 /run/iiot/status/edge-status.json(계약 EdgeStatus)을 쓴다 (B14 (8), INTERFACES §2).
 * 수집기는 커넥터 파일의 connector 값으로 서비스 collector-{connector}를 알아낸다 (드라이버 팩마다 하나, B05).
 * 수집 서비스가 상태 주기 3회(15초) 연속 /internal/stats에 답하지 않으면 그 드라이버 장치의 conn(false, "collector unreachable")를
 * 대신 낸다 ({@link CollectorWatch}, 점검 B-03).
 */
@Component("ready")
public class HealthRuntime implements HealthIndicator {
    private static final Logger log = LoggerFactory.getLogger(HealthRuntime.class);

    @Value("${health.local-bus.url}") String busUrl;
    @Value("${health.local-bus.user}") String busUser;
    @Value("${health.local-bus.password-file}") String busPasswordFile;
    @Value("${health.host-metrics}") String hostMetricsFile;
    @Value("${health.interval-sec}") int intervalSec;
    @Value("${health.uplink-url}") String uplinkUrl;
    @Value("${health.cmd-url}") String cmdUrl;
    @Value("${health.collector-urls:}") List<String> collectorUrls;
    @Value("${health.collector-url-template}") String collectorUrlTemplate;
    @Value("${health.config-dir}") String configDir;
    @Value("${health.status-file}") String statusFile;
    @Value("${health.status-interval-sec}") int statusIntervalSec;
    @Value("${health.contract-ver}") String contractVer;

    private final MeterRegistry meters;
    private final LoggingSystem logging;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private final ScheduledExecutorService sched = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "health");
        t.setDaemon(true);
        return t;
    });
    private final Map<String, Boolean> conns = new ConcurrentHashMap<>();
    private final Map<String, LocalConn> lastConn = new ConcurrentHashMap<>();
    private final CollectorWatch watch = new CollectorWatch();
    private final AtomicLong published = new AtomicLong();
    private volatile ShadowPolicy.Decision shadow;
    private volatile Map<String, Object> lastSys = Map.of();
    private volatile Long lastSysTs;
    private volatile boolean statusWarned;
    private LocalBus bus;
    private volatile boolean started;

    public HealthRuntime(MeterRegistry meters, LoggingSystem logging) {
        this.meters = meters;
        this.logging = logging;
    }

    @PostConstruct
    void start() {
        FunctionCounter.builder("iiot_health_sys_published_total", published, AtomicLong::get).register(meters);
        bus = new LocalBus(busUrl, busUser, busUser, LocalBus.password(busPasswordFile, ""),
                List.of(Topics.Local.CONN_ALL, Topics.Local.SHADOW_DESIRED), 0, this::onMessage);
        Thread t = new Thread(() -> {
            bus.connect();
            started = true;
        }, "health-start");
        t.setDaemon(true);
        t.start();
        sched.scheduleWithFixedDelay(this::cycle, Math.min(10, intervalSec), intervalSec, TimeUnit.SECONDS);
        sched.scheduleWithFixedDelay(this::statusCycle, 2, Math.max(1, statusIntervalSec), TimeUnit.SECONDS);
    }

    private void onMessage(String topic, byte[] payload) {
        if (Topics.Local.SHADOW_DESIRED.equals(topic)) {
            sched.execute(() -> onDesired(payload));
            return;
        }
        Topics.Local.parse(topic).filter(t -> "conn".equals(t.kind()) && t.deviceId() != null).ifPresent(t -> {
            try {
                LocalConn c = Json.read(payload, LocalConn.class);
                conns.put(t.deviceId(), c.connected());
                lastConn.put(t.deviceId(), c);
            } catch (RuntimeException e) {
                log.warn("invalid conn payload on {}", topic);
            }
        });
    }

    // ---------------------------------------------------------------- 헬스

    private void cycle() {
        try {
            if (!started) return;
            InternalApi.JournalStats journal = get(uplinkUrl, InternalApi.JournalStats.class);
            InternalApi.CmdStats cmd = get(cmdUrl, InternalApi.CmdStats.class);
            List<CollectorApi.Stats> collectors = collectors();
            Map<String, Object> m = SysBuilder.build(readHost(), journal, new LinkedHashMap<>(conns), collectors, cmd, contractVer);
            lastSys = m;
            long now = System.currentTimeMillis();
            bus.publish(Topics.Local.SYS, Json.write(new LocalSys(now, m)), false);
            lastSysTs = now;
            published.incrementAndGet();
            ShadowPolicy.Decision d = shadow;
            if (d != null) apply(d.settings()); // 커넥터가 재기동했을 수 있으므로 주기마다 다시 적용한다 (멱등)
        } catch (RuntimeException e) {
            log.error("health cycle failed", e);
        }
    }

    /** 상태 파일 1회 (5초마다). 쓸 수 없으면(개발 모드에서 마운트가 없을 때) 한 번만 경고한다. */
    void statusCycle() {
        try {
            if (!started) return;
            ShadowPolicy.Decision d = shadow;
            List<CollectorApi.Stats> collectors = watchCollectors();
            EdgeStatus st = EdgeStatusBuilder.build(System.currentTimeMillis(), get(uplinkUrl, JsonNode.class),
                    getPath(uplinkUrl, "/api/uplink/status", JsonNode.class), collectors, get(cmdUrl, JsonNode.class), lastSysTs,
                    d == null ? null : d.version());
            EdgeStatusBuilder.writeAtomic(Path.of(statusFile), Json.write(st));
            statusWarned = false;
        } catch (Exception e) {
            if (!statusWarned) log.warn("cannot write status file {}: {}", statusFile, e.toString());
            statusWarned = true;
        }
    }

    /** 수집 호스트 주소: 커넥터 파일의 connector 값마다 collector-{connector} + 명시 목록(HEALTH_COLLECTOR_URLS). */
    List<String> collectorBases() {
        LinkedHashSet<String> urls = new LinkedHashSet<>();
        for (EdgeConfig.Device dev : ConnectorFiles.load(Path.of(configDir))) urls.add(String.format(collectorUrlTemplate, dev.connector()));
        if (collectorUrls != null) for (String u : collectorUrls) if (u != null && !u.isBlank()) urls.add(u.trim());
        return new ArrayList<>(urls);
    }

    private List<CollectorApi.Stats> collectors() {
        List<CollectorApi.Stats> out = new ArrayList<>();
        for (String u : collectorBases()) {
            CollectorApi.Stats c = get(u, CollectorApi.Stats.class);
            if (c != null) out.add(c);
        }
        return out;
    }

    /**
     * 상태 주기(5초)의 수집기 폴링. 커넥터 설정의 드라이버마다 응답 여부를 {@link CollectorWatch}에 넘기고, 그것이 정한
     * conn 메시지(무응답 3회 → conn(false, "collector unreachable"), 복귀 → 응답의 장치 상태)를 retained로 낸다 (점검 B-03).
     * 명시 목록(HEALTH_COLLECTOR_URLS)의 주소는 어떤 장치를 맡는지 알 수 없어 읽기만 한다.
     */
    private List<CollectorApi.Stats> watchCollectors() {
        Map<String, List<String>> byDriver = new LinkedHashMap<>();
        for (EdgeConfig.Device dev : ConnectorFiles.load(Path.of(configDir))) {
            // 상용 SW가 수집하는 장치(connector: vendor)는 collector-* 서비스가 없다. 대신 내리지 않는다
            if (dev.connector() == null || BundleSpec.VENDOR_CONNECTOR.equals(dev.connector())) continue;
            List<String> ids = byDriver.computeIfAbsent(dev.connector(), k -> new ArrayList<>());
            // 수집 호스트와 같은 기준: 태그가 있는 장치만 수집한다
            if (dev.tags() != null && !dev.tags().isEmpty()) ids.add(dev.deviceId());
        }
        watch.retain(byDriver.keySet());
        List<CollectorApi.Stats> out = new ArrayList<>();
        LinkedHashSet<String> seen = new LinkedHashSet<>();
        boolean busUp = bus != null && bus.isConnected();
        for (Map.Entry<String, List<String>> e : byDriver.entrySet()) {
            String url = String.format(collectorUrlTemplate, e.getKey());
            seen.add(url);
            CollectorApi.Stats c = get(url, CollectorApi.Stats.class);
            if (c != null) out.add(c);
            if (!busUp) continue; // 낼 수 없으면 세지 않는다 (붙은 뒤 3회를 다시 센다)
            for (LocalConn m : watch.observe(e.getKey(), e.getValue(), c, lastConn::get, System.currentTimeMillis())) {
                log.warn("collector-{} {}: publishing conn({}{}) for {}", e.getKey(), c == null ? "unreachable" : "answers again",
                        m.connected(), m.reason() == null ? "" : ", \"" + m.reason() + "\"", m.deviceId());
                bus.publish(Topics.Local.conn(m.deviceId()), Json.write(m), true);
            }
        }
        if (collectorUrls != null) {
            for (String u : collectorUrls) {
                if (u == null || u.isBlank() || !seen.add(u.trim())) continue;
                CollectorApi.Stats c = get(u.trim(), CollectorApi.Stats.class);
                if (c != null) out.add(c);
            }
        }
        return out;
    }

    /** /run/iiot/host-metrics.json (C15가 30초마다 씀). 없으면 컨테이너에서 보이는 CPU·메모리만 채운다 (개발 모드). */
    HostMetrics readHost() {
        Path p = Path.of(hostMetricsFile);
        if (Files.isReadable(p)) {
            try {
                return Json.read(Files.readAllBytes(p), HostMetrics.class);
            } catch (Exception e) {
                log.warn("cannot read {}: {}", p, e.getMessage());
            }
        }
        return null;
    }

    private <T> T get(String base, Class<T> type) {
        return getPath(base, InternalApi.STATS, type);
    }

    private <T> T getPath(String base, String path, Class<T> type) {
        try {
            HttpResponse<byte[]> r = http.send(HttpRequest.newBuilder(URI.create(base + path))
                    .timeout(Duration.ofSeconds(2)).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
            return r.statusCode() == 200 ? Json.read(r.body(), type) : null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception e) {
            return null; // 그 프로파일이 꺼져 있거나 아직 기동 중
        }
    }

    // ---------------------------------------------------------------- 섀도

    private void onDesired(byte[] payload) {
        ShadowPolicy.Decision d = ShadowPolicy.evaluate(payload);
        shadow = d;
        d.rejected().forEach(r -> log.warn("shadow desired '{}' rejected: {}", r.key(), r.reason()));
        apply(d.settings());
        bus.publish(Topics.Local.SHADOW_REPORTED, Json.write(d.reported(System.currentTimeMillis(), EdgeVersion.VERSION)), true);
        log.info("shadow version {} applied: scanIntervalMs={} logLevel={}", d.version(), d.settings().scanIntervalMs(), d.settings().logLevel());
    }

    private void apply(InternalApi.Settings s) {
        if (s.scanIntervalMs() == null && s.logLevel() == null) return;
        if (s.logLevel() != null) logging.setLogLevel("com.myiot", LogLevel.valueOf(s.logLevel()));
        byte[] full = Json.write(s);
        byte[] logOnly = Json.write(new InternalApi.Settings(null, s.logLevel()));
        for (String u : collectorBases()) post(u, full);
        if (s.logLevel() != null) {
            post(uplinkUrl, logOnly);
            post(cmdUrl, logOnly);
        }
    }

    private void post(String base, byte[] body) {
        try {
            http.send(HttpRequest.newBuilder(URI.create(base + InternalApi.SETTINGS)).timeout(Duration.ofSeconds(2))
                    .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofByteArray(body)).build(),
                    HttpResponse.BodyHandlers.discarding());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.debug("settings not applied to {}: {}", base, e.toString());
        }
    }

    @Override
    public Health health() {
        return (started && bus.isConnected() ? Health.up() : Health.down()).withDetail("devices", conns)
                .withDetail("collectorsUnreachable", watch.unreachable()).build();
    }

    public Map<String, Object> lastSys() {
        return lastSys;
    }

    @PreDestroy
    void stop() {
        sched.shutdownNow();
        if (bus != null) bus.close();
    }
}
