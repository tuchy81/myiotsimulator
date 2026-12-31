package com.myiot.edge.collector.host;

import com.myiot.contracts.Json;
import com.myiot.contracts.Topics;
import com.myiot.contracts.edgeconfig.EdgeConfig;
import com.myiot.contracts.payload.LocalBirth;
import com.myiot.contracts.payload.LocalConn;
import com.myiot.contracts.payload.LocalTagValue;
import com.myiot.contracts.payload.Quality;
import com.myiot.contracts.payload.TagDef;
import com.myiot.contracts.payload.TagType;
import com.myiot.edge.common.CollectorApi;
import com.myiot.edge.common.ConnectorFiles;
import com.myiot.edge.spi.CollectorDriver;
import com.myiot.edge.spi.DriverException;
import com.myiot.edge.spi.SampleSink;
import com.myiot.edge.spi.TagDescriptor;
import com.myiot.edge.spi.TagSample;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntFunction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 장치 1대의 수집 루프 (스펙 03 §5.1, B05 수집 호스트). 장치마다 전용 스레드라 한 장치가 느려도 다른 장치에 영향이 없다.
 * 기동·재연결: driver.connect() → birth(describe()) → conn(true). 주기마다 변경된 태그만 raw 1건 (변경분 판정은 호스트).
 * 폴링형은 주기마다 poll(), 구독형은 sink로 들어온 값을 주기마다 모아 낸다. 끊기면 conn(false, reason) 뒤 1초–30초 지수 백오프.
 * 호스트가 내려갈 때는 종료 훅이 {@link #stopAndAnnounce}로 conn(false, "collector stopped")를 바로 낸다 (점검 B-03).
 * 드라이버 예외는 무엇이든(LinkageError 포함) 이 장치의 재연결로만 처리하고 호스트를 멈추지 않는다.
 */
public final class DeviceWorker implements Runnable {
    private static final Logger log = LoggerFactory.getLogger(DeviceWorker.class);
    static final long RATE_WINDOW_MS = 10_000;

    private final EdgeConfig.Device cfg;
    private final BusPublisher bus;
    private final IntFunction<CollectorDriver> driverFactory; // 인자: scanIntervalMs
    private final AtomicLong errors;
    private final Map<String, LocalTagValue> last = new HashMap<>();
    private final Deque<long[]> rate = new ArrayDeque<>(); // {ts, 값 수}
    private final AtomicLong deviceErrors = new AtomicLong();
    private Map<String, TagType> types = Map.of();
    private volatile boolean running = true;
    private volatile int scanMs;
    private volatile boolean reconfigure;
    private volatile boolean connected;
    private volatile String reason = "starting";
    private volatile long lastCollectTs;
    private volatile int tagCount;
    private volatile int tagsGood;
    /** conn 발행 순서와 종료 표시를 지킨다 (수집 스레드와 종료 훅이 같이 쓴다). */
    private final Object connLock = new Object();
    private Boolean lastConn;
    private boolean announcedStop;
    static final String STOPPED = "collector stopped";

    public DeviceWorker(EdgeConfig.Device cfg, BusPublisher bus, IntFunction<CollectorDriver> driverFactory, AtomicLong errors) {
        this.cfg = cfg;
        this.bus = bus;
        this.driverFactory = driverFactory;
        this.errors = errors;
        this.scanMs = ConnectorFiles.scanIntervalMs(cfg);
        this.tagCount = cfg.tags() == null ? 0 : cfg.tags().size();
    }

    public String deviceId() {
        return cfg.deviceId();
    }

    public EdgeConfig.Device config() {
        return cfg;
    }

    public void stop() {
        running = false;
    }

    /**
     * 종료 훅에서 부른다 (점검 B-03). 수집 스레드가 연결 대기·주기 대기·백오프에 걸려 있어도 기다리지 않고 바로
     * retained conn(false, "collector stopped")를 낸다. 지금 상태가 무엇이든(이미 끊김이어도) 낸다: 컨테이너가 내려간 뒤
     * conn(true)가 남지 않게 하는 마지막 기회다. 이 뒤로 이 워커는 conn을 더 내지 않는다 (늦게 끝난 connect()의 conn(true) 방지).
     */
    public void stopAndAnnounce(BusPublisher out) {
        running = false;
        synchronized (connLock) {
            announcedStop = true;
            connected = false;
            reason = STOPPED;
            lastConn = false;
            out.publish(Topics.Local.conn(cfg.deviceId()), Json.write(new LocalConn(cfg.deviceId(), false, System.currentTimeMillis(), STOPPED)), true);
        }
    }

    /** 섀도로 수집 주기를 바꾼다 (스펙 03 §9). 드라이버를 새 주기로 다시 만든다. */
    public void setScanIntervalMs(int ms) {
        int v = Math.max(100, ms);
        if (v == scanMs) return;
        log.info("{} scan interval {} → {} ms", cfg.deviceId(), scanMs, v);
        scanMs = v;
        reconfigure = true;
    }

    public int scanIntervalMs() {
        return scanMs;
    }

    public synchronized CollectorApi.Device stat(long now) {
        while (!rate.isEmpty() && now - rate.peekFirst()[0] > RATE_WINDOW_MS) rate.removeFirst();
        long n = rate.stream().mapToLong(r -> r[1]).sum();
        return new CollectorApi.Device(cfg.deviceId(), connected, connected ? null : reason, lastCollectTs > 0 ? lastCollectTs : null,
                tagCount, tagsGood, Math.round(n * 10.0 / (RATE_WINDOW_MS / 1000.0)) / 10.0, deviceErrors.get(), scanMs);
    }

    /** 구독형 드라이버가 값을 넘기는 곳. 끊김 알림은 다음 주기에 재연결로 이어진다. */
    static final class QueueSink implements SampleSink {
        final ConcurrentLinkedQueue<TagSample> queue = new ConcurrentLinkedQueue<>();
        volatile String lost;

        @Override
        public void accept(TagSample s) {
            if (s != null) queue.add(s);
        }

        @Override
        public void disconnected(String r) {
            lost = r == null ? "disconnected" : r;
        }

        List<TagSample> drain() {
            List<TagSample> out = new ArrayList<>();
            TagSample s;
            while ((s = queue.poll()) != null) out.add(s);
            return out;
        }
    }

    @Override
    public void run() {
        long backoff = 1000;
        while (running) {
            CollectorDriver driver = null;
            try {
                reconfigure = false;
                driver = driverFactory.apply(scanMs);
                if (driver == null) throw new DriverException("driver", "factory returned null");
                driver.connect();
                List<TagDescriptor> desc = driver.describe();
                Map<String, TagType> t = new LinkedHashMap<>();
                for (TagDescriptor d : desc) t.put(d.tag(), Values.type(d.type()));
                types = t;
                tagCount = t.size();
                last.clear();
                publishBirth(desc);
                publishConn(true, null);
                log.info("{} connected ({}, {} tags, {})", cfg.deviceId(), cfg.connector(), t.size(), driver.mode());
                backoff = 1000;
                if (driver.mode() == CollectorDriver.Mode.SUBSCRIBE) subscribeLoop(driver);
                else pollLoop(driver);
                if (reconfigure && running) {
                    closeQuietly(driver);
                    driver = null;
                    continue;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                running = false;
            } catch (DriverException e) {
                failed(e.getMessage() != null ? e.getMessage() : String.valueOf(e.reason()), e);
            } catch (Throwable e) { // 드라이버 버그(RuntimeException, LinkageError)도 이 장치만의 오류로 다룬다
                if (e instanceof VirtualMachineError vme && !(e instanceof StackOverflowError)) throw vme;
                failed(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage(), e);
            } finally {
                if (driver != null) closeQuietly(driver);
            }
            if (!running) break;
            sleep(backoff);
            backoff = Math.min(backoff * 2, 30_000);
        }
        publishConn(false, STOPPED);
    }

    private void failed(String why, Throwable e) {
        errors.incrementAndGet();
        deviceErrors.incrementAndGet();
        log.warn("{} error: {}", cfg.deviceId(), why);
        if (log.isDebugEnabled()) log.debug("{} driver error", cfg.deviceId(), e);
        publishConn(false, why);
    }

    private static void closeQuietly(CollectorDriver d) {
        try {
            d.close();
        } catch (Throwable t) {
            log.debug("driver close failed: {}", t.toString());
        }
    }

    private void pollLoop(CollectorDriver driver) throws Exception {
        long nextNs = System.nanoTime();
        while (running && !reconfigure) {
            nextNs += scanMs * 1_000_000L;
            long waitMs = (nextNs - System.nanoTime()) / 1_000_000L;
            if (waitMs < -scanMs) nextNs = System.nanoTime(); // 많이 밀렸으면 지난 주기는 건너뛴다
            sleep(waitMs);
            if (!running || reconfigure) return;
            List<TagSample> s = driver.poll();
            cycle(s == null ? List.of() : s);
        }
    }

    private void subscribeLoop(CollectorDriver driver) throws Exception {
        QueueSink sink = new QueueSink();
        driver.subscribe(sink);
        while (running && !reconfigure) {
            sleep(scanMs);
            List<TagSample> got = sink.drain();
            if (!got.isEmpty() || sink.lost == null) cycle(got);
            if (sink.lost != null) throw new DriverException("disconnected", sink.lost);
        }
    }

    /** 한 주기: 변경된 태그만 모아 raw 1건으로 발행한다. 선언(describe)하지 않은 태그는 버린다. */
    synchronized void cycle(List<TagSample> samples) {
        long now = System.currentTimeMillis();
        List<LocalTagValue> changed = new ArrayList<>();
        for (TagSample s : samples) {
            TagType type = types.get(s.tag());
            if (type == null) {
                log.debug("{}: undeclared tag {} dropped", cfg.deviceId(), s.tag());
                continue;
            }
            LocalTagValue v = Values.of(s.tag(), type, s.ts() > 0 ? s.ts() : now, s.value(), Values.quality(s.quality()));
            if (Values.changed(last.get(v.tag()), v)) {
                if (v.quality() == Quality.BAD) {
                    errors.incrementAndGet();
                    deviceErrors.incrementAndGet();
                }
                changed.add(v);
                last.put(v.tag(), v);
            }
        }
        lastCollectTs = now;
        tagsGood = (int) last.values().stream().filter(v -> v.quality() == Quality.GOOD).count();
        if (!changed.isEmpty()) {
            rate.addLast(new long[] {now, changed.size()});
            bus.publish(Topics.Local.raw(cfg.deviceId()), Json.write(changed), false);
        }
    }

    /** 시험용: 태그 타입 표를 직접 준다. */
    synchronized void declare(List<TagDescriptor> desc) {
        Map<String, TagType> t = new LinkedHashMap<>();
        for (TagDescriptor d : desc) t.put(d.tag(), Values.type(d.type()));
        types = t;
        tagCount = t.size();
    }

    private void publishBirth(List<TagDescriptor> desc) {
        List<TagDef> defs = desc.stream().map(d -> new TagDef(d.tag(), Values.type(d.type()), d.engUnit())).toList();
        bus.publish(Topics.Local.birth(cfg.deviceId()), Json.write(new LocalBirth(cfg.deviceId(), cfg.connector(), defs)), true);
    }

    private void publishConn(boolean on, String why) {
        synchronized (connLock) {
            if (announcedStop) return; // 종료 훅이 이미 conn(false, "collector stopped")를 냈다
            connected = on;
            reason = on ? null : why;
            if (Objects.equals(lastConn, on)) return;
            lastConn = on;
            bus.publish(Topics.Local.conn(cfg.deviceId()), Json.write(new LocalConn(cfg.deviceId(), on, System.currentTimeMillis(), why)), true);
        }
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
