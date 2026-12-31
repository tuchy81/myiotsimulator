package com.myiot.edge.linktck;

import com.myiot.contracts.CommandArea;
import com.myiot.contracts.edgeconfig.EdgeConfig;
import com.myiot.contracts.payload.ReasonCodes;
import com.myiot.edge.cmdlink.CommandField;
import com.myiot.edge.cmdlink.CommandLink;
import com.myiot.edge.cmdlink.LinkException;
import com.myiot.edge.linkhost.LinkHandshake;
import com.myiot.edge.linkhost.Readback;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;

/**
 * 시뮬레이터 핸드셰이크 5종 (B16-4 검수): 수락·거부·무응답·재읽기 불일치·SEQ 재전송.
 * C04와 같은 코드(cmdlink-host {@link LinkHandshake}, {@link Readback})로 링크를 돌리고 C04가 낼 판정을 확인한다.
 */
public final class HandshakeScenarios {
    /** 시험 시간 (실시간). */
    public static final LinkHandshake.Timing TIMING = new LinkHandshake.Timing(1500, 4000, 25);
    static final long READBACK_TIMEOUT_MS = 1000;
    static final long READBACK_POLL_MS = 50;

    public record Outcome(String scenario, boolean pass, String detail) {}

    /** C04 판정 하나. stage: VERIFIED | REJECTED, reason: 사유 코드. */
    public record Run(String stage, String reason, Integer plcReason, Double readback, long elapsedMs) {
        @Override
        public String toString() {
            return stage + (reason == null ? "" : ":" + reason) + (plcReason == null ? "" : " plcReason=" + plcReason)
                    + (readback == null ? "" : " readback=" + readback) + " (" + elapsedMs + " ms)";
        }
    }

    private HandshakeScenarios() {}

    /** C04 CommandProcessor와 같은 판정: 핸드셰이크 → (DONE) 재읽기. */
    public static Run execute(CommandLink link, int seq, int code, float value, String tag, double tol, LinkHandshake.Timing t) {
        long t0 = System.currentTimeMillis();
        try {
            LinkHandshake.Result r = LinkHandshake.run(link, seq, code, value, t, System::currentTimeMillis, Thread::sleep);
            return switch (r.kind()) {
                case NAK -> new Run("REJECTED", ReasonCodes.E_PLC_REJECT, r.reason(), null, System.currentTimeMillis() - t0);
                case TIMEOUT -> new Run("REJECTED", ReasonCodes.E_PLC_TIMEOUT, null, null, System.currentTimeMillis() - t0);
                case DONE -> {
                    Readback.Verdict v = Readback.judge(link, tag, value, tol, r.result(), READBACK_TIMEOUT_MS, READBACK_POLL_MS,
                            System::currentTimeMillis, Thread::sleep);
                    yield new Run(v.ok() ? "VERIFIED" : "REJECTED", v.ok() ? null : ReasonCodes.E_READBACK, null, v.value(),
                            System.currentTimeMillis() - t0);
                }
            };
        } catch (LinkException e) {
            return new Run("REJECTED", ReasonCodes.E_PLC_TIMEOUT, null, null, System.currentTimeMillis() - t0);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Run("REJECTED", ReasonCodes.E_PLC_TIMEOUT, null, null, System.currentTimeMillis() - t0);
        }
    }

