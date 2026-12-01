package com.myiot.kafkaconsole.monitor;

/** 토픽 크기 급증 판정 (스펙 05 §6.4: 7일 평균의 2배 초과). */
public final class UsageRules {
    public static final double FACTOR = 2.0;

    private UsageRules() {}

    /**
     * @param currentBytes 지금 크기
     * @param avgBytes     최근 7일 표본의 평균 (표본이 없으면 null)
     * @param samples      표본 수. minSamples 보다 적으면 판단하지 않는다 (새 토픽이 처음 차오를 때의 헛경보를 막는다)
     * @param minBytes     이보다 작은 토픽은 보지 않는다
     */
    public static boolean surge(long currentBytes, Double avgBytes, int samples, int minSamples, long minBytes) {
        if (avgBytes == null || samples < minSamples || currentBytes < minBytes) return false;
        return currentBytes > FACTOR * avgBytes;
    }

    /** 평균 대비 배수 (표시용). 평균이 0 이면 null. */
    public static Double ratio(long currentBytes, Double avgBytes) {
        if (avgBytes == null || avgBytes <= 0) return null;
        return Math.round(currentBytes * 100.0 / avgBytes) / 100.0;
    }
}
