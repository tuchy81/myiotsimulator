package com.myiot.edge.cmdlink;

/**
 * PLC 명령 전용 영역 필드 (아키텍처 §10.1 "+0–+12", 계약 CommandArea와 같은 오프셋). offset·words는 Modbus holding register 워드 기준이고,
 * 다른 프로토콜의 링크는 이름으로 주소를 정해도 된다 (예: OPC UA는 base 노드 아래 같은 이름의 노드).
 */
public enum CommandField {
    HB_EDGE(0, 1, Type.UINT16, Dir.WRITE),
    HB_PLC(1, 1, Type.UINT16, Dir.READ),
    CMD_SEQ(2, 1, Type.UINT16, Dir.WRITE),
    CMD_CODE(3, 1, Type.UINT16, Dir.WRITE),
    CMD_VALUE(4, 2, Type.REAL, Dir.WRITE),
    CMD_REQ(6, 1, Type.BOOL, Dir.WRITE),
    CMD_ACK(7, 1, Type.BOOL, Dir.READ),
    CMD_NAK(8, 1, Type.BOOL, Dir.READ),
    CMD_REASON(9, 1, Type.UINT16, Dir.READ),
    CMD_DONE(10, 1, Type.BOOL, Dir.READ),
    CMD_RESULT(11, 2, Type.REAL, Dir.READ);

    /** 영역 전체 워드 수. */
    public static final int WORDS = 13;

    private final int offset;
    private final int words;
    private final Type type;
    private final Dir dir;

    CommandField(int offset, int words, Type type, Dir dir) {
        this.offset = offset;
        this.words = words;
        this.type = type;
        this.dir = dir;
    }

    public int offset() { return offset; }

    public int words() { return words; }

    public Type type() { return type; }

    public Dir dir() { return dir; }

    /** UINT16 → Integer, REAL → Float(상위 워드 먼저), BOOL → Boolean. */
    public enum Type { UINT16, REAL, BOOL }

    public enum Dir { READ, WRITE }
}
