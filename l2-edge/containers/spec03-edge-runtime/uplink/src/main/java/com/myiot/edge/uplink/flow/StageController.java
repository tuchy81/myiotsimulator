package com.myiot.edge.uplink.flow;

/**
 * 혼잡 단계 (B02). S0 1/1 → S1 1/5 → S2 1/10 → S3 1/60.
 * <pre>
 * S1: 미확인 ≥ 1,000건 또는 ack 왕복 p95 ≥ 2초
 * S2: 미확인 ≥ 1,500건 또는 p95 ≥ 5초
 * S3: 송신 윈도우 포화가 10초 이어짐
 * 올라갈 때는 즉시, 내려갈 때는 목표 단계가 30초 동안 더 낮게 유지되면 한 단계씩.
 * </pre>
 */
public final class StageController {
    public static final int[] DIVISORS = {1, 5, 10, 60};

    public record Thresholds(long s1Unacked, long s2Unacked, long s1RttMs, long s2RttMs, long s3SaturatedMs, long downHoldMs) {
        public static final Thresholds DEFAULT = new Thresholds(1000, 1500, 2000, 5000, 10_000, 30_000);
    }

    private final Thresholds t;
    private int stage;
    private long saturatedSince = -1;
    private long lowerSince = -1;

    public StageController(Thresholds t) {
        this.t = t;
    }

    /**
     * 1초마다 부른다.
     *
     * @param unacked 송신·미확인 행 수
     * @param rttP95Ms ack 왕복 p95 (모르면 0)
     * @param saturated 지금 송신 윈도우가 가득 찼는지
     * @return 바뀐 뒤의 단계
     */
    public int update(long nowMs, long unacked, long rttP95Ms, boolean saturated) {
        if (saturated) {
            if (saturatedSince < 0) saturatedSince = nowMs;
        } else {
            saturatedSince = -1;
        }
        int target = 0;
        if (unacked >= t.s1Unacked() || rttP95Ms >= t.s1RttMs()) target = 1;
        if (unacked >= t.s2Unacked() || rttP95Ms >= t.s2RttMs()) target = 2;
        if (saturatedSince >= 0 && nowMs - saturatedSince >= t.s3SaturatedMs()) target = 3;
        if (target > stage) {
            stage = target;
            lowerSince = -1;
        } else if (target < stage) {
            if (lowerSince < 0) {
                lowerSince = nowMs;
            } else if (nowMs - lowerSince >= t.downHoldMs()) {
                stage--;
                lowerSince = stage > target ? nowMs : -1;
            }
        } else {
            lowerSince = -1;
        }
        return stage;
    }

    /** ack 방식이 아닐 때 등: 바로 S0으로. */
    public void reset() {
        stage = 0;
        saturatedSince = -1;
        lowerSince = -1;
    }

    public int stage() {
        return stage;
    }

    public int divisor() {
        return DIVISORS[stage];
    }

    public String mode() {
        return "S" + stage;
    }
}
