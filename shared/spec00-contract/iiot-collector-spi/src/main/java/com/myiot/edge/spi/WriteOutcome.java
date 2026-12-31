package com.myiot.edge.spi;

/** outcome: DONE | NAK | TIMEOUT. result: 재읽기 값 (DONE일 때). */
public record WriteOutcome(String outcome, String plcReason, Object result, Long plcTs) {
    public static WriteOutcome done(Object result, long plcTs) { return new WriteOutcome("DONE", null, result, plcTs); }

    public static WriteOutcome nak(String reason) { return new WriteOutcome("NAK", reason, null, System.currentTimeMillis()); }

    public static WriteOutcome timeout() { return new WriteOutcome("TIMEOUT", null, null, null); }
}
