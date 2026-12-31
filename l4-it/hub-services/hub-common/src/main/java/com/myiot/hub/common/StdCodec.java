package com.myiot.hub.common;

import com.myiot.contracts.Json;
import com.myiot.contracts.std.StdRecord;

/**
 * iiot.std.{site} 값 코덱 (INTERFACES-v2.2 §6). C09 는 Protobuf 로 쓰고 헤더 contentType 으로 알린다.
 * 읽는 쪽(C14·C16·C18)은 헤더가 Protobuf 면 Protobuf, 아니면 1차 stub 의 JSON(payload.StdRecord)으로 읽는다.
 */
public final class StdCodec {
    private StdCodec() {}

    public static boolean isProtobuf(String contentType) {
        return contentType != null && contentType.trim().toLowerCase().startsWith("application/x-protobuf");
    }

    public static byte[] encode(StdRecord r) {
        return r.toByteArray();
    }

    /** 헤더 contentType 에 따라 읽는다. 못 읽으면 IllegalArgumentException. */
    public static StdRecord decode(byte[] value, String contentType) {
        if (value == null) throw new IllegalArgumentException("빈 값 (tombstone)");
        if (isProtobuf(contentType)) {
            try {
                return StdRecord.parseFrom(value);
            } catch (Exception e) {
                throw new IllegalArgumentException("Protobuf StdRecord 아님: " + e.getMessage(), e);
            }
        }
        try {
            return fromJson(Json.read(value, com.myiot.contracts.payload.StdRecord.class));
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("JSON StdRecord 아님: " + e.getMessage(), e);
        }
    }

    /** 1차 JSON StdRecord → Protobuf. 정수는 i, 실수는 d, 참거짓 b, 그 밖은 s. */
    public static StdRecord fromJson(com.myiot.contracts.payload.StdRecord j) {
        StdRecord.Builder b = StdRecord.newBuilder()
                .setAssetId(nz(j.assetId())).setMetricId(nz(j.metricId())).setTsMs(j.tsMs())
                .setQuality(j.quality() == null ? "GOOD" : j.quality().name()).setUnit(nz(j.unit())).setIsHistorical(j.historical())
                .setSite(nz(j.site())).setEdgeNodeId(nz(j.edgeNodeId())).setDeviceId(nz(j.deviceId()))
                .setSourceMetric(nz(j.sourceMetric())).setContractVer(nz(j.contractVer()));
        setValue(b, j.value());
        return b.build();
    }

    /** 값 넣기. null 이면 값 없음 (VALUE_NOT_SET). */
    public static StdRecord.Builder setValue(StdRecord.Builder b, Object v) {
        if (v == null) return b;
        if (v instanceof Boolean x) return b.setB(x);
        if (v instanceof Float || v instanceof Double || v instanceof java.math.BigDecimal) return b.setD(((Number) v).doubleValue());
        if (v instanceof Number n) return b.setI(n.longValue());
        return b.setS(String.valueOf(v));
    }

    public static Object value(StdRecord r) {
        return switch (r.getValueCase()) {
            case D -> r.getD();
            case I -> r.getI();
            case B -> r.getB();
            case S -> r.getS();
            case VALUE_NOT_SET -> null;
        };
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }
}
