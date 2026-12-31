package com.myiot.edge.collector.host;

import com.myiot.contracts.driver.DriverManifest;
import com.myiot.contracts.driver.DriverManifestValidator;
import com.myiot.contracts.edgeconfig.EdgeConfig;
import com.myiot.edge.common.CollectorApi;
import com.myiot.edge.common.ConnectorFiles;
import com.myiot.edge.common.InternalApi;
import com.myiot.edge.common.LocalBus;
import com.myiot.edge.common.driver.DeviceContext;
import com.myiot.edge.common.driver.DriverLoader;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.stereotype.Component;

/**
 * 수집 호스트 실행부 (B05, INTERFACES §1.4). 드라이버 팩 하나({@code COLLECTOR_DRIVER_DIR})를 검사하고 격리 클래스 로더로 올린 뒤,
 * 커넥터 파일 중 {@code connector == COLLECTOR_DRIVER}인 장치마다 수집 루프를 띄운다.
 * 3.0.0 (B16-4·5, INTERFACES-v2.3 §5): 읽기 전용. 로컬 버스에는 raw·birth·conn만 발행하고 아무것도 구독하지 않는다 (쓰기 대행 없음).
 * driver.yaml 검사(apiVersion iiot/v2, 이름, spiVersion "2", minHostVer, native, 자원 상한)에 실패하거나
 * 팩토리의 spiVersion이 "2"가 아니면 기동하지 않는다 (C15 헬스 게이트가 직전 버전으로 되돌린다).
 */
@Component("ready")
public class HostRuntime implements HealthIndicator {
    private static final Logger log = LoggerFactory.getLogger(HostRuntime.class);

    @Value("${collector.driver}") String driver;
    @Value("${collector.driver-dir}") String driverDir;
    @Value("${collector.config-dir}") String configDir;
    @Value("${collector.work-dir}") String workDir;
    @Value("${collector.local-bus.url}") String busUrl;
    @Value("${collector.local-bus.user}") String busUser;
    @Value("${collector.local-bus.password-file}") String busPasswordFile;

    private final MeterRegistry meters;
    private final AtomicLong errors = new AtomicLong();
    private final List<DeviceWorker> workers = new ArrayList<>();
    private DriverManifest manifest;
    private DriverLoader.Loaded loaded;
    private LocalBus bus;
    private volatile boolean started;

    public HostRuntime(MeterRegistry meters) {
        this.meters = meters;
    }

    @PostConstruct
    void start() throws Exception {
        if (driver == null || !driver.matches(com.myiot.contracts.BundleSpec.DRIVER_NAME_REGEX)) {
            throw new IllegalStateException("COLLECTOR_DRIVER invalid: " + driver);
        }
        Path dir = Path.of(driverDir);
        manifest = checkManifest(Files.readString(dir.resolve("driver.yaml")), driver);
        loaded = DriverLoader.load(dir, driver);
        try {
            checkSpi(loaded.factory().spiVersion());
        } catch (IllegalStateException e) {
            loaded.close();
            throw e;
        }

        List<EdgeConfig.Device> devices = ConnectorFiles.load(Path.of(configDir)).stream()
                .filter(d -> driver.equals(d.connector()) && d.tags() != null && !d.tags().isEmpty()).toList();
        if (devices.isEmpty()) log.warn("no {} devices in {}", driver, configDir);

        FunctionCounter.builder("iiot_collector_errors_total", errors, AtomicLong::get).register(meters);
        Gauge.builder("iiot_collector_devices", workers, List::size).register(meters);
        Gauge.builder("iiot_collector_devices_connected", this,
                r -> r.stats().devices().stream().filter(CollectorApi.Device::connected).count()).register(meters);

        Path work = Path.of(workDir);
        ClassLoader dl = loaded.loader();
        for (EdgeConfig.Device d : devices) {
            DeviceWorker[] self = new DeviceWorker[1];
            self[0] = new DeviceWorker(d, (t, p, r) -> bus.publish(t, p, r), scanMs -> {
                Thread.currentThread().setContextClassLoader(dl);
                return loaded.factory().create(DeviceContext.of(d, scanMs, work));
            }, errors);
            workers.add(self[0]);
        }
        // 발행만 한다 (구독 없음). 계정은 드라이버마다 c01-{name} (번들 3.1.0: 공용 c01 없음), 클라이언트 ID도 드라이버마다 다르다
        bus = new LocalBus(busUrl, "collector-" + driver, busUser, LocalBus.password(busPasswordFile, ""), List.of(), 0, (tp, pl) -> { });

        Thread t = new Thread(() -> {
            bus.connect();
            for (DeviceWorker w : workers) {
                Thread wt = new Thread(w, "device-" + w.deviceId());
                wt.setDaemon(true);
                wt.setContextClassLoader(dl);
                wt.start();
            }
            started = true;
            log.info("collector-host {} started: driver={}@{} (spi {}) devices={}", HostVersion.VERSION, driver,
                    manifest.version(), HostVersion.SPI_VERSION, devices.size());
        }, "collector-start");
        t.setDaemon(true);
        t.start();
    }

