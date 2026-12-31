package com.myiot.contracts.payload;

/**
 * local/v1/cmd/write/{deviceId} (B05 (6), C04 → 드라이버, QoS 1). C04가 G4 검증을 끝낸 지시만 나간다.
 * writeId = "{commandId}/{시도 번호}". 같은 writeId를 다시 받으면 드라이버는 PLC에 쓰지 않고 직전 결과를 회신한다.
 */
public record CmdWrite(String writeId, String commandId, String deviceId, long cmdSeq, int commandCode,
                       Object value, String valueType, long ackTimeoutMs, long deadlineTs) {}
