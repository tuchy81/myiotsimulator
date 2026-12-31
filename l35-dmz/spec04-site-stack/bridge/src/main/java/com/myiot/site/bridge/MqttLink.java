package com.myiot.site.bridge;

import com.hivemq.client.mqtt.MqttClient;
import com.hivemq.client.mqtt.MqttClientSslConfig;
import com.hivemq.client.mqtt.MqttGlobalPublishFilter;
import com.hivemq.client.mqtt.datatypes.MqttQos;
import com.hivemq.client.mqtt.mqtt5.Mqtt5AsyncClient;
import com.hivemq.client.mqtt.mqtt5.lifecycle.Mqtt5ClientDisconnectedContext;
import com.hivemq.client.mqtt.mqtt5.message.connect.Mqtt5Connect;
import com.hivemq.client.mqtt.mqtt5.message.publish.Mqtt5Publish;
import com.hivemq.client.mqtt.mqtt5.message.publish.Mqtt5PublishResult;
import com.hivemq.client.mqtt.mqtt5.message.publish.Mqtt5WillPublish;
import com.myiot.contracts.Json;
import com.myiot.contracts.Topics;
import com.myiot.contracts.payload.StatePayload;
import com.myiot.contracts.tls.TlsMaterial;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 사이트 브로커 연결 (bridge 리스너 8884, mTLS, clientId = bridge-{G}) (스펙 04 §4.1, §5.2 STATE).
 * STATE 규칙: 접속 시 Will(offline)을 걸고, 구독을 마친 뒤 online을 retain으로 발행한다.
 * 한 연결 동안 Will·online·offline은 같은 timestamp(연결 시각)를 쓴다. 엣지는 더 오래된 timestamp만 무시한다.
 */
@Component
public class MqttLink {
    private static final Logger log = LoggerFactory.getLogger(MqttLink.class);

    private final BridgeProperties props;
    private final BridgeEvents events;
    private final ExecutorService inbound = Executors.newSingleThreadExecutor(r -> new Thread(r, "mqtt-in"));
    private volatile Mqtt5AsyncClient client;
    private volatile Consumer<Mqtt5Publish> handler;
    private volatile boolean connected;
    private volatile long stateTs;
    private volatile Boolean lastStateOnline;
    private volatile long lastStatePublishedAt;
    private volatile boolean wantOnline = true;
    private volatile String stateReason;
    private volatile long connectedAt;
    // iiot_bridge_state_offline_seconds_total 계산용
    private final long startedAt = System.currentTimeMillis();
    private volatile long onlineSince;
    private volatile long onlineAccumMs;

    public MqttLink(BridgeProperties props, BridgeEvents events, MeterRegistry meters) {
        this.props = props;
        this.events = events;
        meters.gauge("iiot.bridge.state.online", this, l -> l.isStateOnline() ? 1 : 0);
        FunctionCounter.builder("iiot.bridge.state.offline.seconds", this, MqttLink::offlineSeconds).register(meters);
    }

    /**
     * handler를 등록한다. 연결은 activate()가 만든다(리더일 때만, B03).
     * handler는 단일 스레드에서 수신 순서대로 호출된다(엣지별 순서 보존). handler가 publish.acknowledge()를 책임진다.
     */
    public void start(Consumer<Mqtt5Publish> handler) {
        this.handler = handler;
    }

