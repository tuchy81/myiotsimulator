package com.myiot.hub.common;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/** 대시보드 "최근 경보" 링버퍼 (메모리). */
@Component
public class Alerts {
    public record Alert(long ts, String level, String source, String message) {}

    private final Deque<Alert> buf = new ArrayDeque<>();

    public synchronized void add(String level, String source, String message) {
        buf.addFirst(new Alert(System.currentTimeMillis(), level, source, message));
        while (buf.size() > 200) buf.removeLast();
    }

    public synchronized List<Alert> recent(int n) {
        return new ArrayList<>(buf).subList(0, Math.min(n, buf.size()));
    }

    public Map<String, Object> asMap(Alert a) {
        return Map.of("ts", a.ts(), "level", a.level(), "source", a.source(), "message", a.message());
    }
}
