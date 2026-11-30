package com.myiot.sim.modbus;

import com.myiot.contracts.payload.TagType;

/**
 * 값 ↔ Modbus 16비트 워드. 여러 워드 값은 big-endian, 상위 워드 먼저 (스펙 00 §3.2).
 * Boolean 1워드, Int32·Float 2워드, Int64·Double 4워드. String은 Modbus에 없다(0워드).
 */
public final class WordCodec {
    private WordCodec() {}

    public static int words(TagType type) {
        return switch (type) {
            case BOOL -> 1;
            case INT32, FLOAT -> 2;
            case INT64, DOUBLE -> 4;
            case STRING -> 0;
        };
    }

    public static int[] encode(TagType type, double v) {
        return switch (type) {
            case BOOL -> new int[] {v != 0 ? 1 : 0};
            case INT32 -> split32((int) v);
            case FLOAT -> split32(Float.floatToIntBits((float) v));
            case INT64 -> split64((long) v);
            case DOUBLE -> split64(Double.doubleToLongBits(v));
            case STRING -> new int[0];
        };
    }

    public static double decode(TagType type, int[] w, int off) {
        return switch (type) {
            case BOOL -> w[off] != 0 ? 1 : 0;
            case INT32 -> join32(w, off);
            case FLOAT -> Float.intBitsToFloat(join32(w, off));
            case INT64 -> join64(w, off);
            case DOUBLE -> Double.longBitsToDouble(join64(w, off));
            case STRING -> 0;
        };
    }

    public static int[] encodeFloat(float v) { return split32(Float.floatToIntBits(v)); }

    public static float decodeFloat(int hi, int lo) { return Float.intBitsToFloat(((hi & 0xFFFF) << 16) | (lo & 0xFFFF)); }

    private static int[] split32(int bits) { return new int[] {(bits >>> 16) & 0xFFFF, bits & 0xFFFF}; }

    private static int[] split64(long bits) {
        return new int[] {(int) ((bits >>> 48) & 0xFFFF), (int) ((bits >>> 32) & 0xFFFF), (int) ((bits >>> 16) & 0xFFFF), (int) (bits & 0xFFFF)};
    }

    private static int join32(int[] w, int off) { return ((w[off] & 0xFFFF) << 16) | (w[off + 1] & 0xFFFF); }

    private static long join64(int[] w, int off) {
        return ((long) (w[off] & 0xFFFF) << 48) | ((long) (w[off + 1] & 0xFFFF) << 32) | ((long) (w[off + 2] & 0xFFFF) << 16) | (w[off + 3] & 0xFFFF);
    }
}
