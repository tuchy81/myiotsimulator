package com.myiot.site.bridge;

import com.myiot.contracts.payload.ConnectionPackage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.admin.Admin;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.SmartLifecycle;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 기동 순서: 접속 패키지 대기(콘솔 마법사 3단계가 놓는다) → Kafka 토픽 확인 → 프로듀서 → 리더 선출 시작 → (액티브가 되면) MQTT 접속·구독·STATE online
 * → 하향 컨슈머(액티브만 그룹 참여). 스탠바이는 BIRTH 캐시를 채우며 기다린다 (B03).
 * 리더를 잃으면 MQTT를 즉시 끊고 ack 집합·백필 허가를 버린다 (B02 "리더 전환").
 * 종료: 컨슈머 정지 → STATE offline → DISCONNECT → 리더 그룹 탈퇴 → 프로듀서 종료.
 * 접속 패키지 파일이 바뀌면 프로세스를 끝낸다(컨테이너 재시작 정책이 새 설정으로 다시 띄운다).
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
    private final ConfigurableApplicationContext ctx;
    private final LeaderElector leader;
    private final BirthCacheWarmer warmer;
    private final DataAckAggregator acks;
    private final BackfillGovernor backfill;
    private final EdgeSessions sessions;
    private volatile String phase = "INIT";
    private volatile String phaseDetail;
    private volatile boolean running;
    private volatile ConnectionPackage pkg;
    private volatile String pkgHash;
    private final long startedAt = System.currentTimeMillis();

    public BridgeLifecycle(BridgeProperties props, KafkaUplink kafka, MqttLink mqtt, UplinkRouter router, Downlink downlink,
                           BridgeEvents events, ConfigurableApplicationContext ctx, LeaderElector leader, BirthCacheWarmer warmer,
                           DataAckAggregator acks, BackfillGovernor backfill, EdgeSessions sessions) {
        this.leader = leader;
        this.warmer = warmer;
        this.acks = acks;
        this.backfill = backfill;
        this.sessions = sessions;
        this.props = props;
        this.kafka = kafka;
        this.mqtt = mqtt;
        this.router = router;
        this.downlink = downlink;
        this.events = events;
        this.ctx = ctx;
        kafka.onStateChange(mqtt::publishState);
        leader.addListener(this::onLeadership);
    }

    /** 리더 변경 (LeaderElector 알림 스레드). */
    private void onLeadership(boolean active) {
        if (active) {
            if (!running) return;
            try {
                mqtt.activate();
                events.emit("ACTIVE", null, "instance " + props.ha().instanceId() + " active: MQTT subscribe + STATE (mode " + leader.mode() + ")");
                if ("kafka".equals(leader.mode())) markLeader("ACQUIRED");
            } catch (Exception e) {
                log.error("MQTT activate failed", e);
                events.emit("ACTIVATE_FAILED", null, e.toString());
            }
        } else {
            mqtt.deactivate("leadership lost");
            acks.clear();
            backfill.reset();
            sessions.onLeadershipLost();
            events.emit("STANDBY", null, "instance " + props.ha().instanceId() + " standby: MQTT disconnected, ack sets dropped");
        }
    }

    /** 리더 선출 토픽에 기록 (관찰용. 선출 자체는 컨슈머 그룹 배정으로 한다). */
    private void markLeader(String event) {
        String body = "{\"bridgeId\":\"" + props.hostId() + "\",\"instanceId\":\"" + props.ha().instanceId()
                + "\",\"event\":\"" + event + "\",\"ts\":" + System.currentTimeMillis() + "}";
        kafka.sendDirect(new org.apache.kafka.clients.producer.ProducerRecord<>(com.myiot.contracts.KafkaTopics.bridgeLeader(props.site()),
                props.site(), body.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }

    @Override
    public void start() {
        running = true;
        Thread.ofPlatform().name("bridge-start").daemon(true).start(this::boot);
    }

    private void boot() {
        try {
            phase = "WAITING_PACKAGE";
            Path file = Path.of(props.kafka().packageFile());
            ConnectionPackage p = null;
            while (running && p == null) {
                if (Files.isReadable(file)) {
                    try {
                        ConnectionPackage c = KafkaConnection.load(file);
                        List<String> errors = KafkaConnection.validate(c, props.site(), props.hostId());
                        if (errors.isEmpty()) {
                            p = c;
                            pkgHash = hash(file);
                        } else phaseDetail = "connection package invalid: " + errors;
                    } catch (Exception e) {
                        phaseDetail = "connection package unreadable: " + e.getMessage();
                    }
                } else phaseDetail = "waiting for " + file + " (콘솔 마법사 3단계에서 접속 패키지를 올린다)";
                if (p == null) {
                    log.warn("{}", phaseDetail);
                    Thread.sleep(5000);
                }
            }
            if (!running) return;
            pkg = p;
            Properties common = KafkaConnection.clientProps(p, Path.of(props.kafka().cert()), Path.of(props.kafka().key()));
            phase = "WAITING_TOPICS";
            waitForTopics(common, p);
            if (!running) return;
            phase = "STARTING";
            phaseDetail = null;
            kafka.start(common, p);
            mqtt.start(router::handle);
            downlink.start(common);
            if ("kafka".equals(leader.mode())) warmer.start(common);
            leader.start(common); // single: 바로 액티브 → MQTT 접속. kafka: 배정받으면 액티브
            phase = "RUNNING";
            events.emit("STARTED", null, "bridge " + props.hostId() + " running (kafka " + p.bootstrapServers() + ", " + p.auth() + ")");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            phase = "FAILED";
            phaseDetail = e.toString();
            log.error("bridge start failed", e);
            events.emit("START_FAILED", null, e.toString());
        }
    }

    /** 토픽은 Kafka 콘솔이 미리 만든다(auto-create off). 패키지의 쓰기·읽기 토픽이 모두 보일 때까지 기다린다. */
    private void waitForTopics(Properties common, ConnectionPackage p) throws InterruptedException {
        List<String> required = new ArrayList<>(p.topics().write());
        required.addAll(p.topics().read());
        // 이중화(kafka 모드)는 리더 선출 토픽도 있어야 한다 (P5 카탈로그가 만든다)
        if ("kafka".equals(leader.mode())) required.add(com.myiot.contracts.KafkaTopics.bridgeLeader(props.site()));
        Properties a = new Properties();
        a.putAll(common);
        a.put("request.timeout.ms", 5000);
        a.put("default.api.timeout.ms", 8000);
        a.put("client.id", props.hostId() + "-admin");
        while (running) {
            try (Admin admin = Admin.create(a)) {
                admin.describeTopics(required).allTopicNames().get(10, TimeUnit.SECONDS);
                log.info("required Kafka topics present: {}", required);
                return;
            } catch (InterruptedException e) {
                throw e;
            } catch (Exception e) {
                Throwable c = e.getCause() != null ? e.getCause() : e;
                phaseDetail = "waiting for Kafka topics at " + p.bootstrapServers() + ": " + c;
                log.warn("{}", phaseDetail);
            }
            Thread.sleep(5000);
        }
    }

    /** 접속 패키지가 바뀌면 끝낸다 → 재시작으로 새 설정 적용. */
    @Scheduled(fixedDelay = 10000, initialDelay = 30000)
    void watchPackage() {
        if (pkgHash == null) return;
        try {
            Path file = Path.of(props.kafka().packageFile());
            if (Files.isReadable(file) && !pkgHash.equals(hash(file))) {
                List<String> errors = KafkaConnection.validate(KafkaConnection.load(file), props.site(), props.hostId());
                if (!errors.isEmpty()) return;
                events.emit("PACKAGE_CHANGED", null, "connection package changed — restarting");
                pkgHash = null;
                Thread.ofPlatform().name("bridge-restart").start(() -> System.exit(org.springframework.boot.SpringApplication.exit(ctx, () -> 0)));
            }
        } catch (Exception e) {
            log.debug("package watch: {}", e.toString());
        }
    }

    private static String hash(Path f) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(f)));
    }

    @Override
    public void stop() {
        running = false;
        phase = "STOPPING";
        downlink.stop();
        mqtt.shutdown();
        warmer.stop();
        leader.stop();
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
    public String phaseDetail() { return phaseDetail; }
    public ConnectionPackage connectionPackage() { return pkg; }
    public long startedAt() { return startedAt; }
}
