package com.myiot.edge.linkhost;

import com.myiot.edge.cmdlink.CommandLink;
import java.util.function.LongSupplier;

/**
 * 재읽기 판정 (스펙 03 §8.2-4, v2.2 C04와 같은 규칙): PLC가 돌려준 CMD_RESULT(적용 후 값)와 다시 읽은 대상 태그
 * ({@link CommandLink#readTag})가 모두 목표값 ± 허용오차 안이면 통과. 태그는 timeoutMs 동안 pollMs 간격으로 다시 읽는다.
 */
public final class Readback {
    /** ok: VERIFIED 여부. value: 마지막으로 본 값(CMD_RESULT 불일치면 그 값). resultMismatch: CMD_RESULT에서 이미 어긋남. */
    public record Verdict(boolean ok, Double value, boolean resultMismatch, String error) {}

    private Readback() {}

    public static Verdict judge(CommandLink link, String tag, double target, double tol, Float plcResult, long timeoutMs, long pollMs,
                                LongSupplier clock, LinkHandshake.Sleeper sleeper) throws InterruptedException {
        if (plcResult != null && Math.abs(plcResult - target) > tol) return new Verdict(false, (double) plcResult, true, null);
        long deadline = clock.getAsLong() + timeoutMs;
        Double cur = null;
        String err = null;
        while (true) {
            try {
                cur = LinkHandshake.number(tag, link.readTag(tag));
                if (Math.abs(cur - target) <= tol) return new Verdict(true, cur, false, null);
            } catch (Exception e) {
                err = e.getMessage();
            }
            if (clock.getAsLong() >= deadline) break;
            sleeper.sleep(pollMs);
        }
        return new Verdict(false, cur, false, err);
    }

    /** 기본 허용오차: 목표값의 0.1% (최소 0.001). */
    public static double defaultTolerance(double target) {
        return Math.max(0.001, Math.abs(target) * 0.001);
    }
}
