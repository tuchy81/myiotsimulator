package com.myiot.site.extadapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.myiot.contracts.payload.Quality;
import com.myiot.contracts.payload.TagType;
import java.util.ArrayList;
import java.util.List;

/**
 * JSON → 태그 값 매핑 (스펙 04 §7 "JSON 경로 → 태그, 타입, 단위").
 * 경로가 없으면 그 메트릭은 건너뛴다. 값이 타입에 맞지 않으면 값 없이 quality BAD로 보낸다.
 */
public final class Mapper {
    private record Compiled(JsonPath path, String tag, TagType type) {}

    private final List<Compiled> compiled = new ArrayList<>();

    public Mapper(List<ExtSource.TagMapping> mappings) {
        for (ExtSource.TagMapping m : mappings) compiled.add(new Compiled(JsonPath.parse(m.path()), m.tag(), m.type()));
    }

    public Sample map(JsonNode root, long receivedTs) {
        List<Sample.Value> out = new ArrayList<>();
        for (Compiled c : compiled) {
            JsonNode n = c.path().eval(root);
            if (n == null || n.isMissingNode()) continue;
            Object v = convert(n, c.type());
            out.add(new Sample.Value(c.tag(), v, v == null ? Quality.BAD : Quality.GOOD));
        }
        return new Sample(receivedTs, out);
    }

    /** 타입에 맞으면 Java 값, 아니면 null. */
    static Object convert(JsonNode n, TagType type) {
        return switch (type) {
            case BOOL -> n.isBoolean() ? (Object) n.booleanValue() : null;
            case INT32 -> {
                Long l = integral(n);
                yield l != null && l >= Integer.MIN_VALUE && l <= Integer.MAX_VALUE ? (Object) l.intValue() : null;
            }
            case INT64 -> integral(n);
            case FLOAT -> n.isNumber() ? (Object) n.floatValue() : null;
            case DOUBLE -> n.isNumber() ? (Object) n.doubleValue() : null;
            case STRING -> n.isTextual() ? n.textValue() : n.isNumber() || n.isBoolean() ? n.asText() : null;
        };
    }

    private static Long integral(JsonNode n) {
        if (n.isIntegralNumber()) return n.canConvertToLong() ? n.longValue() : null;
        if (n.isNumber()) {
            double d = n.doubleValue();
            return d == Math.rint(d) && Math.abs(d) < 9.0e15 ? (long) d : null; // 21.0 같은 값은 정수로 받는다
        }
        return null;
    }

    /**
     * 스풀에서 읽은 값(JSON을 거쳐 Integer·Double 등으로 바뀐 것)을 현재 매핑 타입에 맞춘다.
     * 그 사이 매핑 타입이 바뀌어 맞지 않으면 null (→ BAD).
     */
    static Object coerce(Object v, TagType type) {
        if (v == null) return null;
        return switch (type) {
            case BOOL -> v instanceof Boolean ? v : null;
            case INT32 -> v instanceof Number n && n.doubleValue() == Math.rint(n.doubleValue())
                    && n.longValue() >= Integer.MIN_VALUE && n.longValue() <= Integer.MAX_VALUE ? (Object) n.intValue() : null;
            case INT64 -> v instanceof Number n && n.doubleValue() == Math.rint(n.doubleValue()) ? (Object) n.longValue() : null;
            case FLOAT -> v instanceof Number n ? (Object) n.floatValue() : null;
            case DOUBLE -> v instanceof Number n ? (Object) n.doubleValue() : null;
            case STRING -> v instanceof String || v instanceof Number || v instanceof Boolean ? String.valueOf(v) : null;
        };
    }
}
