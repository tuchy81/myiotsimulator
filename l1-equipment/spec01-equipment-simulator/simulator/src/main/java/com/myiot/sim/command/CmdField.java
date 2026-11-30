package com.myiot.sim.command;

import com.myiot.contracts.CommandArea;

/** 명령 영역 항목의 이름·오프셋·타입·방향 (스펙 00 §3.3). OPC UA 노드 이름으로도 쓴다. */
public enum CmdField {
    HB_EDGE(CommandArea.HB_EDGE, Kind.UINT16, true),
    HB_PLC(CommandArea.HB_PLC, Kind.UINT16, false),
    CMD_SEQ(CommandArea.CMD_SEQ, Kind.UINT16, true),
    CMD_CODE(CommandArea.CMD_CODE, Kind.UINT16, true),
    CMD_VALUE(CommandArea.CMD_VALUE, Kind.REAL, true),
    CMD_REQ(CommandArea.CMD_REQ, Kind.BOOL, true),
    CMD_ACK(CommandArea.CMD_ACK, Kind.BOOL, false),
    CMD_NAK(CommandArea.CMD_NAK, Kind.BOOL, false),
    CMD_REASON(CommandArea.CMD_REASON, Kind.UINT16, false),
    CMD_DONE(CommandArea.CMD_DONE, Kind.BOOL, false),
    CMD_RESULT(CommandArea.CMD_RESULT, Kind.REAL, false);

    public enum Kind { UINT16, BOOL, REAL }

    public final int offset;
    public final Kind kind;
    /** 엣지가 쓰는 항목인가. */
    public final boolean edgeWritable;

    CmdField(int offset, Kind kind, boolean edgeWritable) {
        this.offset = offset;
        this.kind = kind;
        this.edgeWritable = edgeWritable;
    }

    public int words() { return kind == Kind.REAL ? 2 : 1; }
}