    /** 액티브가 되었을 때: 새 클라이언트로 접속(Will 포함)·구독·STATE online. Client ID는 두 인스턴스가 같다(bridge-{site}). */
    public synchronized void activate() throws Exception {
        if (client != null) return;
        if (handler == null) throw new IllegalStateException("MqttLink.start(handler) first");
        MqttClientSslConfig ssl = MqttClientSslConfig.builder()
                .keyManagerFactory(TlsMaterial.keyManagerFactory(Path.of(props.cert()), Path.of(props.key())))
                .trustManagerFactory(TlsMaterial.trustManagerFactory(Path.of(props.ca())))
                .handshakeTimeout(10, TimeUnit.SECONDS)
                .build();
        var uri = props.mqttUri();
        stateTs = System.currentTimeMillis();
        Mqtt5AsyncClient[] self = new Mqtt5AsyncClient[1];
        self[0] = MqttClient.builder()
                .useMqttVersion5()
                .identifier(props.hostId())
                .serverHost(uri.getHost())
                .serverPort(uri.getPort() > 0 ? uri.getPort() : 8884)
                .sslConfig(ssl)
                .automaticReconnect().initialDelay(1, TimeUnit.SECONDS).maxDelay(30, TimeUnit.SECONDS).applyAutomaticReconnect()
                .addConnectedListener(ctx -> inbound.execute(() -> {
                    if (client == self[0]) onConnected();
                }))
                .addDisconnectedListener(ctx -> {
                    if (client != self[0]) return; // 비활성화된 이전 클라이언트
                    boolean was = connected;
                    connected = false;
                    markOnline(false);
                    if (was) events.emit("MQTT_DISCONNECTED", null, String.valueOf(ctx.getCause().getMessage()));
                    // 재접속마다 새 timestamp로 Will을 다시 건다
                    stateTs = System.currentTimeMillis();
                    if (ctx instanceof Mqtt5ClientDisconnectedContext c5) c5.getReconnector().connect(connectMessage(stateTs));
                })
                .buildAsync();
        client = self[0];
        client.publishes(MqttGlobalPublishFilter.ALL, handler, inbound, true);
        client.connect(connectMessage(stateTs)).whenComplete((ack, err) -> {
            if (err != null) log.warn("initial MQTT connect failed ({}), auto-reconnect continues", err.toString());
        });
    }

    /**
     * 리더를 잃었을 때: 즉시 연결을 끊는다(이중 액티브 방지, B03). 정상 DISCONNECT라 Will(offline)은 나가지 않고
     * retained STATE는 그대로 둔다 — 새 액티브가 더 새로운 timestamp로 online을 발행한다. 세션(cleanStart=false)은 브로커에 남아
     * 같은 Client ID로 붙는 새 액티브가 큐를 이어받는다.
     */
    public void deactivate(String reason) {
        Mqtt5AsyncClient c;
        synchronized (this) {
            c = client;
            client = null;
            boolean was = connected;
            connected = false;
            markOnline(false);
            if (c == null) return;
            if (was) events.emit("MQTT_DISCONNECTED", null, "leadership lost — disconnecting (" + reason + ")");
        }
        try {
            c.disconnect().get(3, TimeUnit.SECONDS);
        } catch (Exception e) {
            log.debug("disconnect on leadership loss: {}", e.toString());
        }
    }

    private Mqtt5Connect connectMessage(long ts) {
        return Mqtt5Connect.builder()
                .cleanStart(false)
                .sessionExpiryInterval(300)
                .keepAlive(30)
                .willPublish(Mqtt5WillPublish.builder()
                        .topic(Topics.Sparkplug.state(props.hostId()))
                        .qos(MqttQos.AT_LEAST_ONCE)
                        .retain(true)
                        .payload(Json.write(new StatePayload(false, ts)))
                        .build())
                .build();
    }

    private void onConnected() {
        String g = props.group();
        try {
            client.subscribeWith()
                    .addSubscription().topicFilter(Topics.Sparkplug.groupFilter(g)).qos(MqttQos.AT_LEAST_ONCE).applySubscription()
                    .addSubscription().topicFilter(Topics.Iiot.cmdAckFilter(g)).qos(MqttQos.AT_LEAST_ONCE).applySubscription()
                    .addSubscription().topicFilter(Topics.Iiot.shadowReportedFilter(g)).qos(MqttQos.AT_LEAST_ONCE).applySubscription()
                    .send().get(10, TimeUnit.SECONDS)
                    .getReasonCodes().forEach(rc -> {
                        if (rc.isError()) events.emit("SUBSCRIBE_DENIED", null, rc.toString());
                    });
            connected = true;
            connectedAt = System.currentTimeMillis();
            events.emit("MQTT_CONNECTED", null, "connected to " + props.mqttUrl() + " as " + props.hostId());
            publishState(wantOnline, stateReason);
        } catch (Exception e) {
            log.error("subscribe after connect failed", e);
        }
    }

