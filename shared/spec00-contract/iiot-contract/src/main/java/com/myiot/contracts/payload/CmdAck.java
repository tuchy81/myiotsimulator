package com.myiot.contracts.payload;

/** local/v1/cmd/ack = iiot/v1/{G}/{E}/cmd/ack = iiot.cmd.result 값 (스펙 00 §5.5). */
public record CmdAck(String commandId, CmdStage stage, String reasonCode, Object readbackValue,
                     Long edgeTs, Long plcTs, String agentVersion) {}
