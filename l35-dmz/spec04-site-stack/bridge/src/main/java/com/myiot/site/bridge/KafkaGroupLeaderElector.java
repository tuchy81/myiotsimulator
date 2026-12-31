package com.myiot.site.bridge;

import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRebalanceListener;
import org.apache.kafka.clients.consumer.CooperativeStickyAssignor;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.Metric;
import org.apache.kafka.common.MetricName;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.WakeupException;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Compose용 리더 선출 (B03, 아키텍처 §7.4): 컨슈머 그룹 bridge-{site}-leader 로 토픽 iiot.bridge.leader.{site}(파티션 1)를 구독하고,
 * 파티션 0을 배정받은 인스턴스가 액티브다. session.timeout 10000, heartbeat 3000, max.poll 15000.
 * <ul>
 *   <li>배정 → 리더. 회수·분실(onPartitionsRevoked·Lost) → 즉시 스탠바이. 리스너가 MQTT를 끊는다.</li>
 *   <li>이중 액티브 방지: 리더인데 마지막 하트비트가 (session.timeout − heartbeat) 넘게 오래되면 그룹 코디네이터가 이미 다른 쪽에
 *       넘겼을 수 있으므로 스스로 내려오고 그룹에 다시 들어간다. 두 인스턴스는 같은 MQTT Client ID를 써서 브로커가 한쪽을 밀어낸다.</li>
 *   <li>POST /admin/failover: 액티브가 unsubscribe(그룹 탈퇴) → 스탠바이가 배정받는다. failoverHoldMs 뒤 스탠바이로 다시 들어간다.</li>
 *   <li>배정기는 CooperativeStickyAssignor: 다시 들어온 쪽이 리더를 뺏지 않고, 리더는 재조정 중에도 파티션을 놓지 않는다.</li>
 * </ul>
 * 컨슈머는 이 클래스의 스레드에서만 다룬다. 리더 변경 알림은 별도 단일 스레드로 순서대로 보낸다.
 */
public class KafkaGroupLeaderElector implements LeaderElector {
    private static final Logger log = LoggerFactory.getLogger(KafkaGroupLeaderElector.class);
    static final long POLL_MS = 500;

