package com.myiot.edge.common;

import com.hivemq.client.mqtt.MqttClient;
import com.hivemq.client.mqtt.MqttGlobalPublishFilter;
import com.hivemq.client.mqtt.datatypes.MqttQos;
import com.hivemq.client.mqtt.mqtt5.Mqtt5AsyncClient;
import com.hivemq.client.mqtt.mqtt5.message.subscribe.Mqtt5Subscribe;
import com.hivemq.client.mqtt.mqtt5.message.subscribe.Mqtt5Subscription;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * C02 로컬 버스 클라이언트 (스펙 00 §4). 서비스별 계정으로 접속하고 끊기면 스스로 다시 붙는다.
 * 구독은 접속할 때마다 다시 건다. 발행은 QoS 1이 기본이다.
 */
public final class LocalBus implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(LocalBus.class);

    private final Mqtt5AsyncClient client;
    private final String url;
    private final List<String> filters;
    private final boolean persistent;
    private final long sessionExpirySec;

    /**
     * @param clientId 클라이언트 ID는 서비스마다 다르게 준다 (계정은 서비스·드라이버마다 하나: c03, c04, c05, c01-{name})
     * @param filters 구독할 토픽 필터 (없으면 발행 전용)
     * @param persistentSessionExpirySec 0보다 크면 영속 세션(cleanStart=false)으로 접속한다 (C03: 3,600초)
     */
    public LocalBus(String url, String clientId, String user, String password, List<String> filters, long persistentSessionExpirySec,
                    BiConsumer<String, byte[]> onMessage) {
        this.url = url;
        this.filters = filters == null ? List.of() : filters;
        this.persistent = persistentSessionExpirySec > 0;
        this.sessionExpirySec = persistentSessionExpirySec;
        URI u = URI.create(url);
        client = MqttClient.builder().useMqttVersion5()
                .identifier(clientId)
                .serverHost(u.getHost()).serverPort(u.getPort() < 0 ? 1883 : u.getPort())
                .simpleAuth().username(user).password(password.getBytes(StandardCharsets.UTF_8)).applySimpleAuth()
                .automaticReconnect().initialDelay(1, TimeUnit.SECONDS).maxDelay(30, TimeUnit.SECONDS).applyAutomaticReconnect()
                .addConnectedListener(c -> {
                    log.info("local bus connected {} as {}", url, user);
                    subscribe();
                })
                .addDisconnectedListener(c -> log.warn("local bus disconnected: {}", String.valueOf(c.getCause())))
                .buildAsync();
        if (onMessage != null) {
            client.publishes(MqttGlobalPublishFilter.ALL, p -> {
                try {
                    onMessage.accept(p.getTopic().toString(), p.getPayloadAsBytes());
                } catch (RuntimeException e) {
                    log.error("local bus handler error on {}", p.getTopic(), e);
                }
            });
        }
    }

    /** 첫 접속이 될 때까지 기다린다 (접속 전에 낸 발행은 버려지므로). 이후 끊김은 자동 재접속이 맡는다. */
    public LocalBus connect() {
        while (true) {
            try {
                client.connectWith().cleanStart(!persistent).sessionExpiryInterval(sessionExpirySec).keepAlive(30)
                        .send().get(10, TimeUnit.SECONDS);
                return this;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted while connecting to local bus", e);
            } catch (Exception e) {
                log.warn("local bus {} connect failed ({}), retrying", url, e.getMessage());
            }
            try {
                // 자동 재접속이 이어받았으면 붙을 때까지 기다리고, 아니면 처음부터 다시 접속한다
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
        if (filters.isEmpty()) return;
        List<Mqtt5Subscription> subs = filters.stream()
                .map(f -> Mqtt5Subscription.builder().topicFilter(f).qos(MqttQos.AT_LEAST_ONCE).build()).toList();
        client.subscribe(Mqtt5Subscribe.builder().addSubscriptions(subs).build()).whenComplete((a, e) -> {
            if (e != null) log.error("local bus subscribe failed: {}", e.toString());
        });
    }

    public CompletableFuture<?> publish(String topic, byte[] payload, boolean retain) {
        return client.publishWith().topic(topic).qos(MqttQos.AT_LEAST_ONCE).retain(retain).payload(payload).send()
                .whenComplete((r, e) -> {
                    if (e != null) log.warn("local publish {} failed: {}", topic, e.toString());
                });
    }

    /** QoS 0 발행 (잃어도 되는 주기 신호용. 계약 2.0에는 QoS 0 토픽이 없어 지금은 쓰는 곳이 없다). 실패는 조용히 버린다. */
    public CompletableFuture<?> publishQos0(String topic, byte[] payload) {
        return client.publishWith().topic(topic).qos(MqttQos.AT_MOST_ONCE).payload(payload).send()
                .whenComplete((r, e) -> {
                    if (e != null) log.debug("local publish {} failed: {}", topic, e.toString());
                });
    }

    public boolean isConnected() {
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

    /** 비밀번호는 파일에서 읽는다 (C15가 엣지마다 만든 render/localbus/credentials/{계정}을 붙인 것). 파일이 없으면 대체값을 쓴다. */
    public static String password(String file, String fallback) {
        try {
            if (file != null && !file.isBlank() && Files.isReadable(Path.of(file))) return Files.readString(Path.of(file)).trim();
        } catch (Exception e) {
            log.warn("cannot read password file {}: {}", file, e.toString());
        }
        return fallback == null ? "" : fallback;
    }
}
