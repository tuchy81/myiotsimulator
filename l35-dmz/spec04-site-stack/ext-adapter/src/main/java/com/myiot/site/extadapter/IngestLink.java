package com.myiot.site.extadapter;

import com.hivemq.client.mqtt.MqttGlobalPublishFilter;
import com.hivemq.client.mqtt.datatypes.MqttQos;
import com.hivemq.client.mqtt.lifecycle.MqttClientDisconnectedContext;
import com.hivemq.client.mqtt.mqtt5.Mqtt5AsyncClient;
import com.hivemq.client.mqtt.mqtt5.lifecycle.Mqtt5ClientDisconnectedContext;
import com.hivemq.client.mqtt.mqtt5.message.connect.Mqtt5Connect;
import com.hivemq.client.mqtt.mqtt5.message.publish.Mqtt5Publish;
import com.myiot.contracts.Topics;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 구독 연결 (스펙 04 §7 "구독은 영속 세션, QoS 1"): client id ext-adapter-{site}, cleanStart=false, 세션 만료 1시간.
 * ext/v1/# 과 STATE만 구독한다. 이 연결로는 아무것도 발행하지 않는다.
 * 수신 처리는 단일 스레드에서 순서대로 한다.
 */
public final class IngestLink {
    private static final Logger log = LoggerFactory.getLogger(IngestLink.class);

    private final ExtProperties props;
    private final Mqtt5AsyncClient client;
    private final ExecutorService inbound = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "ext-in");
        t.setDaemon(true);
        return t;
    });
    private final Consumer<Boolean> onConnection;
    private volatile boolean connected;
    private volatile boolean wanted;
    private volatile String lastError;

    public IngestLink(ExtProperties props, MqttSupport mqtt, BiConsumer<String, byte[]> handler, Consumer<Boolean> onConnection) throws Exception {
        this.props = props;
        this.onConnection = onConnection;
        this.client = mqtt.builder(props.clientId())
                .addConnectedListener(ctx -> onConnected())
                .addDisconnectedListener(this::onDisconnected)
                .buildAsync();
        this.client.publishes(MqttGlobalPublishFilter.ALL, (Mqtt5Publish m) -> handler.accept(m.getTopic().toString(), m.getPayloadAsBytes()), inbound);
    }

    public void start() {
        wanted = true;
        client.connect(connectMessage()).whenComplete((ack, err) -> {
            if (err != null) log.warn("initial MQTT connect failed ({}), retrying with backoff", err.toString());
        });
    }

    private static Mqtt5Connect connectMessage() {
        return Mqtt5Connect.builder().cleanStart(false).sessionExpiryInterval(3600).keepAlive(30).build();
    }

    private void onConnected() {
        // 영속 세션이어도 접속마다 다시 구독한다: retained STATE를 다시 받기 위해서다
        client.subscribeWith()
                .addSubscription().topicFilter(ExtTopics.ALL).qos(MqttQos.AT_LEAST_ONCE).applySubscription()
                .addSubscription().topicFilter(Topics.Sparkplug.state(Topics.Sparkplug.hostId(props.group()))).qos(MqttQos.AT_LEAST_ONCE).applySubscription()
                .send()
                .whenComplete((ack, err) -> {
                    if (err != null) {
                        lastError = "subscribe failed: " + err.getMessage();
                        log.warn("subscribe failed: {}", err.toString());
                    } else if (ack.getReasonCodes().stream().anyMatch(rc -> rc.isError())) {
                        // 일부만 거부되면 reason code로 온다 (ACL 거부 = 135)
                        lastError = "subscribe denied: " + ack.getReasonCodes();
                        log.warn("{}", lastError);
                    } else {
                        log.info("subscribed {} and STATE as {}", ExtTopics.ALL, props.clientId());
                    }
                });
        connected = true;
        inbound.execute(() -> onConnection.accept(true));
    }

    private void onDisconnected(MqttClientDisconnectedContext ctx) {
        boolean was = connected;
        connected = false;
        if (was) {
            lastError = "disconnected (" + ctx.getSource() + "): " + ctx.getCause().getMessage();
            log.warn("ingest link {}", lastError);
            inbound.execute(() -> onConnection.accept(false));
        }
        if (!wanted) return;
        if (ctx instanceof Mqtt5ClientDisconnectedContext c5) {
            c5.getReconnector().reconnect(true)
                    .delay(MqttSupport.backoffMs(ctx.getReconnector().getAttempts()), TimeUnit.MILLISECONDS)
                    .connect(connectMessage());
        }
    }

    public void stop() {
        wanted = false;
        try {
            client.disconnect().get(3, TimeUnit.SECONDS);
        } catch (Exception e) {
            log.debug("ingest disconnect: {}", e.toString());
        }
        inbound.shutdown();
    }

    public boolean isConnected() { return connected; }
    public String lastError() { return lastError; }
}
