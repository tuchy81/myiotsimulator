package com.myiot.contracts.edgeconfig;

import java.util.List;
import java.util.Map;

/**
 * 엣지 설정 번들의 edge-config.yaml (스펙 00 §8.2).
 * 커넥터별 키: opcua는 endpoint·security·tags[].nodeId, modbus는 host·port·unitId·tags[].address·words,
 * lora는 brokerUrl·topicFilter·devEui·expectedIntervalSec·tags[].field.
 */
public record EdgeConfig(String apiVersion, String kind, String edgeNodeId, String groupId, String ring,
                         String brokerUrl, List<String> profiles, Journal journal, List<Device> devices,
                         List<Driver> drivers, Uplink uplink) {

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
                         Integer scanIntervalMs, List<Tag> tags, Command command,
                         Map<String, Object> params) {}

    /**
     * field: lora 드라이버의 JSON 필드 이름 (object.xxx). addr: jar 드라이버의 주소 표기(드라이버가 정함, 예 "%DW100").
     * params: 드라이버 고유 항목 (팩의 schema/connector.schema.json으로 검증).
     */
    public record Tag(String tag, String nodeId, Integer address, Integer words, String field,
                      String type, String engUnit, String addr, Map<String, Object> params) {}

    /**
     * 드라이버 팩 참조 (B05 (4), 계약 1.1). version이 없으면 엣지의 ring 태그를 따른다.
     * allowWrite: true는 팩이 capabilities에 write를 선언했을 때만 유효하다.
     */
    public record Driver(String name, String version, Boolean allowWrite) {
        public boolean writeAllowed() { return Boolean.TRUE.equals(allowWrite); }
    }

    /**
     * 업링크 설정 (B02 config.uplink, B11). subscribeCmd=false면 명령 채널을 구독하지 않는다 (D형).
     */
    public record Uplink(Boolean subscribeCmd, List<TagGroup> tagGroups) {}

    /** tier: realtime | deferred. tags: 태그 이름 또는 접두어 와일드카드("weld/*"). */
    public record TagGroup(String name, String tier, Boolean alwaysLive, List<String> tags) {}

    /**
     * 실제로 켜진 드라이버 이름 목록. drivers[]의 이름과, N-1 호환으로 profiles의 conn-{name}을 합친다.
     */
    public java.util.Set<String> effectiveDrivers() {
        java.util.Set<String> s = new java.util.LinkedHashSet<>();
        if (drivers != null) for (Driver d : drivers) if (d != null && d.name() != null) s.add(d.name());
        if (profiles != null) for (String p : profiles) if (p.startsWith("conn-")) s.add(p.substring(5));
        return s;
    }

    public Driver driver(String name) {
        if (drivers != null) for (Driver d : drivers) if (d != null && name.equals(d.name())) return d;
        return null;
    }

    /** base: OPC UA 노드 접두어 또는 Modbus 베이스 주소(숫자 문자열). */
    public record Command(String base, List<Whitelist> whitelist, Map<String, Object> options) {}

    public record Whitelist(Integer commandCode, String tag, Double min, Double max) {}
}
