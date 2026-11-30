package com.myiot.edge.collector;

import com.myiot.contracts.payload.LocalTagValue;
import com.myiot.contracts.payload.Quality;
import com.myiot.contracts.payload.TagType;
import java.util.Objects;

/** 값 정규화와 변경 감지 (스펙 03 §5.1, 스펙 00 §3.1 타입 대응). */
public final class Values {
    private Values() {}

    /** 설비에서 읽은 값을 로컬 JSON type에 맞는 Java 값으로 바꾼다. 맞출 수 없으면 IllegalArgumentException. */
    public static Object normalize(TagType type, Object raw) {
        if (raw == null) return null;
        if (raw instanceof Boolean b) {
            return switch (type) {
                case BOOL -> b;
                case INT32 -> b ? 1 : 0;
                case INT64 -> b ? 1L : 0L;
                case FLOAT -> b ? 1f : 0f;
                case DOUBLE -> b ? 1d : 0d;
                case STRING -> String.valueOf(b);
            };
        }
        if (raw instanceof Number n) {
            return switch (type) {
                case BOOL -> n.doubleValue() != 0;
                case INT32 -> n.intValue();
                case INT64 -> n.longValue();
                case FLOAT -> n.floatValue();
                case DOUBLE -> n.doubleValue();
                case STRING -> String.valueOf(n);
            };
        }
        String s = String.valueOf(raw);
        try {
            return switch (type) {
                case STRING -> s;
                case BOOL -> Boolean.parseBoolean(s);
                case INT32 -> Integer.parseInt(s.trim());
                case INT64 -> Long.parseLong(s.trim());
                case FLOAT -> Float.parseFloat(s.trim());
                case DOUBLE -> Double.parseDouble(s.trim());
            };
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("cannot convert '" + s + "' to " + type);
        }
    }

    /** 읽기 실패나 변환 실패는 quality BAD, 값 없음으로 낸다. */
    public static LocalTagValue of(String tag, TagType type, long ts, Object raw, Quality q) {
        if (q == Quality.BAD || raw == null) return new LocalTagValue(tag, ts, null, Quality.BAD);
        try {
            return new LocalTagValue(tag, ts, normalize(type, raw), q);
        } catch (RuntimeException e) {
            return new LocalTagValue(tag, ts, null, Quality.BAD);
        }
    }

    /** 변경 감지: 처음이거나 값 또는 품질이 달라졌으면 true. 시각만 달라진 것은 변경이 아니다. */
    public static boolean changed(LocalTagValue prev, LocalTagValue cur) {
        if (prev == null) return true;
        return prev.quality() != cur.quality() || !Objects.equals(prev.value(), cur.value());
    }
}
