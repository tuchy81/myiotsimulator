package com.myiot.contracts.payload;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/**
 * 로컬 JSON {@code type} (스펙 00 §3.1 타입 대응). JSON 값은 "Boolean", "Int32", "Int64", "Float", "Double", "String".
 * 읽을 때는 대소문자를 가리지 않고 예전 표기 "bool"도 받는다.
 */
public enum TagType {
    BOOL("Boolean"), INT32("Int32"), INT64("Int64"), FLOAT("Float"), DOUBLE("Double"), STRING("String");

    private final String json;

    TagType(String json) { this.json = json; }

    @JsonValue
    public String json() { return json; }

    @JsonCreator
    public static TagType of(String s) {
        if (s == null) throw new IllegalArgumentException("type is null");
        String u = s.trim().toUpperCase();
        if (u.equals("BOOLEAN")) return BOOL;
        if (u.equals("INT16") || u.equals("INT") || u.equals("DINT")) return INT32;
        if (u.equals("REAL")) return FLOAT;
        if (u.equals("LREAL")) return DOUBLE;
        return valueOf(u);
    }
}