    /** STATE 발행 (QoS 1, retain). 현재 연결의 timestamp를 쓴다. 연결이 없으면 원하는 상태만 기억했다가 접속 뒤 발행한다. */
    public CompletableFuture<Mqtt5PublishResult> publishState(boolean online, String reason) {
        wantOnline = online;
        stateReason = online ? null : reason;
        Mqtt5AsyncClient c = client;
        if (c == null || !connected) return CompletableFuture.failedFuture(new IllegalStateException("MQTT not connected"));
        return c.publishWith()
                .topic(Topics.Sparkplug.state(props.hostId()))
                .qos(MqttQos.AT_LEAST_ONCE)
                .retain(true)
                .payload(Json.write(new StatePayload(online, stateTs)))
                .send()
                .whenComplete((r, err) -> {
                    if (err == null && r.getError().isEmpty()) {
                        Boolean prev = lastStateOnline;
                        lastStateOnline = online;
                        lastStatePublishedAt = System.currentTimeMillis();
                        markOnline(online);
                        if (!Boolean.valueOf(online).equals(prev)) {
                            events.emit("STATE", null, "STATE " + (online ? "online" : "offline") + " (timestamp " + stateTs + ")"
                                    + (reason == null || online ? "" : " — " + reason));
                        }
                    } else {
                        events.emit("STATE_PUBLISH_FAILED", null, String.valueOf(err != null ? err : r.getError().get()));
                    }
                });
    }

    /** 지금 원하는 상태(online/offline)를 같은 timestamp로 다시 발행한다. */
    public CompletableFuture<Mqtt5PublishResult> republishState() {
        return publishState(wantOnline, stateReason);
    }

    public CompletableFuture<Mqtt5PublishResult> publish(String topic, byte[] payload, MqttQos qos, boolean retain) {
        Mqtt5AsyncClient c = client;
        if (c == null || !connected) return CompletableFuture.failedFuture(new IllegalStateException("MQTT not connected"));
        return c.publishWith().topic(topic).qos(qos).retain(retain).payload(payload).send();
    }

    public void shutdown() {
        Mqtt5AsyncClient c = client;
        if (c == null) {
            inbound.shutdown();
            return;
        }
        try {
            if (connected) publishState(false, "shutdown").get(3, TimeUnit.SECONDS);
            client = null;
            c.disconnect().get(3, TimeUnit.SECONDS);
        } catch (Exception e) {
            log.warn("graceful MQTT shutdown incomplete: {}", e.toString());
        }
        inbound.shutdown();
    }

    private synchronized void markOnline(boolean online) {
        long now = System.currentTimeMillis();
        if (online && onlineSince == 0) onlineSince = now;
        else if (!online && onlineSince != 0) {
            onlineAccumMs += now - onlineSince;
            onlineSince = 0;
        }
    }

    private synchronized double offlineSeconds() {
        long now = System.currentTimeMillis();
        long online = onlineAccumMs + (onlineSince == 0 ? 0 : now - onlineSince);
        return Math.max(0, (now - startedAt - online) / 1000.0);
    }

    public boolean isConnected() { return connected; }
    public boolean isStateOnline() { return connected && Boolean.TRUE.equals(lastStateOnline); }
    public Boolean lastStateOnline() { return lastStateOnline; }
    public String stateReason() { return stateReason; }
    public long stateTimestamp() { return stateTs; }
    public long lastStatePublishedAt() { return lastStatePublishedAt; }
    public long connectedAt() { return connectedAt; }
}
