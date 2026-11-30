package com.myiot.contracts.edgeconfig;

import java.util.List;
import java.util.Map;

/**
 * 엣지 설정 번들의 edge-config.yaml (스펙 00 §8.2).
 * 커넥터별 키: opcua는 endpoint·security·tags[].nodeId, modbus는 host·port·unitId·tags[].address·words,
 * lora는 brokerUrl·topicFilter·devEui·expectedIntervalSec·tags[].field.
 */
public record EdgeConfig(String apiVersion, String kind, String edgeNodeId, String groupId, String ring,
                         String brokerUrl, List<String> profiles, Journal journal, List<Device> devices) {

    public static final String API_VERSION = "iiot/v1";
    public static final String KIND = "EdgeConfig";

    public record Journal(Integer retainHours, Integer replayFactor, Integer rewindSeconds, Integer commitMs) {
        public static final Journal DEFAULT = new Journal(72, 5, 10, 1000);

        public Journal withDefaults() {
            return new Journal(retainHours == null ? 72 : retainHours, replayFactor == null ? 5 : replayFactor,
                    rewindSeconds == null ? 10 : rewindSeconds, commitMs == null ? 1000 : commitMs);
        }
    }

    public record Device(String deviceId, String connector, String endpoint, String security,
                         String host, Integer port, Integer unitId,
                         String brokerUrl, String topicFilter, String devEui, Integer expectedIntervalSec,
                         Integer scanIntervalMs, List<Tag> tags, Command command) {}

    /** fields: lora 드라이버의 JSON 필드 이름 (object.xxx). */
    public record Tag(String tag, String nodeId, Integer address, Integer words, String field,
                      String type, String engUnit) {}

    /** base: OPC UA 노드 접두어 또는 Modbus 베이스 주소(숫자 문자열). */
    public record Command(String base, List<Whitelist> whitelist, Map<String, Object> options) {}

    public record Whitelist(Integer commandCode, String tag, Double min, Double max) {}
}
