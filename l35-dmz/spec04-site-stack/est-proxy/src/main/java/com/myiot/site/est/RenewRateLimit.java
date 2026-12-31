package com.myiot.site.est;

import java.util.List;

/**
 * 갱신 횟수 제한 (B14 (9), INTERFACES §5): 엣지당 {@code simplereenroll} 성공이 최근 1시간(구르는 창)에 3회면 4번째는 429.
 * 횟수는 콘솔 DB의 cert_event(reenroll OK)에서 센다 — 재시작해도 이어지고, 거부된 요청은 횟수에 들어가지 않는다.
 */
public final class RenewRateLimit {
    public static final int LIMIT = 3;
    public static final long WINDOW_MS = 3_600_000L;

    private RenewRateLimit() {}

    /** 창 안의 성공 시각(오름차순 아니어도 됨)으로 판정. 허용이면 0, 아니면 Retry-After 초(가장 오래된 성공이 창에서 빠질 때까지, 올림). */
    public static long retryAfterSeconds(List<Long> successTimes, long now, int limit, long windowMs) {
        List<Long> in = successTimes.stream().filter(t -> t > now - windowMs).sorted().toList();
        if (in.size() < limit) return 0;
        long freeAt = in.get(in.size() - limit) + windowMs; // limit개 중 가장 오래된 것이 빠지는 시각
        return Math.max(1, (freeAt - now + 999) / 1000);
    }

    public static long retryAfterSeconds(List<Long> successTimes, long now) {
        return retryAfterSeconds(successTimes, now, LIMIT, WINDOW_MS);
    }
}
