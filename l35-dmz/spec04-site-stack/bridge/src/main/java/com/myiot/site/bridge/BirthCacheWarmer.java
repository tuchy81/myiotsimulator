package com.myiot.site.bridge;

import com.myiot.contracts.KafkaHeaderNames;
import com.myiot.contracts.KafkaTopics;
import com.myiot.contracts.MsgType;
import com.myiot.contracts.sparkplug.SparkplugCodec;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.eclipse.tahu.protobuf.SparkplugBProto.Payload;
import org.eclipse.tahu.protobuf.SparkplugBProto.Payload.Metric;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 스탠바이의 BIRTH 캐시 채우기 (B03). 스탠바이인 동안 iiot.device.birth.{site}(compact)를 처음부터 읽어 EdgeSessions에 넣는다.
 * 액티브가 되면 멈춘다(그 뒤로는 MQTT로 받은 BIRTH가 기준). 그룹 없이 assign으로 읽으므로 토픽 Read 권한만 있으면 된다.
 * 권한이 없거나 Kafka에 닿지 않으면 30초마다 다시 시도한다. 캐시가 없어도 동작은 한다(BIRTH 없는 DDATA → Rebirth 요청).
 */
@Component
public class BirthCacheWarmer {
    private static final Logger log = LoggerFactory.getLogger(BirthCacheWarmer.class);

    private final BridgeProperties props;
    private final EdgeSessions sessions;
    private final LeaderElector leader;
    private volatile boolean running;
    private volatile long applied;
    private volatile String lastError;
    private volatile long lastRecordTs;
    private Thread worker;

    public BirthCacheWarmer(BridgeProperties props, EdgeSessions sessions, LeaderElector leader) {
        this.props = props;
        this.sessions = sessions;
        this.leader = leader;
    }

    public synchronized void start(Properties common) {
        if (running) return;
        running = true;
        worker = Thread.ofPlatform().name("birth-warm").daemon(true).start(() -> loop(common));
    }

    private void loop(Properties common) {
        Properties p = new Properties();
        p.putAll(common);
        p.put(ConsumerConfig.CLIENT_ID_CONFIG, "bridge-" + props.ha().instanceId() + "-birth-warm");
        p.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        p.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, 500);
        String topic = KafkaTopics.birth(props.site());
        while (running) {
            if (leader.isLeader()) {
                sleep(1000);
                continue;
            }
            try (KafkaConsumer<String, byte[]> c = new KafkaConsumer<>(p, new StringDeserializer(), new ByteArrayDeserializer())) {
                List<TopicPartition> parts = c.partitionsFor(topic, Duration.ofSeconds(10)).stream()
                        .map(pi -> new TopicPartition(pi.topic(), pi.partition())).toList();
                c.assign(parts);
                c.seekToBeginning(parts);
                log.info("warming BIRTH cache from {} ({} partitions)", topic, parts.size());
                while (running && !leader.isLeader()) {
                    for (ConsumerRecord<String, byte[]> r : c.poll(Duration.ofMillis(500))) {
                        if (leader.isLeader()) break; // 액티브가 되면 MQTT가 기준
                        apply(r);
                    }
                }
                lastError = null;
            } catch (Exception e) {
                lastError = e.toString();
                log.warn("BIRTH cache warm failed (retry in 30s): {}", e.toString());
                sleep(30_000);
            }
        }
    }

    void apply(ConsumerRecord<String, byte[]> r) {
        String type = header(r, KafkaHeaderNames.MSG_TYPE);
        String edge = header(r, KafkaHeaderNames.EDGE_NODE_ID);
        String device = header(r, KafkaHeaderNames.DEVICE_ID);
        if (type == null || edge == null) return;
        MsgType t;
        try {
            t = MsgType.valueOf(type);
        } catch (IllegalArgumentException e) {
            return;
        }
        Long bdSeq = null;
        Map<Long, String> aliases = null;
        if (t == MsgType.NBIRTH && r.value() != null) {
            try {
                Payload pl = SparkplugCodec.decode(r.value());
                bdSeq = SparkplugCodec.bdSeq(pl);
                aliases = new HashMap<>();
                for (Metric m : pl.getMetricsList()) if (m.hasAlias() && m.hasName()) aliases.put(m.getAlias(), m.getName());
            } catch (Exception e) {
                // 디코드 실패: BIRTH가 있었다는 사실만 쓴다
            }
        }
        sessions.warm(t, edge, device, bdSeq, aliases);
        applied++;
        lastRecordTs = r.timestamp();
    }

    private static String header(ConsumerRecord<?, ?> r, String name) {
        Header h = r.headers().lastHeader(name);
        return h == null ? null : new String(h.value(), StandardCharsets.UTF_8);
    }

    private void sleep(long ms) {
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
        return BridgeEvents.map("running", running, "recordsApplied", applied, "edgesWarmed", sessions.warmedCount(),
                "lastRecordTs", lastRecordTs == 0 ? null : lastRecordTs, "lastError", lastError);
    }
}
