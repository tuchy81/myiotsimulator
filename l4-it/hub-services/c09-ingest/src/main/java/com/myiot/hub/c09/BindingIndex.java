package com.myiot.hub.c09;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 바인딩 캐시 (C13 → C09, 아키텍처 §4.3). 원천 키(사이트/엣지/장치/태그)마다 유효기간 목록을 두고,
 * 레코드 ts 시점에 유효한 행을 고른다 (B09 "바인딩은 ts 시점 기준"). 통째로 바꿔 끼운다 (읽기 쪽 잠금 없음).
 */
public final class BindingIndex {
    private volatile Map<String, List<Binding>> bySource = Map.of();
    private volatile int size;
    private volatile long loadedAt;

    public static String key(String site, String edge, String device, String sourceMetric) {
        return site + "/" + edge + "/" + device + "/" + sourceMetric;
    }

    public void replace(Collection<Binding> all, long now) {
        Map<String, List<Binding>> m = new HashMap<>();
        for (Binding b : all) m.computeIfAbsent(b.sourceKey(), k -> new ArrayList<>()).add(b);
        bySource = m;
        size = all.size();
        loadedAt = now;
    }

    /** ts 시점에 유효한 바인딩. 없으면 null. */
    public Binding find(String site, String edge, String device, String sourceMetric, long ts) {
        List<Binding> l = bySource.get(key(site, edge, device, sourceMetric));
        if (l == null) return null;
        for (Binding b : l) if (b.validAt(ts)) return b;
        return null;
    }

    public int size() { return size; }

    public long loadedAt() { return loadedAt; }

    public boolean loaded() { return loadedAt > 0; }
}
