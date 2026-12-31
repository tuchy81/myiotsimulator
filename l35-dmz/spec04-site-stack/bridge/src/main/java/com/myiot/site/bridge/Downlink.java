package com.myiot.site.bridge;

import com.hivemq.client.mqtt.datatypes.MqttQos;
import com.myiot.contracts.KafkaHeaderNames;
import com.myiot.contracts.KafkaTopics;
import com.myiot.contracts.Topics;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Properties;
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
 * 하향 중계 (스펙 04 §5.2 하향, 스펙 00 §6.1·6.4).
 * iiot.cmd.request.{site} → iiot/v1/{G}/{E}/cmd/req (JWS 그대로), iiot.device.shadow.desired.{site} → shadow/desired (retain).
 * MQTT 발행(PUBACK) 뒤에 오프셋을 커밋한다. 대상이 다른 사이트면 버리고 기록한다. 서명은 검증하지 않는다.
 * 컨슈머 그룹은 bridge-{site}. 이중화(B03)에서는 액티브만 그룹에 들어간다.
 */
@Component
public class Downlink {
    private static final Logger log = LoggerFactory.getLogger(Downlink.class);

    private final BridgeProperties props;
    private final MqttLink mqtt;
    private final LeaderElector leader;
    private final BridgeEvents events;
    private final UplinkRouter router;
    private final MeterRegistry meters;
    private final AtomicLong publishedCount = new AtomicLong();
    private final AtomicLong errorCount = new AtomicLong();
    private final AtomicLong foreignCount = new AtomicLong();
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
        this.meters = meters;
    }

    public synchronized void start(Properties common) {
        if (running) return;
        running = true;
        worker = Thread.ofPlatform().name("downlink").daemon(true).start(() -> loop(common));
    }

    private void loop(Properties common) {
        Properties p = new Properties();
        p.putAll(common);
        p.put(ConsumerConfig.GROUP_ID_CONFIG, "bridge-" + props.site());
        p.put(ConsumerConfig.CLIENT_ID_CONFIG, props.hostId() + "-downlink");
        p.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        p.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, 100);
        p.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "latest"); // 오래된 명령은 어차피 TTL 만료
        String cmdTopic = KafkaTopics.cmdRequest(props.site());
        String shadowTopic = KafkaTopics.shadowDesired(props.site());
        while (running) {
            try (KafkaConsumer<String, byte[]> consumer = new KafkaConsumer<>(p, new StringDeserializer(), new ByteArrayDeserializer())) {
                boolean subscribed = false;
                while (running) {
                    if (!leader.isLeader()) {
                        // 스탠바이는 하향 그룹에 들어가지 않는다 (B03). 들어가 있으면 파티션을 쥔 채 멈춰 명령이 밀린다
                        if (subscribed) {
                            consumer.unsubscribe();
                            subscribed = false;
                        }
                        sleep(500);
                        continue;
                    }
                    if (!subscribed) {
                        consumer.subscribe(List.of(cmdTopic, shadowTopic));
                        subscribed = true;
                    }
                    if (!mqtt.isConnected()) {
                        // MQTT가 없으면 가져오지 않는다
                        consumer.pause(consumer.assignment());
                        consumer.poll(Duration.ofMillis(500));
                        continue;
                    }
                    consumer.resume(consumer.paused());
                    ConsumerRecords<String, byte[]> records = consumer.poll(Duration.ofSeconds(1));
                    for (TopicPartition tp : records.partitions()) {
                        for (ConsumerRecord<String, byte[]> r : records.records(tp)) {
                            if (!forward(r, tp.topic().equals(cmdTopic))) {
                                // MQTT 발행 실패: 이 레코드부터 다시 받는다
                                consumer.seek(tp, r.offset());
                                sleep(1000);
                                break;
                            }
                            consumer.commitSync(Map.of(tp, new OffsetAndMetadata(r.offset() + 1)));
                        }
                    }
                }
            } catch (Exception e) {
                if (running) {
                    lastError = e.toString();
                    log.warn("downlink consumer error, retry in 5s: {}", e.toString());
                    sleep(5000);
                }
            }
        }
    }

    /** false = 다시 시도해야 함. 형식 오류·다른 사이트 레코드는 건너뛴다(true). */
    private boolean forward(ConsumerRecord<String, byte[]> r, boolean cmd) {
        String route = cmd ? "DOWN_CMD" : "DOWN_SHADOW";
        DownlinkTarget target = DownlinkTarget.resolve(r, cmd);
        switch (target.verdict(props.site())) {
            case INVALID -> {
                errorCount.incrementAndGet();
                router.fail(route);
                lastError = r.topic() + " offset " + r.offset() + ": cannot resolve target edge";
                events.emit("DOWNLINK_SKIP", null, lastError);
                return true;
            }
            case FOREIGN_SITE -> {
                foreignCount.incrementAndGet();
                meters.counter("iiot.bridge.downlink.foreign.dropped").increment();
                events.emit("DOWNLINK_FOREIGN", target.edgeNodeId(), r.topic() + " offset " + r.offset()
                        + ": target site " + target.site() + " is not " + props.site() + " — dropped");
                return true;
            }
            default -> { }
        }
        String edge = target.edgeNodeId();
        try {
            String topic = cmd ? Topics.Iiot.cmdReq(props.group(), edge) : Topics.Iiot.shadowDesired(props.group(), edge);
            var res = mqtt.publish(topic, r.value() == null ? new byte[0] : r.value(), MqttQos.AT_LEAST_ONCE, !cmd).get(10, TimeUnit.SECONDS);
            if (res.getError().isPresent()) throw res.getError().get();
            publishedCount.incrementAndGet();
            meters.counter("iiot.bridge.downlink.published", "kind", cmd ? "cmd" : "shadow").increment();
            router.count(route);
            lastPublishedTs = System.currentTimeMillis();
            log.info("{} → {} commandId={}", cmd ? "cmd/req" : "shadow/desired", edge, header(r, KafkaHeaderNames.COMMAND_ID));
            return true;
        } catch (Throwable e) {
            errorCount.incrementAndGet();
            router.fail(route);
            lastError = "publish to " + edge + " failed: " + e;
            events.emit("DOWNLINK_ERROR", edge, lastError);
            return false;
        }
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
                "topics", List.of(KafkaTopics.cmdRequest(props.site()), KafkaTopics.shadowDesired(props.site())),
                "published", publishedCount.get(), "droppedForeign", foreignCount.get(), "errors", errorCount.get(),
                "lastPublishedTs", lastPublishedTs == 0 ? null : lastPublishedTs, "lastError", lastError);
    }
}
