package com.myiot.contracts.payload;

/** local/v1/cmd/ack = iiot/v1/{G}/{E}/cmd/ack 페이로드. */
public record CmdAck(String commandId, CmdStage stage, String reasonCode, Object readbackValue, Long edgeTs, Long plcTs) {}
