package com.myiot.contracts.payload;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/** local/v1/birth 태그 타입. JSON 값은 소문자("bool", "int32", "float" …). Sparkplug 데이터 타입으로 1:1 매핑된다. */
public enum TagType {
    BOOL, INT32, INT64, FLOAT, DOUBLE, STRING;

    @JsonValue
    public String json() {
        return name().toLowerCase();
    }

    @JsonCreator
    public static TagType of(String s) {
        return valueOf(s.toUpperCase());
    }
}
