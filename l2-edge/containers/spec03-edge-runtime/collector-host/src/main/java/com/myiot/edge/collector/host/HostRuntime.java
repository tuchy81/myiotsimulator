package com.myiot.edge.collector.host;

import com.myiot.contracts.Topics;
import com.myiot.contracts.driver.DriverManifest;
import com.myiot.contracts.driver.DriverManifestValidator;
import com.myiot.contracts.edgeconfig.EdgeConfig;
import com.myiot.edge.common.CollectorApi;
import com.myiot.edge.common.ConnectorFiles;
import com.myiot.edge.common.InternalApi;
import com.myiot.edge.common.LocalBus;
import com.myiot.edge.common.driver.DeviceContext;
import com.myiot.edge.common.driver.DriverLoader;
import com.myiot.edge.common.driver.WriteRoute;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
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
 * {@code COLLECTOR_ALLOW_WRITE=true}이고 팩이 write를 선언했으면 명령 영역이 있는 쓰기 대행 장치의 cmd/write를 받아 드라이버로 넘긴다.
 * driver.yaml 검사(이름, spiVersion, minHostVer, native, 자원 상한)에 실패하면 기동하지 않는다 (C15 헬스 게이트가 직전 버전으로 되돌린다).
 */
@Component("ready")
public class HostRuntime implements HealthIndicator {
    private static final Logger log = LoggerFactory.getLogger(HostRuntime.class);

    @Value("${collector.driver}") String driver;
    @Value("${collector.driver-dir}") String driverDir;
    @Value("${collector.config-dir}") String configDir;
    @Value("${collector.allow-write}") boolean allowWriteEnv;
    @Value("${collector.work-dir}") String workDir;
    @Value("${collector.local-bus.url}") String busUrl;
    @Value("${collector.local-bus.user}") String busUser;
    @Value("${collector.local-bus.password-file}") String busPasswordFile;

    private final MeterRegistry meters;
    private final AtomicLong errors = new AtomicLong();
    private final List<DeviceWorker> workers = new ArrayList<>();
    private final Map<String, ExecutorService> writeExec = new ConcurrentHashMap<>();
    private final ScheduledExecutorService sched;
    private DriverManifest manifest;
    private DriverLoader.Loaded loaded;
    private WriteProxy proxy;
    private boolean allowWrite;
    private LocalBus bus;
    private volatile boolean started;

    public HostRuntime(MeterRegistry meters) {
        this.meters = meters;
        this.sched = Executors.newScheduledThreadPool(2, daemon("collector-sched", null));
    }

    private static ThreadFactory daemon(String name, ClassLoader tccl) {
        AtomicLong n = new AtomicLong();
        return r -> {
            Thread t = new Thread(r, name + "-" + n.incrementAndGet());
            t.setDaemon(true);
            if (tccl != null) t.setContextClassLoader(tccl);
            return t;
        };
    }

