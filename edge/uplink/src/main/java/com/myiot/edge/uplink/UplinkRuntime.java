package com.myiot.edge.uplink;

import com.hivemq.client.mqtt.MqttClient;
import com.hivemq.client.mqtt.MqttGlobalPublishFilter;
import com.hivemq.client.mqtt.datatypes.MqttQos;
import com.hivemq.client.mqtt.lifecycle.MqttClientDisconnectedContext;
import com.hivemq.client.mqtt.lifecycle.MqttDisconnectSource;
import com.hivemq.client.mqtt.mqtt5.lifecycle.Mqtt5ClientDisconnectedContext;
import com.hivemq.client.mqtt.mqtt5.message.connect.Mqtt5Connect;
import com.hivemq.client.mqtt.mqtt5.Mqtt5AsyncClient;
import com.hivemq.client.mqtt.mqtt5.message.publish.Mqtt5Publish;
import com.hivemq.client.mqtt.mqtt5.message.subscribe.Mqtt5Subscribe;
import com.hivemq.client.mqtt.mqtt5.message.subscribe.Mqtt5Subscription;
import com.myiot.contracts.IdRules;
import com.myiot.contracts.MsgType;
import com.myiot.contracts.Topics;
import com.myiot.contracts.tls.CertIdentity;
import com.myiot.contracts.tls.Pem;
import com.myiot.contracts.tls.TlsMaterial;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * C03 실행부: 인증서에서 {G}·{E}를 얻고, 로컬 버스·사이트 브로커 두 MQTT 연결을 엔진에 잇는다.
 * 엔진은 단일 스레드 실행기에서만 돈다. 브로커 재접속은 클라이언트 reconnector로 하되, 접속마다 bdSeq를 올려 Will을 다시 만든다.
 */
@Component
public class UplinkRuntime {
    private static final Logger log = LoggerFactory.getLogger(UplinkRuntime.class);

