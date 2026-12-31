package com.myiot.edge.uplink;

import com.hivemq.client.mqtt.MqttClient;
import com.hivemq.client.mqtt.MqttGlobalPublishFilter;
import com.hivemq.client.mqtt.datatypes.MqttQos;
import com.hivemq.client.mqtt.lifecycle.MqttClientDisconnectedContext;
import com.hivemq.client.mqtt.lifecycle.MqttDisconnectSource;
import com.hivemq.client.mqtt.mqtt5.Mqtt5AsyncClient;
import com.hivemq.client.mqtt.mqtt5.lifecycle.Mqtt5ClientDisconnectedContext;
import com.hivemq.client.mqtt.mqtt5.datatypes.Mqtt5UserProperties;
import com.hivemq.client.mqtt.mqtt5.datatypes.Mqtt5UserPropertiesBuilder;
import com.hivemq.client.mqtt.mqtt5.message.connect.Mqtt5Connect;
import com.hivemq.client.mqtt.mqtt5.message.publish.Mqtt5Publish;
import com.hivemq.client.mqtt.mqtt5.message.subscribe.Mqtt5Subscribe;
import com.hivemq.client.mqtt.mqtt5.message.subscribe.Mqtt5Subscription;
import com.myiot.contracts.IdRules;
import com.myiot.contracts.MsgType;
import com.myiot.contracts.SysMetrics;
import com.myiot.contracts.Topics;
import com.myiot.contracts.tls.CertIdentity;
import com.myiot.contracts.tls.Pem;
import com.myiot.contracts.tls.TlsMaterial;
import com.myiot.edge.common.LocalBus;
import com.myiot.edge.uplink.journal.Journal;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.stereotype.Component;

/**
 * C03 실행부 (스펙 03 §6.1): Identity(인증서 SAN) → 로컬 버스 → 사이트 브로커(mTLS, Will=NDEATH).
 * 엔진은 실행기 한 스레드에서만 돈다. 접속할 때마다 bdSeq를 올려 Will을 다시 만든다.
 */
@Component("ready")
public class UplinkRuntime implements HealthIndicator {
    private static final Logger log = LoggerFactory.getLogger(UplinkRuntime.class);

