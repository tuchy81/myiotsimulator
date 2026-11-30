package com.myiot.site.console;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

/** C06 브로커 설정 적용과 상태 (스펙 04 §4, D5). */
@Service
public class BrokerService {
    static final List<String> LISTENERS = List.of("ssl:edge", "ssl:bridge", "ssl:ext");

    private final ConsoleProperties props;
    private final EmqxClient emqx;
    private final SiteConfig site;
    private final Db db;
    private final MonitorMqtt monitor;

    public BrokerService(ConsoleProperties props, EmqxClient emqx, SiteConfig site, Db db, MonitorMqtt monitor) {
        this.props = props;
        this.emqx = emqx;
        this.site = site;
        this.db = db;
        this.monitor = monitor;
    }

    public List<String> virtualEdges() {
        return db.rows("select virtual_edge from ext_source where enabled order by virtual_edge").stream().map(r -> (String) r.get("virtualEdge")).toList();
    }

    public String acl() {
        return site.renderAcl(virtualEdges());
    }

    /**
     * site.yaml의 값을 실행 중인 브로커에 적용한다: ACL(파일 소스 교체), edge·ext 리스너 한도, ACL 거부 규칙, 리스너 3개 확인.
     * zone 값(세션 큐 길이 등)은 emqx.conf에 들어 있어 브로커를 다시 띄워야 바뀐다(설치 스크립트가 만든다).
     */
    public List<Check> apply(String actor) {
        List<Check> checks = new ArrayList<>();
        Map<String, String> v = site.values();
        checks.add(Check.of("ACL 적용", () -> {
            String acl = acl();
            emqx.put("/authorization/sources/file", Map.of("type", "file", "enable", true, "rules", acl));
            return acl.lines().filter(l -> l.startsWith("{")).count() + "개 규칙, 기본 거부, DCMD 전면 차단";
        }));
        checks.add(Check.of("edge 리스너 한도", () -> setLimits("ssl:edge", v.getOrDefault("broker.edgeMessagesRate", "2000/s"), v.getOrDefault("broker.edgeMaxConnRate", "10/s"))));
        checks.add(Check.of("ext 리스너 한도", () -> setLimits("ssl:ext", v.getOrDefault("broker.extMessagesRate", "100/s"), null)));
        checks.add(Check.of("ACL 거부 감시 규칙", () -> {
            monitor.ensureRule();
            if (!monitor.ruleInstalled()) throw new IllegalStateException("룰 엔진 규칙을 만들지 못했습니다");
            return MonitorMqtt.RULE_ID;
        }));
        try {
            Map<String, JsonNode> byId = new LinkedHashMap<>();
            for (JsonNode l : emqx.get("/listeners")) byId.put(l.path("id").asText(), l);
            for (String id : LISTENERS) {
                // 목록 응답에는 zone이 없어서 리스너별로 다시 읽는다
                JsonNode l = byId.get(id) == null ? null : emqx.getOrNull("/listeners/{id}", id);
                String zone = id.substring(4);
                if (l == null) checks.add(Check.fail("리스너 " + id, "없음 — emqx.conf를 다시 만들고 브로커를 재시작해야 합니다"));
                else if (!l.path("running").asBoolean(byId.get(id).path("status").path("running").asBoolean(true))) checks.add(Check.fail("리스너 " + id, "정지 상태"));
                else if (!zone.equals(l.path("zone").asText())) checks.add(Check.fail("리스너 " + id, "zone이 " + l.path("zone").asText() + " (기대: " + zone + ")"));
                else checks.add(Check.pass("리스너 " + id, l.path("bind").asText() + ", zone " + zone));
            }
            for (String id : List.of("tcp:default", "ws:default", "wss:default", "ssl:default")) {
                JsonNode l = byId.get(id);
                if (l != null && l.path("enable").asBoolean(false)) checks.add(Check.fail("리스너 " + id, "평문·기본 리스너가 열려 있습니다"));
            }
        } catch (RuntimeException e) {
            checks.add(Check.fail("리스너 확인", String.valueOf(e.getMessage())));
        }
        checks.add(Check.pass("zone 값", "bridge 세션 큐 " + v.getOrDefault("broker.bridgeQueueLen", "200000") + " (emqx.conf, 변경은 브로커 재시작 필요)"));
        db.setSetting("broker.lastAppliedAt", String.valueOf(System.currentTimeMillis()));
        db.setSetting("broker.lastAppliedBy", actor);
        return checks;
    }

    private String setLimits(String id, String messagesRate, String maxConnRate) {
        ObjectNode l = (ObjectNode) emqx.get("/listeners/{id}", id);
        l.put("messages_rate", messagesRate);
        if (maxConnRate != null) l.put("max_conn_rate", maxConnRate);
        for (String ro : List.of("current_connections", "running", "status", "node_status", "number")) l.remove(ro);
        emqx.put("/listeners/{id}", l, id);
        return "messages_rate " + messagesRate + (maxConnRate == null ? "" : ", max_conn_rate " + maxConnRate);
    }

