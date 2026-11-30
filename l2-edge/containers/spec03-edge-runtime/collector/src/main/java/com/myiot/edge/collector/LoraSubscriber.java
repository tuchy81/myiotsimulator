package com.myiot.edge.collector;

import com.hivemq.client.mqtt.MqttClient;
import com.hivemq.client.mqtt.MqttGlobalPublishFilter;
import com.hivemq.client.mqtt.datatypes.MqttQos;
import com.hivemq.client.mqtt.mqtt3.Mqtt3AsyncClient;
import java.net.URI;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** LNS 브로커 접속 (스펙 03 §5.2 lora). brokerUrl마다 하나씩 붙어 topicFilter를 구독한다. LNS 호환을 위해 MQTT 3.1.1을 쓴다. */
final class LoraSubscriber implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(LoraSubscriber.class);
    private final Mqtt3AsyncClient client;
    private volatile boolean connected;

    LoraSubscriber(String brokerUrl, Set<String> filters, LoraHub hub) {
        URI u = URI.create(brokerUrl);
        var b = MqttClient.builder().useMqttVersion3()
                .identifier("iiot-lora-" + UUID.randomUUID().toString().substring(0, 8))
                .serverHost(u.getHost()).serverPort(u.getPort() < 0 ? 1883 : u.getPort())
                .automaticReconnect().initialDelay(1, TimeUnit.SECONDS).maxDelay(30, TimeUnit.SECONDS).applyAutomaticReconnect();
        if ("mqtts".equals(u.getScheme()) || "ssl".equals(u.getScheme())) b = b.sslWithDefaultConfig();
        client = b.addConnectedListener(c -> {
                    connected = true;
                    log.info("LNS broker connected {}", brokerUrl);
                    for (String f : filters) client().subscribeWith().topicFilter(f).qos(MqttQos.AT_LEAST_ONCE).send();
                })
                .addDisconnectedListener(c -> {
                    connected = false;
                    log.warn("LNS broker {} disconnected: {}", brokerUrl, String.valueOf(c.getCause()));
                })
                .buildAsync();
        client.publishes(MqttGlobalPublishFilter.ALL, p -> hub.onUplink(p.getPayloadAsBytes(), System.currentTimeMillis()));
        client.connectWith().cleanSession(true).keepAlive(30).send();
    }

    private Mqtt3AsyncClient client() {
        return client;
    }

    boolean connected() {
        return connected;
    }

    @Override
    public void close() {
        client.disconnect();
    }
}
