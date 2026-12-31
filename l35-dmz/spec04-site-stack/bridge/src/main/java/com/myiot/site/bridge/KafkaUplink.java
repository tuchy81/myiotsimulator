package com.myiot.site.bridge;

import com.myiot.contracts.payload.ConnectionPackage;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.LongConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 상향 Kafka 발행 (스펙 04 §5.2, 스펙 00 §6.4).
 * MQTT 수신 스레드가 내부 큐에 넣고, 전용 스레드 하나가 받은 순서대로 produce 한다(엣지별 순서 보존).
 * 실패한 묶음은 순서를 지켜 큐 앞에 되돌려 성공할 때까지 다시 보낸다(유실 0, 중복 가능).
 * produce가 kafkaOfflineAfterMs 넘게 성공하지 못하면 STATE offline, 회복이 kafkaRecoverAfterMs 유지되면 online (KafkaHealthRule).
 * 프로듀서: acks=all, idempotence, lz4, linger 20ms, batch 256KB.
 */
@Component
public class KafkaUplink {
    private static final Logger log = LoggerFactory.getLogger(KafkaUplink.class);

    /** recvTs: 브리지가 MQTT에서 받은 시각 (지연 측정용). */
    public record Pending(List<ProducerRecord<String, byte[]>> records, long recvTs, Runnable onDone) {}

