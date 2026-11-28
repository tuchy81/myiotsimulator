package com.myiot.edge.collector;

import com.myiot.contracts.Json;
import com.myiot.contracts.Topics;
import com.myiot.contracts.payload.LocalBirth;
import com.myiot.contracts.payload.LocalConn;
import com.myiot.contracts.payload.LocalTagValue;
import com.myiot.contracts.payload.TagDef;
import com.myiot.edge.collector.CollectorConfig.DeviceConfig;
import com.myiot.edge.collector.CollectorConfig.TagConfig;
import com.myiot.edge.collector.driver.ProtocolDriver;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 장치 1대 전용 폴링 루프 (03-edge §4.4). 한 장치의 장애가 다른 장치에 영향을 주지 않는다.
 * 폴링 시각은 주기 경계 + 주기/2 로 맞춘다(시뮬레이터 counter가 초 경계에서 바뀌므로 한 값을 정확히 한 번 읽는다).
 * 간격은 단조 시계로 잰다.
 */
public class DeviceWorker implements Runnable {
    private static final Logger log = LoggerFactory.getLogger(DeviceWorker.class);

    private final DeviceConfig cfg;
    private final LocalBus bus;
    private final Map<String, TagConfig> tagsByName = new HashMap<>();
    private final Map<String, LocalTagValue> last = new HashMap<>();
    private volatile boolean running = true;
    private Boolean lastOnline;

    public DeviceWorker(DeviceConfig cfg, LocalBus bus) {
        this.cfg = cfg;
        this.bus = bus;
        cfg.tags().forEach(t -> tagsByName.put(t.name(), t));
    }

    public void stop() {
        running = false;
    }

    @Override
    public void run() {
        long backoff = 1000;
        while (running) {
            ProtocolDriver driver = ProtocolDriver.forProtocol(cfg.protocol());
            try {
                driver.connect(cfg);
                log.info("{} connected ({} {})", cfg.deviceId(), cfg.protocol(), cfg.endpoint());
                publishConn(true, null);
                publishBirth();
                last.clear();
                backoff = 1000;
                pollLoop(driver);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                log.warn("{} error: {}", cfg.deviceId(), e.toString());
                publishConn(false, e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            } finally {
                driver.close();
            }
            sleep(backoff);
            backoff = Math.min(backoff * 2, 30_000);
        }
    }

    private void pollLoop(ProtocolDriver driver) throws Exception {
        int period = cfg.periodMs();
        // 첫 폴링은 벽시계 주기 경계 + 주기/2, 이후는 단조 시계로 고정 간격(호스트 시계가 뛰어도 간격 유지)
        long wall = System.currentTimeMillis();
        long firstDelayMs = (wall / period + 1) * period + period / 2 - wall;
        long periodNs = period * 1_000_000L;
        long nextNs = System.nanoTime() + firstDelayMs * 1_000_000L;
        while (running) {
            long nowNs = System.nanoTime();
            while (nextNs <= nowNs) nextNs += periodNs; // 읽기가 늦어지면 지난 주기는 건너뛴다
            sleep((nextNs - nowNs) / 1_000_000L);
            nextNs += periodNs;
            List<LocalTagValue> values = driver.read(cfg.tags());
            List<LocalTagValue> changed = new ArrayList<>();
            for (LocalTagValue v : values) {
                if (isChange(last.get(v.tag()), v, tagsByName.get(v.tag()).deadband())) {
                    changed.add(v);
                    last.put(v.tag(), v);
                }
            }
            if (!changed.isEmpty()) bus.publish(Topics.Local.raw(cfg.deviceId()), Json.write(changed), 0, false);
        }
    }

    static boolean isChange(LocalTagValue prev, LocalTagValue cur, Double deadband) {
        if (prev == null || prev.quality() != cur.quality()) return true;
        if (prev.value() == null || cur.value() == null) return !Objects.equals(prev.value(), cur.value());
        if (deadband != null && deadband > 0 && prev.value() instanceof Number a && cur.value() instanceof Number b) {
            return Math.abs(a.doubleValue() - b.doubleValue()) >= deadband;
        }
        return !Objects.equals(prev.value(), cur.value());
    }

    private void publishBirth() {
        List<TagDef> defs = cfg.tags().stream().map(t -> new TagDef(t.name(), t.birthType(), t.unit())).toList();
        bus.publish(Topics.Local.birth(cfg.deviceId()),
                Json.write(new LocalBirth(cfg.deviceId(), cfg.protocol(), System.currentTimeMillis(), defs)), 1, true);
    }

    private void publishConn(boolean online, String error) {
        if (Objects.equals(lastOnline, online)) return;
        lastOnline = online;
        bus.publish(Topics.Local.conn(cfg.deviceId()), Json.write(new LocalConn(online, System.currentTimeMillis(), error)), 1, true);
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
