package com.myiot.kafkaconsole.monitor;

/** 인증서 만료 판정 (스펙 05 §6.4: 30일 전부터 경보). */
public final class CertRules {
    public static final long DAY_MS = 86_400_000L;

    private CertRules() {}

    /** 만료까지 남은 날 (내림). 이미 만료했으면 음수. */
    public static long daysLeft(long notAfterMs, long nowMs) {
        return Math.floorDiv(notAfterMs - nowMs, DAY_MS);
    }

    /** OK | WARN(만료 warnDays 일 전부터) | EXPIRED. */
    public static String state(long notAfterMs, long nowMs, int warnDays) {
        if (notAfterMs <= nowMs) return "EXPIRED";
        return notAfterMs - nowMs <= warnDays * DAY_MS ? "WARN" : "OK";
    }
}
