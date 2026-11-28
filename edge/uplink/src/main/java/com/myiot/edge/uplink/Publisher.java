package com.myiot.edge.uplink;

import java.util.concurrent.CompletableFuture;

/** MQTT 발행 추상화. 엔진을 브로커 없이 시험하기 위해 둔다. */
@FunctionalInterface
public interface Publisher {
    CompletableFuture<?> publish(String topic, byte[] payload, int qos, boolean retain);
}
