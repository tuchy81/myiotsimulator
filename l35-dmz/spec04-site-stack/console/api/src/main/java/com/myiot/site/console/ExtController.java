package com.myiot.site.console;

import com.fasterxml.jackson.databind.JsonNode;
import com.myiot.contracts.IdRules;
import com.myiot.contracts.Json;
import com.myiot.contracts.payload.TagType;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

/**
 * D9 예외 소스 (스펙 04 §7, §8.2): ext 계정(브로커 내장 DB), 접두어, 매핑(JSON 경로 → 태그, 타입, 단위).
 * 소스 하나 = ext 계정 하나 = 가상 엣지 하나(EXT-{이름}-01). 등록·변경하면 ACL을 다시 적용한다(가상 엣지별 규칙).
 * 중지(enabled=false)하면 계정을 EMQX banned(username)로 막고 접속 중인 세션을 끊는다. 재개하면 금지를 푼다 (점검 B-17).
 * 어댑터는 /api/internal/ext-sources 에서 매핑을 가져간다.
 */
@RestController
@RequestMapping("/api")
public class ExtController {
    record Mapping(String path, String tag, String type, String engUnit) {}
    record SourceBody(String name, String password, String deviceId, Boolean enabled, List<Mapping> mapping) {}

    static final String AUTHN = "password_based:built_in_database";

    private final ConsoleProperties props;
    private final Db db;
    private final EmqxClient emqx;
    private final BrokerService broker;
    private final BridgeClient bridge;

    public ExtController(ConsoleProperties props, Db db, EmqxClient emqx, BrokerService broker, BridgeClient bridge) {
        this.props = props;
        this.db = db;
        this.emqx = emqx;
        this.broker = broker;
        this.bridge = bridge;
    }

