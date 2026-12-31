package com.myiot.edge.uplink;

import com.hivemq.client.mqtt.MqttClient;
import com.hivemq.client.mqtt.MqttGlobalPublishFilter;
import com.hivemq.client.mqtt.datatypes.MqttQos;
import com.hivemq.client.mqtt.mqtt5.Mqtt5AsyncClient;
import com.hivemq.client.mqtt.mqtt5.message.subscribe.Mqtt5Subscribe;
import com.hivemq.client.mqtt.mqtt5.message.subscribe.Mqtt5Subscription;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * C03 전용 로컬 버스 클라이언트 (B02). edge-common LocalBus와 같지만 PUBACK을 직접 보낸다 (manual acknowledgement):
 * 받은 메시지마다 ack 콜백을 넘기고, C03은 저널 커밋 뒤에 그것을 부른다 (F14: 커밋 전 kill -9 → Mosquitto 재전달).
 * Receive Maximum은 커밋 묶음(500건) 이상으로 연다. 실제 동시 미확인 수는 Mosquitto max_inflight_messages(지금 100)가
 * 더 작으면 그 값이 상한이라, 엔진은 PUBACK 대기가 50건이 되거나 100ms가 지나면 커밋한다.
 */
final class AckingLocalBus implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(AckingLocalBus.class);
    /** Receive Maximum (≥ Journal.COMMIT_ROWS). */
    static final int RECEIVE_MAXIMUM = 1000;

    @FunctionalInterface
    interface Handler {
        void accept(String topic, byte[] payload, Runnable ack);
    }

    private final Mqtt5AsyncClient client;
    private final String url;
    private final List<String> filters;
    private final long sessionExpirySec;

    AckingLocalBus(String url, String clientId, String user, String password, List<String> filters, long sessionExpirySec, Handler onMessage) {
        this.url = url;
        this.filters = filters;
        this.sessionExpirySec = sessionExpirySec;
        URI u = URI.create(url);
        client = MqttClient.builder().useMqttVersion5()
                .identifier(clientId)
                .serverHost(u.getHost()).serverPort(u.getPort() < 0 ? 1883 : u.getPort())
                .simpleAuth().username(user).password(password.getBytes(StandardCharsets.UTF_8)).applySimpleAuth()
                .automaticReconnect().initialDelay(1, TimeUnit.SECONDS).maxDelay(30, TimeUnit.SECONDS).applyAutomaticReconnect()
                .addConnectedListener(c -> {
                    log.info("local bus connected {} as {} (manual PUBACK, receive maximum {})", url, user, RECEIVE_MAXIMUM);
                    subscribe();
                })
                .addDisconnectedListener(c -> log.warn("local bus disconnected: {}", String.valueOf(c.getCause())))
                .buildAsync();
        client.publishes(MqttGlobalPublishFilter.ALL, p -> {
            try {
                onMessage.accept(p.getTopic().toString(), p.getPayloadAsBytes(), p::acknowledge);
            } catch (RuntimeException e) {
                log.error("local bus handler error on {}", p.getTopic(), e);
                p.acknowledge();
            }
        }, true);
    }

    /** 첫 접속이 될 때까지 기다린다. 영속 세션(cleanStart=false)이라 끊긴 동안의 메시지와 PUBACK 못 한 메시지를 다시 받는다. */
    AckingLocalBus connect() {
        while (true) {
            try {
                client.connectWith().cleanStart(false).sessionExpiryInterval(sessionExpirySec).keepAlive(30)
                        .restrictions().receiveMaximum(RECEIVE_MAXIMUM).applyRestrictions()
                        .send().get(10, TimeUnit.SECONDS);
                return this;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted while connecting to local bus", e);
            } catch (Exception e) {
                log.warn("local bus {} connect failed ({}), retrying", url, e.getMessage());
            }
            try {
                do {
                    Thread.sleep(1000);
                    if (client.getState().isConnected()) return this;
                } while (client.getState().isConnectedOrReconnect());
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(ie);
            }
        }
    }

    private void subscribe() {
        List<Mqtt5Subscription> subs = filters.stream()
                .map(f -> Mqtt5Subscription.builder().topicFilter(f).qos(MqttQos.AT_LEAST_ONCE).build()).toList();
        client.subscribe(Mqtt5Subscribe.builder().addSubscriptions(subs).build()).whenComplete((a, e) -> {
            if (e != null) log.error("local bus subscribe failed: {}", e.toString());
        });
    }

    CompletableFuture<?> publish(String topic, byte[] payload, boolean retain) {
        return client.publishWith().topic(topic).qos(MqttQos.AT_LEAST_ONCE).retain(retain).payload(payload).send()
                .whenComplete((r, e) -> {
                    if (e != null) log.warn("local publish {} failed: {}", topic, e.toString());
                });
    }

    boolean isConnected() {
        return client.getState().isConnected();
    }

    @Override
    public void close() {
        try {
            client.disconnect().get(2, TimeUnit.SECONDS);
        } catch (Exception ignored) {
            // 종료 중
        }
    }
}
