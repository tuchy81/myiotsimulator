package com.myiot.site.admin;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 사이트 이벤트 스트림: 브리지 이벤트(2초 폴링) + 클라이언트 접속/해제(BrokerSampler) + ACL 거부(MonitorMqtt).
 * 브리지가 죽어도 브로커 쪽 이벤트는 계속 나온다.
 */
@Component
public class SiteEvents {
    public record Event(long id, long ts, String source, String type, String edgeNodeId, String message) {}

    private static final int MAX = 500;
    private final Deque<Event> ring = new ArrayDeque<>();
    private final AtomicLong seq = new AtomicLong();
    private final List<SseEmitter> emitters = new CopyOnWriteArrayList<>();
    private final BridgeClient bridge;
    private volatile Long lastBridgeEventId;
    private volatile boolean bridgeReachable;

    public SiteEvents(BridgeClient bridge) {
        this.bridge = bridge;
    }

    public void emit(String source, String type, String edge, String message, long ts) {
        Event e = new Event(seq.incrementAndGet(), ts, source, type, edge, message);
        synchronized (ring) {
            ring.addFirst(e);
            while (ring.size() > MAX) ring.removeLast();
        }
        for (SseEmitter em : emitters) {
            try {
                em.send(SseEmitter.event().id(String.valueOf(e.id())).data(e));
            } catch (IOException | IllegalStateException ex) {
                emitters.remove(em);
            }
        }
    }

    public List<Event> recent(int limit) {
        List<Event> out = new ArrayList<>();
        synchronized (ring) {
            for (Event e : ring) {
                out.add(e);
                if (out.size() >= limit) break;
            }
        }
        return out;
    }

    public SseEmitter subscribe() {
        SseEmitter em = new SseEmitter(0L);
        emitters.add(em);
        em.onCompletion(() -> emitters.remove(em));
        em.onTimeout(() -> emitters.remove(em));
        em.onError(t -> emitters.remove(em));
        return em;
    }

    @Scheduled(fixedDelay = 2000, initialDelay = 3000)
    void pollBridge() {
        try {
            JsonNode list = lastBridgeEventId == null
                    ? bridge.get("/events/recent?limit=50")
                    : bridge.get("/events/recent?limit=200&after={a}", lastBridgeEventId);
            if (!bridgeReachable) {
                bridgeReachable = true;
                if (lastBridgeEventId != null) emit("site-admin", "BRIDGE_REACHABLE", null, "bridge admin API reachable", System.currentTimeMillis());
            }
            if (list == null || list.isEmpty()) {
                if (lastBridgeEventId == null) lastBridgeEventId = 0L;
                return;
            }
            // 응답은 최신순 → 오래된 것부터 내보낸다
            for (int i = list.size() - 1; i >= 0; i--) {
                JsonNode e = list.get(i);
                long id = e.path("id").asLong();
                if (lastBridgeEventId != null && id <= lastBridgeEventId) continue;
                emit("bridge", e.path("type").asText(), e.path("edgeNodeId").asText(null), e.path("message").asText(), e.path("ts").asLong());
            }
            lastBridgeEventId = list.get(0).path("id").asLong();
        } catch (Exception ex) {
            if (bridgeReachable || lastBridgeEventId == null) {
                emit("site-admin", "BRIDGE_UNREACHABLE", null, "bridge admin API unreachable: " + ex.getMessage(), System.currentTimeMillis());
            }
            bridgeReachable = false;
            // 브리지가 재기동되면 이벤트 id가 처음부터 다시 시작하므로 기준을 초기화한다
            lastBridgeEventId = 0L;
        }
    }
}
