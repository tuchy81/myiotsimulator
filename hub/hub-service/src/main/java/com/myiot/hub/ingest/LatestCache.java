package com.myiot.hub.ingest;

import com.myiot.contracts.payload.StdRecord;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

/** iiot.std 최신값 캐시: key별 마지막 1건 + 최근 300건 링버퍼 (H8 데이터 탐색). */
@Component
public class LatestCache {
    private static final int HISTORY = 300;

    private static final class Entry {
        volatile StdRecord last;
        final Deque<StdRecord> history = new ArrayDeque<>();
    }

    private final Map<String, Entry> entries = new ConcurrentHashMap<>();

    public void put(StdRecord r) {
        Entry e = entries.computeIfAbsent(r.assetId() + "|" + r.metricId(), k -> new Entry());
        synchronized (e) {
            e.history.addLast(r);
            while (e.history.size() > HISTORY) e.history.removeFirst();
            // 과거 데이터(is_historical)가 현재값을 덮지 않는다
            if (e.last == null || r.tsMs() >= e.last.tsMs()) e.last = r;
        }
    }

    public List<StdRecord> latest(String site, String assetId) {
        return entries.values().stream().map(e -> e.last).filter(Objects::nonNull)
                .filter(r -> site == null || site.equals(r.site()))
                .filter(r -> assetId == null || assetId.equals(r.assetId()))
                .sorted(Comparator.comparing(StdRecord::assetId).thenComparing(StdRecord::metricId))
                .toList();
    }

    public List<StdRecord> history(String assetId, String metricId) {
        Entry e = entries.get(assetId + "|" + metricId);
        if (e == null) return List.of();
        synchronized (e) {
            List<StdRecord> l = new ArrayList<>(e.history);
            l.sort(Comparator.comparingLong(StdRecord::tsMs));
            return l;
        }
    }
}
