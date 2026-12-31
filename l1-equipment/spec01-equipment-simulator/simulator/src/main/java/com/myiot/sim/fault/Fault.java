package com.myiot.sim.fault;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.List;
import java.util.Set;

/** 장애 주입 1건 (스펙 01 §5). 요청 본문이자 조회 응답이다. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class Fault {
    public static final Set<String> KINDS = Set.of("disconnect", "quality", "freeze", "clockSkew", "slow", "burst",
            "cmdTimeout", "cmdReject", "readbackDrift", "noResponse");
    /** 태그를 고르는 종류. tag·tags가 없으면 그 PLC의 모든 태그. */
    public static final Set<String> TAG_KINDS = Set.of("quality", "freeze", "burst");

    public String id;
    public String kind;
    /** deviceId. "*"면 모든 가상 PLC. */
    public String plc;
    public String tag;
    public List<String> tags;
    /** 지속 시간(초). 없거나 0이면 해제할 때까지. */
    public Double durationSec;
    /** quality: BAD(기본) 또는 UNCERTAIN */
    public String quality;
    /** clockSkew: SourceTimestamp 오차(ms). 기본 +5000 */
    public Long skewMs;
    /** slow: 응답 지연(ms). 기본 1000 */
    public Long delayMs;
    /** cmdReject: NAK 사유. 기본 3 */
    public Integer reason;
    /** readbackDrift: CMD_RESULT에 더할 값. 기본 5 */
    public Double drift;

    public Instant startedAt;
    public Instant endsAt;
    /** 누가 시작했나 (api, scenario:이름) */
    public String source;

    public boolean matches(String deviceId) { return "*".equals(plc) || deviceId.equals(plc); }

    public boolean targetsTag(String name) {
        if (tag != null) return tag.equals(name);
        if (tags != null && !tags.isEmpty()) return tags.contains(name);
        return true;
    }
}
