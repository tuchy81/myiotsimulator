package com.myiot.edge.health;

import com.myiot.contracts.Json;
import com.myiot.contracts.Topics;
import com.myiot.contracts.payload.HostMetrics;
import com.myiot.contracts.payload.LocalConn;
import com.myiot.contracts.payload.LocalSys;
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
    @Value("${health.collector-urls}") List<String> collectorUrls;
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
    private final AtomicLong published = new AtomicLong();
    private volatile ShadowPolicy.Decision shadow;
    private volatile Map<String, Object> lastSys = Map.of();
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
    }

    private void onMessage(String topic, byte[] payload) {
        if (Topics.Local.SHADOW_DESIRED.equals(topic)) {
            sched.execute(() -> onDesired(payload));
            return;
        }
        Topics.Local.parse(topic).filter(t -> "conn".equals(t.kind()) && t.deviceId() != null).ifPresent(t -> {
            try {
                conns.put(t.deviceId(), Json.read(payload, LocalConn.class).connected());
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
            List<InternalApi.CollectorStats> collectors = new ArrayList<>();
            for (String u : collectorUrls) {
                InternalApi.CollectorStats c = get(u, InternalApi.CollectorStats.class);
                if (c != null) collectors.add(c);
            }
            Map<String, Object> m = SysBuilder.build(readHost(), journal, new LinkedHashMap<>(conns), collectors, cmd, contractVer);
            lastSys = m;
            bus.publish(Topics.Local.SYS, Json.write(new LocalSys(System.currentTimeMillis(), m)), false);
            published.incrementAndGet();
            ShadowPolicy.Decision d = shadow;
            if (d != null) apply(d.settings()); // 커넥터가 재기동했을 수 있으므로 주기마다 다시 적용한다 (멱등)
        } catch (RuntimeException e) {
            log.error("health cycle failed", e);
        }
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
        try {
            HttpResponse<byte[]> r = http.send(HttpRequest.newBuilder(URI.create(base + InternalApi.STATS))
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
        for (String u : collectorUrls) post(u, full);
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
        return (started && bus.isConnected() ? Health.up() : Health.down()).withDetail("devices", conns).build();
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
