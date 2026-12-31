package com.myiot.edge.driver.lora;

import com.myiot.edge.spi.SampleSink;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;
import java.util.function.Consumer;

/**
 * LoRa 센서 공용 처리 (스펙 03 §5.2, B05로 팩 분리). LNS 브로커 접속은 brokerUrl마다 하나를 센서들이 같이 쓴다.
 * devEUI(대문자)가 device_id이고, 등록(attach)된 devEUI만 받는다. 기대 주기 × missFactor 동안 수신이 없으면 그 센서의
 * sink.disconnected()를 부른다 (호스트가 conn(false)를 내고 다시 연결을 시도한다).
 * 무수신으로 끊긴 센서의 재연결은 다음 uplink가 올 때까지 connect()에서 기다리므로, 그동안 브로커 접속을 바로 닫지 않고
 * {@link #LINGER_MS} 동안 남겨 둔다 (호스트 백오프 최대 30초 사이에 온 uplink도 놓치지 않게).
 */
final class LoraHub {
    static final long LINGER_MS = 45_000;
    static final long WATCHDOG_MS = 5_000;

    interface Broker extends AutoCloseable {
        void addFilter(String filter);

        boolean connected();

        @Override
        void close();
    }

    static final class Sensor {
        final String eui;
        volatile long lastSeen;
        volatile boolean silent;
        volatile LoraUplink pending;
        volatile Consumer<LoraUplink> sink;
        volatile SampleSink disconnectSink;
        volatile long limitMs;
        String brokerUrl;

        Sensor(String eui, long now) {
            this.eui = eui;
            this.lastSeen = now;
        }
    }

    private static final class BrokerRef {
        final Broker broker;
        int refs;
        ScheduledFuture<?> lingerClose;

        BrokerRef(Broker broker) {
            this.broker = broker;
        }
    }

    private final BiFunction<String, Consumer<byte[]>, Broker> brokerFactory;
    private final Map<String, Sensor> sensors = new HashMap<>();
    private final Map<String, BrokerRef> brokers = new HashMap<>();
    final AtomicLong errors = new AtomicLong();
    final AtomicLong unregistered = new AtomicLong();
    private ScheduledExecutorService sched;
    private int attached;

    LoraHub(BiFunction<String, Consumer<byte[]>, Broker> brokerFactory) {
        this.brokerFactory = brokerFactory;
    }

    /** 센서를 등록하고 그 brokerUrl의 접속을 (없으면) 연다. 센서 상태(마지막 수신, 무수신 여부)는 다시 붙어도 이어진다. */
    synchronized Sensor attach(String eui, String brokerUrl, String topicFilter, long limitMs, long now) {
        Sensor s = sensors.computeIfAbsent(eui, k -> new Sensor(k, now));
        s.limitMs = limitMs;
        s.brokerUrl = brokerUrl;
        BrokerRef b = brokers.get(brokerUrl);
        if (b == null) {
            b = new BrokerRef(brokerFactory.apply(brokerUrl, p -> onUplink(p, System.currentTimeMillis())));
            brokers.put(brokerUrl, b);
        }
        if (b.lingerClose != null) {
            b.lingerClose.cancel(false);
            b.lingerClose = null;
        }
        b.refs++;
        b.broker.addFilter(topicFilter);
        attached++;
        if (sched == null) {
            sched = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "lora-hub");
                t.setDaemon(true);
                return t;
            });
            sched.scheduleWithFixedDelay(() -> watchdog(System.currentTimeMillis()), WATCHDOG_MS, WATCHDOG_MS, TimeUnit.MILLISECONDS);
        }
        return s;
    }

    synchronized boolean brokerConnected(String brokerUrl) {
        BrokerRef b = brokers.get(brokerUrl);
        return b != null && b.broker.connected();
    }

    /** 센서를 내린다. linger면 마지막 센서여도 브로커 접속을 잠시 남긴다. */
    synchronized void detach(Sensor s, boolean linger) {
        s.sink = null;
        s.disconnectSink = null;
        attached = Math.max(0, attached - 1);
        BrokerRef b = brokers.get(s.brokerUrl);
        if (b != null && --b.refs <= 0) {
            b.refs = 0;
            if (linger && sched != null) {
                BrokerRef ref = b;
                String url = s.brokerUrl;
                b.lingerClose = sched.schedule(() -> closeIfUnused(url, ref), LINGER_MS, TimeUnit.MILLISECONDS);
            } else {
                brokers.remove(s.brokerUrl);
                b.broker.close();
            }
        }
        stopIfIdle();
    }

    private synchronized void closeIfUnused(String url, BrokerRef b) {
        if (b.refs == 0 && brokers.get(url) == b) {
            brokers.remove(url);
            b.broker.close();
        }
        stopIfIdle();
    }

    private void stopIfIdle() {
        if (attached == 0 && brokers.isEmpty() && sched != null) {
            sched.shutdownNow();
            sched = null;
        }
    }

    void onUplink(byte[] payload, long nowMs) {
        LoraUplink u;
        try {
            u = LoraUplink.parse(payload, nowMs);
        } catch (RuntimeException e) {
            errors.incrementAndGet();
            return;
        }
        Sensor s;
        synchronized (this) {
            s = sensors.get(u.devEui());
        }
        if (s == null) {
            unregistered.incrementAndGet(); // 등록되지 않은 devEUI는 받지 않는다
            return;
        }
        s.lastSeen = nowMs;
        s.silent = false;
        Consumer<LoraUplink> k = s.sink;
        if (k != null) k.accept(u);
        else s.pending = u;
        synchronized (this) {
            notifyAll(); // 무수신 센서의 connect() 대기를 깨운다
        }
    }

    /** 기대 주기 × N 동안 수신이 없는 (연결된) 센서를 끊김으로 알린다. 한 번만 알린다. */
    void watchdog(long nowMs) {
        for (Sensor s : snapshot()) {
            SampleSink d = s.disconnectSink;
            if (d != null && !s.silent && nowMs - s.lastSeen > s.limitMs) {
                s.silent = true;
                d.disconnected("no uplink for " + (nowMs - s.lastSeen) / 1000 + "s");
            }
        }
    }

    private synchronized java.util.List<Sensor> snapshot() {
        return java.util.List.copyOf(sensors.values());
    }

    /** 무수신 센서가 다시 보낼 때까지 최대 waitMs 기다린다. */
    synchronized boolean awaitUplink(Sensor s, long waitMs) throws InterruptedException {
        long until = System.currentTimeMillis() + waitMs;
        while (s.silent && s.pending == null) {
            long left = until - System.currentTimeMillis();
            if (left <= 0) return false;
            wait(Math.min(left, 500));
        }
        return true;
    }

    synchronized int attachedCount() {
        return attached;
    }

    synchronized int brokerCount() {
        return brokers.size();
    }
}
