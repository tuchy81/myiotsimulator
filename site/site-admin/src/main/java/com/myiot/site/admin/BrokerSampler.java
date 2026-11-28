package com.myiot.site.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 5초마다 EMQX 지표를 샘플링해 msg in/out/s 추이(최근 1시간)를 만들고, 접속 변화를 이벤트로 낸다. */
@Component
public class BrokerSampler {
    private static final Logger log = LoggerFactory.getLogger(BrokerSampler.class);
    private static final int MAX_POINTS = 720; // 5초 × 720 = 1시간

    public record Point(long ts, double inRate, double outRate, double droppedRate, long connections) {}

    private final EmqxClient emqx;
    private final SiteEvents events;
    private final Deque<Point> series = new ArrayDeque<>();
    private volatile ObjectNode lastMetrics;
    private volatile long lastTs;
    private volatile Set<String> lastConnected;
    private volatile boolean reachable;
    private volatile String lastError;

    public BrokerSampler(EmqxClient emqx, SiteEvents events) {
        this.emqx = emqx;
        this.events = events;
    }

    @Scheduled(fixedDelay = 5000, initialDelay = 1000)
    void sample() {
        long now = System.currentTimeMillis();
        try {
            ObjectNode m = emqx.aggregate("/metrics");
            ObjectNode stats = emqx.aggregate("/stats");
            if (lastMetrics != null) {
                double dt = (now - lastTs) / 1000.0;
                Point p = new Point(now,
                        rate(m, lastMetrics, "messages.received", dt),
                        rate(m, lastMetrics, "messages.sent", dt),
                        rate(m, lastMetrics, "messages.dropped", dt),
                        stats.path("live_connections.count").asLong(stats.path("connections.count").asLong()));
                synchronized (series) {
                    series.addLast(p);
                    while (series.size() > MAX_POINTS) series.removeFirst();
                }
            }
            lastMetrics = m;
            lastTs = now;
            trackClients(now);
            if (!reachable) events.emit("site-admin", "BROKER_REACHABLE", null, "EMQX API reachable", now);
            reachable = true;
            lastError = null;
        } catch (Exception e) {
            if (reachable || lastError == null) events.emit("site-admin", "BROKER_UNREACHABLE", null, "EMQX API unreachable: " + e.getMessage(), now);
            reachable = false;
            lastError = e.getMessage();
            log.debug("sample failed", e);
        }
    }

    private void trackClients(long now) {
        JsonNode res = emqx.get("/clients?limit=10000");
        Set<String> connected = new HashSet<>();
        for (JsonNode c : res.path("data")) {
            if (c.path("connected").asBoolean()) connected.add(c.path("clientid").asText());
        }
        Set<String> prev = lastConnected;
        if (prev != null) {
            for (String id : connected) if (!prev.contains(id)) events.emit("broker", "CLIENT_CONNECTED", edgeOf(id), id + " connected", now);
            for (String id : prev) if (!connected.contains(id)) events.emit("broker", "CLIENT_DISCONNECTED", edgeOf(id), id + " disconnected", now);
        }
        lastConnected = connected;
    }

    private static String edgeOf(String clientId) {
        return SiteController.clientType(clientId).equals("edge") ? clientId : null;
    }

    private static double rate(JsonNode now, JsonNode prev, String key, double dt) {
        if (dt <= 0) return 0;
        return Math.max(0, now.path(key).asLong() - prev.path(key).asLong()) / dt;
    }

    public List<Point> series() {
        synchronized (series) {
            return new ArrayList<>(series);
        }
    }

    public Point latest() {
        synchronized (series) {
            return series.peekLast();
        }
    }

    public Map<String, Object> metric(String... keys) {
        ObjectNode m = lastMetrics;
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        for (String k : keys) out.put(k, m == null ? null : m.path(k).asLong());
        return out;
    }

    public boolean reachable() { return reachable; }
    public String lastError() { return lastError; }
}
