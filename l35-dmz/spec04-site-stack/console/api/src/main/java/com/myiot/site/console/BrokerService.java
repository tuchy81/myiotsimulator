package com.myiot.site.console;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

/** C06 브로커 설정 적용과 상태 (스펙 04 §4, §4.4, D5). */
@Service
public class BrokerService {
    static final List<String> LISTENERS = List.of("ssl:edge", "ssl:bridge", "ssl:ext");

    private final ConsoleProperties props;
    private final EmqxClient emqx;
    private final SiteConfig site;
    private final Db db;
    private final MonitorMqtt monitor;
    private final DriftService drift;

    public BrokerService(ConsoleProperties props, EmqxClient emqx, SiteConfig site, Db db, MonitorMqtt monitor, DriftService drift) {
        this.props = props;
        this.emqx = emqx;
        this.site = site;
        this.db = db;
        this.monitor = monitor;
        this.drift = drift;
    }

    public List<String> virtualEdges() {
        return site.virtualEdges();
    }

    public String acl() {
        return site.acl();
    }

    /**
     * 원본(site.yaml)을 실행 중인 브로커에 적용한다 (스펙 04 §4.4): ACL(파일 소스 교체), 그리고 어긋남 검사가 찾은 차이를 모두 원본으로 맞춘다
     * (리스너 값, zone의 세션 큐·클라이언트 속성, 전역 mqtt, 권한 설정). 적용과 검사가 같은 원본·같은 코드를 쓴다.
     * 이어서 ACL 거부 감시 규칙과 리스너 3개를 확인한다.
     */
    public List<Check> apply(String actor) {
        List<Check> checks = new ArrayList<>();
        checks.add(Check.of("ACL 적용", () -> {
            drift.applyAcl();
            return Drift.aclRules(acl()).size() + "개 규칙, 기본 거부, DCMD 전면 차단";
        }));
        try {
            Map<String, Object> r = drift.revert(null);
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> done = (List<Map<String, Object>>) r.get("reverted");
            List<Map<String, Object>> failed = done.stream().filter(x -> !Boolean.TRUE.equals(x.get("ok"))).toList();
            String detail = done.isEmpty() ? "원본과 차이 없음" : done.size() + "건을 원본으로 맞춤: "
                    + String.join("; ", done.stream().map(x -> x.get("path") + " " + x.get("before") + " → " + x.get("after")).toList());
            if (failed.isEmpty()) checks.add(Check.pass("원본과 맞추기 (리스너·zone·한도)", detail));
            else checks.add(Check.fail("원본과 맞추기 (리스너·zone·한도)", failed.size() + "건 실패: "
                    + String.join("; ", failed.stream().map(x -> x.get("path") + " — " + x.get("message")).toList())));
            if (!done.isEmpty()) AuditService.detail("broker", "apply: " + detail);
        } catch (RuntimeException e) {
            checks.add(Check.fail("원본과 맞추기 (리스너·zone·한도)", String.valueOf(e.getMessage())));
        }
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
                if (l == null) checks.add(Check.fail("리스너 " + id, "없음 — 어긋남 목록에서 재적용하거나 브로커를 다시 설치해야 합니다"));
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
        db.setSetting("broker.lastAppliedAt", String.valueOf(System.currentTimeMillis()));
        db.setSetting("broker.lastAppliedBy", actor);
        return checks;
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
        m.put("bridgeQueueLimit", bridge == null ? null : bridge.path("mqueue_max").asLong(0));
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

    /** 원본(site.yaml → 템플릿)이 정한 한도와 ACL. 기본값은 템플릿에 있다. */
    public Map<String, Object> config() {
        Map<String, Object> exp = site.expected();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("site", props.site());
        m.put("source", site.path());
        m.put("bridgeQueueLen", Hocon.at(exp, "zones", "bridge", "mqtt", "max_mqueue_len"));
        m.put("edgeMessagesRate", Hocon.at(exp, "listeners", "ssl", "edge", "messages_rate"));
        m.put("edgeMaxConnRate", Hocon.at(exp, "listeners", "ssl", "edge", "max_conn_rate"));
        m.put("extMessagesRate", Hocon.at(exp, "listeners", "ssl", "ext", "messages_rate"));
        m.put("acl", acl());
        String at = db.setting("broker.lastAppliedAt", null);
        m.put("lastAppliedAt", at == null ? null : Long.parseLong(at));
        m.put("lastAppliedBy", db.setting("broker.lastAppliedBy", null));
        return m;
    }

    /** site.yaml의 한도 키. 화면 이름 → (site.yaml 키, 숫자 여부). 값이 브로커의 어느 설정으로 가는지는 템플릿이 정한다. */
    static final Map<String, String> LIMIT_KEYS = Map.of(
            "edgeMessagesRate", "broker.edgeMessagesRate", "edgeMaxConnRate", "broker.edgeMaxConnRate",
            "extMessagesRate", "broker.extMessagesRate", "bridgeQueueLen", "broker.bridgeQueueLen");

    static String validateLimit(String name, String value) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(name + " 값이 비었습니다");
        String v = value.trim();
        if (name.equals("bridgeQueueLen")) {
            if (!v.matches("[0-9]{1,9}") || Long.parseLong(v) < 1000) throw new IllegalArgumentException("세션 큐 길이는 1000 이상의 정수여야 합니다: " + v);
        } else if (!v.matches("^[0-9]+/(s|[0-9]+s|m)$")) throw new IllegalArgumentException("한도 형식이 틀립니다 (예: 2000/s): " + v);
        return v;
    }

