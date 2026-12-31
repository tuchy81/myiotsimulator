package com.myiot.contracts.payload;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.TreeSet;

/** jid 범위 목록 문자열 "1001-1050,1063" ↔ 닫힌 구간 목록 (B02 MQTT 5 User Property·Kafka 헤더 jid). */
public final class JidRanges {
    private JidRanges() {}

    public static List<long[]> parse(String s) {
        List<long[]> out = new ArrayList<>();
        if (s == null || s.isBlank()) return out;
        for (String part : s.split(",")) {
            String p = part.trim();
            if (p.isEmpty()) continue;
            int dash = p.indexOf('-');
            long a = Long.parseLong(dash < 0 ? p : p.substring(0, dash));
            long b = dash < 0 ? a : Long.parseLong(p.substring(dash + 1));
            if (b < a) throw new IllegalArgumentException("bad jid range: " + p);
            out.add(new long[] {a, b});
        }
        return out;
    }

    public static String format(Collection<long[]> ranges) {
        StringBuilder sb = new StringBuilder();
        for (long[] r : ranges) {
            if (sb.length() > 0) sb.append(',');
            sb.append(r[0]);
            if (r[1] != r[0]) sb.append('-').append(r[1]);
        }
        return sb.toString();
    }

    /** 개별 jid 목록을 연속 구간으로 묶는다. */
    public static List<long[]> compress(Collection<Long> jids) {
        List<long[]> out = new ArrayList<>();
        long[] cur = null;
        for (long j : new TreeSet<>(jids)) {
            if (cur != null && j == cur[1] + 1) cur[1] = j;
            else { cur = new long[] {j, j}; out.add(cur); }
        }
        return out;
    }

    /** 구간 목록을 정렬·병합한다. */
    public static List<long[]> merge(Collection<long[]> ranges) {
        List<long[]> sorted = new ArrayList<>();
        for (long[] r : ranges) sorted.add(new long[] {r[0], r[1]});
        sorted.sort((x, y) -> Long.compare(x[0], y[0]));
        List<long[]> out = new ArrayList<>();
        for (long[] r : sorted) {
            if (!out.isEmpty() && r[0] <= out.get(out.size() - 1)[1] + 1) {
                long[] last = out.get(out.size() - 1);
                last[1] = Math.max(last[1], r[1]);
            } else out.add(r);
        }
        return out;
    }

    public static long count(Collection<long[]> ranges) {
        long n = 0;
        for (long[] r : ranges) n += r[1] - r[0] + 1;
        return n;
    }
}