    @GetMapping("/ext/sources")
    public List<Map<String, Object>> sources() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : db.rows("select * from ext_source order by name")) out.add(view(r));
        return out;
    }

    /** 어댑터 전용 (X-Internal-Token). */
    @GetMapping("/internal/ext-sources")
    public ResponseEntity<?> internal(@RequestHeader(value = "X-Internal-Token", required = false) String token) {
        if (token == null || !MessageDigest.isEqual(token.getBytes(StandardCharsets.UTF_8), props.internalToken().getBytes(StandardCharsets.UTF_8)))
            return ResponseEntity.status(401).body(Map.of("message", "invalid X-Internal-Token"));
        return ResponseEntity.ok(sources());
    }

    @PostMapping("/ext/sources")
    public Map<String, Object> create(@RequestBody SourceBody b, Authentication auth) {
        if (b.name() == null || !b.name().matches("^[a-z0-9]{1,16}$")) throw new IllegalArgumentException("name은 소문자·숫자 1–16자여야 합니다");
        if (b.password() == null || b.password().length() < 8) throw new IllegalArgumentException("password는 8자 이상이어야 합니다");
        String deviceId = b.deviceId() == null || b.deviceId().isBlank() ? "DEV-01" : b.deviceId();
        validate(deviceId, b.mapping());
        if (db.row("select 1 from ext_source where name = ?", b.name()) != null) throw new IllegalArgumentException("이미 등록된 소스입니다: " + b.name());
        String username = "ext-" + b.name();
        String virtualEdge = "EXT-" + b.name().toUpperCase() + "-01";
        try {
            emqx.post("/authentication/{id}/users", Map.of("user_id", username, "password", b.password()), AUTHN);
        } catch (org.springframework.web.client.HttpClientErrorException.Conflict e) {
            emqx.put("/authentication/{id}/users/{u}", Map.of("password", b.password()), AUTHN, username);
        }
        db.update("insert into ext_source(name, username, virtual_edge, device_id, enabled, mapping, created_at, created_by) values (?,?,?,?,true,?,?,?)",
                b.name(), username, virtualEdge, deviceId, Json.writeString(b.mapping()), System.currentTimeMillis(), auth.getName());
        reapplyAcl(auth.getName());
        AuditService.detail(b.name(), "ext source created account=" + username + " virtualEdge=" + virtualEdge);
        return view(db.row("select * from ext_source where name = ?", b.name()));
    }

    @PutMapping("/ext/sources/{name}")
    public Map<String, Object> update(@PathVariable String name, @RequestBody SourceBody b, Authentication auth) {
        Map<String, Object> cur = db.row("select * from ext_source where name = ?", name);
        if (cur == null) throw new ApiErrors.NotFound("unknown source " + name);
        String deviceId = b.deviceId() == null || b.deviceId().isBlank() ? (String) cur.get("deviceId") : b.deviceId();
        String mapping = (String) cur.get("mapping");
        if (b.mapping() != null) {
            validate(deviceId, b.mapping());
            mapping = Json.writeString(b.mapping());
        }
        boolean enabled = b.enabled() == null ? (Boolean) cur.get("enabled") : b.enabled();
        boolean newPassword = b.password() != null && !b.password().isBlank();
        // 입력 검사는 모두 DB·브로커를 건드리기 전에 한다 (점검 B-17: 비밀번호가 짧아 400인데 다른 값은 이미 저장되는 일이 없게)
        if (newPassword && b.password().length() < 8) throw new IllegalArgumentException("password는 8자 이상이어야 합니다");
        String username = (String) cur.get("username");
        db.update("update ext_source set device_id = ?, enabled = ?, mapping = ? where name = ?", deviceId, enabled, mapping, name);
        if (newPassword) emqx.put("/authentication/{id}/users/{u}", Map.of("password", b.password()), AUTHN, username);
        String broker = "";
        if (enabled != (Boolean) cur.get("enabled")) {
            if (enabled) {
                // 재개: 계정 접속 금지를 풀고 가상 엣지 규칙을 다시 넣는다
                unbanAccount(username);
            } else {
                // 중지 (점검 B-17): 계정은 지우지 않고(비밀번호 보존) EMQX banned(username)로 비활성 → 접속 중인 세션을 끊는다 → 가상 엣지 규칙을 뺀다.
                // 어댑터는 enabled=false인 소스를 버린다.
                boolean banned = banAccount(username);
                int kicked = kickAccount(username);
                broker = " accountDisabled=" + banned + " kicked=" + kicked;
            }
            reapplyAcl(auth.getName());
        }
        AuditService.detail(name, "ext source updated enabled=" + enabled + broker);
        return view(db.row("select * from ext_source where name = ?", name));
    }

    @DeleteMapping("/ext/sources/{name}")
    public Map<String, Object> delete(@PathVariable String name, Authentication auth) {
        Map<String, Object> cur = db.row("select * from ext_source where name = ?", name);
        if (cur == null) throw new ApiErrors.NotFound("unknown source " + name);
        try {
            emqx.delete("/authentication/{id}/users/{u}", AUTHN, cur.get("username"));
        } catch (RuntimeException ignored) {
            // 계정이 이미 없으면 넘어간다
        }
        kickAccount((String) cur.get("username")); // 계정을 지워도 이미 붙은 세션은 남으므로 끊는다
        unbanAccount((String) cur.get("username")); // 중지 상태에서 지운 소스의 금지 항목을 남기지 않는다 (같은 이름으로 다시 등록할 수 있게)
        db.update("delete from ext_source where name = ?", name);
        reapplyAcl(auth.getName());
        AuditService.detail(name, "ext source deleted");
        return Map.of("ok", true);
    }

    @GetMapping("/ext/status")
    public Object status() {
        JsonNode n = bridge.extStatusOrNull();
        if (n == null) return Map.of("reachable", false, "mqttConnected", false, "stateOnline", false, "sources", List.of(),
                "message", props.ext().enabled() ? "어댑터 관리 API에 닿지 않습니다" : "ext.enabled=false (어댑터를 설치하지 않음)");
        ((com.fasterxml.jackson.databind.node.ObjectNode) n).put("reachable", true);
        return n;
    }

    /** ext 계정 비활성: EMQX 내장 DB 사용자에는 사용 중지 값이 없어 banned(username)로 막는다. 이미 있으면 그대로 성공. */
    private boolean banAccount(String username) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("as", "username");
        body.put("who", username);
        body.put("by", "site-console");
        body.put("reason", "ext source stopped");
        try {
            emqx.post("/banned", body);
            return true;
        } catch (org.springframework.web.client.HttpClientErrorException e) {
            return e.getStatusCode().value() == 400 && e.getResponseBodyAsString().contains("ALREADY");
        } catch (RuntimeException e) {
            return false;
        }
    }

    private void unbanAccount(String username) {
        try {
            emqx.delete("/banned/{as}/{who}", "username", username);
        } catch (org.springframework.web.client.HttpClientErrorException.NotFound e) {
            // 금지 항목이 없다 (중지한 적이 없는 소스)
        } catch (RuntimeException e) {
            throw new IllegalStateException("ext 계정 접속 금지를 풀지 못했습니다 (" + username + "): " + e.getMessage());
        }
    }

    /** 그 계정으로 붙어 있는 세션을 모두 끊는다. 끊은 수. 브로커에 닿지 않으면 0. */
    private int kickAccount(String username) {
        int n = 0;
        try {
            JsonNode clients = emqx.get("/clients?username={u}&limit=100", username);
            for (JsonNode c : clients.path("data")) {
                try {
                    emqx.delete("/clients/{id}", c.path("clientid").asText());
                    n++;
                } catch (RuntimeException ignored) {
                    // 그 사이 끊겼다
                }
            }
        } catch (RuntimeException ignored) {
            // 브로커 불통: 금지 항목과 ACL로 막는다
        }
        return n;
    }

    private void reapplyAcl(String actor) {
        try {
            emqx.put("/authorization/sources/file", Map.of("type", "file", "enable", true, "rules", broker.acl()));
        } catch (RuntimeException e) {
            throw new IllegalStateException("소스는 저장했지만 ACL 재적용에 실패했습니다 (D5에서 설정 재적용을 실행하세요): " + e.getMessage());
        }
    }

    private static void validate(String deviceId, List<Mapping> mapping) {
        if (!IdRules.isNodeId(deviceId)) throw new IllegalArgumentException("deviceId 형식이 틀립니다: " + deviceId);
        if (mapping == null || mapping.isEmpty()) throw new IllegalArgumentException("매핑이 하나 이상 필요합니다");
        java.util.Set<String> tags = new java.util.HashSet<>();
        for (Mapping m : mapping) {
            if (m.path() == null || !m.path().startsWith("$.")) throw new IllegalArgumentException("path는 $.로 시작해야 합니다: " + m.path());
            if (!IdRules.isMetricName(m.tag())) throw new IllegalArgumentException("태그 이름 형식이 틀립니다: " + m.tag());
            if (!tags.add(m.tag())) throw new IllegalArgumentException("태그 중복: " + m.tag());
            try {
                TagType.of(m.type());
            } catch (RuntimeException e) {
                throw new IllegalArgumentException("알 수 없는 타입: " + m.type());
            }
        }
    }

    private Map<String, Object> view(Map<String, Object> r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", r.get("name"));
        m.put("username", r.get("username"));
        m.put("prefix", "ext/v1/" + r.get("username") + "/");
        m.put("virtualEdge", r.get("virtualEdge"));
        m.put("deviceId", r.get("deviceId"));
        m.put("enabled", r.get("enabled"));
        try {
            m.put("mapping", Json.MAPPER.readTree((String) r.get("mapping")));
        } catch (Exception e) {
            m.put("mapping", List.of());
        }
        m.put("createdAt", r.get("createdAt"));
        return m;
    }
}
