package com.myiot.site.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.myiot.contracts.IdRules;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** 사이트 콘솔 API (02 문서 §3.1). EMQX REST + 브리지 Admin API + 모니터 MQTT를 조합한다. */
@RestController
@RequestMapping("/api/site")
public class SiteController {
    private final SiteAdminProperties props;
    private final EmqxClient emqx;
    private final BridgeClient bridge;
    private final BrokerSampler sampler;
    private final MonitorMqtt monitor;
    private final SiteEvents events;
    private final AuthzDenyRule authzRule;

    public SiteController(SiteAdminProperties props, EmqxClient emqx, BridgeClient bridge, BrokerSampler sampler,
            MonitorMqtt monitor, SiteEvents events, AuthzDenyRule authzRule) {
        this.props = props;
        this.emqx = emqx;
        this.bridge = bridge;
        this.sampler = sampler;
        this.monitor = monitor;
        this.events = events;
        this.authzRule = authzRule;
    }

    /** CN 형식으로 주체 유형 분류 (02 문서 §1.2). */
    static String clientType(String id) {
        if (id == null) return "other";
        if (id.startsWith("bridge-")) return "bridge";
        if (id.startsWith("site-admin-")) return "admin";
        if (IdRules.isNodeId(id)) return "edge";
        return "other";
    }

    // ---------- 개요 (S1) ----------

