package com.myiot.edge.collector;

import com.myiot.contracts.Json;
import com.myiot.contracts.Topics;
import com.myiot.contracts.edgeconfig.EdgeConfig;
import com.myiot.contracts.payload.LocalBirth;
import com.myiot.contracts.payload.LocalConn;
import com.myiot.contracts.payload.LocalTagValue;
import com.myiot.contracts.payload.Quality;
import com.myiot.contracts.payload.TagDef;
import com.myiot.contracts.payload.TagType;
import com.myiot.edge.collector.driver.Driver;
import com.myiot.edge.common.ConnectorFiles;
import com.myiot.edge.common.InternalApi;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntFunction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 장치 1대의 수집 루프 (스펙 03 §5.1). 장치마다 전용 스레드라 한 장치가 느려도 다른 장치에 영향이 없다.
 * 기동·재연결: birth → conn(true). 주기마다 변경된 태그만 raw 1건. 끊기면 conn(false) 뒤 1초–30초 지수 백오프.
 */
public final class DeviceWorker implements Runnable {
    private static final Logger log = LoggerFactory.getLogger(DeviceWorker.class);

    private final EdgeConfig.Device cfg;
    private final BusPublisher bus;
    private final IntFunction<Driver> driverFactory; // 인자: scanIntervalMs
    private final AtomicLong errors;
    private final Map<String, LocalTagValue> last = new HashMap<>();
    private volatile boolean running = true;
    private volatile int scanMs;
    private volatile boolean reconfigure;
    private volatile boolean connected;
    private volatile long lastCollectTs;
    private Boolean lastConn;

    public DeviceWorker(EdgeConfig.Device cfg, BusPublisher bus, IntFunction<Driver> driverFactory, AtomicLong errors) {
        this.cfg = cfg;
        this.bus = bus;
        this.driverFactory = driverFactory;
        this.errors = errors;
        this.scanMs = ConnectorFiles.scanIntervalMs(cfg);
    }

    public String deviceId() {
        return cfg.deviceId();
    }

    public void stop() {
        running = false;
    }

    /** 섀도로 수집 주기를 바꾼다 (스펙 03 §9). 구독형은 다시 연결해 samplingInterval을 새로 건다. */
    public void setScanIntervalMs(int ms) {
        int v = Math.max(100, ms);
        if (v == scanMs) return;
        log.info("{} scan interval {} → {} ms", cfg.deviceId(), scanMs, v);
        scanMs = v;
        reconfigure = true;
    }

    public InternalApi.DeviceStat stat() {
        return new InternalApi.DeviceStat(connected, lastCollectTs, scanMs);
    }

    @Override
    public void run() {
        long backoff = 1000;
        while (running) {
            Driver driver = null;
            try {
                reconfigure = false;
                driver = driverFactory.apply(scanMs);
                driver.connect();
                log.info("{} connected ({})", cfg.deviceId(), cfg.connector());
                publishBirth();
                publishConn(true, null);
                last.clear();
                backoff = 1000;
                loop(driver);
                if (reconfigure) {
                    driver.close();
                    continue;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                errors.incrementAndGet();
                String reason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                log.warn("{} error: {}", cfg.deviceId(), reason);
                publishConn(false, reason);
            } finally {
                if (driver != null) driver.close();
            }
            if (!running) break;
            sleep(backoff);
            backoff = Math.min(backoff * 2, 30_000);
        }
        publishConn(false, "collector stopped");
    }

    private void loop(Driver driver) throws Exception {
        long nextNs = System.nanoTime();
        while (running && !reconfigure) {
            nextNs += scanMs * 1_000_000L;
            long waitMs = (nextNs - System.nanoTime()) / 1_000_000L;
            if (waitMs < -scanMs) nextNs = System.nanoTime(); // 많이 밀렸으면 지난 주기는 건너뛴다
            sleep(waitMs);
            if (!running || reconfigure) return;
            cycle(driver.collect());
        }
    }

    /** 한 주기: 변경된 태그만 모아 raw 1건으로 발행한다. */
    void cycle(List<LocalTagValue> values) {
        List<LocalTagValue> changed = new ArrayList<>();
        for (LocalTagValue v : values) {
            if (Values.changed(last.get(v.tag()), v)) {
                if (v.quality() == Quality.BAD) errors.incrementAndGet();
                changed.add(v);
                last.put(v.tag(), v);
            }
        }
        lastCollectTs = System.currentTimeMillis();
        if (!changed.isEmpty()) bus.publish(Topics.Local.raw(cfg.deviceId()), Json.write(changed), false);
    }

    private void publishBirth() {
        List<TagDef> defs = cfg.tags().stream().map(t -> new TagDef(t.tag(), TagType.of(t.type()), t.engUnit())).toList();
        bus.publish(Topics.Local.birth(cfg.deviceId()), Json.write(new LocalBirth(cfg.deviceId(), cfg.connector(), defs)), true);
    }

    private void publishConn(boolean on, String reason) {
        connected = on;
        if (Objects.equals(lastConn, on)) return;
        lastConn = on;
        bus.publish(Topics.Local.conn(cfg.deviceId()),
                Json.write(new LocalConn(cfg.deviceId(), on, System.currentTimeMillis(), reason)), true);
    }

    private void sleep(long ms) {
        if (ms <= 0) return;
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            running = false;
        }
    }
}