    private final ScheduledExecutorService engineExec = Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, "uplink-engine"));
    private final AtomicBoolean stopping = new AtomicBoolean();
    private final MeterRegistry meters;

    @Value("${uplink.broker-url}") String brokerUrl;
    @Value("${uplink.local-bus.url}") String localUrl;
    @Value("${uplink.local-bus.user}") String localUser;
    @Value("${uplink.local-bus.password}") String localPassword;
    @Value("${uplink.cert}") String certPath;
    @Value("${uplink.key}") String keyPath;
    @Value("${uplink.ca}") String caPath;
    @Value("${uplink.buffer-dir}") String bufferDir;
    @Value("${uplink.buffer-max-gb}") double bufferMaxGb;
    @Value("${uplink.replay-rate}") int replayRate;
    @Value("${uplink.test-seq-skip-every}") int seqSkipEvery;

    private UplinkEngine engine;
    private BufferStore buffer;
    private Mqtt5AsyncClient broker;
    private Mqtt5AsyncClient local;
    private volatile long backoffMs = 1000;
    private volatile long currentBdSeq;

    public UplinkRuntime(MeterRegistry meters) {
        this.meters = meters;
    }

    @PostConstruct
    void start() throws Exception {
        // {G}·{E}는 인증서 SAN URI가 유일한 원천이다. 없거나 형식이 틀리면 기동하지 않는다.
        X509Certificate cert = Pem.certificate(Path.of(certPath));
        CertIdentity id = CertIdentity.from(cert);
        if (!IdRules.isNodeId(id.id())) throw new IllegalStateException("certificate id " + id.id() + " is not an edge node id");
        if (System.getenv("IIOT_GROUP_ID") != null || System.getenv("IIOT_EDGE_NODE_ID") != null) {
            log.warn("IIOT_GROUP_ID / IIOT_EDGE_NODE_ID env ignored: identity comes from certificate SAN only");
        }
        log.info("identity from certificate SAN: group={} edge={}", id.group(), id.id());

        buffer = new BufferStore(Path.of(bufferDir), (long) (bufferMaxGb * 1024 * 1024 * 1024));
        engine = new UplinkEngine(id.group(), id.id(), this::publishUplink, this::publishLocal, buffer,
                System::currentTimeMillis, seqSkipEvery, cert.getNotAfter().getTime());
        registerMetrics();

        local = buildLocal();
        local.connectWith().cleanStart(false).sessionExpiryInterval(120).keepAlive(30).send();

        broker = buildBroker(id.id());
        connectBroker();

        int perTick = Math.max(1, replayRate / 10);
        engineExec.scheduleWithFixedDelay(() -> safe(() -> engine.replayStep(perTick)), 100, 100, TimeUnit.MILLISECONDS);
        engineExec.scheduleAtFixedRate(() -> safe(engine::publishHealth), 60, 60, TimeUnit.SECONDS);
    }

    // ---------------------------------------------------------------- 로컬 버스

    private Mqtt5AsyncClient buildLocal() {
        URI u = URI.create(localUrl);
        Mqtt5AsyncClient c = MqttClient.builder().useMqttVersion5()
                .identifier(localUser)
                .serverHost(u.getHost()).serverPort(u.getPort() < 0 ? 1883 : u.getPort())
                .simpleAuth().username(localUser).password(localPassword.getBytes(StandardCharsets.UTF_8)).applySimpleAuth()
                .automaticReconnect().initialDelay(1, TimeUnit.SECONDS).maxDelay(30, TimeUnit.SECONDS).applyAutomaticReconnect()
                .addConnectedListener(ctx -> {
                    log.info("local bus connected {}", localUrl);
                    subscribeLocal();
                })
                .addDisconnectedListener(ctx -> log.warn("local bus disconnected: {}", ctx.getCause().toString()))
                .buildAsync();
        c.publishes(MqttGlobalPublishFilter.ALL, this::onLocalMessage);
        return c;
    }

    private void subscribeLocal() {
        List<String> filters = List.of(Topics.Local.RAW_ALL, Topics.Local.BIRTH_ALL, Topics.Local.CONN_ALL,
                Topics.Local.SYS, Topics.Local.CMD_ACK, Topics.Local.SHADOW_REPORTED);
        subscribe(local, filters).whenComplete((a, e) -> {
            if (e != null) log.error("local subscribe failed: {}", e.toString());
        });
    }

    private void onLocalMessage(Mqtt5Publish p) {
        String topic = p.getTopic().toString();
        byte[] payload = p.getPayloadAsBytes();
        engineExec.execute(() -> safe(() -> {
            if (topic.equals(Topics.Local.CMD_ACK)) engine.onLocalCmdAck(payload);
            else if (topic.equals(Topics.Local.SYS)) engine.onLocalSys(payload);
            else Topics.Local.parse(topic).ifPresent(t -> {
                    if (t.deviceId() == null) return; // shadow/reported는 2차
                    switch (t.kind()) {
                        case "raw" -> engine.onLocalRaw(t.deviceId(), payload);
                        case "birth" -> engine.onLocalBirth(t.deviceId(), payload);
                        case "conn" -> engine.onLocalConn(t.deviceId(), payload);
                        default -> { }
                    }
                });
        }));
    }

    private java.util.concurrent.CompletableFuture<?> publishLocal(String topic, byte[] payload, int qos, boolean retain) {
        return local.publishWith().topic(topic).qos(qos(qos)).retain(retain).payload(payload).send();
    }

    // ---------------------------------------------------------------- 사이트 브로커 (F1)

    private Mqtt5AsyncClient buildBroker(String clientId) throws Exception {
        URI u = URI.create(brokerUrl);
        if (!"mqtts".equals(u.getScheme())) throw new IllegalStateException("IIOT_BROKER_URL must be mqtts://");
        Mqtt5AsyncClient c = MqttClient.builder().useMqttVersion5()
                .identifier(clientId)
                .serverHost(u.getHost()).serverPort(u.getPort() < 0 ? 8883 : u.getPort())
                // 호스트명 검증은 기본(HTTPS 방식)으로 켜져 있다: 서버 인증서 SAN이 접속 주소와 일치해야 한다.
                .sslConfig()
                .keyManagerFactory(TlsMaterial.keyManagerFactory(Path.of(certPath), Path.of(keyPath)))
                .trustManagerFactory(TlsMaterial.trustManagerFactory(Path.of(caPath)))
                .applySslConfig()
                .addConnectedListener(ctx -> onBrokerConnected())
                .addDisconnectedListener(this::onBrokerDisconnected)
                .buildAsync();
        // 전역 수신 흐름은 한 번만 건다. 재접속을 클라이언트 reconnector로 하면 흐름이 끊기지 않는다.
        // (세션을 이어받으면 SUBSCRIBE 전에 기존 구독으로 retained STATE가 먼저 도착하므로 구독별 콜백으로는 놓친다)
        c.publishes(MqttGlobalPublishFilter.ALL, this::onBrokerMessage);
        return c;
    }

    /** 접속마다 bdSeq를 올리고 같은 값으로 Will(NDEATH)을 만든다. */
    private Mqtt5Connect nextConnect() throws Exception {
        long bdSeq = onEngine(engine::nextBdSeq);
        currentBdSeq = bdSeq;
        return Mqtt5Connect.builder().cleanStart(false).sessionExpiryInterval(300).keepAlive(30)
                // 송신 토픽 alias를 쓰지 않는다(브로커 ACL이 항상 전체 토픽을 보게)
                .restrictions().sendTopicAliasMaximum(0).applyRestrictions()
                .willPublish().topic(engine.ndeathTopic()).qos(MqttQos.AT_LEAST_ONCE).retain(false)
                .payload(engine.ndeathPayload(bdSeq)).applyWillPublish()
                .build();
    }

    private void connectBroker() {
        try {
            broker.connect(nextConnect()).whenComplete((ack, err) -> {
                if (err != null) log.warn("site broker connect failed: {}", err.toString()); // 끊김 리스너가 재접속을 맡는다
            });
        } catch (Exception e) {
            throw new IllegalStateException("cannot prepare CONNECT", e);
        }
    }

    private void onBrokerConnected() {
        long bdSeq = currentBdSeq;
        backoffMs = 1000;
        log.info("site broker connected {} (bdSeq={})", brokerUrl, bdSeq);
        engineExec.execute(() -> safe(() -> engine.onConnected(bdSeq)));
        // retained STATE를 다시 받기 위해 접속할 때마다 구독한다
        subscribe(broker, engine.uplinkSubscriptions()).whenComplete((a, e) -> {
            if (e != null) log.error("uplink subscribe failed: {}", e.toString());
        });
    }

    private void onBrokerDisconnected(MqttClientDisconnectedContext ctx) {
        log.warn("site broker disconnected: {}", ctx.getCause() == null ? "-" : ctx.getCause().toString());
        engineExec.execute(() -> safe(engine::onDisconnected));
        if (stopping.get() || ctx.getSource() == MqttDisconnectSource.USER) return;
        long delay = backoffMs;
        backoffMs = Math.min(backoffMs * 2, 30_000);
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
            if (sp.isPresent() && sp.get().type() == MsgType.NCMD && engine.edge().equals(sp.get().edgeNodeId())) {
                engine.onNcmd(payload);
                return;
            }
            Topics.Iiot.parse(topic).ifPresent(t -> {
                if (t.type() == MsgType.CMD_REQ && engine.edge().equals(t.edgeNodeId())) engine.onCmdReq(payload);
                // shadow/desired는 2차: 구독만 한다
            });
        }));
    }

    private java.util.concurrent.CompletableFuture<?> publishUplink(String topic, byte[] payload, int qos, boolean retain) {
        return broker.publishWith().topic(topic).qos(qos(qos)).retain(retain).payload(payload).send();
    }

    // ---------------------------------------------------------------- 공통

    private static java.util.concurrent.CompletableFuture<?> subscribe(Mqtt5AsyncClient c, List<String> filters) {
        List<Mqtt5Subscription> subs = filters.stream()
                .map(f -> Mqtt5Subscription.builder().topicFilter(f).qos(MqttQos.AT_LEAST_ONCE).build()).toList();
        return c.subscribe(Mqtt5Subscribe.builder().addSubscriptions(subs).build());
    }

    private static MqttQos qos(int q) {
        return q == 0 ? MqttQos.AT_MOST_ONCE : MqttQos.AT_LEAST_ONCE;
    }

    public UplinkEngine.Status status() throws Exception {
        return onEngine(engine::status);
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

    private void registerMetrics() {
        Gauge.builder("uplink_state", engine, e -> e.state().ordinal()).description("0=DISCONNECTED 1=WAIT_STATE 2=BIRTHING 3=ONLINE 4=BUFFERING 5=REPLAYING").register(meters);
        Gauge.builder("uplink_buffer_bytes", buffer, BufferStore::bytes).register(meters);
        Gauge.builder("uplink_buffer_rows", buffer, BufferStore::rows).register(meters);
        FunctionCounter.builder("uplink_replay_total", engine.replayed, java.util.concurrent.atomic.AtomicLong::get).register(meters);
        FunctionCounter.builder("uplink_rebirth_total", engine.rebirths, java.util.concurrent.atomic.AtomicLong::get).register(meters);
        FunctionCounter.builder("uplink_local_in_total", engine.localIn, java.util.concurrent.atomic.AtomicLong::get).register(meters);
        FunctionCounter.builder("uplink_collect_errors_total", engine.collectErrors, java.util.concurrent.atomic.AtomicLong::get).register(meters);
        for (String t : List.of("NBIRTH", "DBIRTH", "DDATA", "NDATA", "DDEATH", "CMD_ACK", "CMD_REQ")) {
            var counter = engine.published.computeIfAbsent(t, k -> new java.util.concurrent.atomic.AtomicLong());
            FunctionCounter.builder("uplink_published_total", counter, java.util.concurrent.atomic.AtomicLong::get).tag("type", t).register(meters);
        }
    }

    @PreDestroy
    void stop() {
        stopping.set(true);
        try {
            // 정상 종료(DISCONNECT)는 Will을 발행하지 않으므로 NDEATH를 직접 보낸다
            if (engine != null && broker != null && broker.getState().isConnected()) {
                long bd = onEngine(() -> engine.status().bdSeq());
                broker.publishWith().topic(engine.ndeathTopic()).qos(MqttQos.AT_LEAST_ONCE).payload(engine.ndeathPayload(bd))
                        .send().get(3, TimeUnit.SECONDS);
                broker.disconnect().get(3, TimeUnit.SECONDS);
            }
            if (local != null) local.disconnect();
        } catch (Exception e) {
            log.warn("shutdown: {}", e.toString());
        }
        engineExec.shutdown();
        try {
            engineExec.awaitTermination(5, TimeUnit.SECONDS);
            if (buffer != null) buffer.close();
        } catch (Exception ignored) {
            // 종료 중
        }
    }
}