    @GetMapping("/overview")
    public Map<String, Object> overview() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("site", props.site());
        Map<String, Object> broker = new LinkedHashMap<>();
        broker.put("reachable", sampler.reachable());
        broker.put("error", sampler.lastError());
        try {
            JsonNode nodes = emqx.get("/nodes");
            if (nodes.isArray() && !nodes.isEmpty()) {
                JsonNode n = nodes.get(0);
                broker.put("node", Map.of("name", n.path("node").asText(), "status", n.path("node_status").asText(),
                        "version", n.path("version").asText(), "uptime", n.path("uptime").asLong(),
                        "memoryUsed", n.path("memory_used").asText(""), "memoryTotal", n.path("memory_total").asText("")));
            }
            ObjectNode stats = emqx.aggregate("/stats");
            broker.put("subscriptions", stats.path("subscriptions.count").asLong());
            broker.put("retained", stats.path("retained.count").asLong());
            Map<String, Long> conns = new TreeMap<>(Map.of("edge", 0L, "bridge", 0L, "admin", 0L, "other", 0L));
            for (JsonNode c : emqx.get("/clients?limit=10000").path("data")) {
                if (c.path("connected").asBoolean()) conns.merge(clientType(c.path("clientid").asText()), 1L, Long::sum);
            }
            broker.put("connections", conns);
            broker.put("connectionsTotal", conns.values().stream().mapToLong(Long::longValue).sum());
        } catch (Exception e) {
            broker.put("reachable", false);
            broker.put("error", e.getMessage());
        }
        BrokerSampler.Point p = sampler.latest();
        broker.put("msgInRate", p == null ? null : round(p.inRate()));
        broker.put("msgOutRate", p == null ? null : round(p.outRate()));
        broker.put("droppedRate", p == null ? null : round(p.droppedRate()));
        broker.put("totals", sampler.metric("messages.received", "messages.sent", "messages.dropped", "authorization.deny"));
        out.put("broker", broker);
        out.put("series", sampler.series());
        out.put("primaryHost", monitor.primaryHostState());
        out.put("monitorConnected", monitor.isConnected());
        out.put("bridge", bridgeStatus());
        out.put("events", events.recent(10));
        return out;
    }

    private Map<String, Object> bridgeStatus() {
        try {
            Map<String, Object> m = EmqxClient.toMap(bridge.get("/status"));
            m.put("reachable", true);
            return m;
        } catch (Exception e) {
            return Map.of("reachable", false, "error", String.valueOf(e.getMessage()));
        }
    }

    private static double round(double v) {
        return Math.round(v * 100) / 100.0;
    }

    // ---------- 클라이언트·구독 (S3) ----------

    @GetMapping("/clients")
    public List<Map<String, Object>> clients(@RequestParam(required = false) String type) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (JsonNode c : emqx.get("/clients?limit=10000").path("data")) {
            Map<String, Object> m = clientRow(c);
            if (type == null || type.isBlank() || type.equals(m.get("type"))) out.add(m);
        }
        out.sort((a, b) -> String.valueOf(a.get("clientid")).compareTo(String.valueOf(b.get("clientid"))));
        return out;
    }

    private static Map<String, Object> clientRow(JsonNode c) {
        Map<String, Object> m = new LinkedHashMap<>();
        String id = c.path("clientid").asText();
        m.put("clientid", id);
        m.put("type", clientType(id));
        m.put("certCn", c.path("username").asText(null)); // peer_cert_as_username = cn
        m.put("connected", c.path("connected").asBoolean());
        m.put("ip", c.path("ip_address").asText(null));
        m.put("port", c.path("port").asInt());
        m.put("connectedAt", c.path("connected_at").asText(null));
        m.put("disconnectedAt", c.path("disconnected_at").asText(null));
        m.put("keepalive", c.path("keepalive").asInt());
        m.put("protoVer", c.path("proto_ver").asInt());
        m.put("cleanStart", c.path("clean_start").asBoolean());
        m.put("expiryInterval", c.path("expiry_interval").asLong());
        m.put("subscriptions", c.path("subscriptions_cnt").asInt());
        m.put("inflight", c.path("inflight_cnt").asInt());
        m.put("mqueueLen", c.path("mqueue_len").asInt());
        m.put("mqueueDropped", c.path("mqueue_dropped").asLong());
        m.put("recvMsg", c.path("recv_msg").asLong());
        m.put("sendMsg", c.path("send_msg").asLong());
        return m;
    }

    @GetMapping("/clients/{id}")
    public ResponseEntity<Map<String, Object>> client(@PathVariable String id) {
        JsonNode c = emqx.getOrNull("/clients/{id}", id);
        if (c == null) return ResponseEntity.notFound().build();
        Map<String, Object> m = clientRow(c);
        m.put("raw", EmqxClient.toMap(c));
        m.put("subscriptionList", subscriptions(id));
        return ResponseEntity.ok(m);
    }

    @DeleteMapping("/clients/{id}")
    public Map<String, Object> kick(@PathVariable String id) {
        emqx.delete("/clients/{id}", id);
        events.emit("site-admin", "CLIENT_KICKED", "edge".equals(clientType(id)) ? id : null, id + " kicked by operator", System.currentTimeMillis());
        return Map.of("kicked", id);
    }

    @GetMapping("/subscriptions")
    public List<Map<String, Object>> subscriptions(@RequestParam(required = false) String clientId) {
        JsonNode res = clientId == null || clientId.isBlank()
                ? emqx.get("/subscriptions?limit=10000")
                : emqx.get("/subscriptions?limit=10000&clientid={c}", clientId);
        List<Map<String, Object>> out = new ArrayList<>();
        for (JsonNode s : res.path("data")) {
            out.add(Map.of("clientid", s.path("clientid").asText(), "topic", s.path("topic").asText(), "qos", s.path("qos").asInt(),
                    "type", clientType(s.path("clientid").asText())));
        }
        return out;
    }

    // ---------- retain · ACL (S6) ----------

    @GetMapping("/retained")
    public List<Map<String, Object>> retained() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (JsonNode r : emqx.get("/mqtt/retainer/messages?limit=1000").path("data")) {
            String topic = r.path("topic").asText();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("topic", topic);
            m.put("qos", r.path("qos").asInt());
            m.put("from", r.path("from_clientid").asText(null));
            m.put("publishAt", r.path("publish_at").asText(null));
            try {
                JsonNode full = emqx.get("/mqtt/retainer/message/{t}", topic);
                byte[] payload = Base64.getDecoder().decode(full.path("payload").asText(""));
                m.put("payload", SparkplugJson.traceItem(topic, payload, r.path("qos").asInt(), true).get("decoded"));
                m.put("size", payload.length);
            } catch (Exception e) {
                m.put("payload", null);
            }
            out.add(m);
        }
        return out;
    }

    @DeleteMapping("/retained")
    public Map<String, Object> deleteRetained(@RequestParam String topic) {
        emqx.delete("/mqtt/retainer/message/{t}", topic);
        events.emit("site-admin", "RETAINED_DELETED", null, "retained message deleted: " + topic, System.currentTimeMillis());
        return Map.of("deleted", topic);
    }

    @GetMapping("/acl")
    public Map<String, Object> acl() throws Exception {
        Map<String, Object> out = new LinkedHashMap<>();
        Path p = Path.of(props.aclFile());
        String content = Files.exists(p) ? Files.readString(p, StandardCharsets.UTF_8) : "";
        out.put("path", props.aclFile());
        out.put("content", content);
        out.put("rules", parseRules(content));
        out.put("denies", monitor.denies(100));
        out.put("denyTotal", sampler.metric("authorization.deny").get("authorization.deny"));
        out.put("denyEventsInstalled", authzRule.installed());
        return out;
    }

    /** "%%" 주석을 버리고 "{...}." 단위로 규칙을 나눈다. */
    static List<Map<String, Object>> parseRules(String content) {
        List<Map<String, Object>> rules = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        String comment = null;
        for (String line : content.split("\n")) {
            String t = line.trim();
            if (t.startsWith("%%")) {
                if (cur.isEmpty()) comment = t.substring(2).trim();
                continue;
            }
            if (t.isEmpty()) continue;
            cur.append(cur.isEmpty() ? "" : " ").append(t);
            if (t.endsWith("}.")) {
                String r = cur.toString();
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("index", rules.size() + 1);
                m.put("permission", r.startsWith("{allow") ? "allow" : "deny");
                m.put("rule", r);
                m.put("comment", comment);
                rules.add(m);
                cur.setLength(0);
            }
        }
        return rules;
    }

    // ---------- 엣지 (S2) ----------

    @GetMapping("/edges")
    public Map<String, Object> edges() {
        Map<String, Map<String, Object>> rows = new TreeMap<>();
        for (JsonNode c : emqx.get("/clients?limit=10000").path("data")) {
            String id = c.path("clientid").asText();
            if (!"edge".equals(clientType(id))) continue;
            Map<String, Object> r = rows.computeIfAbsent(id, SiteController::edgeRow);
            r.put("connected", c.path("connected").asBoolean());
            r.put("certCn", c.path("username").asText(null));
            r.put("ip", c.path("ip_address").asText(null));
            r.put("connectedAt", c.path("connected_at").asText(null));
            r.put("subscriptions", c.path("subscriptions_cnt").asInt());
        }
        boolean bridgeOk = true;
        String bridgeError = null;
        try {
            for (JsonNode s : bridge.get("/edges")) {
                Map<String, Object> r = rows.computeIfAbsent(s.path("edgeNodeId").asText(), SiteController::edgeRow);
                r.put("session", EmqxClient.toMap(s));
            }
        } catch (Exception e) {
            bridgeOk = false;
            bridgeError = e.getMessage();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("bridgeReachable", bridgeOk);
        out.put("bridgeError", bridgeError);
        out.put("edges", new ArrayList<>(rows.values()));
        return out;
    }

    private static Map<String, Object> edgeRow(String id) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("edgeNodeId", id);
        r.put("connected", false);
        r.put("session", null);
        return r;
    }

    @GetMapping("/edges/{edge}")
    public ResponseEntity<Map<String, Object>> edge(@PathVariable String edge) {
        if (!IdRules.isNodeId(edge)) return ResponseEntity.badRequest().build();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("edgeNodeId", edge);
        JsonNode c = emqx.getOrNull("/clients/{id}", edge);
        out.put("client", c == null ? null : clientRow(c));
        out.put("subscriptionList", c == null ? List.of() : subscriptions(edge));
        try {
            out.put("session", EmqxClient.toMap(bridge.get("/edges/{e}", edge)));
        } catch (RestClientResponseException e) {
            out.put("session", null);
        } catch (Exception e) {
            out.put("session", null);
            out.put("bridgeError", e.getMessage());
        }
        return ResponseEntity.ok(out);
    }

    @PostMapping("/edges/{edge}/rebirth")
    public ResponseEntity<Object> rebirth(@PathVariable String edge) {
        return proxyPost("/edges/{e}/rebirth", edge);
    }

    // ---------- 브리지 (S4) ----------

    @GetMapping("/bridge/status")
    public Map<String, Object> bridgeStatusApi() {
        return bridgeStatus();
    }

    @GetMapping("/bridge/routes")
    public Object routes() {
        return bridge.get("/routes/stats");
    }

    @GetMapping("/bridge/downlink")
    public Object downlink() {
        return bridge.get("/downlink/stats");
    }

    @GetMapping("/bridge/events")
    public Object bridgeEvents(@RequestParam(defaultValue = "100") int limit) {
        return bridge.get("/events/recent?limit={l}", Math.min(limit, 500));
    }

    @PostMapping("/bridge/state/republish")
    public ResponseEntity<Object> republish() {
        return proxyPost("/state/republish");
    }

    private ResponseEntity<Object> proxyPost(String path, Object... vars) {
        try {
            return ResponseEntity.ok(bridge.post(path, vars));
        } catch (RestClientResponseException e) {
            return ResponseEntity.status(e.getStatusCode()).body(e.getResponseBodyAs(Object.class));
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(Map.of("message", "bridge unreachable: " + e.getMessage()));
        }
    }

    // ---------- 추적 · 이벤트 (S5, 공통) ----------

    @GetMapping("/trace")
    public SseEmitter trace(@RequestParam String filter) {
        return monitor.openTrace(filter);
    }

    @GetMapping("/events")
    public SseEmitter events() {
        return events.subscribe();
    }

    @GetMapping("/events/recent")
    public List<SiteEvents.Event> recentEvents(@RequestParam(defaultValue = "100") int limit) {
        return events.recent(Math.min(limit, 500));
    }
}
