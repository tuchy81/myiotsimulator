package com.myiot.edge.collector;

import com.hivemq.client.mqtt.MqttClient;
import com.hivemq.client.mqtt.datatypes.MqttQos;
import com.hivemq.client.mqtt.mqtt5.Mqtt5AsyncClient;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** C02 로컬 버스 클라이언트 (발행 전용, 자동 재접속). */
public class LocalBus implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(LocalBus.class);
    private final Mqtt5AsyncClient client;

    public LocalBus(String url, String user, String password) {
        URI u = URI.create(url);
        client = MqttClient.builder().useMqttVersion5()
                .identifier(user)
                .serverHost(u.getHost()).serverPort(u.getPort() < 0 ? 1883 : u.getPort())
                .simpleAuth().username(user).password(password.getBytes(StandardCharsets.UTF_8)).applySimpleAuth()
                .automaticReconnect().initialDelay(1, TimeUnit.SECONDS).maxDelay(30, TimeUnit.SECONDS).applyAutomaticReconnect()
                .addConnectedListener(c -> log.info("local bus connected {}", url))
                .addDisconnectedListener(c -> log.warn("local bus disconnected: {}", c.getCause().toString()))
                .buildAsync();
        // 첫 접속이 끝나기 전에 발행하면 클라이언트가 메시지를 버리므로(retained birth 유실) 접속될 때까지 기다린다.
        // 이후 끊김은 automaticReconnect가 처리한다.
        while (true) {
            try {
                client.connectWith().cleanStart(false).sessionExpiryInterval(120).keepAlive(30).send().get(10, TimeUnit.SECONDS);
                break;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted while connecting to local bus", e);
            } catch (Exception e) {
                if (client.getState().isConnectedOrReconnect()) break; // 자동 재접속이 이어받음
                log.warn("local bus connect failed ({}), retrying", e.getMessage());
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(ie);
                }
            }
        }
    }

    public CompletableFuture<?> publish(String topic, byte[] payload, int qos, boolean retain) {
        return client.publishWith().topic(topic).qos(qos == 0 ? MqttQos.AT_MOST_ONCE : MqttQos.AT_LEAST_ONCE)
                .retain(retain).payload(payload).send()
                .whenComplete((r, e) -> {
                    if (e != null) log.warn("publish {} failed: {}", topic, e.toString());
                });
    }

    @Override
    public void close() {
        client.disconnect();
    }
}
