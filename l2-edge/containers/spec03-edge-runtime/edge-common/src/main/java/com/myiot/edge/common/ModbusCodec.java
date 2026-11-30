package com.myiot.edge.common;

import com.myiot.contracts.payload.TagType;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/** Modbus holding register 워드 ↔ 값 (스펙 00 §3.2). big-endian, 상위 워드 먼저. */
public final class ModbusCodec {
    private ModbusCodec() {}

    /** 설정에 words가 없을 때의 워드 수. */
    public static int defaultWords(TagType type) {
        return switch (type) {
            case BOOL -> 1;
            case INT32, FLOAT -> 2;
            case INT64, DOUBLE -> 4;
            case STRING -> 8;
        };
    }

    public static Object decode(TagType type, int[] words) {
        ByteBuffer bb = ByteBuffer.allocate(words.length * 2);
        for (int w : words) bb.putShort((short) w);
        bb.flip();
        return switch (type) {
            case BOOL -> words[0] != 0;
            case INT32 -> words.length == 1 ? (int) bb.getShort() : bb.getInt();           // INT는 1워드, DINT는 2워드
            case INT64 -> words.length >= 4 ? bb.getLong() : words.length == 2 ? Integer.toUnsignedLong(bb.getInt()) : (long) bb.getShort();
            case FLOAT -> {
                if (words.length < 2) throw new IllegalArgumentException("Float needs 2 words");
                yield bb.getFloat();
            }
            case DOUBLE -> words.length >= 4 ? bb.getDouble() : (double) bb.getFloat();
            case STRING -> {
                String s = new String(bb.array(), StandardCharsets.US_ASCII);
                int z = s.indexOf('\0');
                yield (z >= 0 ? s.substring(0, z) : s).trim();
            }
        };
    }

    public static int[] encodeFloat(float v) {
        int bits = Float.floatToIntBits(v);
        return new int[] {(bits >>> 16) & 0xFFFF, bits & 0xFFFF};
    }
}
