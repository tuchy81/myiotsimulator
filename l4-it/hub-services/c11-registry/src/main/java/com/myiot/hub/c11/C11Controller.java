package com.myiot.hub.c11;

import com.fasterxml.jackson.databind.JsonNode;
import com.myiot.hub.common.DevAuthFilter;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * C11 REST. 엣지 관리(/api/edges), 섀도(/api/edges/{edge}/shadow), C20 모양 레지스트리(/api/registry/*).
 * 변경은 operator 이상이고 audit 에 남긴다.
 */
@RestController
@RequestMapping("/api")
public class C11Controller {
    private final JdbcEdgeRegistry reg;
    private final ShadowService shadow;

    public C11Controller(JdbcEdgeRegistry reg, ShadowService shadow) {
        this.reg = reg;
        this.shadow = shadow;
    }

    public record EdgeRequest(String edgeNodeId, String groupId, String ring, String org, String description, String status) {}

    @GetMapping("/edges") public List<Map<String, Object>> edges(@RequestParam(required = false) String site) { return reg.edges(site); }

    @GetMapping("/edges/{edge}")
    public ResponseEntity<Object> edge(@PathVariable String edge) {
        Map<String, Object> e = reg.edgeRow(edge);
        if (e == null) return ResponseEntity.status(404).body(Map.of("message", "없는 엣지: " + edge));
        Map<String, Object> m = new LinkedHashMap<>(e);
        m.put("certs", reg.certs(edge));
        m.put("shadow", shadow.view(shadow.store().get(edge)));
        return ResponseEntity.ok(m);
    }

    @PostMapping("/edges")
    public Map<String, Object> register(@RequestBody EdgeRequest r, HttpServletRequest http) {
        List<String> e = EdgeRules.edge(r.edgeNodeId(), r.groupId(), r.ring());
        if (!e.isEmpty()) throw new IllegalArgumentException(String.join("; ", e));
        long now = System.currentTimeMillis();
        reg.register(r.edgeNodeId(), r.groupId(), r.ring(), r.org(), r.description(), now, DevAuthFilter.actor(http));
        reg.audit(now, DevAuthFilter.actor(http), "EDGE_REGISTER", r.edgeNodeId(), r.groupId() + " " + r.ring());
        return reg.edgeRow(r.edgeNodeId());
    }

    @PutMapping("/edges/{edge}")
    public Map<String, Object> update(@PathVariable String edge, @RequestBody EdgeRequest r, HttpServletRequest http) {
        if (r.status() != null && !List.of("REGISTERED", "ENROLLED", "DISABLED").contains(r.status()))
            throw new IllegalArgumentException("status 는 REGISTERED | ENROLLED | DISABLED");
        if (r.ring() != null && !EdgeRules.edge(edge, "AAA-D00-P00", r.ring()).isEmpty()) throw new IllegalArgumentException("ring 값: " + r.ring());
        if (reg.update(edge, r.ring(), r.org(), r.description(), r.status()) == 0) throw new java.util.NoSuchElementException(edge);
        reg.audit(System.currentTimeMillis(), DevAuthFilter.actor(http), "EDGE_UPDATE", edge, String.valueOf(r));
        return reg.edgeRow(edge);
    }

    /** 1회용 등록 토큰 발급 (24시간). 원문은 이 응답에만 있고 저장하지 않는다. 이전 미사용 토큰은 폐기된다. */
    @PostMapping("/edges/{edge}/tokens")
    public Map<String, Object> token(@PathVariable String edge, HttpServletRequest http) {
        if (reg.findEdge(edge) == null) throw new java.util.NoSuchElementException(edge);
        String t = EdgeRules.newToken();
        long now = System.currentTimeMillis();
        long id = reg.issueToken(edge, EdgeRules.hash(t), now, now + EdgeRules.TOKEN_TTL_MS, DevAuthFilter.actor(http));
        reg.audit(now, DevAuthFilter.actor(http), "TOKEN_ISSUE", edge, "token #" + id);
        return Map.of("edgeNodeId", edge, "tokenId", id, "token", t, "expiresAt", now + EdgeRules.TOKEN_TTL_MS);
    }

    @PostMapping("/certs/{serial}/revoke")
    public Map<String, Object> revoke(@PathVariable String serial, @RequestParam(defaultValue = "") String reason, HttpServletRequest http) {
        int n = reg.revokeCert(serial, reason, System.currentTimeMillis());
        reg.audit(System.currentTimeMillis(), DevAuthFilter.actor(http), "CERT_REVOKE", serial, reason);
        return Map.of("revoked", n);
    }

    @GetMapping("/audit") public List<Map<String, Object>> audit(@RequestParam(defaultValue = "100") int limit) { return reg.auditLog(Math.min(limit, 1000)); }

    // ---------- 섀도 ----------

    @GetMapping("/shadows") public List<Map<String, Object>> shadows() { return shadow.store().all().stream().map(shadow::view).toList(); }

    @GetMapping("/edges/{edge}/shadow")
    public ResponseEntity<Object> getShadow(@PathVariable String edge) {
        Map<String, Object> v = shadow.view(shadow.store().get(edge));
        return v == null ? ResponseEntity.status(404).body(Map.of("message", "섀도 없음: " + edge)) : ResponseEntity.ok(v);
    }

    /** desired 바꾸기 (operator). 사이트는 등록된 엣지의 groupId, 없으면 ?site= 로 준다. */
    @PutMapping("/edges/{edge}/shadow/desired")
    public Map<String, Object> putDesired(@PathVariable String edge, @RequestParam(required = false) String site, @RequestBody JsonNode doc,
                                          HttpServletRequest http) {
        Registry.Edge e = reg.findEdge(edge);
        ShadowStore.Shadow cur = shadow.store().get(edge);
        String s = site != null ? site : e != null ? e.groupId() : cur != null ? cur.site() : null;
        if (s == null) throw new IllegalArgumentException("사이트를 알 수 없습니다 (엣지를 등록하거나 ?site= 를 주세요)");
        Map<String, Object> v = shadow.putDesired(s, edge, doc, DevAuthFilter.actor(http));
        reg.audit(System.currentTimeMillis(), DevAuthFilter.actor(http), "SHADOW_DESIRED", edge, doc.toString());
        return v;
    }

    // ---------- C20 Registry 모양 (O-09 이후 C20 이 부를 REST) ----------

    @GetMapping("/registry/edges/{edge}")
    public ResponseEntity<Registry.Edge> rEdge(@PathVariable String edge) {
        Registry.Edge e = reg.findEdge(edge);
        return e == null ? ResponseEntity.notFound().build() : ResponseEntity.ok(e);
    }

    @GetMapping("/registry/tokens/{hash}")
    public ResponseEntity<Registry.Token> rToken(@PathVariable String hash) {
        Registry.Token t = reg.findToken(hash);
        return t == null ? ResponseEntity.notFound().build() : ResponseEntity.ok(t);
    }

    @PostMapping("/registry/tokens/{id}/claim")
    public Map<String, Object> rClaim(@PathVariable long id, @RequestParam long now) { return Map.of("claimed", reg.claimToken(id, now)); }

    @PostMapping("/registry/tokens/{id}/release")
    public Map<String, Object> rRelease(@PathVariable long id) {
        reg.releaseToken(id);
        return Map.of("released", true);
    }

    @GetMapping("/registry/edges/{edge}/valid-cert")
    public Map<String, Object> rValid(@PathVariable String edge, @RequestParam long now) { return Map.of("valid", reg.hasValidCert(edge, now)); }

    @GetMapping("/registry/certs/{serial}")
    public ResponseEntity<Registry.CertRow> rCert(@PathVariable String serial) {
        Registry.CertRow c = reg.findCert(serial);
        return c == null ? ResponseEntity.notFound().build() : ResponseEntity.ok(c);
    }

    public record CertRequest(String serial, String edgeNodeId, String subject, long notBefore, long notAfter, String issuedVia) {}

    @PostMapping("/registry/certs")
    public Map<String, Object> rSaveCert(@RequestBody CertRequest c) {
        reg.saveCert(c.serial(), c.edgeNodeId(), c.subject(), c.notBefore(), c.notAfter(), c.issuedVia());
        return Map.of("saved", c.serial());
    }

    @PostMapping("/registry/edges/{edge}/enrolled")
    public Map<String, Object> rEnrolled(@PathVariable String edge) {
        reg.markEnrolled(edge);
        return Map.of("enrolled", edge);
    }

    public record EventRequest(long ts, String edgeNodeId, String action, String result, int httpStatus, String reason, String serial,
                               Long notAfter, String remoteAddr) {}

    @PostMapping("/registry/events")
    public Map<String, Object> rEvent(@RequestBody EventRequest e) {
        reg.recordEvent(e.ts(), e.edgeNodeId(), e.action(), e.result(), e.httpStatus(), e.reason(), e.serial(), e.notAfter(), e.remoteAddr());
        return Map.of("recorded", true);
    }

    @ExceptionHandler({IllegalArgumentException.class})
    public ResponseEntity<Map<String, Object>> bad(Exception e) { return ResponseEntity.badRequest().body(Map.of("message", e.getMessage())); }

    @ExceptionHandler({java.util.NoSuchElementException.class})
    public ResponseEntity<Map<String, Object>> missing(Exception e) { return ResponseEntity.status(404).body(Map.of("message", "없음: " + e.getMessage())); }

    @ExceptionHandler({DuplicateKeyException.class})
    public ResponseEntity<Map<String, Object>> dup(Exception e) { return ResponseEntity.status(409).body(Map.of("message", "이미 있습니다")); }
}
