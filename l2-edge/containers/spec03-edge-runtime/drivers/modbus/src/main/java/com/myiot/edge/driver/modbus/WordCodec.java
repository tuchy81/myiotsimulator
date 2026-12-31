package com.myiot.edge.driver.modbus;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Modbus holding register 워드 ↔ 값 (스펙 00 §3.2). big-endian, 상위 워드 먼저. edge-common ModbusCodec과 같은 규칙이다
 * (드라이버에는 호스트 라이브러리가 보이지 않으므로 따로 둔다. B05 (9): 같은 시험 벡터를 양쪽이 통과해야 한다).
 */
public final class WordCodec {
    private WordCodec() {}

    static String norm(String type) {
        String u = type == null ? "" : type.trim().toUpperCase(Locale.ROOT);
        return switch (u) {
            case "BOOLEAN", "BOOL" -> "BOOL";
            case "INT16", "INT", "DINT", "INT32", "UINT16" -> "INT32";
            case "UINT32", "INT64", "UINT64" -> "INT64";
            case "REAL", "FLOAT" -> "FLOAT";
            case "LREAL", "DOUBLE" -> "DOUBLE";
            case "STRING" -> "STRING";
            default -> throw new IllegalArgumentException("unsupported type " + type);
        };
    }

    /** 설정에 words가 없을 때의 워드 수. */
    public static int defaultWords(String type) {
        return switch (norm(type)) {
            case "BOOL" -> 1;
            case "INT32", "FLOAT" -> 2;
            case "INT64", "DOUBLE" -> 4;
            default -> 8;
        };
    }

    public static Object decode(String type, int[] words) {
        ByteBuffer bb = ByteBuffer.allocate(words.length * 2);
        for (int w : words) bb.putShort((short) w);
        bb.flip();
        return switch (norm(type)) {
            case "BOOL" -> words[0] != 0;
            case "INT32" -> words.length == 1 ? (int) bb.getShort() : bb.getInt();
            case "INT64" -> words.length >= 4 ? bb.getLong() : words.length == 2 ? Integer.toUnsignedLong(bb.getInt()) : (long) bb.getShort();
            case "FLOAT" -> {
                if (words.length < 2) throw new IllegalArgumentException("Float needs 2 words");
                yield bb.getFloat();
            }
            case "DOUBLE" -> words.length >= 4 ? bb.getDouble() : (double) bb.getFloat();
            default -> {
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
