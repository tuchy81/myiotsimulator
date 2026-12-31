package com.myiot.edge.uplink.flow;

import java.util.Arrays;

/**
 * ack 왕복 시간 표본의 p95. 최근 capacity개 가운데 windowMs 안에 들어온 것만 본다
 * (혼잡이 풀린 뒤 오래된 큰 값 때문에 단계가 내려오지 못하는 일을 막는다).
 */
public final class RttStats {
    private final long[] value;
    private final long[] at;
    private final long windowMs;
    private int size;
    private int next;

    public RttStats(int capacity, long windowMs) {
        value = new long[capacity];
        at = new long[capacity];
        this.windowMs = windowMs;
    }

    public void add(long nowMs, long rttMs) {
        value[next] = Math.max(0, rttMs);
        at[next] = nowMs;
        next = (next + 1) % value.length;
        if (size < value.length) size++;
    }

    /** 최근 windowMs 안의 표본이 없으면 0. */
    public long p95(long nowMs) {
        long[] a = new long[size];
        int n = 0;
        for (int i = 0; i < size; i++) if (nowMs - at[i] <= windowMs) a[n++] = value[i];
        if (n == 0) return 0;
        a = Arrays.copyOf(a, n);
        Arrays.sort(a);
        int idx = (int) Math.ceil(n * 0.95) - 1;
        return a[Math.max(0, Math.min(n - 1, idx))];
    }
}
