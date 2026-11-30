package com.myiot.contracts;

/**
 * PLC 명령 영역 맵 (스펙 00 §3.3). 값은 베이스 주소에서의 오프셋(Modbus holding register 워드)이다.
 * OPC UA에서는 베이스 노드 아래 같은 이름의 노드다 (예: {@code "DB20"."Cmd"."CMD_REQ"}).
 */
public final class CommandArea {
    public static final int HB_EDGE = 0;      // W UInt16, 1초마다 증가
    public static final int HB_PLC = 1;       // R UInt16
    public static final int CMD_SEQ = 2;      // W UInt16, commandId 해시 하위 16비트
    public static final int CMD_CODE = 3;     // W UInt16
    public static final int CMD_VALUE = 4;    // W REAL (2워드, 상위 워드 먼저)
    public static final int CMD_REQ = 6;      // W Bool
    public static final int CMD_ACK = 7;      // R Bool
    public static final int CMD_NAK = 8;      // R Bool
    public static final int CMD_REASON = 9;   // R UInt16
    public static final int CMD_DONE = 10;    // R Bool
    public static final int CMD_RESULT = 11;  // R REAL (2워드)
    public static final int WORDS = 13;

    public static final long ACK_TIMEOUT_MS = 2000;
    public static final long HB_STALE_MS = 5000;

    /** PLC 거부 사유 (스펙 01 §4.3). */
    public static final int NAK_STATE = 3;
    public static final int NAK_RANGE = 4;
    public static final int NAK_UNKNOWN_CODE = 5;
    public static final int NAK_NO_HEARTBEAT = 9;

    private CommandArea() {}

    /** OPC UA 노드 식별자 문자열: base가 {@code "DB20"."Cmd"}이면 {@code "DB20"."Cmd"."CMD_REQ"}. */
    public static String node(String base, String name) { return base + ".\"" + name + "\""; }

    /** CMD_SEQ 값: commandId 해시의 하위 16비트. 0은 "명령 없음"과 헷갈리므로 1로 바꾼다. */
    public static int seqOf(String commandId) {
        int v = commandId.hashCode() & 0xFFFF;
        return v == 0 ? 1 : v;
    }
}
