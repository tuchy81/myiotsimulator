package com.myiot.site.bridge;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 상향 Kafka 발행. MQTT 수신 메시지를 내부 큐(최대 internalQueueMax)에 넣고 전용 스레드가 순서대로 produce 한다.
 * Kafka 성공 후에만 MQTT QoS 1 PUBACK(onDone)을 보낸다. 큐가 차면 backpressure(true)를 알려 STATE offline을 유도하고,
 * Kafka가 회복돼 큐가 10% 미만으로 줄면 backpressure(false)를 알린다 (02 문서 §2.2).
 */
@Component
public class KafkaUplink {
    private static final Logger log = LoggerFactory.getLogger(KafkaUplink.class);

    public record Pending(List<ProducerRecord<String, byte[]>> records, Runnable onDone) {}

    private final BridgeProperties props;
    private final BridgeEvents events;
    private final MeterRegistry meters;
    private final LinkedBlockingDeque<Pending> queue;
    private final Map<String, Counter> outCounters = new ConcurrentHashMap<>();
    private final Counter errors;
    private final AtomicLong dropped = new AtomicLong();
    private final AtomicLong sent = new AtomicLong();
    private volatile KafkaProducer<String, byte[]> producer;
    private volatile boolean healthy = true;
    private volatile boolean backpressure;
    private volatile String lastError;
    private volatile boolean running;
    private volatile Consumer<Boolean> backpressureListener = b -> {};
    private Thread worker;

    public KafkaUplink(BridgeProperties props, BridgeEvents events, MeterRegistry meters) {
        this.props = props;
        this.events = events;
        this.meters = meters;
        this.queue = new LinkedBlockingDeque<>(props.internalQueueMax());
        this.errors = meters.counter("bridge_kafka_errors_total");
        meters.gauge("bridge_internal_queue_size", queue, LinkedBlockingDeque::size);
    }

    public void onBackpressure(Consumer<Boolean> listener) {
        this.backpressureListener = listener;
    }

    public synchronized void start() {
        if (running) return;
        Properties p = new Properties();
        p.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, props.kafkaBootstrap());
        p.put(ProducerConfig.ACKS_CONFIG, "all");
        p.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true);
        p.put(ProducerConfig.COMPRESSION_TYPE_CONFIG, "lz4");
        p.put(ProducerConfig.LINGER_MS_CONFIG, 5);
        p.put(ProducerConfig.MAX_BLOCK_MS_CONFIG, 5000);
        p.put(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, 10000);
        p.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, 30000);
        p.put(ProducerConfig.CLIENT_ID_CONFIG, props.hostId() + "-uplink");
        producer = new KafkaProducer<>(p, new StringSerializer(), new ByteArraySerializer());
        running = true;
        worker = Thread.ofPlatform().name("kafka-uplink").daemon(true).start(this::loop);
    }

    /** false면 큐가 가득 차 버려진 것(이미 STATE offline 유도됨). */
    public boolean offer(Pending p) {
        if (!queue.offerLast(p)) {
            dropped.incrementAndGet();
            setBackpressure(true);
            return false;
        }
        if (queue.remainingCapacity() == 0) setBackpressure(true);
        return true;
    }

    private void loop() {
        List<Pending> batch = new ArrayList<>();
        while (running || !queue.isEmpty()) {
            try {
                Pending first = queue.pollFirst(500, TimeUnit.MILLISECONDS);
                if (first == null) {
                    maybeRecover();
                    continue;
                }
                batch.clear();
                batch.add(first);
                queue.drainTo(batch, 199);
                int done = sendBatch(batch);
                if (done < batch.size()) {
                    // 실패분부터 원래 순서대로 큐 앞에 되돌린다
                    for (int i = batch.size() - 1; i >= done; i--) queue.offerFirst(batch.get(i));
                    if (queue.remainingCapacity() == 0) setBackpressure(true);
                    Thread.sleep(1000);
                } else {
                    maybeRecover();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException e) {
                log.error("uplink loop error", e);
            }
        }
    }

    /** 앞에서부터 성공한 Pending 수를 돌려준다. */
    private int sendBatch(List<Pending> batch) {
        List<List<Future<?>>> futures = new ArrayList<>(batch.size());
        int i = 0;
        try {
            for (; i < batch.size(); i++) {
                List<Future<?>> f = new ArrayList<>();
                for (ProducerRecord<String, byte[]> r : batch.get(i).records()) f.add(producer.send(r));
                futures.add(f);
            }
        } catch (RuntimeException e) {
            fail(e);
        }
        for (int k = 0; k < futures.size(); k++) {
            try {
                for (Future<?> f : futures.get(k)) f.get(35, TimeUnit.SECONDS);
            } catch (Exception e) {
                fail(e);
                return k;
            }
            Pending p = batch.get(k);
            for (ProducerRecord<String, byte[]> r : p.records()) {
                outCounters.computeIfAbsent(r.topic(), t -> meters.counter("bridge_kafka_out_total", "topic", t)).increment();
            }
            sent.addAndGet(p.records().size());
            try {
                p.onDone().run();
            } catch (RuntimeException e) {
                log.debug("ack failed: {}", e.toString());
            }
        }
        if (!healthy && futures.size() == batch.size()) {
            healthy = true;
            events.emit("KAFKA_RECOVERED", null, "Kafka produce succeeded again");
        }
        return futures.size();
    }

    private void fail(Exception e) {
        errors.increment();
        Throwable c = e.getCause() != null ? e.getCause() : e;
        lastError = c.getClass().getSimpleName() + ": " + c.getMessage();
        if (healthy) {
            healthy = false;
            events.emit("KAFKA_ERROR", null, lastError);
        }
    }

    private void maybeRecover() {
        if (backpressure && healthy && queue.size() < props.internalQueueMax() / 10) setBackpressure(false);
    }

    private synchronized void setBackpressure(boolean on) {
        if (backpressure == on) return;
        backpressure = on;
        events.emit(on ? "QUEUE_FULL" : "QUEUE_RECOVERED", null,
                on ? "internal queue full (" + props.internalQueueMax() + ") → STATE offline" : "queue drained → STATE online");
        backpressureListener.accept(on);
    }

    public synchronized void stop() {
        running = false;
        if (worker != null) {
            try {
                worker.join(5000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (producer != null) producer.close(Duration.ofSeconds(3));
    }

    public boolean isHealthy() { return healthy; }
    public boolean isBackpressure() { return backpressure; }
    public int queueSize() { return queue.size(); }
    public long dropped() { return dropped.get(); }
    public long sent() { return sent.get(); }
    public String lastError() { return lastError; }
    public boolean isStarted() { return running; }
}
