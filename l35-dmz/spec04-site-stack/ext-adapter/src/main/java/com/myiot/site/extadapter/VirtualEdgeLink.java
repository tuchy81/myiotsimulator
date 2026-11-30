package com.myiot.site.extadapter;

import com.hivemq.client.mqtt.MqttGlobalPublishFilter;
import com.hivemq.client.mqtt.datatypes.MqttQos;
import com.hivemq.client.mqtt.lifecycle.MqttClientDisconnectedContext;
import com.hivemq.client.mqtt.mqtt5.Mqtt5AsyncClient;
import com.hivemq.client.mqtt.mqtt5.lifecycle.Mqtt5ClientDisconnectedContext;
import com.hivemq.client.mqtt.mqtt5.message.connect.Mqtt5Connect;
import com.hivemq.client.mqtt.mqtt5.message.disconnect.Mqtt5DisconnectReasonCode;
import com.hivemq.client.mqtt.mqtt5.message.publish.Mqtt5Publish;
import com.hivemq.client.mqtt.mqtt5.message.publish.Mqtt5WillPublish;
import com.myiot.contracts.sparkplug.SparkplugCodec;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 가상 엣지 1개의 발행 전용 연결 (client id ext-adapter-{site}-{virtualEdge}).
 * 가상 엣지마다 연결을 따로 두는 까닭: Will(NDEATH, bdSeq)을 엣지마다 걸어야 하기 때문이다.
 * 구독은 자기 NCMD(Rebirth)뿐이다. 하향 명령 토픽(iiot/v1 cmd·shadow, DCMD)은 다루지 않는다 (스펙 04 §7 MUST).
 */
public final class VirtualEdgeLink implements VirtualEdge.Transport {
    private static final Logger log = LoggerFactory.getLogger(VirtualEdgeLink.class);

    private final Mqtt5AsyncClient client;
    private final Consumer<String> onError;
    private volatile VirtualEdge core;
    private volatile boolean wanted;

    public VirtualEdgeLink(MqttSupport mqtt, String clientId, Consumer<String> onError) throws Exception {
        this.onError = onError;
        this.client = mqtt.builder(clientId)
                .addConnectedListener(ctx -> onConnected())
                .addDisconnectedListener(this::onDisconnected)
                .buildAsync();
        this.client.publishes(MqttGlobalPublishFilter.ALL, this::onMessage);
    }

    public void start(VirtualEdge core) {
        this.core = core;
        this.wanted = true;
        client.connect(connectMessage()).whenComplete((ack, err) -> {
            // 실패하면 disconnected 리스너가 백오프로 다시 시도한다
            if (err != null) log.debug("{} connect failed: {}", core.edgeId(), err.toString());
        });
    }

    /** 소스가 꺼지거나 지워졌다: 브로커가 Will(NDEATH)을 내보내도록 끊는다 (MQTT 5 reason 0x04). */
    public void stop() {
        wanted = false;
        client.disconnectWith().reasonCode(Mqtt5DisconnectReasonCode.DISCONNECT_WITH_WILL_MESSAGE).send()
                .whenComplete((v, err) -> {
                    if (err != null) log.debug("{} disconnect: {}", core.edgeId(), err.toString());
                });
    }

    private Mqtt5Connect connectMessage() {
        return Mqtt5Connect.builder()
                .cleanStart(true)
                .sessionExpiryInterval(0)
                .keepAlive(30)
                .willPublish(Mqtt5WillPublish.builder()
                        .topic(core.ndeathTopic())
                        .qos(MqttQos.AT_LEAST_ONCE)
                        .retain(false)
                        .payload(core.newWill(System.currentTimeMillis()))
                        .build())
                .build();
    }

    private void onConnected() {
        client.subscribeWith().topicFilter(core.ncmdTopic()).qos(MqttQos.AT_LEAST_ONCE).send()
                .whenComplete((ack, err) -> {
                    // NCMD 구독이 거부돼도 발행은 한다 (Rebirth 요청만 못 받는다)
                    if (err != null) onError.accept("NCMD subscribe failed: " + err.getMessage());
                });
        core.onConnected(System.currentTimeMillis());
    }

    private void onDisconnected(MqttClientDisconnectedContext ctx) {
        core.onDisconnected();
        if (!wanted) return;
        onError.accept("publish link disconnected (" + ctx.getSource() + "): " + ctx.getCause().getMessage());
        if (ctx instanceof Mqtt5ClientDisconnectedContext c5) {
            c5.getReconnector().reconnect(true)
                    .delay(MqttSupport.backoffMs(ctx.getReconnector().getAttempts()), TimeUnit.MILLISECONDS)
                    .connect(connectMessage());
        }
    }

    private void onMessage(Mqtt5Publish msg) {
        try {
            if (msg.getTopic().toString().equals(core.ncmdTopic()) && SparkplugCodec.isRebirth(SparkplugCodec.decode(msg.getPayloadAsBytes()))) {
                core.onRebirthRequest(System.currentTimeMillis());
            }
        } catch (Exception e) {
            onError.accept("bad NCMD: " + e.getMessage());
        }
    }

    @Override
    public void publish(String topic, byte[] payload) {
        client.publishWith().topic(topic).qos(MqttQos.AT_MOST_ONCE).payload(payload).send()
                .whenComplete((r, err) -> {
                    if (err != null) onError.accept("publish failed: " + err.getMessage());
                });
    }
}
