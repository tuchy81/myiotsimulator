package com.myiot.edge.spi;

/** C04가 G4를 끝낸 쓰기 지시 (local/v1/cmd/write/{deviceId}에서 호스트가 옮겨 준 것). */
public record CommandWrite(String writeId, String commandId, long cmdSeq, int commandCode, Object value,
                           String valueType, long ackTimeoutMs, long deadlineTs) {}
