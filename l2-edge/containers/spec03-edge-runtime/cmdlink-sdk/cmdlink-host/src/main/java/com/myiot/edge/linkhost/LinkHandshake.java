package com.myiot.edge.linkhost;

import com.myiot.contracts.CommandArea;
import com.myiot.edge.cmdlink.CommandField;
import com.myiot.edge.cmdlink.CommandLink;
import com.myiot.edge.cmdlink.LinkException;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * 프로토콜 중립 PLC 핸드셰이크 (B16-4, INTERFACES-v2.3 §4, 아키텍처 §10.1). v2.2 C04 {@code plc/Handshake}와 같은 순서·시간 초과다:
 * REQ=0으로 앞 요청 정리(ackTimeout 안에 ACK·NAK·DONE이 내려가지 않으면 쓰지 않고 TIMEOUT) → SEQ·CODE·VALUE → REQ=1
 * → ACK 또는 NAK(ackTimeout) → DONE과 RESULT(doneTimeout) → 어떤 결과든 REQ=0 (이때 난 예외는 결과를 바꾸지 않는다).
 * 필드 I/O만 명령 링크({@link CommandLink#write}/{@link CommandLink#read})에 맡기고, 판정·순서·시간은 여기(C04)가 한다.
 */
public final class LinkHandshake {
    public enum Kind { DONE, NAK, TIMEOUT }

    /** reason: NAK일 때 CMD_REASON. result: DONE일 때 CMD_RESULT. plcTs: ACK·NAK·DONE을 본 엣지 시각. */
    public record Result(Kind kind, int reason, Float result, long plcTs) {}

    public record Timing(long ackTimeoutMs, long doneTimeoutMs, long pollMs) {
        public static final Timing DEFAULT = new Timing(CommandArea.ACK_TIMEOUT_MS, 10_000, 50);

        /** command.params의 ackTimeoutMs·doneTimeoutMs로 덮어쓴다 (INTERFACES-v2.3 §4). */
        public Timing with(Map<String, Object> params) {
            if (params == null) return this;
            return new Timing(num(params.get("ackTimeoutMs"), ackTimeoutMs), num(params.get("doneTimeoutMs"), doneTimeoutMs), pollMs);
        }

        private static long num(Object v, long def) {
            if (v instanceof Number n && n.longValue() > 0) return n.longValue();
            if (v instanceof String s) {
                try {
                    long l = Long.parseLong(s.trim());
                    return l > 0 ? l : def;
                } catch (NumberFormatException ignored) {
                    return def;
                }
            }
            return def;
        }
    }

    @FunctionalInterface
    public interface Sleeper {
        void sleep(long ms) throws InterruptedException;
    }

    private static final System.Logger LOG = System.getLogger(LinkHandshake.class.getName());

    private LinkHandshake() {}

    public static Result run(CommandLink plc, int seq, int code, float value, Timing t, LongSupplier clock, Sleeper sleeper)
            throws LinkException, InterruptedException {
        // 앞선 요청의 흔적을 지운다: REQ=0으로 두고 PLC가 ACK·NAK·DONE을 내릴 시간(ackTimeout)을 준다.
        // 그 안에 내려가지 않으면 SEQ·CODE·VALUE·REQ=1을 쓰지 않고 끝낸다 (A-05 ①): 묵은 DONE을 새 요청의 결과로 읽지 않는다.
        // 이때의 TIMEOUT(E_PLC_TIMEOUT)은 PLC가 이 요청을 실행하지 않았음이 확실한 경우다.
        plc.write(CommandField.CMD_REQ, Boolean.FALSE);
        long clearUntil = clock.getAsLong() + t.ackTimeoutMs();
        while (bool(plc, CommandField.CMD_ACK) || bool(plc, CommandField.CMD_NAK) || bool(plc, CommandField.CMD_DONE)) {
            if (clock.getAsLong() >= clearUntil) {
                LOG.log(System.Logger.Level.WARNING,
                        "PLC did not clear ACK/NAK/DONE within {0} ms after CMD_REQ=0; request seq {1} not written", t.ackTimeoutMs(), seq & 0xFFFF);
                return new Result(Kind.TIMEOUT, 0, null, clock.getAsLong());
            }
            sleeper.sleep(t.pollMs());
        }
        plc.write(CommandField.CMD_SEQ, seq & 0xFFFF);
        plc.write(CommandField.CMD_CODE, code & 0xFFFF);
        plc.write(CommandField.CMD_VALUE, value);
        Result outcome;
        try {
            plc.write(CommandField.CMD_REQ, Boolean.TRUE);
            outcome = await(plc, t, clock, sleeper);
        } catch (LinkException | InterruptedException | RuntimeException e) {
            // 결과를 정하지 못했다: 요청은 내리되, 내리다 난 예외가 원래 예외를 가리지 않게 한다
            try {
                plc.write(CommandField.CMD_REQ, Boolean.FALSE);
            } catch (LinkException | RuntimeException release) {
                e.addSuppressed(release);
            }
            throw e;
        }
        // 어떤 결과든 요청을 내린다. 내리다 난 예외는 이미 정해진 결과를 바꾸지 않는다 (A-05 ②):
        // PLC가 DONE을 냈는데 E_PLC_TIMEOUT으로 보고하면 실행된 명령이 미실행으로 기록된다. 남은 REQ=1은 다음 요청의 정리 단계가 내린다
        try {
            plc.write(CommandField.CMD_REQ, Boolean.FALSE);
        } catch (LinkException | RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING,
                    "CMD_REQ=0 failed after outcome {0} of seq {1} (outcome kept): {2}", outcome.kind(), seq & 0xFFFF, e.toString());
        }
        return outcome;
    }

    private static Result await(CommandLink plc, Timing t, LongSupplier clock, Sleeper sleeper) throws LinkException, InterruptedException {
        long deadline = clock.getAsLong() + t.ackTimeoutMs();
        while (true) {
            if (bool(plc, CommandField.CMD_NAK)) return new Result(Kind.NAK, u16(plc, CommandField.CMD_REASON), null, clock.getAsLong());
            if (bool(plc, CommandField.CMD_ACK)) break;
            if (clock.getAsLong() >= deadline) return new Result(Kind.TIMEOUT, 0, null, clock.getAsLong());
            sleeper.sleep(t.pollMs());
        }
        deadline = clock.getAsLong() + t.doneTimeoutMs();
        while (true) {
            if (bool(plc, CommandField.CMD_DONE)) return new Result(Kind.DONE, 0, real(plc, CommandField.CMD_RESULT), clock.getAsLong());
            if (bool(plc, CommandField.CMD_NAK)) return new Result(Kind.NAK, u16(plc, CommandField.CMD_REASON), null, clock.getAsLong());
            if (clock.getAsLong() >= deadline) return new Result(Kind.TIMEOUT, 0, null, clock.getAsLong());
            sleeper.sleep(t.pollMs());
        }
    }

    // ---- 링크가 돌려준 값의 정규화 (SPI: UINT16 → Integer, REAL → Float, BOOL → Boolean. 숫자로 와도 받아 준다) ----

    public static boolean bool(CommandLink plc, CommandField f) throws LinkException {
        return toBool(f, plc.read(f));
    }

    public static int u16(CommandLink plc, CommandField f) throws LinkException {
        Object v = plc.read(f);
        if (v instanceof Number n) return n.intValue() & 0xFFFF;
        if (v instanceof Boolean b) return b ? 1 : 0;
        throw new LinkException("type", f + ": expected UINT16, got " + typeName(v));
    }

    public static Float real(CommandLink plc, CommandField f) throws LinkException {
        Object v = plc.read(f);
        if (v instanceof Number n) return n.floatValue();
        throw new LinkException("type", f + ": expected REAL, got " + typeName(v));
    }

    static boolean toBool(CommandField f, Object v) throws LinkException {
        if (v instanceof Boolean b) return b;
        if (v instanceof Number n) return n.intValue() != 0;
        throw new LinkException("type", f + ": expected BOOL, got " + typeName(v));
    }

    /** 재읽기·사전조건용 태그값 → double. Boolean은 1/0. 숫자가 아니면 LinkException. */
    public static double number(String tag, Object v) throws LinkException {
        if (v instanceof Boolean b) return b ? 1 : 0;
        if (v instanceof Number n) return n.doubleValue();
        throw new LinkException("type", tag + " is not numeric: " + typeName(v));
    }

    private static String typeName(Object v) {
        return v == null ? "null" : v.getClass().getSimpleName();
    }
}
