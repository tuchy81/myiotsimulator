package com.myiot.edge.uplink.journal;

/** 저널 기록 1건 (스펙 03 §7.1 msg 테이블). */
public record Rec(Pos pos, long tsMs, String deviceId, int kind, byte[] payload) {
    public static final int KIND_DATA = 1;
    public static final int KIND_BIRTH = 2;
    public static final int KIND_CONN = 3;
    public static final int KIND_SYS = 4;
}
