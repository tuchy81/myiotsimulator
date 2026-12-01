package com.myiot.site.console;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.myiot.contracts.BundleSpec;
import com.myiot.contracts.Json;
import com.myiot.contracts.tls.Pem;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

/** D2 대시보드, D5 브로커, D6 브리지, D7 인증서, D8 배포, D10 경보·감사 (스펙 04 §8.2, §8.4). */
@RestController
@RequestMapping("/api")
public class OpsController {
    record Limits(String edgeMessagesRate, String edgeMaxConnRate, String extMessagesRate, String bridgeQueueLen) {}
    record Revert(List<String> ids, Boolean all) {}
    record Reason(String topic, String reason, String confirm) {}
    record Revoke(String reason) {}

    private final ConsoleProperties props;
    private final Db db;
    private final EmqxClient emqx;
    private final BridgeClient bridge;
    private final BrokerService broker;
    private final MonitorMqtt monitor;
    private final AlertService alerts;
    private final AuditService audit;
    private final EdgeService edges;
    private final Components components;
    private final DriftService drift;
    private final BrokerOpsService ops;

    public OpsController(ConsoleProperties props, Db db, EmqxClient emqx, BridgeClient bridge, BrokerService broker, MonitorMqtt monitor,
                         AlertService alerts, AuditService audit, EdgeService edges, Components components, DriftService drift, BrokerOpsService ops) {
        this.props = props;
        this.db = db;
        this.emqx = emqx;
        this.bridge = bridge;
        this.broker = broker;
        this.monitor = monitor;
        this.alerts = alerts;
        this.audit = audit;
        this.edges = edges;
        this.components = components;
        this.drift = drift;
        this.ops = ops;
    }

