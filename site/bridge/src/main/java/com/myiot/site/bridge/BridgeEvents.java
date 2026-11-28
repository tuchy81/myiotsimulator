package com.myiot.site.bridge;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** 운영 이벤트(gap 감지, rebirth 요청, STATE 변경, Kafka 오류) 링버퍼 + SSE 방송. */
@Component
public class BridgeEvents {
    private static final Logger log = LoggerFactory.getLogger(BridgeEvents.class);
    private static final int MAX = 500;

    public record Event(long id, long ts, String type, String edgeNodeId, String message) {}

    private final Deque<Event> ring = new ArrayDeque<>();
    private final AtomicLong seq = new AtomicLong();
    private final List<SseEmitter> emitters = new CopyOnWriteArrayList<>();

    public Event emit(String type, String edgeNodeId, String message) {
        Event e = new Event(seq.incrementAndGet(), System.currentTimeMillis(), type, edgeNodeId, message);
        synchronized (ring) {
            ring.addFirst(e);
            while (ring.size() > MAX) ring.removeLast();
        }
        log.info("[event] {} {} {}", type, edgeNodeId == null ? "-" : edgeNodeId, message);
        for (SseEmitter em : emitters) {
            try {
                em.send(SseEmitter.event().id(String.valueOf(e.id())).data(e));
            } catch (IOException | IllegalStateException ex) {
                emitters.remove(em);
            }
        }
        return e;
    }

    /** 최신순. after가 있으면 그보다 id가 큰 것만. */
    public List<Event> recent(int limit, Long after, String edgeNodeId) {
        List<Event> out = new ArrayList<>();
        synchronized (ring) {
            for (Event e : ring) {
                if (after != null && e.id() <= after) break;
                if (edgeNodeId != null && !edgeNodeId.equals(e.edgeNodeId())) continue;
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

    public static Map<String, Object> map(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }
}
