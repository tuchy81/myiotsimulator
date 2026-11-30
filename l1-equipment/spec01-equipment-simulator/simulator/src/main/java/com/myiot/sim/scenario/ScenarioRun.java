package com.myiot.sim.scenario;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** 시나리오 실행 결과 (스펙 01 §6). GET /api/scenarios/runs/{id} 로 JSON이 나간다. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ScenarioRun {
    public String id;
    public String name;
    public String title;
    /** RUNNING, PASSED, FAILED, CANCELLED */
    public volatile String status;
    public double speed;
    public Instant startedAt;
    public volatile Instant endedAt;
    public final List<Step> steps = new ArrayList<>();

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class Step {
        public int index;
        /** 설정의 at 원문 */
        public String at;
        /** speed를 적용한 실제 예정 시각(시작 후 ms) */
        public long plannedMs;
        /** do 또는 expect */
        public String type;
        public Object spec;
        /** PENDING, RUNNING, OK, FAIL, SKIPPED */
        public volatile String status = "PENDING";
        public volatile Instant startedAt;
        public volatile Instant finishedAt;
        public volatile Boolean ok;
        public volatile String message;
        public volatile Object detail;
    }
}
