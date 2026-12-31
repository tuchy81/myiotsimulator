package com.myiot.edge.driver.cmdarea;

/**
 * 명령 영역 필드 (스펙 00 §3.3, 계약 CommandArea와 같은 오프셋). 이름은 OPC UA 노드 이름, offset은 Modbus 워드 오프셋이다.
 * 드라이버에는 계약 라이브러리가 보이지 않으므로 값을 여기에 다시 둔다.
 */
public enum CmdField {
    HB_EDGE(0), HB_PLC(1), CMD_SEQ(2), CMD_CODE(3), CMD_VALUE(4), CMD_REQ(6), CMD_ACK(7), CMD_NAK(8),
    CMD_REASON(9), CMD_DONE(10), CMD_RESULT(11);

    public final int offset;

    CmdField(int offset) {
        this.offset = offset;
    }
}