    private final String topic;
    private final String groupId;
    private final BridgeProperties.Ha cfg;
    private final BridgeEvents events;
    private final TopicPartition tp;
    private final List<Consumer<Boolean>> listeners = new CopyOnWriteArrayList<>();
    private final ExecutorService notifier = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "leader-notify");
        t.setDaemon(true);
        return t;
    });
    private final AtomicBoolean failoverRequested = new AtomicBoolean();
    private final long leaseMs;
    private volatile boolean leader;
    private volatile long leaderSince;
    private volatile long transitions;
    private volatile String lastReason = "not started";
    private volatile boolean running;
    private volatile long rejoinAt;
    private volatile String lastError;
    private Thread worker;
    // 시험용으로 바꿀 수 있는 것
    LongSupplier clock = System::currentTimeMillis;
    /** 마지막 하트비트 뒤 지난 ms. 모르면 -1. 기본은 컨슈머 지표 last-heartbeat-seconds-ago. */
    LongSupplier heartbeatAgeMs = () -> -1;
    boolean asyncNotify = true;

    // 컨슈머 스레드 전용
    private org.apache.kafka.clients.consumer.Consumer<byte[], byte[]> consumer;
    private boolean subscribed;

    public KafkaGroupLeaderElector(String topic, String groupId, BridgeProperties.Ha cfg, BridgeEvents events) {
        this.topic = topic;
        this.groupId = groupId;
        this.cfg = cfg;
        this.events = events;
        this.tp = new TopicPartition(topic, 0);
        this.leaseMs = Math.max(1000, cfg.sessionTimeoutMs() - cfg.heartbeatMs());
    }

    public static Properties consumerProps(Properties common, String groupId, String clientId, BridgeProperties.Ha cfg) {
        Properties p = new Properties();
        p.putAll(common);
        p.put(ConsumerConfig.GROUP_ID_CONFIG, groupId);
        p.put(ConsumerConfig.CLIENT_ID_CONFIG, clientId);
        p.put(ConsumerConfig.SESSION_TIMEOUT_MS_CONFIG, cfg.sessionTimeoutMs());
        p.put(ConsumerConfig.HEARTBEAT_INTERVAL_MS_CONFIG, cfg.heartbeatMs());
        p.put(ConsumerConfig.MAX_POLL_INTERVAL_MS_CONFIG, cfg.maxPollMs());
        p.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        p.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "latest");
        p.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, 10);
        p.put(ConsumerConfig.PARTITION_ASSIGNMENT_STRATEGY_CONFIG, CooperativeStickyAssignor.class.getName());
        p.put(ConsumerConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, 5000);
        p.put(ConsumerConfig.REQUEST_TIMEOUT_MS_CONFIG, 5000);
        return p;
    }

    @Override
    public String mode() {
        return "kafka";
    }

    @Override
    public boolean isLeader() {
        return leader;
    }

    @Override
    public void addListener(Consumer<Boolean> listener) {
        listeners.add(listener);
    }

    @Override
    public synchronized void start(Properties common) {
        if (running) return;
        Properties p = consumerProps(common, groupId, "bridge-" + cfg.instanceId() + "-leader", cfg);
        start(() -> new KafkaConsumer<>(p, new ByteArrayDeserializer(), new ByteArrayDeserializer()));
    }

    synchronized void start(Supplier<org.apache.kafka.clients.consumer.Consumer<byte[], byte[]>> factory) {
        running = true;
        lastReason = "joining group " + groupId;
        worker = Thread.ofPlatform().name("leader-elector").daemon(true).start(() -> loop(factory));
    }

    private void loop(Supplier<org.apache.kafka.clients.consumer.Consumer<byte[], byte[]>> factory) {
        while (running) {
            try {
                if (consumer == null) {
                    consumer = factory.get();
                    subscribed = false;
                    if (consumer instanceof KafkaConsumer<byte[], byte[]> kc) heartbeatAgeMs = () -> heartbeatAge(kc.metrics());
                }
                step();
                lastError = null;
            } catch (WakeupException e) {
                // failover 요청으로 깨움 → 다음 step에서 처리
            } catch (Exception e) {
                if (!running) break;
                lastError = e.toString();
                log.warn("leader election consumer error: {}", e.toString());
                demote("consumer error: " + e.getMessage());
                closeConsumer();
                sleep(2000);
            }
        }
        demote("stopped");
        closeConsumer();
    }

    /** 한 번의 반복. 시험에서 직접 부른다(컨슈머 스레드 대신). */
    void step() {
        long now = clock.getAsLong();
        if (failoverRequested.getAndSet(false)) {
            if (subscribed) consumer.unsubscribe();
            subscribed = false;
            demote("failover requested (left group " + groupId + ")");
            rejoinAt = now + cfg.failoverHoldMs();
            events.emit("FAILOVER", null, "left leader group; rejoining as standby after " + cfg.failoverHoldMs() + " ms");
        }
        if (!subscribed) {
            if (now < rejoinAt) {
                sleep(POLL_MS);
                return;
            }
            consumer.subscribe(List.of(topic), rebalanceListener());
            subscribed = true;
        }
        consumer.poll(Duration.ofMillis(POLL_MS)); // 레코드는 쓰지 않는다. 그룹 참여·하트비트 유지용
        if (leader) {
            long age = heartbeatAgeMs.getAsLong();
            // 막 리더가 된 직후에는 이전 세대의 하트비트 시각이 남아 있을 수 있어 leaseMs 동안은 보지 않는다
            if (age > leaseMs && clock.getAsLong() - leaderSince > leaseMs) {
                demote("heartbeat stale (" + age + " ms > " + leaseMs + " ms)");
                consumer.unsubscribe();
                subscribed = false;
                rejoinAt = clock.getAsLong() + 1000;
            }
        }
    }

    ConsumerRebalanceListener rebalanceListener() {
        return new ConsumerRebalanceListener() {
            @Override
            public void onPartitionsAssigned(Collection<TopicPartition> partitions) {
                if (partitions.contains(tp) || consumer.assignment().contains(tp)) promote();
            }

            @Override
            public void onPartitionsRevoked(Collection<TopicPartition> partitions) {
                if (partitions.contains(tp)) demote("partition revoked");
            }

            @Override
            public void onPartitionsLost(Collection<TopicPartition> partitions) {
                demote("partition lost (session expired)");
            }
        };
    }

    /** 컨슈머 스레드 밖에서 consumer를 바꾸지 않기 위해 시험에서만 쓴다. */
    void bindConsumer(org.apache.kafka.clients.consumer.Consumer<byte[], byte[]> c) {
        this.consumer = c;
        this.subscribed = false;
    }

    private synchronized void promote() {
        if (leader) return;
        leader = true;
        leaderSince = clock.getAsLong();
        transitions++;
        lastReason = "assigned " + tp;
        events.emit("LEADER_ACQUIRED", null, "instance " + cfg.instanceId() + " is ACTIVE (group " + groupId + ")");
        notifyListeners(true);
    }

    private synchronized void demote(String reason) {
        if (!leader) {
            lastReason = reason;
            return;
        }
        leader = false;
        leaderSince = 0;
        transitions++;
        lastReason = reason;
        events.emit("LEADER_LOST", null, "instance " + cfg.instanceId() + " is STANDBY: " + reason);
        notifyListeners(false);
    }

    private void notifyListeners(boolean v) {
        for (Consumer<Boolean> l : listeners) {
            Runnable r = () -> {
                try {
                    l.accept(v);
                } catch (RuntimeException e) {
                    log.error("leader listener failed", e);
                }
            };
            if (asyncNotify) notifier.execute(r);
            else r.run();
        }
    }

    @Override
    public FailoverResult failover() {
        if (!running) return new FailoverResult(409, false, "리더 선출이 아직 시작되지 않았습니다");
        if (!leader) return new FailoverResult(409, false, "이 인스턴스(" + cfg.instanceId() + ")는 스탠바이입니다. 액티브 인스턴스에 요청하세요");
        failoverRequested.set(true);
        org.apache.kafka.clients.consumer.Consumer<byte[], byte[]> c = consumer;
        if (c != null) c.wakeup();
        return new FailoverResult(202, true, "액티브(" + cfg.instanceId() + ")가 리더 그룹에서 빠집니다. 스탠바이가 이어받고, 이 인스턴스는 "
                + cfg.failoverHoldMs() + " ms 뒤 스탠바이로 다시 참여합니다");
    }

    /** 시험용: 요청만 걸어 둔다. */
    void requestFailover() {
        failoverRequested.set(true);
    }

    @Override
    public void stop() {
        running = false;
        org.apache.kafka.clients.consumer.Consumer<byte[], byte[]> c = consumer;
        if (c != null) {
            try {
                c.wakeup();
            } catch (RuntimeException ignored) {
                // 이미 닫힘
            }
        }
        if (worker != null) {
            try {
                worker.join(5000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        notifier.shutdown();
    }

    private void closeConsumer() {
        if (consumer == null) return;
        try {
            consumer.close(Duration.ofSeconds(3)); // 그룹에서 빠진다 → 상대가 빨리 이어받는다
        } catch (RuntimeException e) {
            log.debug("leader consumer close: {}", e.toString());
        }
        consumer = null;
        subscribed = false;
    }

    static long heartbeatAge(Map<MetricName, ? extends Metric> metrics) {
        for (Map.Entry<MetricName, ? extends Metric> e : metrics.entrySet()) {
            MetricName n = e.getKey();
            if (n.name().equals("last-heartbeat-seconds-ago") && n.group().equals("consumer-coordinator-metrics")) {
                Object v = e.getValue().metricValue();
                if (v instanceof Number num && num.doubleValue() >= 0 && !Double.isNaN(num.doubleValue()))
                    return (long) (num.doubleValue() * 1000);
            }
        }
        return -1;
    }

    private void sleep(long ms) {
        if (!asyncNotify) return; // 시험: 기다리지 않는다
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public Map<String, Object> status() {
        return BridgeEvents.map("mode", mode(), "leader", leader, "instanceId", cfg.instanceId(), "topic", topic, "group", groupId,
                "leaderSince", leaderSince == 0 ? null : leaderSince, "transitions", transitions, "reason", lastReason,
                "rejoinAt", rejoinAt > clock.getAsLong() ? rejoinAt : null, "lastError", lastError,
                "sessionTimeoutMs", cfg.sessionTimeoutMs(), "heartbeatMs", cfg.heartbeatMs(), "maxPollMs", cfg.maxPollMs());
    }
}