    /**
     * 한도 변경 (D5, 스펙 04 §4.4 MUST): site.yaml을 먼저 고치고, 그다음 브로커에 적용한다. 순서를 뒤집지 않는다.
     * site.yaml에 쓰지 못하면 브로커는 건드리지 않는다. 브로커 적용이 실패하면 원본은 바뀐 채로 남고, 어긋남으로 보인다(재적용하면 된다).
     * 감사 기록에 변경 전후 값을 남긴다.
     */
    public synchronized Map<String, Object> setLimits(Map<String, String> requested) {
        Map<String, String> changes = new LinkedHashMap<>();
        Map<String, String> current = site.values();
        requested.forEach((name, value) -> {
            if (value == null) return;
            String key = LIMIT_KEYS.get(name);
            if (key == null) throw new IllegalArgumentException("바꿀 수 없는 한도입니다: " + name);
            String v = validateLimit(name, value);
            if (!v.equals(current.get(key))) changes.put(key, v);
        });
        if (changes.isEmpty()) {
            AuditService.detail("site.yaml", "limits: 바뀐 값 없음");
            Map<String, Object> out = config();
            out.put("changes", List.of());
            return out;
        }
        Map<String, String> expBefore = Hocon.flatten(site.expected());
        AuditService.detail("site.yaml", "limits: site.yaml 쓰기 시도 " + changes.entrySet().stream()
                .map(c -> c.getKey() + ": " + current.get(c.getKey()) + " → " + c.getValue()).toList());
        // 1) 원본
        Map<String, String> before = site.update(changes);
        List<Map<String, Object>> changed = new ArrayList<>();
        StringBuilder audit = new StringBuilder("limits (site.yaml 먼저 → 브로커):");
        changes.forEach((k, v) -> {
            changed.add(Map.of("key", k, "before", String.valueOf(before.get(k)), "after", v));
            audit.append(' ').append(k).append(": ").append(before.get(k)).append(" → ").append(v).append(';');
        });
        AuditService.detail("site.yaml", audit + " 브로커 적용 전");
        // 2) 브로커: 원본에서 달라진 경로만 맞춘다 (다른 어긋남은 건드리지 않는다)
        Map<String, String> expAfter = Hocon.flatten(site.expected());
        List<String> ids = drift.check().items().stream()
                .filter(i -> {
                    String p = DriftService.sourcePath(i);
                    return expAfter.containsKey(p) ? !expAfter.get(p).equals(expBefore.get(p))
                            : expAfter.keySet().stream().anyMatch(k -> k.startsWith(p + "[") && !expAfter.get(k).equals(expBefore.get(k)));
                })
                .map(Drift.Item::id).toList();
        Map<String, Object> applied = ids.isEmpty() ? Map.of("reverted", List.of()) : drift.revert(ids);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> done = (List<Map<String, Object>>) applied.get("reverted");
        for (Map<String, Object> d : done) audit.append(" [브로커 ").append(d.get("path")).append(": ").append(d.get("before")).append(" → ").append(d.get("after"))
                .append(Boolean.TRUE.equals(d.get("ok")) ? "" : " 실패: " + d.get("message")).append(']');
        AuditService.detail("site.yaml", audit.toString());
        List<Map<String, Object>> failed = done.stream().filter(x -> !Boolean.TRUE.equals(x.get("ok"))).toList();
        if (!failed.isEmpty()) {
            throw new IllegalStateException("site.yaml은 고쳤지만 브로커 적용에 실패했습니다 (어긋남 목록에서 재적용하세요): " + failed.get(0).get("message"));
        }
        Map<String, Object> out = config();
        out.put("changes", changed);
        out.put("applied", done);
        if (changes.containsKey("broker.bridgeQueueLen")) {
            out.put("note", "세션 큐 길이는 새로 만들어지는 세션부터 적용됩니다. 이미 떠 있는 브리지 세션은 다시 붙을 때 바뀝니다");
        }
        return out;
    }
}
