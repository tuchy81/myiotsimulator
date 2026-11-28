package com.myiot.sim.plc;

import java.nio.ByteBuffer;

/** 값 → 16비트 워드 배열. byteOrder: ABCD(빅엔디언, 기본), CDAB(워드 스왑), BADC(바이트 스왑), DCBA(리틀엔디언). */
public final class Codec {
    private Codec() {}

    public static int[] encode(String type, double v, String byteOrder) {
        int n = Address.words(type);
        ByteBuffer b = ByteBuffer.allocate(n * 2);
        switch (type) {
            case "bool", "int16", "uint16" -> b.putShort((short) Math.round(v));
            case "int32", "uint32" -> b.putInt((int) Math.round(v));
            case "float32" -> b.putFloat((float) v);
            case "int64" -> b.putLong(Math.round(v));
            case "float64" -> b.putDouble(v);
            default -> throw new IllegalArgumentException(type);
        }
        byte[] bytes = reorder(b.array(), byteOrder);
        int[] words = new int[n];
        for (int i = 0; i < n; i++) words[i] = ((bytes[2 * i] & 0xff) << 8) | (bytes[2 * i + 1] & 0xff);
        return words;
    }

    static byte[] reorder(byte[] be, String order) {
        if (order == null || order.equals("ABCD") || be.length < 4) return be;
        byte[] out = new byte[be.length];
        int words = be.length / 2;
        for (int w = 0; w < words; w++) {
            int src = switch (order) {
                case "CDAB" -> words - 1 - w;
                case "DCBA" -> words - 1 - w;
                default -> w; // BADC
            };
            boolean swapBytes = order.equals("BADC") || order.equals("DCBA");
            out[2 * w] = be[2 * src + (swapBytes ? 1 : 0)];
            out[2 * w + 1] = be[2 * src + (swapBytes ? 0 : 1)];
        }
        return out;
    }
}
