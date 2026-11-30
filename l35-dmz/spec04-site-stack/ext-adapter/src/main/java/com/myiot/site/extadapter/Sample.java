package com.myiot.site.extadapter;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.myiot.contracts.payload.Quality;
import java.util.List;

/** 메시지 1건을 매핑한 결과. 스풀 파일의 한 줄이기도 하다. ts는 어댑터가 받은 시각(ms). */
public record Sample(@JsonProperty("ts") long ts, @JsonProperty("v") List<Value> values) {
    /** value가 null이면 q는 BAD다. */
    public record Value(@JsonProperty("tag") String tag, @JsonProperty("value") Object value, @JsonProperty("q") Quality quality) {}
}
