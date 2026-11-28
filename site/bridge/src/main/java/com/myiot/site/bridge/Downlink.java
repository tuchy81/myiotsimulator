package com.myiot.site.bridge;

import com.hivemq.client.mqtt.datatypes.MqttQos;
import com.myiot.contracts.IdRules;
import com.myiot.contracts.KafkaHeaderNames;
import com.myiot.contracts.KafkaTopics;
import com.myiot.contracts.Topics;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 하향 중계 (02 문서 §2.5). iiot.cmd.request.{site}를 poll 해서 iiot/v1/{G}/{E}/cmd/req로 바이트 그대로 발행한다.
 * 브리지는 서명을 검증·생성·수정하지 않는다. MQTT PUBACK 후 오프셋을 커밋한다(at-least-once).
 */
@Component
public class Downlink {
    private static final Logger log = LoggerFactory.getLogger(Downlink.class);

    private final BridgeProperties props;
    private final MqttLink mqtt;
    private final LeaderElector leader;
    private final BridgeEvents events;
    private final UplinkRouter router;
    private final Counter published;
    private final AtomicLong publishedCount = new AtomicLong();
    private final AtomicLong errorCount = new AtomicLong();
    private volatile long lag = -1;
    private volatile long lastPublishedTs;
    private volatile String lastError;
    private volatile boolean running;
    private Thread worker;

    public Downlink(BridgeProperties props, MqttLink mqtt, LeaderElector leader, BridgeEvents events, UplinkRouter router, MeterRegistry meters) {
        this.props = props;
        this.mqtt = mqtt;
        this.leader = leader;
        this.events = events;
        this.router = router;
        this.published = meters.counter("bridge_downlink_published_total");
        meters.gauge("bridge_downlink_lag", this, d -> d.lag);
    }

    public synchronized void start() {
        if (running) return;
        running = true;
        worker = Thread.ofPlatform().name("downlink").daemon(true).start(this::loop);
    }

    private void loop() {
        Properties p = new Properties();
        p.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, props.kafkaBootstrap());
        p.put(ConsumerConfig.GROUP_ID_CONFIG, "bridge-" + props.site());
        p.put(ConsumerConfig.CLIENT_ID_CONFIG, props.hostId() + "-downlink");
        p.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        p.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, 100);
        p.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "latest"); // 오래된 명령은 어차피 TTL 만료
        String topic = KafkaTopics.cmdRequest(props.site());
        long lastLagCheck = 0;
        try (KafkaConsumer<String, byte[]> consumer = new KafkaConsumer<>(p, new StringDeserializer(), new ByteArrayDeserializer())) {
            consumer.subscribe(List.of(topic));
            while (running) {
                if (!leader.isLeader() || !mqtt.isConnected()) {
                    // MQTT가 없으면 가져오지 않는다 (가져온 뒤 발행 못 하면 되감기가 필요하므로)
                    consumer.pause(consumer.assignment());
                    consumer.poll(Duration.ofMillis(500));
                    continue;
                }
                consumer.resume(consumer.paused());
                ConsumerRecords<String, byte[]> records = consumer.poll(Duration.ofSeconds(1));
                for (TopicPartition tp : records.partitions()) {
                    for (ConsumerRecord<String, byte[]> r : records.records(tp)) {
                        if (!forward(r)) {
                            // MQTT 발행 실패: 이 레코드부터 다시 받는다
                            consumer.seek(tp, r.offset());
                            sleep(1000);
                            break;
                        }
                        consumer.commitSync(Map.of(tp, new OffsetAndMetadata(r.offset() + 1)));
                    }
                }
                long now = System.currentTimeMillis();
                if (now - lastLagCheck > 5000) {
                    lastLagCheck = now;
                    lag = computeLag(consumer);
                }
            }
        } catch (Exception e) {
            if (running) {
                log.error("downlink consumer stopped", e);
                events.emit("DOWNLINK_ERROR", null, e.toString());
                running = false;
            }
        }
    }

    /** false = 다시 시도해야 함. 형식 오류 레코드는 건너뛴다(true). */
    private boolean forward(ConsumerRecord<String, byte[]> r) {
        String edge = header(r, KafkaHeaderNames.EDGE_NODE_ID);
        if (!IdRules.isNodeId(edge)) {
            errorCount.incrementAndGet();
            router.fail("DOWN_CMD");
            lastError = "offset " + r.offset() + ": missing/invalid edgeNodeId header '" + edge + "'";
            events.emit("DOWNLINK_SKIP", null, lastError);
            return true;
        }
        try {
            var res = mqtt.publish(Topics.Iiot.cmdReq(props.group(), edge), r.value(), MqttQos.AT_LEAST_ONCE).get(10, TimeUnit.SECONDS);
            if (res.getError().isPresent()) throw res.getError().get();
            publishedCount.incrementAndGet();
            published.increment();
            router.count("DOWN_CMD");
            lastPublishedTs = System.currentTimeMillis();
            log.info("cmd/req → {} commandId={}", edge, header(r, KafkaHeaderNames.COMMAND_ID));
            return true;
        } catch (Throwable e) {
            errorCount.incrementAndGet();
            router.fail("DOWN_CMD");
            lastError = "publish to " + edge + " failed: " + e;
            events.emit("DOWNLINK_ERROR", edge, lastError);
            return false;
        }
    }

    private static long computeLag(KafkaConsumer<String, byte[]> c) {
        Set<TopicPartition> parts = c.assignment();
        if (parts.isEmpty()) return 0;
        long sum = 0;
        for (var e : c.endOffsets(parts).entrySet()) sum += Math.max(0, e.getValue() - c.position(e.getKey()));
        return sum;
    }

    private static String header(ConsumerRecord<?, ?> r, String name) {
        Header h = r.headers().lastHeader(name);
        return h == null ? null : new String(h.value(), StandardCharsets.UTF_8);
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    public synchronized void stop() {
        running = false;
        if (worker != null) {
            try {
                worker.join(3000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    public Map<String, Object> stats() {
        return BridgeEvents.map("running", running, "consumerGroup", "bridge-" + props.site(),
                "topic", KafkaTopics.cmdRequest(props.site()), "lag", lag < 0 ? null : lag,
                "published", publishedCount.get(), "errors", errorCount.get(),
                "lastPublishedTs", lastPublishedTs == 0 ? null : lastPublishedTs, "lastError", lastError);
    }
}
