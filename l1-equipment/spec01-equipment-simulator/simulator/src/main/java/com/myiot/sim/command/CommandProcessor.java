package com.myiot.sim.command;

import com.myiot.contracts.CommandArea;
import com.myiot.sim.expr.Expr;
import com.myiot.sim.modbus.WordCodec;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * PLC 쪽 명령 영역 핸드셰이크와 인터록 (스펙 00 §3.3, 스펙 01 §4.3).
 * 상태는 13워드 배열 하나다. Modbus는 워드 그대로, OPC UA는 항목별로 읽고 쓴다.
 * 시각은 밖에서 넘겨받는다. 읽기·쓰기·엔진 틱마다 {@link #advance(long)}가 불려 그 시각까지의 상태를 만든다.
 * 스레드 안전하지 않다. 소유한 가상 PLC의 잠금 안에서만 쓴다.
 */
public final class CommandProcessor {
    public interface Host {
        /** 인터록 수식의 tag(). 없으면 NaN. */
        double tagValue(String name);

        /** 명령 번호가 가리키는 태그 이름. 없으면 null (사유 5). */
        String commandTarget(int code);

        /** 값을 태그에 적용하고 적용 후 값을 돌려준다. */
        double apply(int code, double value, long nowMs);
    }

    public record Interlock(Expr when, int nak, Integer code) {}

    private static final AtomicLong IDS = new AtomicLong();
    private static final int LOG_MAX = 500;

    private final String plcId;
    private final Host host;
    private final List<Interlock> interlocks;
    private final long ackDelayMs;
    private final long doneDelayMs;
    private final int[] w = new int[CommandArea.WORDS];
    private final Deque<CommandLogEntry> log = new ArrayDeque<>();
    private Consumer<CommandLogEntry> listener = e -> {};

    private long lastHbPlcMs = -1;
    private long lastHbEdgeMs = -1;

    // 장애 주입 (스펙 01 §5)
    private boolean faultTimeout;
    private int faultReject;
    private double faultDrift;

    private Pending pending;
    private CommandLogEntry current;
    private Last last;

    private static final class Pending {
        CommandLogEntry e;
        long ackAt, doneAt;
        boolean accept, replay, ackSent;
        int seq, code, reason;
        float value;
    }

    /** 직전에 끝난 명령 (같은 SEQ 재전송 판정용). */
    private record Last(int seq, int reason, float result) {}

    public CommandProcessor(String plcId, Host host, List<Interlock> interlocks, long ackDelayMs, long doneDelayMs) {
        this.plcId = plcId;
        this.host = host;
        this.interlocks = List.copyOf(interlocks);
        this.ackDelayMs = ackDelayMs;
        this.doneDelayMs = Math.max(ackDelayMs, doneDelayMs);
    }

    public void setListener(Consumer<CommandLogEntry> l) { this.listener = l; }

    public void setFaults(boolean timeout, int rejectReason, double drift) {
        this.faultTimeout = timeout;
        this.faultReject = rejectReason;
        this.faultDrift = drift;
    }

    /** nowMs까지의 상태를 만든다: HB_PLC 증가, 예약된 ACK·NAK·DONE. */
    public void advance(long now) {
        if (lastHbPlcMs < 0) lastHbPlcMs = now;
        while (now - lastHbPlcMs >= 1000) {       // HB_PLC는 1초마다 증가 (스펙 01 §4.3)
            w[CommandArea.HB_PLC] = (w[CommandArea.HB_PLC] + 1) & 0xFFFF;
            lastHbPlcMs += 1000;
        }
        Pending p = pending;
        if (p == null) return;
        if (!p.ackSent && now >= p.ackAt) {
            p.ackSent = true;
            if (p.accept) {
                w[CommandArea.CMD_ACK] = 1;
                p.e.ackAt = Instant.ofEpochMilli(p.ackAt);
            } else {
                w[CommandArea.CMD_NAK] = 1;
                w[CommandArea.CMD_REASON] = p.reason;
                p.e.nakAt = Instant.ofEpochMilli(p.ackAt);
                if (!p.replay) last = new Last(p.seq, p.reason, 0f);
                pending = null;
                return;
            }
        }
        if (p.accept && p.ackSent && now >= p.doneAt) {
            float result;
            if (p.replay) {
                result = last.result();              // 다시 실행하지 않고 직전 결과
            } else {
                double readback = host.apply(p.code, p.value, now);
                result = (float) (readback + faultDrift);   // readbackDrift 장애면 목표값과 다르게
                last = new Last(p.seq, 0, result);
                p.e.executed = true;
            }
            putFloat(CommandArea.CMD_RESULT, result);
            w[CommandArea.CMD_DONE] = 1;
            p.e.doneAt = Instant.ofEpochMilli(p.doneAt);
            p.e.result = result;
            pending = null;
        }
    }

    /** 워드 읽기 (offset은 베이스에서의 오프셋). */
    public int read(int offset, long now) {
        advance(now);
        return w[offset];
    }

    /** 13워드 전체. */
    public int[] snapshot(long now) {
        advance(now);
        return w.clone();
    }

    /** 워드 쓰기. 엣지가 쓰는 항목만 받고 나머지는 무시한다. */
    public void write(int offset, int word, long now) {
        advance(now);
        word &= 0xFFFF;
        switch (offset) {
            case CommandArea.HB_EDGE -> {
                if (lastHbEdgeMs < 0 || w[offset] != word) lastHbEdgeMs = now;
                w[offset] = word;
            }
            case CommandArea.CMD_SEQ, CommandArea.CMD_CODE, CommandArea.CMD_VALUE, CommandArea.CMD_VALUE + 1 -> w[offset] = word;
            case CommandArea.CMD_REQ -> {
                boolean nv = word != 0, old = w[offset] != 0;
                w[offset] = nv ? 1 : 0;
                if (nv && !old) onRequest(now);
                else if (!nv && old) onRelease(now);
            }
            default -> { /* 읽기 전용 */ }
        }
    }

    public Object readField(CmdField f, long now) {
        advance(now);
        return switch (f.kind) {
            case UINT16 -> w[f.offset];
            case BOOL -> w[f.offset] != 0;
            case REAL -> WordCodec.decodeFloat(w[f.offset], w[f.offset + 1]);
        };
    }

    public void writeField(CmdField f, Object v, long now) {
        if (!f.edgeWritable) return;
        switch (f.kind) {
            case UINT16 -> write(f.offset, ((Number) v).intValue(), now);
            case BOOL -> write(f.offset, v instanceof Boolean b ? (b ? 1 : 0) : ((Number) v).intValue() != 0 ? 1 : 0, now);
            case REAL -> {
                int[] ws = WordCodec.encodeFloat(((Number) v).floatValue());
                write(f.offset, ws[0], now);
                write(f.offset + 1, ws[1], now);
            }
        }
    }

    public List<CommandLogEntry> log() { return new ArrayList<>(log); }

    private void onRequest(long now) {
        w[CommandArea.CMD_ACK] = 0;
        w[CommandArea.CMD_NAK] = 0;
        w[CommandArea.CMD_DONE] = 0;
        w[CommandArea.CMD_REASON] = 0;
        putFloat(CommandArea.CMD_RESULT, 0f);
        int seq = w[CommandArea.CMD_SEQ], code = w[CommandArea.CMD_CODE];
        float value = WordCodec.decodeFloat(w[CommandArea.CMD_VALUE], w[CommandArea.CMD_VALUE + 1]);

        CommandLogEntry e = new CommandLogEntry();
        e.id = IDS.incrementAndGet();
        e.plc = plcId;
        e.receivedAt = Instant.ofEpochMilli(now);
        e.seq = seq;
        e.code = code;
        e.value = value;
        e.targetTag = host.commandTarget(code);
        current = e;
        log.addFirst(e);
        while (log.size() > LOG_MAX) log.removeLast();
        pending = null;

        if (faultTimeout) {                       // cmdTimeout: ACK·NAK를 보내지 않는다
            e.verdict = "TIMEOUT";
            e.detail = "장애 주입 cmdTimeout: 응답하지 않음";
            listener.accept(e);
            return;
        }
        Pending p = new Pending();
        p.e = e;
        p.seq = seq;
        p.code = code;
        p.value = value;
        p.ackAt = now + ackDelayMs;
        p.doneAt = now + doneDelayMs;
        if (last != null && last.seq() == seq) {  // 같은 CMD_SEQ: 다시 실행하지 않는다 (스펙 01 §4.3)
            p.replay = true;
            p.reason = last.reason();
            p.accept = p.reason == 0;
            e.verdict = "DUPLICATE";
            e.reason = p.reason;
            e.detail = "같은 CMD_SEQ 재전송: 다시 실행하지 않고 직전 결과를 돌려줌";
        } else {
            String[] detail = new String[1];
            p.reason = judge(seq, code, value, now, detail);
            p.accept = p.reason == 0;
            e.verdict = p.accept ? "ACCEPT" : "NAK";
            e.reason = p.reason;
            e.detail = detail[0];
        }
        pending = p;
        listener.accept(e);
    }

    /** 인터록 판정. 0이면 수락, 아니면 NAK 사유 코드. */
    private int judge(int seq, int code, float value, long now, String[] detail) {
        if (lastHbEdgeMs < 0 || now - lastHbEdgeMs > CommandArea.HB_STALE_MS) {
            detail[0] = "HB_EDGE가 " + CommandArea.HB_STALE_MS / 1000 + "초 이상 멈춤";
            return CommandArea.NAK_NO_HEARTBEAT;
        }
        if (faultReject > 0) {
            detail[0] = "장애 주입 cmdReject: 사유 " + faultReject;
            return faultReject;
        }
        if (host.commandTarget(code) == null) {
            detail[0] = "알 수 없는 명령 코드 " + code;
            return CommandArea.NAK_UNKNOWN_CODE;
        }
        Expr.Env env = new Expr.Env() {
            @Override public double var(String name) {
                return switch (name) {
                    case "cmd.value" -> value;
                    case "cmd.code" -> code;
                    case "cmd.seq" -> seq;
                    default -> Double.NaN;
                };
            }

            @Override public double tag(String name) { return host.tagValue(name); }
        };
        for (Interlock il : interlocks) {
            if (il.code() != null && il.code() != code) continue;
            if (il.when().test(env)) {
                detail[0] = "인터록: " + il.when().source() + " → NAK " + il.nak();
                return il.nak();
            }
        }
        detail[0] = "인터록 통과";
        return 0;
    }

    /** REQ=0: PLC가 ACK·NAK·DONE을 0으로 (스펙 00 §3.3). REASON·RESULT는 다음 요청까지 남긴다. */
    private void onRelease(long now) {
        w[CommandArea.CMD_ACK] = 0;
        w[CommandArea.CMD_NAK] = 0;
        w[CommandArea.CMD_DONE] = 0;
        if (pending != null) {
            pending.e.detail = pending.e.detail + " (끝나기 전에 REQ 해제)";
            pending = null;
        }
        if (current != null && current.reqClearedAt == null) current.reqClearedAt = Instant.ofEpochMilli(now);
    }

    private void putFloat(int offset, float v) {
        int[] ws = WordCodec.encodeFloat(v);
        w[offset] = ws[0];
        w[offset + 1] = ws[1];
    }
}