    /**
     * 5종을 돌린다. links: 시나리오 설정 → 새 링크 (연결 전). 시나리오마다 연결 → HB_EDGE → 명령 → 닫기.
     */
    public static List<Outcome> run(Harness h, EdgeConfig.Device dev, Function<Harness.Setup, CommandLink> links) {
        List<Outcome> out = new ArrayList<>();
        EdgeConfig.Whitelist w = dev.command().whitelist().get(0);
        String tag = w.tag();
        int code = w.commandCode();
        double lo = w.min();
        double hi = w.max();
        float v1 = round(lo + (hi - lo) * 0.5);
        float v2 = round(lo + (hi - lo) * 0.6);
        float v3 = round(lo + (hi - lo) * 0.7);
        int[] hb = {1};

        out.add(scenario("S1 accept", h, Harness.Fault.NONE, dev, links, hb, link -> {
            Run r = execute(link, seq(), code, v1, tag, Readback.defaultTolerance(v1), TIMING);
            if (!"VERIFIED".equals(r.stage())) return "expected VERIFIED, got " + r;
            String cleared = cleared(link);
            return cleared != null ? cleared : "ok " + r;
        }));
        out.add(scenario("S2 reject (NAK)", h, Harness.Fault.REJECT, dev, links, hb, link -> {
            double before = LinkHandshake.number(tag, link.readTag(tag));
            Run r = execute(link, seq(), code, v2, tag, Readback.defaultTolerance(v2), TIMING);
            if (!ReasonCodes.E_PLC_REJECT.equals(r.reason())) return "expected REJECTED:E_PLC_REJECT, got " + r;
            if (r.plcReason() == null || r.plcReason() != h.rejectReason()) return "expected plcReason " + h.rejectReason() + ", got " + r;
            double after = LinkHandshake.number(tag, link.readTag(tag));
            if (Math.abs(after - before) > 1e-6) return "PLC value changed on NAK: " + before + " → " + after;
            String cleared = cleared(link);
            return cleared != null ? cleared : "ok " + r;
        }));
        out.add(scenario("S3 no response", h, Harness.Fault.SILENT, dev, links, hb, link -> {
            Run r = execute(link, seq(), code, v2, tag, Readback.defaultTolerance(v2), TIMING);
            if (!ReasonCodes.E_PLC_TIMEOUT.equals(r.reason())) return "expected REJECTED:E_PLC_TIMEOUT, got " + r;
            if (r.elapsedMs() < TIMING.ackTimeoutMs() || r.elapsedMs() > TIMING.ackTimeoutMs() + 2000)
                return "ACK wait should be ~" + TIMING.ackTimeoutMs() + " ms, was " + r.elapsedMs();
            return "ok " + r;
        }));
        out.add(scenario("S4 readback mismatch", h, Harness.Fault.DRIFT, dev, links, hb, link -> {
            Run r = execute(link, seq(), code, v3, tag, Readback.defaultTolerance(v3), TIMING);
            if (!ReasonCodes.E_READBACK.equals(r.reason())) return "expected REJECTED:E_READBACK, got " + r;
            return "ok " + r;
        }));
        out.add(scenario("S5 SEQ resend", h, Harness.Fault.NONE, dev, links, hb, link -> {
            int s = seq();
            Run first = execute(link, s, code, v2, tag, Readback.defaultTolerance(v2), TIMING);
            if (!"VERIFIED".equals(first.stage())) return "first command: expected VERIFIED, got " + first;
            Run again = execute(link, s, code, v3, tag, Readback.defaultTolerance(v3), TIMING);
            double now = LinkHandshake.number(tag, link.readTag(tag));
            if (Math.abs(now - v2) > Readback.defaultTolerance(v2)) return "PLC re-executed the same CMD_SEQ: value " + now + " (want " + v2 + ")";
            if (!ReasonCodes.E_READBACK.equals(again.reason())) return "resend with same CMD_SEQ: expected REJECTED:E_READBACK, got " + again;
            return "ok first " + first + ", resend " + again;
        }));
        return out;
    }

    @FunctionalInterface
    interface Body {
        /** 실패 사유 또는 "ok …". */
        String run(CommandLink link) throws Exception;
    }

    private static Outcome scenario(String name, Harness h, Harness.Fault fault, EdgeConfig.Device dev,
                                    Function<Harness.Setup, CommandLink> links, int[] hb, Body body) {
        CommandLink link = null;
        try {
            Harness.Setup s = h.prepare(fault, dev);
            link = links.apply(s);
            link.connect();
            link.write(CommandField.HB_EDGE, hb[0]++ & 0xFFFF);
            String r = body.run(link);
            return new Outcome(name, r.startsWith("ok"), r);
        } catch (Exception e) {
            return new Outcome(name, false, "threw " + e);
        } finally {
            if (link != null) {
                try {
                    link.close();
                } catch (RuntimeException ignored) {
                    // close 실패는 별도 검사
                }
            }
        }
    }

    /** REQ=0 뒤 PLC가 ACK·NAK·DONE을 내렸는가 (C04가 REQ를 원복했다는 뜻). */
    private static String cleared(CommandLink link) throws Exception {
        long until = System.currentTimeMillis() + 1000;
        while (System.currentTimeMillis() < until) {
            if (!LinkHandshake.bool(link, CommandField.CMD_ACK) && !LinkHandshake.bool(link, CommandField.CMD_NAK)
                    && !LinkHandshake.bool(link, CommandField.CMD_DONE)) return null;
            Thread.sleep(25);
        }
        return "ACK/NAK/DONE still set 1 s after CMD_REQ=0";
    }

    private static int seq() {
        return CommandArea.seqOf(UUID.randomUUID().toString());
    }

    private static float round(double v) {
        return (float) (Math.round(v * 10) / 10.0);
    }
}
