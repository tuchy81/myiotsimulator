package com.myiot.edge.uplink;

import java.util.Map;
import java.util.concurrent.CompletableFuture;

/** MQTT 발행 추상화. 엔진을 브로커 없이 시험하기 위해 둔다. userProperties는 MQTT 5 User Property (B02 jid·tier). */
@FunctionalInterface
public interface Publisher {
    CompletableFuture<?> publish(String topic, byte[] payload, int qos, boolean retain, Map<String, String> userProperties);

    default CompletableFuture<?> publish(String topic, byte[] payload, int qos, boolean retain) {
        return publish(topic, payload, qos, retain, Map.of());
    }
}
