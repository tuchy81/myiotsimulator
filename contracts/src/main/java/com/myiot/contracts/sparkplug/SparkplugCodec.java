package com.myiot.contracts.sparkplug;

import com.google.protobuf.InvalidProtocolBufferException;
import com.myiot.contracts.payload.Quality;
import com.myiot.contracts.payload.TagType;
import org.eclipse.tahu.protobuf.SparkplugBProto.DataType;
import org.eclipse.tahu.protobuf.SparkplugBProto.Payload;
import org.eclipse.tahu.protobuf.SparkplugBProto.Payload.Metric;
import org.eclipse.tahu.protobuf.SparkplugBProto.Payload.PropertySet;
import org.eclipse.tahu.protobuf.SparkplugBProto.Payload.PropertyValue;

/** Sparkplug B 페이로드 인코딩·디코딩 도우미. */
public final class SparkplugCodec {
    public static final String PROP_QUALITY = "Quality";
    public static final String PROP_ENG_UNIT = "engUnit";
    public static final String BD_SEQ = "bdSeq";
    public static final String REBIRTH = "Node Control/Rebirth";

    private SparkplugCodec() {}

    public static Payload decode(byte[] bytes) throws InvalidProtocolBufferException {
        return Payload.parseFrom(bytes);
    }

    public static DataType dataType(TagType t) {
        return switch (t) {
            case BOOL -> DataType.Boolean;
            case INT32 -> DataType.Int32;
            case INT64 -> DataType.Int64;
            case FLOAT -> DataType.Float;
            case DOUBLE -> DataType.Double;
            case STRING -> DataType.String;
        };
    }

    /** 값 설정. value가 null이면 is_null. */
    public static Metric.Builder setValue(Metric.Builder m, DataType type, Object value) {
        m.setDatatype(type.getNumber());
        if (value == null) return m.setIsNull(true);
        switch (type) {
            case Boolean -> m.setBooleanValue(toBool(value));
            case Int8, Int16, Int32, UInt8, UInt16 -> m.setIntValue(((Number) value).intValue());
            case Int64, UInt32, UInt64, DateTime -> m.setLongValue(((Number) value).longValue());
            case Float -> m.setFloatValue(((Number) value).floatValue());
            case Double -> m.setDoubleValue(((Number) value).doubleValue());
            case String, Text, UUID -> m.setStringValue(String.valueOf(value));
            default -> throw new IllegalArgumentException("unsupported datatype " + type);
        }
        return m;
    }

    /** 메트릭 값을 Java 객체로. Int32 등 부호 있는 정수는 uint32 필드에 2의 보수로 담기므로 되돌린다. */
    public static Object getValue(Metric m) {
        if (m.getIsNull()) return null;
        DataType t = DataType.forNumber(m.getDatatype());
        if (t == null) t = DataType.Unknown;
        return switch (m.getValueCase()) {
            case INT_VALUE -> switch (t) {
                case Int8 -> (int) (byte) m.getIntValue();
                case Int16 -> (int) (short) m.getIntValue();
                case UInt32 -> Integer.toUnsignedLong(m.getIntValue());
                default -> m.getIntValue();
            };
            case LONG_VALUE -> m.getLongValue();
            case FLOAT_VALUE -> m.getFloatValue();
            case DOUBLE_VALUE -> m.getDoubleValue();
            case BOOLEAN_VALUE -> m.getBooleanValue();
            case STRING_VALUE -> m.getStringValue();
            case BYTES_VALUE -> m.getBytesValue().toByteArray();
            case VALUE_NOT_SET -> null;
        };
    }

    public static PropertySet properties(Quality quality, String engUnit) {
        PropertySet.Builder ps = PropertySet.newBuilder();
        if (quality != null) {
            ps.addKeys(PROP_QUALITY).addValues(PropertyValue.newBuilder()
                    .setType(DataType.Int32.getNumber()).setIntValue(quality.sparkplugCode));
        }
        if (engUnit != null) {
            ps.addKeys(PROP_ENG_UNIT).addValues(PropertyValue.newBuilder()
                    .setType(DataType.String.getNumber()).setStringValue(engUnit));
        }
        return ps.build();
    }

    /** Quality 속성이 없으면 GOOD. */
    public static Quality quality(Metric m) {
        String v = property(m, PROP_QUALITY);
        return v == null ? Quality.GOOD : Quality.fromSparkplug(Integer.parseInt(v));
    }

    public static String engUnit(Metric m) {
        return property(m, PROP_ENG_UNIT);
    }

    private static String property(Metric m, String key) {
        if (!m.hasProperties()) return null;
        PropertySet ps = m.getProperties();
        for (int i = 0; i < ps.getKeysCount() && i < ps.getValuesCount(); i++) {
            if (ps.getKeys(i).equals(key)) {
                PropertyValue pv = ps.getValues(i);
                return switch (pv.getValueCase()) {
                    case INT_VALUE -> String.valueOf(pv.getIntValue());
                    case LONG_VALUE -> String.valueOf(pv.getLongValue());
                    case STRING_VALUE -> pv.getStringValue();
                    case DOUBLE_VALUE -> String.valueOf(pv.getDoubleValue());
                    case FLOAT_VALUE -> String.valueOf(pv.getFloatValue());
                    case BOOLEAN_VALUE -> String.valueOf(pv.getBooleanValue());
                    default -> null;
                };
            }
        }
        return null;
    }

    /** NCMD Rebirth 페이로드. */
    public static byte[] rebirthCommand(long nowMs) {
        Metric.Builder m = Metric.newBuilder().setName(REBIRTH).setTimestamp(nowMs);
        setValue(m, DataType.Boolean, true);
        return Payload.newBuilder().setTimestamp(nowMs).addMetrics(m).build().toByteArray();
    }

    /** NCMD 페이로드가 Rebirth 요청인지. */
    public static boolean isRebirth(Payload p) {
        for (Metric m : p.getMetricsList()) {
            if (REBIRTH.equals(m.getName()) && m.getBooleanValue()) return true;
        }
        return false;
    }

    /** NBIRTH·NDEATH의 bdSeq 메트릭. 없으면 null. */
    public static Long bdSeq(Payload p) {
        for (Metric m : p.getMetricsList()) {
            if (BD_SEQ.equals(m.getName())) {
                Object v = getValue(m);
                return v instanceof Number n ? n.longValue() : null;
            }
        }
        return null;
    }

    public static Metric bdSeqMetric(long bdSeq, long nowMs) {
        Metric.Builder m = Metric.newBuilder().setName(BD_SEQ).setTimestamp(nowMs);
        return setValue(m, DataType.Int64, bdSeq).build();
    }

    private static boolean toBool(Object v) {
        if (v instanceof Boolean b) return b;
        if (v instanceof Number n) return n.doubleValue() != 0;
        return Boolean.parseBoolean(String.valueOf(v));
    }
}
