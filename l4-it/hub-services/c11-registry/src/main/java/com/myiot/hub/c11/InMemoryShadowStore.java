package com.myiot.hub.c11;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** 메모리 섀도 저장소 (단위 시험). */
public class InMemoryShadowStore implements ShadowStore {
    private final Map<String, Shadow> m = new TreeMap<>();

    @Override public synchronized Shadow get(String e) { return m.get(e); }
    @Override public synchronized List<Shadow> all() { return new ArrayList<>(m.values()); }
    @Override public synchronized void saveDesired(String e, String site, String json, long v, long now, String actor) {
        Shadow c = m.get(e);
        m.put(e, new Shadow(e, site, json, v, now, actor, null, c == null ? null : c.reported(), c == null ? null : c.reportedVersion(),
                c == null ? null : c.reportedAt()));
    }
    @Override public synchronized void saveReported(String e, String site, String json, Long v, long now) {
        Shadow c = m.get(e);
        m.put(e, new Shadow(e, c == null ? site : c.site(), c == null ? null : c.desired(), c == null ? 0 : c.desiredVersion(),
                c == null ? null : c.desiredAt(), c == null ? null : c.desiredBy(), c == null ? null : c.desiredPublishedAt(), json, v, now));
    }
    @Override public synchronized List<Shadow> unpublished() {
        return m.values().stream().filter(s -> s.desired() != null && s.desiredPublishedAt() == null).toList();
    }
    @Override public synchronized void markPublished(String e, long v, long now) {
        Shadow c = m.get(e);
        if (c != null && c.desiredVersion() == v) m.put(e, new Shadow(e, c.site(), c.desired(), v, c.desiredAt(), c.desiredBy(), now,
                c.reported(), c.reportedVersion(), c.reportedAt()));
    }
}