    private final ScheduledExecutorService engineExec = Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, "uplink-engine"));
    private final AtomicBoolean stopping = new AtomicBoolean();
    private final MeterRegistry meters;

    @Value("${uplink.broker-url}") String brokerUrl;
    @Value("${uplink.local-bus.url}") String localUrl;
    @Value("${uplink.local-bus.user}") String localUser;
    @Value("${uplink.local-bus.password-file}") String localPasswordFile;
    @Value("${uplink.cert}") String certPath;
    @Value("${uplink.key}") String keyPath;
    @Value("${uplink.ca}") String caPath;
    @Value("${uplink.journal.dir}") String journalDir;
    @Value("${uplink.journal.retain-hours}") int retainHours;
    @Value("${uplink.journal.replay-factor}") int replayFactor;
    @Value("${uplink.journal.rewind-seconds}") int rewindSeconds;
    @Value("${uplink.journal.commit-ms:1000}") long commitMs;
    @Value("${uplink.journal.max-bytes}") long maxBytes;
    @Value("${uplink.journal.replay-min-rate}") double replayMinRate;
    @Value("${uplink.test-seq-skip-every}") int seqSkipEvery;
    @Value("${uplink.settings-file:}") String settingsFile;

    private UplinkEngine engine;
    private Journal journal;
    private Mqtt5AsyncClient broker;
    private AckingLocalBus local;
    private volatile long backoffMs = 1000;
    private volatile long currentBdSeq;
    private volatile boolean started;

    public UplinkRuntime(MeterRegistry meters) {
        this.meters = meters;
    }

    @PostConstruct
    void start() throws Exception {
        // {G}·{E}는 인증서 SAN URI에서만 읽는다. 실패하면 기동하지 않는다 (스펙 03 §6.1 Identity).
        X509Certificate cert = Pem.certificate(Path.of(certPath));
        CertIdentity id = CertIdentity.from(cert);
        if (!IdRules.isNodeId(id.id())) throw new IllegalStateException("certificate id " + id.id() + " is not an edge node id");
        if (!Files.isReadable(Path.of(keyPath))) {
            // 운영은 TPM(PKCS#11, /etc/iiot/certs/key.ref)이다. 1차 개발은 PEM 파일 키만 지원한다 (규약 §6).
            throw new IllegalStateException("private key file " + keyPath + " not readable (TPM/PKCS#11 keys are not supported in this build)");
        }
        log.info("identity from certificate SAN: group={} edge={}", id.group(), id.id());

        journal = new Journal(Path.of(journalDir), System::currentTimeMillis, retainHours, maxBytes, null);
        engine = new UplinkEngine(id.group(), id.id(), this::publishUplink, (t, p, q, r, u) -> local.publish(t, p, r),
                journal, System::currentTimeMillis,
                new UplinkEngine.Config(rewindSeconds * 1000L, replayFactor, replayMinRate, seqSkipEvery));
        engine.applySettings(UplinkSettings.load(settingsFile));
        registerMetrics(id.group());

        // 1) 로컬 버스: 영속 세션(만료 3,600초)으로 구독 (스펙 00 §4). PUBACK은 저널 커밋 뒤 (B02, F14)
        local = new AckingLocalBus(localUrl, localUser, localUser, LocalBus.password(localPasswordFile, ""),
                List.of(Topics.Local.RAW_ALL, Topics.Local.BIRTH_ALL, Topics.Local.CONN_ALL, Topics.Local.SYS,
                        Topics.Local.CMD_ACK, Topics.Local.SHADOW_REPORTED),
                3600, this::onLocalMessage);
        Thread t = new Thread(() -> {
            local.connect();
            // 2) 사이트 브로커
            try {
                broker = buildBroker("edge-" + id.id());
                connectBroker();
            } catch (Exception e) {
                log.error("cannot start site broker client", e);
                return;
            }
            started = true;
        }, "uplink-start");
        t.setDaemon(true);
        t.start();

        engineExec.scheduleWithFixedDelay(() -> safe(engine::replayStep), 100, 100, TimeUnit.MILLISECONDS);
        // 저널 커밋 간격 = 엣지 설정 journal.commitMs (IIOT_JOURNAL_COMMIT_MS, 기본 1000, 하한 100. 점검 B-05).
        // 로컬 버스 PUBACK이 기다릴 때의 커밋은 그 1/10 간격이다 (기본 100ms). 500건·PUBACK 50건 즉시 커밋은 그대로다
        long commit = commitInterval(commitMs);
        long flush = Math.max(10, commit / 10);
        log.info("journal commit every {} ms (pending local PUBACK: every {} ms)", commit, flush);
        engineExec.scheduleWithFixedDelay(() -> safe(engine::flushLocalAcks), flush, flush, TimeUnit.MILLISECONDS);
        engineExec.scheduleWithFixedDelay(() -> safe(engine::commitTick), commit, commit, TimeUnit.MILLISECONDS);
        engineExec.scheduleWithFixedDelay(() -> safe(() -> engine.tickSecond(false)), 1, 1, TimeUnit.SECONDS);
        engineExec.scheduleWithFixedDelay(() -> safe(engine::maintain), 5, 30, TimeUnit.SECONDS);
    }

    /** journal.commitMs → 커밋 간격(ms). 계약 검증기의 하한(100)보다 작거나 잘못된 값은 100으로 올린다. */
    static long commitInterval(long commitMs) {
        return Math.max(100, commitMs);
    }

    /** 준비 상태: 저널이 열렸고 로컬 버스에 붙었다. 사이트 브로커 끊김은 정상 동작(HOLD)이므로 보지 않는다. */
    @Override
    public Health health() {
        boolean ok = started && local != null && local.isConnected();
        return (ok ? Health.up() : Health.down()).withDetail("journalState", engine == null ? "-" : engine.state().name())
                .withDetail("brokerConnected", broker != null && broker.getState().isConnected())
                .withDetail("uplinkMode", engine == null || engine.stats() == null ? "-" : engine.stats().uplinkMode())
                .withDetail("ackMode", engine != null && engine.stats() != null && engine.stats().ackMode()).build();
    }

    // ---------------------------------------------------------------- 로컬 버스

    private void onLocalMessage(String topic, byte[] payload, Runnable ack) {
        engineExec.execute(() -> safe(() -> engine.localReceived(ack, () -> {
            switch (topic) {
                case Topics.Local.CMD_ACK -> engine.onLocalCmdAck(payload);
                case Topics.Local.SYS -> engine.onLocalSys(payload);
                case Topics.Local.SHADOW_REPORTED -> engine.onLocalShadowReported(payload);
                default -> {
                    var t = Topics.Local.parse(topic);
                    if (t.isEmpty() || t.get().deviceId() == null) {
                        engine.errors.incrementAndGet(); // device_id 형식 위반 (스펙 03 §6.3)
                        return;
                    }
                    switch (t.get().kind()) {
                        case "raw" -> engine.onLocalRaw(t.get().deviceId(), payload);
                        case "birth" -> engine.onLocalBirth(t.get().deviceId(), payload);
                        case "conn" -> engine.onLocalConn(t.get().deviceId(), payload);
                        default -> { }
                    }
                }
            }
        })));
    }

    // ---------------------------------------------------------------- 사이트 브로커 (IF-3)

    private Mqtt5AsyncClient buildBroker(String clientId) throws Exception {
        URI u = URI.create(brokerUrl);
        if (!"mqtts".equals(u.getScheme())) throw new IllegalStateException("IIOT_BROKER_URL must be mqtts://");
        Mqtt5AsyncClient c = MqttClient.builder().useMqttVersion5()
                .identifier(clientId)
                .serverHost(u.getHost()).serverPort(u.getPort() < 0 ? 8883 : u.getPort())
                // 호스트 이름 검증은 기본으로 켜져 있다: 서버 인증서 SAN이 접속 주소와 같아야 한다 (스펙 00 §5.1)
                .sslConfig()
                .keyManagerFactory(TlsMaterial.keyManagerFactory(Path.of(certPath), Path.of(keyPath)))
                .trustManagerFactory(TlsMaterial.trustManagerFactory(Path.of(caPath)))
                .protocols(List.of("TLSv1.3", "TLSv1.2"))
                .applySslConfig()
                .addConnectedListener(ctx -> onBrokerConnected())
                .addDisconnectedListener(this::onBrokerDisconnected)
                .buildAsync();
        c.publishes(MqttGlobalPublishFilter.ALL, this::onBrokerMessage);
        return c;
    }

    /** 접속마다 bdSeq를 올리고 같은 값으로 Will(NDEATH, QoS 1)을 만든다. */
    private Mqtt5Connect nextConnect() throws Exception {
        long bdSeq = onEngine(engine::nextBdSeq);
        currentBdSeq = bdSeq;
        return Mqtt5Connect.builder().cleanStart(true).sessionExpiryInterval(0).keepAlive(30)
                .restrictions().sendTopicAliasMaximum(0).applyRestrictions()
                .willPublish().topic(engine.ndeathTopic()).qos(MqttQos.AT_LEAST_ONCE).retain(false)
                .payload(engine.ndeathPayload(bdSeq)).applyWillPublish()
                .build();
    }

    private void connectBroker() throws Exception {
        broker.connect(nextConnect()).whenComplete((ack, err) -> {
            if (err != null) log.warn("site broker connect failed: {}", err.toString()); // 끊김 리스너가 재접속을 맡는다
        });
    }

    private void onBrokerConnected() {
        long bdSeq = currentBdSeq;
        backoffMs = 1000;
        log.info("site broker connected {} (bdSeq={})", brokerUrl, bdSeq);
        engineExec.execute(() -> safe(() -> engine.onConnected(bdSeq)));
        // 토픽마다 따로 구독한다: ACL이 data/ack를 아직 허용하지 않는 사이트(N-1)에서도 나머지는 붙는다
        for (String f : engine.uplinkSubscriptions()) {
            broker.subscribe(Mqtt5Subscribe.builder().addSubscription(Mqtt5Subscription.builder().topicFilter(f)
                    .qos(MqttQos.AT_LEAST_ONCE).build()).build()).whenComplete((a, e) -> {
                if (e != null) log.warn("uplink subscribe {} failed: {}", f, e.toString());
            });
        }
    }

    /** 재접속: 지수 백오프 1초–60초, 지터 ±20% (스펙 00 §5.1). */
    private void onBrokerDisconnected(MqttClientDisconnectedContext ctx) {
        log.warn("site broker disconnected: {}", ctx.getCause() == null ? "-" : ctx.getCause().toString());
        engineExec.execute(() -> safe(engine::onDisconnected));
        if (stopping.get() || ctx.getSource() == MqttDisconnectSource.USER) return;
        long delay = (long) (backoffMs * (0.8 + 0.4 * ThreadLocalRandom.current().nextDouble()));
        backoffMs = Math.min(backoffMs * 2, 60_000);
        try {
            ((Mqtt5ClientDisconnectedContext) ctx).getReconnector()
                    .connect(nextConnect()).reconnect(true).delay(delay, TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            log.error("cannot prepare reconnect CONNECT: {}", e.toString());
            ctx.getReconnector().reconnect(true).delay(delay, TimeUnit.MILLISECONDS);
        }
    }

    private void onBrokerMessage(Mqtt5Publish p) {
        String topic = p.getTopic().toString();
        byte[] payload = p.getPayloadAsBytes();
        engineExec.execute(() -> safe(() -> {
            if (topic.equals(engine.stateTopic())) {
                engine.onState(payload);
                return;
            }
            var sp = Topics.Sparkplug.parse(topic);
            if (sp.isPresent()) {
                if (sp.get().type() == MsgType.NCMD && engine.edge().equals(sp.get().edgeNodeId())) engine.onNcmd(payload);
                return;
            }
            Topics.Iiot.parse(topic).ifPresent(t -> {
                if (!engine.edge().equals(t.edgeNodeId())) return;
                if (t.type() == MsgType.CMD_REQ) engine.onCmdReq(payload);
                else if (t.type() == MsgType.SHADOW_DESIRED) engine.onShadowDesired(payload);
                else if (t.type() == MsgType.DATA_ACK) engine.onDataAck(payload);
            });
        }));
    }

    /** MQTT 5 발행. userProperties는 DDATA의 jid·tier (B02, INTERFACES §3). */
    private CompletableFuture<?> publishUplink(String topic, byte[] payload, int qos, boolean retain, Map<String, String> userProperties) {
        if (broker == null) return CompletableFuture.completedFuture(null);
        var b = broker.publishWith().topic(topic).qos(qos == 0 ? MqttQos.AT_MOST_ONCE : MqttQos.AT_LEAST_ONCE)
                .retain(retain).payload(payload);
        if (userProperties != null && !userProperties.isEmpty()) {
            Mqtt5UserPropertiesBuilder ub = Mqtt5UserProperties.builder();
            userProperties.forEach(ub::add);
            b.userProperties(ub.build());
        }
        return b.send();
    }

    // ---------------------------------------------------------------- 공통

    public UplinkEngine.Status status() throws Exception {
        return onEngine(engine::status);
    }

    public UplinkStats stats() {
        return engine.stats();
    }

    private <T> T onEngine(Callable<T> c) throws Exception {
        return engineExec.submit(c).get(5, TimeUnit.SECONDS);
    }

    private static void safe(Runnable r) {
        try {
            r.run();
        } catch (RuntimeException e) {
            log.error("engine error", e);
        }
    }

    /** 운영 지표 (스펙 00 §10): iiot_uplink_*, 라벨 site·component·instance. */
    private void registerMetrics(String site) {
        meters.config().commonTags("site", site);
        Gauge.builder("iiot_uplink_journal_state", engine, e -> e.state().ordinal()).description("0=LIVE 1=HOLD 2=REPLAY 3=CONGESTED").register(meters);
        Gauge.builder("iiot_uplink_sampling_divisor", engine, e -> e.stats().samplingDivisor()).register(meters);
        Gauge.builder("iiot_uplink_journal_unacked", engine, e -> e.stats().journalUnacked()).register(meters);
        Gauge.builder("iiot_uplink_journal_unsent", engine, e -> e.stats().journalUnsent()).register(meters);
        Gauge.builder("iiot_uplink_journal_complete_until_ts", engine, e -> e.stats().journalCompleteUntilTs()).register(meters);
        Gauge.builder("iiot_uplink_ack_rtt_p95_ms", engine, e -> e.stats().ackRttP95Ms()).register(meters);
        Gauge.builder("iiot_uplink_buffer_full_warn", engine, e -> e.stats().bufferFullWarn() ? 1 : 0).register(meters);
        Gauge.builder("iiot_uplink_ack_mode", engine, e -> e.stats().ackMode() ? 1 : 0).register(meters);
        FunctionCounter.builder("iiot_uplink_journal_resent_total", engine.resent, AtomicLong::get).register(meters);
        FunctionCounter.builder("iiot_uplink_localbus_dropped_total", engine.localbusDropped, AtomicLong::get).register(meters);
        FunctionCounter.builder("iiot_uplink_data_ack_total", engine.dataAcks, AtomicLong::get).register(meters);
        Gauge.builder("iiot_uplink_" + SysMetrics.BUFFER_BYTES, engine, e -> e.stats().bufferBytes()).register(meters);
        Gauge.builder("iiot_uplink_buffer_remain_hours", engine, e -> e.stats().bufferRemainH()).register(meters);
        Gauge.builder("iiot_uplink_buffer_oldest_age_seconds", engine, e -> e.stats().bufferOldestAgeS()).register(meters);
        Gauge.builder("iiot_uplink_replay_rate", engine, e -> e.stats().replayRate()).register(meters);
        Gauge.builder("iiot_uplink_journal_bytes", journal, Journal::totalBytes).register(meters);
        FunctionCounter.builder("iiot_uplink_buffer_dropped_total", engine, e -> e.stats().bufferDroppedTotal()).register(meters);
        FunctionCounter.builder("iiot_uplink_replayed_total", engine.replayed, AtomicLong::get).register(meters);
        FunctionCounter.builder("iiot_uplink_rebirth_total", engine.rebirths, AtomicLong::get).register(meters);
        FunctionCounter.builder("iiot_uplink_local_in_total", engine.localIn, AtomicLong::get).register(meters);
        FunctionCounter.builder("iiot_uplink_errors_total", engine.errors, AtomicLong::get).register(meters);
        for (String t : List.of("NBIRTH", "DBIRTH", "DDATA", "NDATA", "DDEATH", "CMD_ACK", "CMD_REQ")) {
            AtomicLong counter = engine.published.computeIfAbsent(t, k -> new AtomicLong());
            FunctionCounter.builder("iiot_uplink_published_total", counter, AtomicLong::get).tag("type", t).register(meters);
        }
    }

    @PreDestroy
    void stop() {
        stopping.set(true);
        try {
            // 저널을 먼저 커밋해 PUBACK을 내보낸다 (로컬 버스를 닫기 전에)
            engineExec.submit(() -> safe(engine::tickSecond)).get(3, TimeUnit.SECONDS);
        } catch (Exception ignored) {
            // 종료 중
        }
        try {
            // 정상 종료(DISCONNECT)에는 Will이 나가지 않으므로 NDEATH를 직접 보낸다
            if (engine != null && broker != null && broker.getState().isConnected()) {
                broker.publishWith().topic(engine.ndeathTopic()).qos(MqttQos.AT_LEAST_ONCE).payload(engine.ndeathPayload(currentBdSeq))
                        .send().get(3, TimeUnit.SECONDS);
                broker.disconnect().get(3, TimeUnit.SECONDS);
            }
            if (local != null) local.close();
        } catch (Exception e) {
            log.warn("shutdown: {}", e.toString());
        }
        try {
            engineExec.submit(() -> safe(engine::tickSecond)).get(3, TimeUnit.SECONDS);
        } catch (Exception ignored) {
            // 종료 중
        }
        engineExec.shutdown();
        try {
            engineExec.awaitTermination(5, TimeUnit.SECONDS);
            if (journal != null) journal.close();
        } catch (Exception ignored) {
            // 종료 중
        }
    }
}
