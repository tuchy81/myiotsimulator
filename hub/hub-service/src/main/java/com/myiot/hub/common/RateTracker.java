package com.myiot.hub.common;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.IntStream;

/** 키별 분 단위 건수 (최근 60분). 사이트별 수집량, DLQ 건수 추이에 쓴다. */
public class RateTracker {
    private static final int MINUTES = 60;

    private static final class Series {
        final long[] counts = new long[MINUTES];
        final long[] minuteOf = new long[MINUTES];
    }

    private final Map<String, Series> series = new ConcurrentHashMap<>();

    public void add(String key, long n) {
        long minute = System.currentTimeMillis() / 60_000;
        Series s = series.computeIfAbsent(key, k -> new Series());
        int i = (int) (minute % MINUTES);
        synchronized (s) {
            if (s.minuteOf[i] != minute) {
                s.minuteOf[i] = minute;
                s.counts[i] = 0;
            }
            s.counts[i] += n;
        }
    }

    /** 최근 60분, 오래된 것부터. 각 원소 {minute(epoch ms), count}. */
    public List<Map<String, Long>> series(String key) {
        long now = System.currentTimeMillis() / 60_000;
        Series s = series.get(key);
        return IntStream.range(0, MINUTES).mapToObj(k -> {
            long minute = now - (MINUTES - 1 - k);
            long c = 0;
            if (s != null) {
                int i = (int) (minute % MINUTES);
                synchronized (s) {
                    if (s.minuteOf[i] == minute) c = s.counts[i];
                }
            }
            Map<String, Long> m = new LinkedHashMap<>();
            m.put("ts", minute * 60_000);
            m.put("count", c);
            return m;
        }).toList();
    }

    /** 최근 n분 합계 (현재 분 포함). */
    public long sum(String key, int minutes) {
        List<Map<String, Long>> s = series(key);
        return s.subList(MINUTES - minutes, MINUTES).stream().mapToLong(m -> m.get("count")).sum();
    }

    public java.util.Set<String> keys() {
        return series.keySet();
    }
}
