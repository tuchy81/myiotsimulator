package com.myiot.contracts.edgeconfig;

import java.util.List;
import java.util.Map;

/**
 * 엣지 설정 번들의 edge-config.yaml (계약 2.0, B16-1). 계약이 아는 필드는 모든 프로토콜에 공통인 것뿐이다.
 * 프로토콜 고유 값은 장치 {@code params}, 태그 {@code addr}·{@code params}, 명령 {@code params}에만 두고,
 * 그 키와 표기는 팩의 {@code schema/connector.schema.json}이 정한다 (B16-2).
 * 1.x 필드(nodeId·address·words·field, host·port·unitId 등, conn-* 프로파일, allowWrite)는 없다. 변환은 {@link EdgeConfigMigrator}.
 */
public record EdgeConfig(String apiVersion, String kind, String edgeNodeId, String groupId, String ring,
                         String brokerUrl, List<String> profiles, Journal journal, Uplink uplink,
                         List<PackRef> drivers, List<PackRef> commandLinks, List<Device> devices) {

    public static final String API_VERSION = "iiot/v2";
    /** 1.x 설정의 apiVersion. 받지 않고 변환 도구로 안내한다. */
    public static final String API_VERSION_V1 = "iiot/v1";
    public static final String KIND = "EdgeConfig";

    public record Journal(Integer retainHours, Integer replayFactor, Integer rewindSeconds, Integer commitMs) {
        public static final Journal DEFAULT = new Journal(72, 5, 10, 1000);

        public Journal withDefaults() {
            return new Journal(retainHours == null ? 72 : retainHours, replayFactor == null ? 5 : replayFactor,
                    rewindSeconds == null ? 10 : rewindSeconds, commitMs == null ? 1000 : commitMs);
        }
    }

    /** 업링크 설정 (B02 config.uplink, B11). subscribeCmd=false면 명령 채널을 구독하지 않는다 (D형). */
    public record Uplink(Boolean subscribeCmd, List<TagGroup> tagGroups) {}

    /** tier: realtime | deferred. tags: 태그 이름 또는 접두어 와일드카드("weld/*"). */
    public record TagGroup(String name, String tier, Boolean alwaysLive, List<String> tags) {}

    /** 팩 참조 (수집 드라이버 또는 명령 링크). version이 없으면 엣지의 ring 태그를 따른다. */
    public record PackRef(String name, String version) {}

    /**
     * 장치 1대. connector = drivers[].name 중 하나 (또는 상용 SW 대행용 "vendor").
     * endpoint: 접속 주소 1개 (형식은 드라이버 스키마가 검사). params: 드라이버 고유 장치 설정.
     */
    public record Device(String deviceId, String connector, String endpoint, Integer scanIntervalMs,
                         Map<String, Object> params, List<Tag> tags, Command command) {}

    /** 태그 1개. addr: 태그 주소 1개 (표기는 드라이버가 정함). params: 태그별 드라이버 고유 값. */
    public record Tag(String tag, String type, String engUnit, String addr, Map<String, Object> params) {}

    /**
     * 명령 영역 (B16-4). link = commandLinks[].name 중 하나. base: 명령 영역 베이스 (표기는 링크가 정함). params: 링크 고유 값.
     */
    public record Command(String link, String base, Map<String, Object> params, List<Whitelist> whitelist) {}

    public record Whitelist(Integer commandCode, String tag, Double min, Double max) {}

    /** 켜진 수집 드라이버 이름 (선언 순서). */
    public java.util.Set<String> driverNames() {
        java.util.Set<String> s = new java.util.LinkedHashSet<>();
        if (drivers != null) for (PackRef d : drivers) if (d != null && d.name() != null) s.add(d.name());
        return s;
    }

    /** 켜진 명령 링크 이름 (선언 순서). */
    public java.util.Set<String> commandLinkNames() {
        java.util.Set<String> s = new java.util.LinkedHashSet<>();
        if (commandLinks != null) for (PackRef d : commandLinks) if (d != null && d.name() != null) s.add(d.name());
        return s;
    }

    public PackRef driver(String name) {
        if (drivers != null) for (PackRef d : drivers) if (d != null && name.equals(d.name())) return d;
        return null;
    }

    public PackRef commandLink(String name) {
        if (commandLinks != null) for (PackRef d : commandLinks) if (d != null && name.equals(d.name())) return d;
        return null;
    }
}