    @PostConstruct
    void start() throws Exception {
        if (driver == null || !driver.matches(com.myiot.contracts.BundleSpec.DRIVER_NAME_REGEX)) {
            throw new IllegalStateException("COLLECTOR_DRIVER invalid: " + driver);
        }
        Path dir = Path.of(driverDir);
        manifest = DriverManifestValidator.parse(Files.readString(dir.resolve("driver.yaml")));
        List<String> errs = DriverManifestValidator.validate(manifest, driver, HostVersion.VERSION);
        if (!errs.isEmpty()) throw new IllegalStateException("driver.yaml rejected: " + errs);
        loaded = DriverLoader.load(dir, driver);
        if (!HostVersion.SPI_VERSION.equals(loaded.factory().spiVersion())) {
            throw new IllegalStateException("driver spiVersion " + loaded.factory().spiVersion() + " != " + HostVersion.SPI_VERSION);
        }
        allowWrite = allowWriteEnv && manifest.canWrite();
        if (allowWriteEnv && !manifest.canWrite()) log.warn("COLLECTOR_ALLOW_WRITE=true but driver {} does not declare write: ignored", driver);

        List<EdgeConfig.Device> devices = ConnectorFiles.load(Path.of(configDir)).stream()
                .filter(d -> driver.equals(d.connector()) && d.tags() != null && !d.tags().isEmpty()).toList();
        if (devices.isEmpty()) log.warn("no {} devices in {}", driver, configDir);
        Set<String> writeDevices = new LinkedHashSet<>();
        if (allowWrite) for (EdgeConfig.Device d : devices) if (WriteRoute.viaDriver(d)) writeDevices.add(d.deviceId());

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
        Map<String, DeviceWorker> byId = new LinkedHashMap<>();
        workers.forEach(w -> byId.put(w.deviceId(), w));
        proxy = new WriteProxy(writeDevices, id -> byId.containsKey(id) ? byId.get(id).currentDriver() : null,
                (t, p, r) -> bus.publish(t, p, r), System::currentTimeMillis);

        List<String> filters = new ArrayList<>();
        for (String id : writeDevices) filters.add(Topics.Local.cmdWrite(id));
        if (!writeDevices.isEmpty()) filters.add(Topics.Local.CMD_ALIVE);
        // 클라이언트 ID는 드라이버마다 다르게 (개발 모드에서 c01 계정을 여럿이 같이 쓸 때도 겹치지 않게)
        bus = new LocalBus(busUrl, "collector-" + driver, busUser, LocalBus.password(busPasswordFile, ""), filters, 0, this::onMessage);

        Thread t = new Thread(() -> {
            bus.connect();
            for (DeviceWorker w : workers) {
                Thread wt = new Thread(w, "device-" + w.deviceId());
                wt.setDaemon(true);
                wt.setContextClassLoader(dl);
                wt.start();
            }
            for (String id : writeDevices) sched.scheduleWithFixedDelay(() -> exec(id).execute(() -> proxy.heartbeat(id)), 1, 1, TimeUnit.SECONDS);
            started = true;
            log.info("collector-host {} started: driver={}@{} devices={} writeProxy={} (allowWrite={})", HostVersion.VERSION, driver,
                    manifest.version(), devices.size(), writeDevices, allowWrite);
        }, "collector-start");
        t.setDaemon(true);
        t.start();
    }

    private ExecutorService exec(String deviceId) {
        return writeExec.computeIfAbsent(deviceId, k -> Executors.newSingleThreadExecutor(daemon("write-" + k, loaded.loader())));
    }

    private void onMessage(String topic, byte[] payload) {
        if (Topics.Local.CMD_ALIVE.equals(topic)) {
            proxy.onAlive(payload);
            return;
        }
        String dev = proxy.writeDevice(topic);
        if (dev != null) exec(dev).execute(() -> proxy.onWrite(dev, payload)); // 장치별 직렬 실행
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
        for (DeviceWorker w : List.copyOf(workers)) devs.add(w.stat(proxy != null && proxy.devices().contains(w.deviceId()), now));
        return new CollectorApi.Stats("collector-" + driver, driver, manifest == null ? null : manifest.version(), HostVersion.VERSION,
                allowWrite, errors.get(), devs);
    }

    /** 섀도 항목 적용: 장치별 수집 주기 (스펙 03 §9). */
    public void apply(InternalApi.Settings s) {
        if (s.scanIntervalMs() == null) return;
        for (DeviceWorker w : workers) {
            Integer ms = s.scanIntervalMs().get(w.deviceId());
            if (ms != null) w.setScanIntervalMs(ms);
        }
    }

    @PreDestroy
    void stop() {
        workers.forEach(DeviceWorker::stop);
        sched.shutdownNow();
        writeExec.values().forEach(ExecutorService::shutdownNow);
        try {
            Thread.sleep(500); // conn(false) 발행과 드라이버 close() 여유
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (bus != null) bus.close();
    }
}
