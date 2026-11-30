package com.myiot.edge.collector;

import com.myiot.contracts.edgeconfig.EdgeConfig;
import com.myiot.edge.collector.driver.ModbusDriver;
import com.myiot.edge.collector.driver.OpcUaDriver;
import com.myiot.edge.common.ConnectorFiles;
import com.myiot.edge.common.EdgeVersion;
import com.myiot.edge.common.InternalApi;
import com.myiot.edge.common.LocalBus;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.stereotype.Component;

/**
 * C01 실행부 (스펙 03 §5.1). 커넥터 설정 디렉터리에서 자기 드라이버의 장치만 골라 장치마다 수집 루프를 띄운다.
 * 이미지 하나에 드라이버 셋이 들어 있고 COLLECTOR_DRIVER로 하나를 고른다.
 */
@Component("ready")
public class CollectorRuntime implements HealthIndicator {
    private static final Logger log = LoggerFactory.getLogger(CollectorRuntime.class);

    @Value("${collector.driver}") String driver;
    @Value("${collector.config-dir}") String configDir;
    @Value("${collector.local-bus.url}") String busUrl;
    @Value("${collector.local-bus.user}") String busUser;
    @Value("${collector.local-bus.password-file}") String busPasswordFile;
    @Value("${collector.lora.miss-factor}") int loraMissFactor;

    private final MeterRegistry meters;
    private final AtomicLong errors = new AtomicLong();
    private final List<DeviceWorker> workers = new ArrayList<>();
    private final List<LoraSubscriber> loraSubs = new ArrayList<>();
    private final ScheduledExecutorService sched = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "collector-sched");
        t.setDaemon(true);
        return t;
    });
    private LoraHub lora;
    private LocalBus bus;
    private volatile boolean started;

    public CollectorRuntime(MeterRegistry meters) {
        this.meters = meters;
    }

    @PostConstruct
    void start() {
        if (!Set.of("opcua", "modbus", "lora").contains(driver)) {
            throw new IllegalStateException("COLLECTOR_DRIVER must be opcua, modbus or lora: " + driver);
        }
        List<EdgeConfig.Device> devices = ConnectorFiles.load(Path.of(configDir)).stream()
                .filter(d -> driver.equals(d.connector()) && d.tags() != null && !d.tags().isEmpty()).toList();
        if (devices.isEmpty()) log.warn("no {} devices in {}", driver, configDir);
        FunctionCounter.builder("iiot_collector_errors_total", errors, AtomicLong::get).register(meters);
        Gauge.builder("iiot_collector_devices", this, r -> r.stats().devices().size()).register(meters);
        Gauge.builder("iiot_collector_devices_connected", this,
                r -> r.stats().devices().values().stream().filter(InternalApi.DeviceStat::connected).count()).register(meters);

        bus = new LocalBus(busUrl, busUser + "-" + driver, busUser, LocalBus.password(busPasswordFile, ""), List.of(), 0, null);
        Thread t = new Thread(() -> {
            bus.connect();
            BusPublisher pub = bus::publish;
            if (driver.equals("lora")) {
                startLora(devices, pub);
            } else {
                for (EdgeConfig.Device d : devices) {
                    DeviceWorker w = new DeviceWorker(d, pub,
                            scanMs -> driver.equals("opcua") ? new OpcUaDriver(d, scanMs) : new ModbusDriver(d), errors);
                    workers.add(w);
                    Thread wt = new Thread(w, "device-" + d.deviceId());
                    wt.setDaemon(true);
                    wt.start();
                }
            }
            started = true;
            log.info("collector started: driver={} devices={} tags={}", driver, devices.size(),
                    devices.stream().mapToInt(d -> d.tags().size()).sum());
        }, "collector-start");
        t.setDaemon(true);
        t.start();
    }

    private void startLora(List<EdgeConfig.Device> devices, BusPublisher pub) {
        lora = new LoraHub(devices, pub, loraMissFactor, errors, System.currentTimeMillis());
        lora.start(System.currentTimeMillis());
        Map<String, Set<String>> filtersByBroker = new LinkedHashMap<>();
        for (EdgeConfig.Device d : devices) {
            if (d.brokerUrl() == null || d.topicFilter() == null) {
                log.warn("{}: brokerUrl and topicFilter required", d.deviceId());
                continue;
            }
            filtersByBroker.computeIfAbsent(d.brokerUrl(), k -> new LinkedHashSet<>()).add(d.topicFilter());
        }
        filtersByBroker.forEach((url, filters) -> loraSubs.add(new LoraSubscriber(url, filters, lora)));
        sched.scheduleWithFixedDelay(() -> lora.watchdog(System.currentTimeMillis()), 5, 5, TimeUnit.SECONDS);
    }

    @Override
    public Health health() {
        boolean ok = started && bus.isConnected();
        return (ok ? Health.up() : Health.down()).withDetail("driver", driver).withDetail("devices", stats().devices().size()).build();
    }

    public InternalApi.CollectorStats stats() {
        Map<String, InternalApi.DeviceStat> m = new LinkedHashMap<>();
        if (lora != null) m.putAll(lora.stats());
        for (DeviceWorker w : List.copyOf(workers)) m.put(w.deviceId(), w.stat());
        return new InternalApi.CollectorStats(driver, EdgeVersion.VERSION, errors.get(), m);
    }

    /** 섀도 항목 적용: 장치별 수집 주기 (스펙 03 §9). LoRa는 센서가 주기를 정하므로 해당 없다. */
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
        loraSubs.forEach(LoraSubscriber::close);
        sched.shutdownNow();
        try {
            Thread.sleep(300); // conn(false) 발행 여유
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (bus != null) bus.close();
    }
}
