package com.myiot.edge.driver.cmdarea;

import java.util.function.LongSupplier;

/**
 * 명령 영역 핸드셰이크 1회 (스펙 00 §3.3, B05 (6)). C04 cmd-agent의 plc/Handshake와 같은 순서다:
 * REQ=0으로 앞 요청 정리 → SEQ·CODE·VALUE → REQ=1 → ACK 또는 NAK(ackTimeout) → DONE과 RESULT(doneTimeout) → REQ=0.
 * 드라이버는 판정하지 않는다. 결과(DONE·NAK·TIMEOUT)와 PLC가 돌려준 값만 넘긴다.
 */
public final class Handshake {
    public enum Kind { DONE, NAK, TIMEOUT }

    /** reason: NAK일 때 CMD_REASON. result: DONE일 때 CMD_RESULT. plcTs: ACK·NAK·DONE을 본 시각. */
    public record Result(Kind kind, int reason, Float result, long plcTs) {}

    @FunctionalInterface
    public interface Sleeper {
        void sleep(long ms) throws InterruptedException;
    }

    public static final long POLL_MS = 50;

    private Handshake() {}

    public static Result run(CmdLink plc, int seq, int code, float value, long ackTimeoutMs, long doneTimeoutMs,
                             LongSupplier clock, Sleeper sleeper) throws Exception {
        plc.writeBool(CmdField.CMD_REQ, false);
        long clearUntil = clock.getAsLong() + ackTimeoutMs;
        while ((plc.readBool(CmdField.CMD_ACK) || plc.readBool(CmdField.CMD_NAK) || plc.readBool(CmdField.CMD_DONE))
                && clock.getAsLong() < clearUntil) {
            sleeper.sleep(POLL_MS);
        }
        plc.writeU16(CmdField.CMD_SEQ, seq);
        plc.writeU16(CmdField.CMD_CODE, code);
        plc.writeReal(CmdField.CMD_VALUE, value);
        plc.writeBool(CmdField.CMD_REQ, true);
        try {
            long deadline = clock.getAsLong() + ackTimeoutMs;
            while (true) {
                if (plc.readBool(CmdField.CMD_NAK)) return new Result(Kind.NAK, plc.readU16(CmdField.CMD_REASON), null, clock.getAsLong());
                if (plc.readBool(CmdField.CMD_ACK)) break;
                if (clock.getAsLong() >= deadline) return new Result(Kind.TIMEOUT, 0, null, clock.getAsLong());
                sleeper.sleep(POLL_MS);
            }
            deadline = clock.getAsLong() + doneTimeoutMs;
            while (true) {
                if (plc.readBool(CmdField.CMD_DONE)) return new Result(Kind.DONE, 0, plc.readReal(CmdField.CMD_RESULT), clock.getAsLong());
                if (plc.readBool(CmdField.CMD_NAK)) return new Result(Kind.NAK, plc.readU16(CmdField.CMD_REASON), null, clock.getAsLong());
                if (clock.getAsLong() >= deadline) return new Result(Kind.TIMEOUT, 0, null, clock.getAsLong());
                sleeper.sleep(POLL_MS);
            }
        } finally {
            plc.writeBool(CmdField.CMD_REQ, false);
        }
    }
}
