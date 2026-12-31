package com.myiot.contracts.payload;

/** local/v1/cmd/result/{deviceId} (B05 (6), 드라이버 → C04, QoS 1). outcome: DONE | NAK | TIMEOUT. */
public record CmdWriteResult(String writeId, String commandId, String outcome, String plcReason, Object result, Long plcTs) {
    public static final String DONE = "DONE";
    public static final String NAK = "NAK";
    public static final String TIMEOUT = "TIMEOUT";
}