    /** driver.yaml 검사 (계약 2.0 DriverManifestValidator, 번들이 고정한 호스트 버전 기준). 실패하면 IllegalStateException. */
    static DriverManifest checkManifest(String yaml, String name) {
        DriverManifest m;
        try {
            m = DriverManifestValidator.parse(yaml);
        } catch (RuntimeException e) {
            throw new IllegalStateException("driver.yaml unreadable: " + e.getMessage(), e);
        }
        List<String> errs = DriverManifestValidator.validate(m, name, HostVersion.VERSION);
        if (!errs.isEmpty()) throw new IllegalStateException("driver.yaml rejected: " + errs);
        return m;
    }

    /** 팩토리의 spiVersion은 "2"여야 한다 (B16-5: SPI 1 팩 거부). */
    static void checkSpi(String spiVersion) {
        if (!HostVersion.SPI_VERSION.equals(spiVersion)) {
            throw new IllegalStateException("driver spiVersion " + spiVersion + " not supported by collector-host "
                    + HostVersion.VERSION + " (want " + HostVersion.SPI_VERSION + ")");
        }
    }

    @Override
    public Health health() {
        boolean ok = started && bus != null && bus.isConnected();
        return (ok ? Health.up() : Health.down()).withDetail("driver", driver)
                .withDetail("driverVer", manifest == null ? null : manifest.version())
                .withDetail("devices", workers.size()).build();
    }

    public CollectorApi.Stats stats() {
        long now = System.currentTimeMillis();
        List<CollectorApi.Device> devs = new ArrayList<>();
        for (DeviceWorker w : List.copyOf(workers)) devs.add(w.stat(now));
        return new CollectorApi.Stats("collector-" + driver, driver, manifest == null ? null : manifest.version(), HostVersion.VERSION,
                errors.get(), devs);
    }

    /** 섀도 항목 적용: 장치별 수집 주기 (스펙 03 §9). */
    public void apply(InternalApi.Settings s) {
        if (s.scanIntervalMs() == null) return;
        for (DeviceWorker w : workers) {
            Integer ms = s.scanIntervalMs().get(w.deviceId());
            if (ms != null) w.setScanIntervalMs(ms);
        }
    }

    /**
     * 종료 훅 (SIGTERM → Spring 종료). 모든 장치의 retained conn(false, "collector stopped")를 내고 브로커가 받을 때까지(최대 3초)
     * 기다린 뒤 버스를 닫는다 (점검 B-03: 계정 하나에 Will은 하나뿐이라 장치별 Will을 쓸 수 없다). 수집 스레드가 대기 중이어도 기다리지 않는다.
     * SIGKILL·OOM처럼 훅이 돌지 못한 경우는 C05가 /internal/stats 무응답 3회로 대신 낸다.
     */
    @PreDestroy
    void stop() {
        if (bus != null) {
            int n = announceStopped(workers, (t, p, r) -> bus.publish(t, p, r), 3000);
            log.info("collector-host stopping: conn(false, \"{}\") published for {}/{} devices", DeviceWorker.STOPPED, n, workers.size());
        } else {
            workers.forEach(DeviceWorker::stop);
        }
        try {
            Thread.sleep(300); // 드라이버 close() 여유
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (bus != null) bus.close();
    }

    /** 버스 발행 (완료를 기다릴 수 있게 future를 돌려준다). */
    @FunctionalInterface
    interface AsyncPublisher {
        CompletableFuture<?> publish(String topic, byte[] payload, boolean retain);
    }

    /** 모든 워커를 멈추고 conn(false, "collector stopped")를 낸다. waitMs 안에 브로커가 받은(발행이 끝난) 장치 수를 돌려준다. */
    static int announceStopped(List<DeviceWorker> workers, AsyncPublisher bus, long waitMs) {
        List<CompletableFuture<?>> sent = new ArrayList<>();
        for (DeviceWorker w : workers) {
            w.stopAndAnnounce((t, p, r) -> {
                try {
                    sent.add(bus.publish(t, p, r));
                } catch (RuntimeException e) {
                    sent.add(CompletableFuture.failedFuture(e));
                }
            });
        }
        try {
            CompletableFuture.allOf(sent.toArray(CompletableFuture[]::new)).get(waitMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            // 버스가 끊겼거나 늦다: 보낸 만큼만 센다. 나머지는 C05가 대신 낸다
        }
        return (int) sent.stream().filter(f -> f.isDone() && !f.isCompletedExceptionally()).count();
    }
}
