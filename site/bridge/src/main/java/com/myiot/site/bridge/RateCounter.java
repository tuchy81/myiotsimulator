package com.myiot.site.bridge;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;

/** 누적 건수 + 최근 60초 건수(초 단위 버킷). */
public class RateCounter {
    private static final int N = 60;
    private final AtomicLong total = new AtomicLong();
    private final AtomicLongArray buckets = new AtomicLongArray(N);
    private final AtomicLongArray bucketSec = new AtomicLongArray(N);

    public void inc() {
        total.incrementAndGet();
        long sec = System.currentTimeMillis() / 1000;
        int i = (int) (sec % N);
        if (bucketSec.get(i) != sec) {
            synchronized (this) {
                if (bucketSec.get(i) != sec) {
                    buckets.set(i, 0);
                    bucketSec.set(i, sec);
                }
            }
        }
        buckets.incrementAndGet(i);
    }

    public long total() {
        return total.get();
    }

    public long lastMinute() {
        long now = System.currentTimeMillis() / 1000;
        long sum = 0;
        for (int i = 0; i < N; i++) {
            if (now - bucketSec.get(i) < N) sum += buckets.get(i);
        }
        return sum;
    }

    /** 최근 1분 평균 msg/s. */
    public double perSecond() {
        return lastMinute() / (double) N;
    }
}
