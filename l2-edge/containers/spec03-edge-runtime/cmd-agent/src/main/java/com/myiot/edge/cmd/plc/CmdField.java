package com.myiot.edge.cmd.plc;

import com.myiot.contracts.CommandArea;

/** 명령 영역의 필드 (스펙 00 §3.3). 이름은 OPC UA 노드 이름, offset은 Modbus 워드 오프셋이다. */
public enum CmdField {
    HB_EDGE(CommandArea.HB_EDGE), HB_PLC(CommandArea.HB_PLC), CMD_SEQ(CommandArea.CMD_SEQ), CMD_CODE(CommandArea.CMD_CODE),
    CMD_VALUE(CommandArea.CMD_VALUE), CMD_REQ(CommandArea.CMD_REQ), CMD_ACK(CommandArea.CMD_ACK), CMD_NAK(CommandArea.CMD_NAK),
    CMD_REASON(CommandArea.CMD_REASON), CMD_DONE(CommandArea.CMD_DONE), CMD_RESULT(CommandArea.CMD_RESULT);

    public final int offset;

    CmdField(int offset) {
        this.offset = offset;
    }
}
