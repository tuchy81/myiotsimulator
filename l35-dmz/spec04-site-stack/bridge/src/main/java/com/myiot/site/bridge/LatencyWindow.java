package com.myiot.site.bridge;

import java.util.Arrays;

/**
 * 최근 windowMs 동안의 지연 표본으로 백분위를 낸다 (B02 백필 허가 판단용). 표본은 최대 capacity개를 고리 버퍼에 둔다.
 * 시각은 호출자가 준다(시험 가능).
 */
public final class LatencyWindow {
    private final long windowMs;
    private final long[] ts;
    private final long[] val;
    private int next;
    private int size;

    public LatencyWindow(long windowMs, int capacity) {
        this.windowMs = windowMs;
        this.ts = new long[capacity];
        this.val = new long[capacity];
    }

    public synchronized void record(long valueMs, long now) {
        ts[next] = now;
        val[next] = valueMs;
        next = (next + 1) % ts.length;
        if (size < ts.length) size++;
    }

    /** p(0–1) 백분위. 창 안에 표본이 없으면 -1. */
    public synchronized long percentile(double p, long now) {
        long[] buf = new long[size];
        int n = 0;
        for (int i = 0; i < size; i++) if (now - ts[i] <= windowMs) buf[n++] = val[i];
        if (n == 0) return -1;
        Arrays.sort(buf, 0, n);
        int idx = (int) Math.ceil(p * n) - 1;
        return buf[Math.max(0, Math.min(n - 1, idx))];
    }
}
