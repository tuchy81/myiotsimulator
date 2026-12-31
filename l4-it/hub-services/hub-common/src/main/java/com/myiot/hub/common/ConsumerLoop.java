package com.myiot.hub.common;

import java.time.Duration;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 백그라운드 poll 루프. 배치 처리가 끝난 뒤 커밋한다 (처리 중 실패하면 커밋하지 않고 다시 연결 → 같은 배치를 다시 받는다).
 * Kafka 가 없으면 5초 간격으로 다시 시도한다.
 */
public final class ConsumerLoop implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(ConsumerLoop.class);

    public interface Handler {
        /** 배치 처리. 예외를 던지면 커밋하지 않는다. */
        void handle(ConsumerRecords<String, byte[]> batch) throws Exception;
    }

    private final String name;
    private final Supplier<KafkaConsumer<String, byte[]>> factory;
    private final Consumer<KafkaConsumer<String, byte[]>> subscribe;
    private final Handler handler;
    private final boolean commit;
    private volatile boolean running = true;
    private volatile boolean connected;
    private Thread thread;

    public ConsumerLoop(String name, Supplier<KafkaConsumer<String, byte[]>> factory, Consumer<KafkaConsumer<String, byte[]>> subscribe,
                        Handler handler, boolean commit) {
        this.name = name;
        this.factory = factory;
        this.subscribe = subscribe;
        this.handler = handler;
        this.commit = commit;
    }

    public ConsumerLoop start() {
        thread = new Thread(this::run, name);
        thread.setDaemon(true);
        thread.start();
        return this;
    }

    public boolean connected() { return connected; }

    private void run() {
        while (running) {
            try (KafkaConsumer<String, byte[]> c = factory.get()) {
                subscribe.accept(c);
                while (running) {
                    ConsumerRecords<String, byte[]> batch = c.poll(Duration.ofMillis(500));
                    connected = true;
                    if (batch.isEmpty()) continue;
                    handler.handle(batch);
                    if (commit) c.commitSync();
                }
            } catch (Exception e) {
                connected = false;
                if (!running) break;
                log.warn("{}: {} — 5초 뒤 다시 시도", name, e.toString());
                sleep(5000);
            }
        }
    }

    public static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() {
        running = false;
    }
}