    // ---- D2 ----
    @GetMapping("/overview")
    public Map<String, Object> overview() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("site", props.site());
        m.put("components", components.status());
        JsonNode st = bridge.statusOrNull();
        long online = bridge.edges().values().stream().filter(e -> e.path("online").asBoolean()).count();
        m.put("edges", Map.of("registered", db.count("select count(*) from edge"), "online", online));
        m.put("messagesPerSec", st == null ? null : st.path("rates").path("mqttPerSec").asDouble(0));
        JsonNode state = monitor.state() != null ? monitor.state() : st == null ? null : st.path("state");
        m.put("state", state == null ? null : Map.of("online", state.path("online").asBoolean(), "timestamp", state.path("timestamp").asLong()));
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("role", st == null ? null : st.path("role").asText());
        b.put("kafkaConnected", st != null && st.path("kafka").path("connected").asBoolean());
        b.put("lastProduceLatencyMs", st == null || st.path("kafka").path("lastProduceLatencyMs").isNull() ? null : st.path("kafka").path("lastProduceLatencyMs").asLong());
        m.put("bridge", b);
        m.put("alerts", Map.of("open", alerts.openCount(), "recent", alerts.list(true, 10)));
        return m;
    }

    // ---- D5 ----
    @GetMapping("/broker/listeners")
    public List<Map<String, Object>> listeners() { return broker.listeners(); }

    @GetMapping("/broker/metrics")
    public Map<String, Object> brokerMetrics() { return broker.metrics(); }

    @GetMapping("/broker/clients")
    public List<Map<String, Object>> clients() { return broker.clients(); }

    @GetMapping("/broker/acl-denials")
    public List<Map<String, Object>> denials() { return monitor.denials(); }

    @GetMapping("/broker/config")
    public Map<String, Object> brokerConfig() { return broker.config(); }

    /** 한도 변경: site.yaml을 먼저 고친 뒤 브로커에 적용한다 (스펙 04 §4.4). 보낸 항목만 바꾼다. */
    @PutMapping("/broker/limits")
    public Map<String, Object> limits(@RequestBody Limits l) {
        Map<String, String> req = new LinkedHashMap<>();
        req.put("edgeMessagesRate", l.edgeMessagesRate());
        req.put("edgeMaxConnRate", l.edgeMaxConnRate());
        req.put("extMessagesRate", l.extMessagesRate());
        req.put("bridgeQueueLen", l.bridgeQueueLen());
        return broker.setLimits(req);
    }

    /** 원본(site.yaml)과 실제 설정의 차이 (스펙 04 §4.4). refresh=true면 지금 다시 검사한다(기본은 검사 주기 안의 마지막 결과). */
    @GetMapping("/broker/diff")
    public Map<String, Object> diff(@RequestParam(defaultValue = "false") boolean refresh) { return drift.view(drift.current(refresh)); }

    /** 차이를 원본대로 맞춘다: 값은 되돌리고, 원본에 없는 항목은 지우고, 빠진 항목은 재적용한다. {"ids":[…]} 또는 {"all":true}. */
    @PostMapping("/broker/diff/revert")
    public Map<String, Object> revert(@RequestBody(required = false) Revert body) {
        boolean all = body != null && Boolean.TRUE.equals(body.all());
        if (!all && (body == null || body.ids() == null || body.ids().isEmpty())) throw new IllegalArgumentException("ids 또는 all 이 필요합니다");
        AuditService.detail("broker", "diff revert " + (all ? "all" : body.ids()));
        Map<String, Object> r = drift.revert(all ? null : body.ids());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> done = (List<Map<String, Object>>) r.get("reverted");
        AuditService.detail("broker", "diff revert " + done.size() + "건: " + String.join("; ", done.stream()
                .map(x -> x.get("id") + " [" + x.get("action") + "] " + x.get("before") + " → " + x.get("after") + (Boolean.TRUE.equals(x.get("ok")) ? "" : " (실패: " + x.get("message") + ")")).toList()));
        return r;
    }

    /** retained 메시지 목록: spBv1.0/STATE/#, iiot/v1/+/+/shadow/# 만 (스펙 04 §8.2.1). */
    @GetMapping("/broker/retained")
    public Map<String, Object> retained() {
        return Map.of("filters", BrokerOpsService.RETAINED_FILTERS, "messages", ops.retained());
    }

    /** retained 삭제 (admin, 사유 필수, 허용 범위만). topic·reason은 쿼리나 본문으로 받는다. */
    @DeleteMapping("/broker/retained")
    public Map<String, Object> deleteRetained(@RequestParam(required = false) String topic, @RequestParam(required = false) String reason,
                                              @RequestBody(required = false) Reason body) {
        return ops.deleteRetained(topic != null ? topic : body == null ? null : body.topic(), reason != null ? reason : body == null ? null : body.reason());
    }

    /** 세션 큐 비우기 (admin, 사유 필수). confirm 없이 부르면 버려질 건수와 확인 토큰을, 토큰과 함께 부르면 실행한다. */
    @PostMapping("/broker/sessions/{clientId}/purge")
    public Map<String, Object> purge(@PathVariable String clientId, @RequestBody(required = false) Reason body) {
        return ops.purge(clientId, body == null ? null : body.reason(), body == null ? null : body.confirm());
    }

    /** 버전, 라이선스 만료일, 접속 수 한도와 사용량 (D1, D5). */
    @GetMapping("/broker/license")
    public Map<String, Object> license() { return ops.license().toMap(); }

    @PostMapping("/broker/apply")
    public Map<String, Object> apply(Authentication auth) {
        List<Check> checks = broker.apply(auth.getName());
        AuditService.detail("broker", "apply → " + Check.overall(checks));
        return Map.of("status", Check.overall(checks), "checks", checks);
    }

    // ---- D6 ----
    @GetMapping("/bridge/status")
    public Object bridgeStatus() {
        try {
            ObjectNode n = (ObjectNode) bridge.get("/admin/status");
            n.put("reachable", true);
            return n;
        } catch (RuntimeException e) {
            return Map.of("reachable", false, "message", "브리지 관리 API에 닿지 않습니다: " + e.getMessage());
        }
    }

    @GetMapping("/bridge/events")
    public Object bridgeEvents(@RequestParam(required = false) String type) {
        try {
            return bridge.get(type == null ? "/admin/events?limit=200" : "/admin/events?limit=200&type={t}", type);
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    @PostMapping("/bridge/failover")
    public JsonNode failover() {
        AuditService.detail(props.bridgeId(), "failover request");
        return bridge.post("/admin/failover");
    }

    // ---- D7 ----
    @GetMapping("/certs")
    public Map<String, Object> certs() {
        long now = System.currentTimeMillis();
        List<Map<String, Object>> all = edges.certs(null, now);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("events", db.rows("select id, ts, edge_node_id, action, result, http_status, reason, serial, not_after, remote_addr from cert_event order by id desc limit 500"));
        m.put("certs", all);
        m.put("expiring", all.stream().filter(c -> c.get("revokedAt") == null && (Long) c.get("daysLeft") < 30 && (Long) c.get("notAfter") > now).toList());
        return m;
    }

    /**
     * 폐기 (D7). 콘솔 DB에 폐기를 기록해 C20이 그 인증서의 갱신을 거부하게 하고, 접속 중이면 브로커에서 끊는다.
     * 사내 PKI로의 폐기 요청 전달(CRL/OCSP 반영)은 운영 PKI API가 정해진 뒤 붙인다.
     */
    @PostMapping("/certs/{serial}/revoke")
    public Map<String, Object> revoke(@PathVariable String serial, @RequestBody(required = false) Revoke body, Authentication auth) {
        Map<String, Object> c = db.row("select * from cert where serial = ?", serial);
        if (c == null) throw new ApiErrors.NotFound("unknown certificate " + serial);
        String reason = body == null || body.reason() == null ? "" : body.reason();
        long now = System.currentTimeMillis();
        String edge = (String) c.get("edgeNodeId");
        if (db.update("update cert set revoked_at = ?, revoke_reason = ? where serial = ? and revoked_at is null", now, reason, serial) == 1) {
            db.update("insert into cert_event(ts, edge_node_id, action, result, http_status, reason, serial, not_after) values (?,?,'revoke','OK',null,?,?,?)",
                    now, edge, "revoked by " + auth.getName() + ": " + reason, serial, c.get("notAfter"));
            try {
                emqx.delete("/clients/{id}", "edge-" + edge);
            } catch (RuntimeException ignored) {
                // 접속 중이 아니면 끊을 것이 없다
            }
        }
        AuditService.detail(edge, "certificate revoked serial=" + serial + " reason=" + reason);
        Map<String, Object> out = db.row("select serial, edge_node_id, subject, not_before, not_after, issued_via, revoked_at, revoke_reason from cert where serial = ?", serial);
        out.put("daysLeft", Math.floorDiv((Long) out.get("notAfter") - now, EdgeService.DAY));
        return out;
    }

    // ---- D8 ----
    @GetMapping("/deploy")
    public Map<String, Object> deploy() {
        Map<String, Object> m = new LinkedHashMap<>();
        OciPublisher.HttpTransport reg = new OciPublisher.HttpTransport(props.registry().url());
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("url", props.registry().url());
        r.put("refHost", props.registry().refHost());
        boolean up;
        try {
            up = reg.ping();
            r.put("message", up ? null : "레지스트리가 200을 돌려주지 않습니다");
        } catch (RuntimeException e) {
            up = false;
            r.put("message", e.getMessage());
        }
        r.put("reachable", up);
        m.put("registry", r);
        m.put("upstream", props.registry().upstream());
        List<Map<String, Object>> rings = new ArrayList<>();
        List<Map<String, Object>> configs = new ArrayList<>();
        if (up) {
            PublicKey pub = publicKey();
            List<String> tags = reg.tags(BundleSpec.BUNDLE_REPO);
            for (String ring : BundleSpec.RINGS) {
                Map<String, Object> x = artifact(reg, BundleSpec.BUNDLE_REPO, ring, tags.contains(ring), pub);
                x.put("tag", ring);
                rings.add(x);
            }
            for (Map<String, Object> e : db.rows("select edge_node_id, published_at from edge where published_digest is not null order by edge_node_id")) {
                String repo = BundleSpec.configRepo((String) e.get("edgeNodeId"));
                Map<String, Object> x = artifact(reg, repo, BundleSpec.CONFIG_TAG, true, pub);
                x.put("edgeNodeId", e.get("edgeNodeId"));
                x.put("publishedAt", e.get("publishedAt"));
                configs.add(x);
            }
        }
        m.put("rings", rings);
        m.put("edgeConfigs", configs);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> e : edges.list()) {
            Map<String, Object> x = new LinkedHashMap<>();
            x.put("edgeNodeId", e.get("edgeNodeId"));
            x.put("ring", e.get("ring"));
            x.put("deployRev", e.get("deployRev"));
            x.put("configRev", e.get("publishedDigest"));
            x.put("online", e.get("online"));
            rows.add(x);
        }
        m.put("edges", rows);
        return m;
    }

    /** 복제 재시도 (D8). 개발 환경의 registry:2에는 상위 복제가 없어서 미러 상태를 다시 읽기만 한다(Harbor 복제 API 연동은 운영 설치 몫). */
    @PostMapping("/deploy/sync")
    public Map<String, Object> sync() {
        AuditService.detail(props.registry().url(), "mirror re-check");
        return deploy();
    }

    private Map<String, Object> artifact(OciPublisher.HttpTransport reg, String repo, String tag, boolean exists, PublicKey pub) {
        Map<String, Object> x = new LinkedHashMap<>();
        byte[] manifest = exists ? reg.manifest(repo, tag) : null;
        if (manifest == null) {
            x.put("digest", null);
            x.put("version", null);
            x.put("signed", false);
            return x;
        }
        String digest = OciPublisher.digest(manifest);
        x.put("digest", digest);
        String version = null;
        try {
            version = Json.MAPPER.readTree(manifest).path("annotations").path("org.opencontainers.image.version").asText(null);
        } catch (Exception ignored) {
            // 버전 표기 없음
        }
        x.put("version", version);
        byte[] sig = reg.manifest(repo, OciPublisher.signatureTag(digest));
        x.put("signed", sig != null && pub != null && OciPublisher.verify(sig, d -> reg.blob(repo, d), digest, pub));
        return x;
    }

    private PublicKey publicKey() {
        try {
            String pem = Files.readString(Path.of(props.signing().pub()));
            byte[] der = Base64.getMimeDecoder().decode(pem.replaceAll("-----(BEGIN|END) PUBLIC KEY-----", ""));
            return KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(der));
        } catch (Exception e) {
            return null;
        }
    }

    // ---- D10 ----
    @GetMapping("/alerts")
    public List<Map<String, Object>> alertList(@RequestParam(required = false) Boolean open) { return alerts.list(open, 500); }

    @PostMapping("/alerts/{id}/ack")
    public Map<String, Object> ack(@PathVariable long id, Authentication auth) { return alerts.ack(id, auth.getName()); }

    @GetMapping("/audit")
    public List<Map<String, Object>> auditList(@RequestParam(defaultValue = "200") int limit, @RequestParam(required = false) String actor,
                                               @RequestParam(required = false) String action) {
        return audit.list(limit, blank(actor), blank(action));
    }

    private static String blank(String s) {
        return s == null || s.isBlank() ? null : s;
    }
}