    public List<Map<String, Object>> listeners() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (JsonNode l : emqx.get("/listeners")) {
            if (!l.path("enable").asBoolean(true)) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            String id = l.path("id").asText();
            m.put("id", id);
            m.put("name", l.path("name").asText(id.contains(":") ? id.substring(id.indexOf(':') + 1) : id));
            m.put("bind", l.path("bind").asText());
            JsonNode full = emqx.getOrNull("/listeners/{id}", id);
            m.put("zone", full == null ? null : full.path("zone").asText(null));
            m.put("running", l.path("status").path("running").asBoolean(l.path("running").asBoolean(false)));
            m.put("connections", l.path("status").path("current_connections").asLong(full == null ? 0 : full.path("current_connections").asLong(0)));
            m.put("maxConnections", full == null ? null : full.path("max_connections").asText(null));
            m.put("messagesRate", full == null ? null : full.path("messages_rate").asText(null));
            m.put("maxConnRate", full == null ? null : full.path("max_conn_rate").asText(null));
            m.put("mountpoint", full == null ? "" : full.path("mountpoint").asText(""));
            out.add(m);
        }
        return out;
    }

    public Map<String, Object> metrics() {
        Map<String, Object> m = new LinkedHashMap<>();
        ObjectNode stats = emqx.aggregate("/stats");
        ObjectNode met = emqx.aggregate("/metrics");
        JsonNode cur = emqx.getOrNull("/monitor_current");
        JsonNode bridge = emqx.getOrNull("/clients/{id}", props.bridgeId());
        m.put("connections", stats.path("live_connections.count").asLong(stats.path("connections.count").asLong(0)));
        m.put("sessions", stats.path("sessions.count").asLong(0));
        m.put("receivedMsgRate", cur == null ? null : cur.path("received_msg_rate").asDouble(0));
        m.put("sentMsgRate", cur == null ? null : cur.path("sent_msg_rate").asDouble(0));
        m.put("droppedMsgRate", cur == null ? null : cur.path("dropped_msg_rate").asDouble(0));
        m.put("bridgeQueueLen", bridge == null ? null : bridge.path("mqueue_len").asLong(0));
        m.put("bridgeQueueLimit", Long.parseLong(site.value("broker.bridgeQueueLen", "200000")));
        m.put("bridgeQueueDropped", bridge == null ? null : bridge.path("mqueue_dropped").asLong(0));
        m.put("authFailures", met.path("authentication.failure").asLong(0) + met.path("packets.connack.auth_error").asLong(0));
        m.put("aclDenied", met.path("authorization.deny").asLong(0));
        m.put("rateLimited", null);
        m.put("droppedTotal", met.path("messages.dropped").asLong(0));
        try {
            JsonNode node = emqx.get("/nodes").get(0);
            m.put("uptimeSec", node.path("uptime").asLong(0) / 1000);
            m.put("version", node.path("version").asText(null));
        } catch (RuntimeException e) {
            m.put("uptimeSec", null);
            m.put("version", null);
        }
        return m;
    }

    public List<Map<String, Object>> clients() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (JsonNode c : emqx.get("/clients?limit=1000").path("data")) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("clientId", c.path("clientid").asText());
            m.put("username", c.path("username").asText(null));
            m.put("listener", c.path("listener").asText(null));
            m.put("zone", c.path("zone").asText(null));
            m.put("ip", c.path("ip_address").asText(null));
            m.put("connected", c.path("connected").asBoolean());
            m.put("connectedAt", c.path("connected_at").asText(null));
            m.put("mqueueLen", c.path("mqueue_len").asLong(0));
            m.put("mqueueDropped", c.path("mqueue_dropped").asLong(0));
            m.put("subscriptions", c.path("subscriptions_cnt").asLong(0));
            m.put("attrs", c.path("client_attrs"));
            out.add(m);
        }
        return out;
    }

    public Map<String, Object> config() {
        Map<String, String> v = site.values();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("site", props.site());
        m.put("bridgeQueueLen", Long.parseLong(v.getOrDefault("broker.bridgeQueueLen", "200000")));
        m.put("edgeMessagesRate", v.getOrDefault("broker.edgeMessagesRate", "2000/s"));
        m.put("edgeMaxConnRate", v.getOrDefault("broker.edgeMaxConnRate", "10/s"));
        m.put("extMessagesRate", v.getOrDefault("broker.extMessagesRate", "100/s"));
        m.put("acl", acl());
        String at = db.setting("broker.lastAppliedAt", null);
        m.put("lastAppliedAt", at == null ? null : Long.parseLong(at));
        m.put("lastAppliedBy", db.setting("broker.lastAppliedBy", null));
        return m;
    }

    /** 한도 변경 (D5): 콘솔 DB에 덮어쓸 값으로 저장하고 edge 리스너에 바로 적용한다. */
    public Map<String, Object> setEdgeLimits(String messagesRate, String maxConnRate) {
        for (String r : new String[] {messagesRate, maxConnRate})
            if (r == null || !r.matches("^[0-9]+/(s|[0-9]+s|m)$")) throw new IllegalArgumentException("한도 형식이 틀립니다 (예: 2000/s): " + r);
        db.setSetting("broker.edgeMessagesRate", messagesRate);
        db.setSetting("broker.edgeMaxConnRate", maxConnRate);
        setLimits("ssl:edge", messagesRate, maxConnRate);
        AuditService.detail("ssl:edge", "limits messages_rate=" + messagesRate + " max_conn_rate=" + maxConnRate);
        return config();
    }
}
