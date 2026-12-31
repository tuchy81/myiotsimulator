package com.myiot.site.testkit.edgestub;

import com.hivemq.client.mqtt.MqttClient;
import com.hivemq.client.mqtt.MqttClientSslConfig;
import com.hivemq.client.mqtt.MqttClientState;
import com.hivemq.client.mqtt.MqttGlobalPublishFilter;
import com.hivemq.client.mqtt.datatypes.MqttQos;
import com.hivemq.client.mqtt.lifecycle.MqttClientDisconnectedContext;
import com.hivemq.client.mqtt.lifecycle.MqttDisconnectSource;
import com.hivemq.client.mqtt.mqtt5.Mqtt5AsyncClient;
import com.hivemq.client.mqtt.mqtt5.lifecycle.Mqtt5ClientDisconnectedContext;
import com.hivemq.client.mqtt.mqtt5.message.connect.Mqtt5Connect;
import com.hivemq.client.mqtt.mqtt5.message.disconnect.Mqtt5DisconnectReasonCode;
import com.hivemq.client.mqtt.mqtt5.message.publish.Mqtt5Publish;
import com.hivemq.client.mqtt.mqtt5.message.publish.Mqtt5PublishResult;
import com.hivemq.client.mqtt.mqtt5.message.publish.Mqtt5WillPublish;
import com.myiot.contracts.Json;
import com.myiot.contracts.MsgType;
import com.myiot.contracts.Topics;
import com.myiot.contracts.payload.DataAck;
import com.myiot.contracts.payload.StatePayload;
import com.hivemq.client.mqtt.mqtt5.datatypes.Mqtt5UserProperties;
import com.myiot.contracts.sparkplug.SparkplugCodec;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.TrustManagerFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 엣지 1대의 MQTT 5 연결 (스펙 00 §5.1): client id edge-{E}, keepalive 30초, clean start,
 * Will = NDEATH(QoS 1, bdSeq), 재접속은 지수 백오프(1초 → 최대 60초) + 지터 ±20%.
 * 접속 시도마다 bdSeq를 새로 올려 Will을 다시 건다. STATE와 자기 NCMD, 자기 data/ack(B02)를 구독한다.
 */
public final class EdgeConnection implements EdgeCore.Transport {
    private static final Logger log = LoggerFactory.getLogger(EdgeConnection.class);

    private final String group;
    private final String edgeId;
    private final EdgePayloads payloads;
    private final Mqtt5AsyncClient client;
    private volatile EdgeCore core;
    private volatile boolean wanted;
    private volatile boolean stormPending;

    public EdgeConnection(String group, String edgeId, URI broker, EdgeCredentials creds, TrustManagerFactory trust, EdgePayloads payloads) throws Exception {
        this.group = group;
        this.edgeId = edgeId;
        this.payloads = payloads;
        MqttClientSslConfig ssl = MqttClientSslConfig.builder()
                .keyManagerFactory(creds.keyManagerFactory())
                .trustManagerFactory(trust)
                .handshakeTimeout(15, TimeUnit.SECONDS)
                .build();
        this.client = MqttClient.builder()
                .useMqttVersion5()
                .identifier("edge-" + edgeId)
                .serverHost(broker.getHost())
                .serverPort(broker.getPort() > 0 ? broker.getPort() : 8883)
                .sslConfig(ssl)
                .addConnectedListener(ctx -> onConnected())
                .addDisconnectedListener(this::onDisconnected)
                .buildAsync();
        this.client.publishes(MqttGlobalPublishFilter.ALL, this::onMessage);
    }

    public void bind(EdgeCore core) {
        this.core = core;
    }

    public void connect() {
        wanted = true;
        client.connect(connectMessage()).whenComplete((ack, err) -> {
            // 실패하면 disconnected 리스너가 백오프로 다시 시도한다
            if (err != null) log.debug("{} connect failed: {}", edgeId, err.toString());
        });
    }

    /** 끊는다. 브로커가 Will(NDEATH)을 내보내게 한다 (MQTT 5 reason 0x04). reconnectNow면 백오프 없이 바로 다시 붙는다. */
    public void disconnect(boolean reconnectNow) {
        if (reconnectNow) stormPending = true;
        else wanted = false;
        client.disconnectWith().reasonCode(Mqtt5DisconnectReasonCode.DISCONNECT_WITH_WILL_MESSAGE).send()
                .whenComplete((v, err) -> {
                    if (err != null) {
                        stormPending = false; // 붙어 있지 않았다: 진행 중인 백오프 재접속에 맡긴다
                    } else if (reconnectNow) {
                        // 안전망: 리스너의 재접속이 걸리지 않고 완전히 끊긴 채로 남았으면 직접 다시 붙는다
                        CompletableFuture.delayedExecutor(500, TimeUnit.MILLISECONDS).execute(() -> {
                            if (wanted && client.getState() == MqttClientState.DISCONNECTED) connect();
                        });
                    }
                });
    }

    private Mqtt5Connect connectMessage() {
        byte[] will = core.newWill(System.currentTimeMillis());
        return Mqtt5Connect.builder()
                .cleanStart(true)
                .sessionExpiryInterval(0)
                .keepAlive(30)
                .willPublish(Mqtt5WillPublish.builder()
                        .topic(payloads.ndeathTopic())
                        .qos(MqttQos.AT_LEAST_ONCE)
                        .retain(false)
                        .payload(will)
                        .build())
                .build();
    }

