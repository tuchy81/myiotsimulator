package com.myiot.hub.common;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.Headers;

/** Kafka 헤더 읽기 도우미. */
public final class KafkaHeaders2 {
    private KafkaHeaders2() {}

    public static String get(Headers h, String name) {
        Header x = h.lastHeader(name);
        return x == null || x.value() == null ? null : new String(x.value(), StandardCharsets.UTF_8);
    }

    public static Map<String, String> toMap(Headers h) {
        Map<String, String> m = new LinkedHashMap<>();
        for (Header x : h) m.put(x.key(), x.value() == null ? null : new String(x.value(), StandardCharsets.UTF_8));
        return m;
    }

    public static byte[] utf8(Object v) {
        return String.valueOf(v).getBytes(StandardCharsets.UTF_8);
    }
}
