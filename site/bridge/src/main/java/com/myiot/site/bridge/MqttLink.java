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
 * 사이트 브로커 연결 (mTLS, clientId = bridge-{G}). 브리지가 연결을 연다.
 * STATE 규칙: 한 연결 동안 Will(offline)·online·offline 모두 같은 timestamp(연결 시각)를 쓴다.
 * 엣지는 "이전보다 오래된 timestamp"만 무시하므로, 연결이 끊긴 뒤 브로커가 내보내는 Will도 엣지가 받아들인다.
 */
@Component
public class MqttLink {
    private static final Logger log = LoggerFactory.getLogger(MqttLink.class);

    private final BridgeProperties props;
    private final BridgeEvents events;
    private final ExecutorService inbound = Executors.newSingleThreadExecutor(r -> new Thread(r, "mqtt-in"));
    private volatile Mqtt5AsyncClient client;
    private volatile boolean connected;
    private volatile long stateTs;
    private volatile Boolean lastStateOnline;
    private volatile long lastStatePublishedAt;
    private volatile boolean wantOnline = true;
    private volatile long connectedAt;

    public MqttLink(BridgeProperties props, BridgeEvents events, MeterRegistry meters) {
        this.props = props;
        this.events = events;
        meters.gauge("bridge_state_online", this, l -> Boolean.TRUE.equals(l.lastStateOnline) && l.connected ? 1 : 0);
    }

    /** handler는 단일 스레드에서 수신 순서대로 호출된다. handler가 publish.acknowledge()를 책임진다. */
    public void start(Consumer<Mqtt5Publish> handler) throws Exception {
        MqttClientSslConfig ssl = MqttClientSslConfig.builder()
                .keyManagerFactory(TlsMaterial.keyManagerFactory(Path.of(props.cert()), Path.of(props.key())))
                .trustManagerFactory(TlsMaterial.trustManagerFactory(Path.of(props.ca())))
                .handshakeTimeout(10, TimeUnit.SECONDS)
                .build();
        var uri = props.mqttUri();
        stateTs = System.currentTimeMillis();
        client = MqttClient.builder()
                .useMqttVersion5()
                .identifier(props.hostId())
                .serverHost(uri.getHost())
                .serverPort(uri.getPort() > 0 ? uri.getPort() : 8883)
                .sslConfig(ssl)
                .automaticReconnect().initialDelay(1, TimeUnit.SECONDS).maxDelay(30, TimeUnit.SECONDS).applyAutomaticReconnect()
                .addConnectedListener(ctx -> inbound.execute(this::onConnected))
                .addDisconnectedListener(ctx -> {
                    boolean was = connected;
                    connected = false;
                    if (was) events.emit("MQTT_DISCONNECTED", null, String.valueOf(ctx.getCause().getMessage()));
                    // 재접속마다 새 timestamp로 Will을 다시 건다
                    stateTs = System.currentTimeMillis();
                    if (ctx instanceof Mqtt5ClientDisconnectedContext c5) c5.getReconnector().connect(connectMessage(stateTs));
                })
                .buildAsync();
        client.publishes(MqttGlobalPublishFilter.ALL, handler, inbound, true);
        client.connect(connectMessage(stateTs)).whenComplete((ack, err) -> {
            if (err != null) log.warn("initial MQTT connect failed ({}), auto-reconnect continues", err.toString());
        });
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
            publishState(wantOnline);
        } catch (Exception e) {
            log.error("subscribe after connect failed", e);
        }
    }

    /** STATE 발행 (QoS 1, retain). 현재 연결의 timestamp를 쓴다. */
    public CompletableFuture<Mqtt5PublishResult> publishState(boolean online) {
        wantOnline = online;
        if (client == null || !connected) return CompletableFuture.failedFuture(new IllegalStateException("MQTT not connected"));
        return client.publishWith()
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
                        if (!Boolean.valueOf(online).equals(prev)) {
                            events.emit("STATE", null, "STATE " + (online ? "online" : "offline") + " (timestamp " + stateTs + ")");
                        }
                    } else {
                        events.emit("STATE_PUBLISH_FAILED", null, String.valueOf(err != null ? err : r.getError().get()));
                    }
                });
    }

    public CompletableFuture<Mqtt5PublishResult> publish(String topic, byte[] payload, MqttQos qos) {
        if (client == null || !connected) return CompletableFuture.failedFuture(new IllegalStateException("MQTT not connected"));
        return client.publishWith().topic(topic).qos(qos).retain(false).payload(payload).send();
    }

    public void shutdown() {
        if (client == null) return;
        try {
            if (connected) publishState(false).get(3, TimeUnit.SECONDS);
            client.disconnect().get(3, TimeUnit.SECONDS);
        } catch (Exception e) {
            log.warn("graceful MQTT shutdown incomplete: {}", e.toString());
        }
        inbound.shutdown();
    }

    public boolean isConnected() { return connected; }
    public Boolean lastStateOnline() { return lastStateOnline; }
    public long stateTimestamp() { return stateTs; }
    public long lastStatePublishedAt() { return lastStatePublishedAt; }
    public long connectedAt() { return connectedAt; }
}
