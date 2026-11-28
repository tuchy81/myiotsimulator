package com.myiot.edge.collector.driver;

import java.nio.ByteBuffer;

/** 16비트 워드 → 값. byteOrder: ABCD(기본), CDAB(워드 스왑), BADC(바이트 스왑), DCBA(리틀엔디언). */
public final class RegisterCodec {
    private RegisterCodec() {}

    public static Number decode(String type, int[] words, String byteOrder) {
        byte[] b = new byte[words.length * 2];
        for (int i = 0; i < words.length; i++) {
            b[2 * i] = (byte) (words[i] >> 8);
            b[2 * i + 1] = (byte) words[i];
        }
        ByteBuffer bb = ByteBuffer.wrap(toBigEndian(b, byteOrder));
        return switch (type) {
            case "int16" -> bb.getShort();
            case "uint16", "bool" -> bb.getShort() & 0xffff;
            case "int32" -> bb.getInt();
            case "uint32" -> Integer.toUnsignedLong(bb.getInt());
            case "float32" -> bb.getFloat();
            case "int64" -> bb.getLong();
            case "float64" -> bb.getDouble();
            default -> throw new IllegalArgumentException(type);
        };
    }

    /** 장비 바이트 순서 → 빅엔디언. 순서 변환은 자기 역원이다. */
    static byte[] toBigEndian(byte[] in, String order) {
        if (order == null || order.equals("ABCD") || in.length < 4) return in;
        byte[] out = new byte[in.length];
        int words = in.length / 2;
        boolean reverseWords = order.equals("CDAB") || order.equals("DCBA");
        boolean swapBytes = order.equals("BADC") || order.equals("DCBA");
        for (int w = 0; w < words; w++) {
            int src = reverseWords ? words - 1 - w : w;
            out[2 * w] = in[2 * src + (swapBytes ? 1 : 0)];
            out[2 * w + 1] = in[2 * src + (swapBytes ? 0 : 1)];
        }
        return out;
    }
}