    private void onConnected() {
        core.onConnected();
        client.subscribeWith()
                .addSubscription().topicFilter(Topics.Sparkplug.state(Topics.Sparkplug.hostId(group))).qos(MqttQos.AT_LEAST_ONCE).applySubscription()
                .addSubscription().topicFilter(Topics.Sparkplug.node(group, MsgType.NCMD, edgeId)).qos(MqttQos.AT_LEAST_ONCE).applySubscription()
                .addSubscription().topicFilter(Topics.Iiot.dataAck(group, edgeId)).qos(MqttQos.AT_LEAST_ONCE).applySubscription()
                .send()
                .whenComplete((ack, err) -> {
                    // 전부 거부되면 err, 일부만 거부되면 reason code로 온다 (ACL 거부 = 135)
                    if (err != null) core.error("subscribe failed: " + err.getMessage(), System.currentTimeMillis());
                    else if (ack.getReasonCodes().stream().anyMatch(rc -> rc.isError())) core.error("subscribe denied: " + ack.getReasonCodes(), System.currentTimeMillis());
                });
    }

    private void onDisconnected(MqttClientDisconnectedContext ctx) {
        long now = System.currentTimeMillis();
        core.onDisconnected(now);
        boolean storm = stormPending;
        stormPending = false;
        if (ctx.getSource() != MqttDisconnectSource.USER) core.error("disconnected (" + ctx.getSource() + "): " + ctx.getCause().getMessage(), now);
        if (!wanted) return;
        long delay = storm ? 0 : backoffMs(ctx.getReconnector().getAttempts());
        if (ctx instanceof Mqtt5ClientDisconnectedContext c5) {
            c5.getReconnector().reconnect(true).delay(delay, TimeUnit.MILLISECONDS).connect(connectMessage());
        }
    }

    /** 1초부터 두 배씩 최대 60초, 지터 ±20% (스펙 00 §5.1). */
    static long backoffMs(int attempts) {
        long base = Math.min(60_000L, 1000L << Math.min(Math.max(attempts, 0), 6));
        return (long) (base * (0.8 + 0.4 * ThreadLocalRandom.current().nextDouble()));
    }

    private void onMessage(Mqtt5Publish msg) {
        long now = System.currentTimeMillis();
        try {
            var it = Topics.Iiot.parse(msg.getTopic().toString()).orElse(null);
            if (it != null && it.type() == MsgType.DATA_ACK) {
                core.onDataAck(Json.read(msg.getPayloadAsBytes(), DataAck.class), now);
                return;
            }
            var t = Topics.Sparkplug.parse(msg.getTopic().toString()).orElse(null);
            if (t == null) return;
            if (t.type() == MsgType.STATE) {
                StatePayload s = Json.read(msg.getPayloadAsBytes(), StatePayload.class);
                core.onState(s.online(), s.timestamp(), now);
            } else if (t.type() == MsgType.NCMD && SparkplugCodec.isRebirth(SparkplugCodec.decode(msg.getPayloadAsBytes()))) {
                core.onRebirthRequest(now);
            }
        } catch (Exception e) {
            core.error("bad inbound message on " + msg.getTopic() + ": " + e.getMessage(), now);
        }
    }

    /** MQTT 5 User Property를 붙여 발행 (B02 DDATA의 jid·tier). */
    @Override
    public void publish(String topic, byte[] payload, boolean qos1, Map<String, String> userProperties) {
        var b = Mqtt5UserProperties.builder();
        userProperties.forEach(b::add);
        client.publishWith().topic(topic).qos(qos1 ? MqttQos.AT_LEAST_ONCE : MqttQos.AT_MOST_ONCE).payload(payload).userProperties(b.build()).send()
                .whenComplete((r, err) -> {
                    if (err != null) core.error("publish failed: " + err.getMessage(), System.currentTimeMillis());
                });
    }

    @Override
    public void publish(String topic, byte[] payload, boolean qos1) {
        client.publishWith().topic(topic).qos(qos1 ? MqttQos.AT_LEAST_ONCE : MqttQos.AT_MOST_ONCE).payload(payload).send()
                .whenComplete((r, err) -> {
                    if (err != null) core.error("publish failed: " + err.getMessage(), System.currentTimeMillis());
                });
    }

    /** QoS 1로 발행하고 PUBACK reason code를 돌려준다 (ACL 시험 S4-03·S4-04). */
    public CompletableFuture<Map<String, Object>> probe(String topic, byte[] payload) {
        return client.publishWith().topic(topic).qos(MqttQos.AT_LEAST_ONCE).payload(payload).send()
                .orTimeout(10, TimeUnit.SECONDS)
                .handle((r, err) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("edge", edgeId);
                    m.put("topic", topic);
                    if (err != null) {
                        m.put("reasonCode", null);
                        m.put("allowed", false);
                        m.put("error", String.valueOf(err.getMessage() == null ? err : err.getMessage()));
                    } else if (r instanceof Mqtt5PublishResult.Mqtt5Qos1Result q1) {
                        int code = q1.getPubAck().getReasonCode().getCode();
                        m.put("reasonCode", code);
                        m.put("reason", q1.getPubAck().getReasonCode().name());
                        m.put("allowed", code < 0x80);
                    } else {
                        m.put("reasonCode", null);
                        m.put("allowed", r.getError().isEmpty());
                        r.getError().ifPresent(e -> m.put("error", e.getMessage()));
                    }
                    return m;
                });
    }
}
