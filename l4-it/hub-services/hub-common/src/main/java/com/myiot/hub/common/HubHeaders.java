package com.myiot.hub.common;

import java.nio.charset.StandardCharsets;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.Headers;

/**
 * 허브가 더하는 Kafka 헤더 (INTERFACES-v2.2 §6). 계약 KafkaHeaderNames 에 없는 것만 여기 둔다 (계약에 올릴 후보).
 */
public final class HubHeaders {
    /** iiot.std.{site} 값 형식. */
    public static final String CONTENT_TYPE = "contentType";
    public static final String STD_PROTOBUF = "application/x-protobuf;type=hd.iiot.std.v1.StdRecord";
    public static final String JSON = "application/json";
    /** iiot.unmapped.{site}: 미매핑 사유 (NO_BINDING | NO_BIRTH). */
    public static final String UNMAPPED_REASON = "unmappedReason";
    /** iiot.unmapped.{site}: 그 레코드에 담긴 원천 메트릭 이름 목록 (쉼표). */
    public static final String UNMAPPED_METRICS = "unmappedMetrics";
    /** iiot.dlq.{site}: 그 레코드에서 계약을 어긴 메트릭 수 (메트릭 단위 위반일 때. 이름은 sourceMetric 에 쉼표로, 사유는 dlqDetail 에). */
    public static final String DLQ_METRIC_COUNT = "dlqMetricCount";
    /** 재처리로 나온 std 레코드 표시. */
    public static final String REPROCESSED = "reprocessed";

    private HubHeaders() {}

    public static String get(Headers h, String name) {
        Header x = h == null ? null : h.lastHeader(name);
        return x == null || x.value() == null ? null : new String(x.value(), StandardCharsets.UTF_8);
    }

    public static void put(Headers h, String name, String value) {
        if (value != null) h.add(name, value.getBytes(StandardCharsets.UTF_8));
    }
}
