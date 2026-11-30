package com.myiot.edge.cmd.plc;

import java.util.function.LongSupplier;

/**
 * PLC 핸드셰이크 (스펙 00 §3.3, 스펙 03 §8.2).
 * SEQ·CODE·VALUE 쓰기 → REQ=1 → ACK 또는 NAK(2초 대기) → DONE과 RESULT → REQ=0 → PLC가 ACK·DONE을 0으로.
 */
public final class Handshake {
    public enum Kind { DONE, NAK, TIMEOUT }

    /** reason: NAK일 때 CMD_REASON. result: DONE일 때 CMD_RESULT. plcTs: ACK·NAK·DONE을 본 엣지 시각. */
    public record Result(Kind kind, int reason, Float result, long plcTs) {}

    public record Timing(long ackTimeoutMs, long doneTimeoutMs, long pollMs) {
        public static final Timing DEFAULT = new Timing(2000, 10_000, 50);
    }

    @FunctionalInterface
    public interface Sleeper {
        void sleep(long ms) throws InterruptedException;
    }

    private Handshake() {}

    public static Result run(PlcLink plc, int seq, int code, float value, Timing t, LongSupplier clock, Sleeper sleeper) throws Exception {
        // 앞선 요청의 흔적을 지운다: REQ=0으로 두고 PLC가 ACK·NAK·DONE을 내릴 시간을 준다
        plc.writeBool(CmdField.CMD_REQ, false);
        long clearUntil = clock.getAsLong() + t.ackTimeoutMs();
        while ((plc.readBool(CmdField.CMD_ACK) || plc.readBool(CmdField.CMD_NAK) || plc.readBool(CmdField.CMD_DONE))
                && clock.getAsLong() < clearUntil) {
            sleeper.sleep(t.pollMs());
        }
        plc.writeU16(CmdField.CMD_SEQ, seq);
        plc.writeU16(CmdField.CMD_CODE, code);
        plc.writeReal(CmdField.CMD_VALUE, value);
        plc.writeBool(CmdField.CMD_REQ, true);
        try {
            long deadline = clock.getAsLong() + t.ackTimeoutMs();
            while (true) {
                if (plc.readBool(CmdField.CMD_NAK)) return new Result(Kind.NAK, plc.readU16(CmdField.CMD_REASON), null, clock.getAsLong());
                if (plc.readBool(CmdField.CMD_ACK)) break;
                if (clock.getAsLong() >= deadline) return new Result(Kind.TIMEOUT, 0, null, clock.getAsLong());
                sleeper.sleep(t.pollMs());
            }
            deadline = clock.getAsLong() + t.doneTimeoutMs();
            while (true) {
                if (plc.readBool(CmdField.CMD_DONE)) return new Result(Kind.DONE, 0, plc.readReal(CmdField.CMD_RESULT), clock.getAsLong());
                if (plc.readBool(CmdField.CMD_NAK)) return new Result(Kind.NAK, plc.readU16(CmdField.CMD_REASON), null, clock.getAsLong());
                if (clock.getAsLong() >= deadline) return new Result(Kind.TIMEOUT, 0, null, clock.getAsLong());
                sleeper.sleep(t.pollMs());
            }
        } finally {
            plc.writeBool(CmdField.CMD_REQ, false); // 어떤 결과든 요청을 내린다
        }
    }
}
