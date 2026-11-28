package com.myiot.site.bridge;

import com.myiot.contracts.KafkaTopics;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * 기동 순서 (02 문서 §2.2): Kafka 토픽 확인(없으면 5초마다 재시도) → Kafka 프로듀서 → MQTT 접속·구독·STATE online → 하향 컨슈머.
 * 종료: 컨슈머 정지 → STATE offline → DISCONNECT → 프로듀서 종료.
 */
@Component
public class BridgeLifecycle implements SmartLifecycle {
    private static final Logger log = LoggerFactory.getLogger(BridgeLifecycle.class);

    private final BridgeProperties props;
    private final KafkaUplink kafka;
    private final MqttLink mqtt;
    private final UplinkRouter router;
    private final Downlink downlink;
    private final BridgeEvents events;
    private volatile String phase = "INIT";
    private volatile boolean running;
    private final long startedAt = System.currentTimeMillis();
    private Thread starter;

    public BridgeLifecycle(BridgeProperties props, KafkaUplink kafka, MqttLink mqtt, UplinkRouter router, Downlink downlink, BridgeEvents events) {
        this.props = props;
        this.kafka = kafka;
        this.mqtt = mqtt;
        this.router = router;
        this.downlink = downlink;
        this.events = events;
        kafka.onBackpressure(full -> mqtt.publishState(!full));
    }

    @Override
    public void start() {
        running = true;
        starter = Thread.ofPlatform().name("bridge-start").daemon(true).start(this::boot);
    }

    private void boot() {
        try {
            phase = "WAITING_TOPICS";
            waitForTopics();
            if (!running) return;
            phase = "STARTING";
            kafka.start();
            mqtt.start(router::handle);
            downlink.start();
            phase = "RUNNING";
            events.emit("STARTED", null, "bridge " + props.hostId() + " running");
        } catch (Exception e) {
            phase = "FAILED";
            log.error("bridge start failed", e);
            events.emit("START_FAILED", null, e.toString());
        }
    }

    private void waitForTopics() throws InterruptedException {
        List<String> required = List.of(KafkaTopics.raw(props.site()), KafkaTopics.LIFECYCLE, KafkaTopics.HEALTH,
                KafkaTopics.CMD_RESULT, KafkaTopics.cmdRequest(props.site()));
        Properties p = new Properties();
        p.put(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, props.kafkaBootstrap());
        p.put(AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG, 5000);
        p.put(AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, 5000);
        try (Admin admin = Admin.create(p)) {
            while (running) {
                try {
                    Set<String> names = admin.listTopics().names().get(5, TimeUnit.SECONDS);
                    List<String> missing = required.stream().filter(t -> !names.contains(t)).toList();
                    if (missing.isEmpty()) {
                        log.info("required Kafka topics present: {}", required);
                        return;
                    }
                    log.warn("waiting for Kafka topics {} (created by hub-service site provisioning)", missing);
                } catch (Exception e) {
                    log.warn("waiting for Kafka at {}: {}", props.kafkaBootstrap(), e.toString());
                }
                Thread.sleep(5000);
            }
        }
    }

    @Override
    public void stop() {
        running = false;
        phase = "STOPPING";
        downlink.stop();
        mqtt.shutdown();
        kafka.stop();
        phase = "STOPPED";
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        return Integer.MAX_VALUE - 100; // 웹 서버보다 먼저 멈춘다
    }

    public String phase() { return phase; }
    public long startedAt() { return startedAt; }
}