    private final BridgeProperties props;
    private final BridgeEvents events;
    private final MeterRegistry meters;
    private final LinkedBlockingDeque<Pending> queue;
    private final Map<String, Counter> outCounters = new ConcurrentHashMap<>();
    private final Timer latency;
    private final AtomicLong dropped = new AtomicLong();
    private final AtomicLong sent = new AtomicLong();
    private final RateCounter rate = new RateCounter();
    private final KafkaHealthRule rule;
    private final ScheduledExecutorService ticker = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "kafka-health");
        t.setDaemon(true);
        return t;
    });
    private volatile KafkaProducer<String, byte[]> producer;
    private volatile boolean lastOnline = true;
    private volatile String lastError;
    private volatile long lastErrorTs;
    private volatile long lastLatencyMs = -1;
    private volatile long lastSuccessTs;
    private volatile boolean running;
    private volatile BiConsumer<Boolean, String> stateListener = (b, r) -> {};
    private volatile LongConsumer produceLatencyListener = ms -> {};
    private Thread worker;

    public KafkaUplink(BridgeProperties props, BridgeEvents events, MeterRegistry meters) {
        this.props = props;
        this.events = events;
        this.meters = meters;
        this.queue = new LinkedBlockingDeque<>(props.internalQueueMax());
        this.rule = new KafkaHealthRule(props.kafkaOfflineAfterMs(), props.kafkaRecoverAfterMs());
        this.latency = Timer.builder("iiot.bridge.produce.latency").publishPercentiles(0.5, 0.95, 0.99).register(meters);
        meters.gauge("iiot.bridge.internal.queue.size", queue, LinkedBlockingDeque::size);
    }

    /** (online, 사유) — STATE를 바꿔야 할 때 불린다. */
    public void onStateChange(BiConsumer<Boolean, String> listener) {
        this.stateListener = listener;
    }

    /** Kafka 발행 지연(send → acks=all 응답, ms). 백필 허가 판단에 쓴다 (B02). */
    public void onProduceLatency(LongConsumer listener) {
        this.produceLatencyListener = listener;
    }

    /** 내부 큐를 거치지 않고 바로 보낸다 (리더 선출 토픽 기록용, 실패해도 무시). */
    public void sendDirect(ProducerRecord<String, byte[]> r) {
        KafkaProducer<String, byte[]> p = producer;
        if (p == null) return;
        try {
            p.send(r, (md, err) -> {
                if (err != null) log.debug("direct send to {} failed: {}", r.topic(), err.toString());
            });
        } catch (RuntimeException e) {
            log.debug("direct send to {} failed: {}", r.topic(), e.toString());
        }
    }

    public static Properties producerProps(Properties common, String clientId) {
        Properties p = new Properties();
        p.putAll(common);
        p.put(ProducerConfig.ACKS_CONFIG, "all");
        p.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true);
        p.put(ProducerConfig.COMPRESSION_TYPE_CONFIG, "lz4");
        p.put(ProducerConfig.LINGER_MS_CONFIG, 20);
        p.put(ProducerConfig.BATCH_SIZE_CONFIG, 256 * 1024);
        p.put(ProducerConfig.MAX_BLOCK_MS_CONFIG, 3000);
        p.put(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, 5000);
        p.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, 15000);
        p.put(ProducerConfig.RECONNECT_BACKOFF_MAX_MS_CONFIG, 2000);
        p.put(ProducerConfig.CLIENT_ID_CONFIG, clientId);
        return p;
    }

    public synchronized void start(Properties common, ConnectionPackage pkg) {
        if (running) return;
        producer = new KafkaProducer<>(producerProps(common, props.hostId() + "-uplink"), new StringSerializer(), new ByteArraySerializer());
        running = true;
        worker = Thread.ofPlatform().name("kafka-uplink").daemon(true).start(this::loop);
        ticker.scheduleAtFixedRate(this::evaluate, 250, 250, TimeUnit.MILLISECONDS);
    }

    private void evaluate() {
        try {
            boolean online = rule.evaluate(System.currentTimeMillis());
            if (online != lastOnline) {
                lastOnline = online;
                String reason = online ? "Kafka produce recovered for " + props.kafkaRecoverAfterMs() + " ms"
                        : "Kafka produce not succeeding for " + props.kafkaOfflineAfterMs() + " ms" + (lastError == null ? "" : " (" + lastError + ")");
                events.emit(online ? "KAFKA_RECOVERED" : "KAFKA_OFFLINE", null, reason);
                stateListener.accept(online, reason);
            }
        } catch (RuntimeException e) {
            log.error("kafka health evaluation failed", e);
        }
    }

    /** false면 큐가 가득 차 버려진 것. STATE offline이 엣지 발행을 멈추므로 정상 운용에서는 일어나지 않는다. */
    public boolean offer(Pending p) {
        if (!queue.offerLast(p)) {
            if (dropped.incrementAndGet() % 1000 == 1) events.emit("QUEUE_FULL", null, "internal queue full (" + props.internalQueueMax() + "), message dropped");
            return false;
        }
        return true;
    }

    private void loop() {
        List<Pending> batch = new ArrayList<>();
        while (running || !queue.isEmpty()) {
            try {
                Pending first = queue.pollFirst(200, TimeUnit.MILLISECONDS);
                if (first == null) continue;
                batch.clear();
                batch.add(first);
                queue.drainTo(batch, 499);
                int done = sendBatch(batch);
                if (done < batch.size()) {
                    // 실패분부터 원래 순서대로 큐 앞에 되돌린다 (용량을 넘어도 되돌린다: 유실 0)
                    for (int i = batch.size() - 1; i >= done; i--) queue.addFirst(batch.get(i));
                    Thread.sleep(500);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (IllegalStateException e) {
                log.warn("requeue overflow: {}", e.toString());
            } catch (RuntimeException e) {
                log.error("uplink loop error", e);
            }
        }
    }

    /** 앞에서부터 성공한 Pending 수를 돌려준다. */
    private int sendBatch(List<Pending> batch) {
        List<List<Future<?>>> futures = new ArrayList<>(batch.size());
        long batchStart = System.currentTimeMillis();
        try {
            for (Pending p : batch) {
                List<Future<?>> f = new ArrayList<>(p.records().size());
                for (ProducerRecord<String, byte[]> r : p.records()) {
                    rule.sendStarted(System.currentTimeMillis());
                    try {
                        f.add(producer.send(r, (md, err) -> {
                            long now = System.currentTimeMillis();
                            if (err == null) {
                                rule.sendSucceeded(now);
                                lastSuccessTs = now;
                            } else {
                                rule.sendFailed(now);
                            }
                        }));
                    } catch (RuntimeException e) {
                        rule.sendFailed(System.currentTimeMillis());
                        throw e;
                    }
                }
                futures.add(f);
            }
        } catch (RuntimeException e) {
            fail(e);
        }
        producer.flush();
        for (int k = 0; k < futures.size(); k++) {
            try {
                for (Future<?> f : futures.get(k)) f.get(20, TimeUnit.SECONDS);
            } catch (Exception e) {
                fail(e);
                return k;
            }
            Pending p = batch.get(k);
            for (ProducerRecord<String, byte[]> r : p.records()) {
                outCounters.computeIfAbsent(r.topic(), t -> meters.counter("iiot.bridge.kafka.produced", "topic", t)).increment();
                rate.inc();
            }
            sent.addAndGet(p.records().size());
            try {
                produceLatencyListener.accept(Math.max(0, System.currentTimeMillis() - batchStart));
            } catch (RuntimeException e) {
                log.debug("latency listener failed: {}", e.toString());
            }
            long lat = Math.max(0, System.currentTimeMillis() - p.recvTs());
            lastLatencyMs = lat;
            latency.record(lat, TimeUnit.MILLISECONDS);
            try {
                p.onDone().run();
            } catch (RuntimeException e) {
                log.debug("ack failed: {}", e.toString());
            }
        }
        return futures.size();
    }

    private void fail(Exception e) {
        Throwable c = e.getCause() != null ? e.getCause() : e;
        String msg = c.getClass().getSimpleName() + ": " + c.getMessage();
        long now = System.currentTimeMillis();
        if (!msg.equals(lastError) || now - lastErrorTs > 30_000) events.emit("KAFKA_ERROR", null, msg);
        lastError = msg;
        lastErrorTs = now;
        meters.counter("iiot.bridge.kafka.errors").increment();
    }

    public synchronized void stop() {
        running = false;
        ticker.shutdownNow();
        if (worker != null) {
            try {
                worker.join(5000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (producer != null) producer.close(Duration.ofSeconds(3));
    }

    /** 시험용: 큐 맨 앞을 꺼낸다. */
    Pending pollQueued() { return queue.pollFirst(); }

    public boolean isOnline() { return lastOnline; }
    public int queueSize() { return queue.size(); }
    public long dropped() { return dropped.get(); }
    public long sent() { return sent.get(); }
    public double perSecond() { return rate.perSecond(); }
    public String lastError() { return lastOnline && lastSuccessTs > lastErrorTs ? null : lastError; }
    public Long lastLatencyMs() { return lastLatencyMs < 0 ? null : lastLatencyMs; }
    public Long lastSuccessTs() { return lastSuccessTs == 0 ? null : lastSuccessTs; }
    public boolean isStarted() { return running; }
}
