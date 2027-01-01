package com.myiot.site.console;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

/** D3 엣지, D4 엣지 온보딩 (스펙 04 §8.2–8.4). */
@RestController
@RequestMapping("/api")
public class EdgeController {
    record EdgeBody(String edgeNodeId, String ring, String org, String description, String status) {}
    record ConfigBody(String yaml, String csv) {}

    private final EdgeService edges;
    private final BridgeClient bridge;
    private final EmqxClient emqx;
    private final ConsoleProperties props;

    public EdgeController(EdgeService edges, BridgeClient bridge, EmqxClient emqx, ConsoleProperties props) {
        this.edges = edges;
        this.bridge = bridge;
        this.emqx = emqx;
        this.props = props;
    }

    @GetMapping("/edges")
    public List<Map<String, Object>> list() { return edges.list(); }

    @GetMapping("/edges/{edge}")
    public Map<String, Object> detail(@PathVariable String edge) { return edges.detail(edge); }

    @PostMapping("/edges")
    public Map<String, Object> register(@RequestBody EdgeBody b, Authentication auth) {
        return edges.register(b.edgeNodeId(), b.ring(), b.org(), b.description(), auth.getName());
    }

    @PutMapping("/edges/{edge}")
    public Map<String, Object> update(@PathVariable String edge, @RequestBody EdgeBody b) {
        return edges.update(edge, b.ring(), b.org(), b.description(), b.status());
    }

    /** 삭제 (admin): 살아 있는 인증서 폐기 + 브로커 세션 종료·접속 금지 뒤 등록 삭제 (I-22). */
    @DeleteMapping("/edges/{edge}")
    public Map<String, Object> delete(@PathVariable String edge, Authentication auth) {
        Map<String, Object> m = new java.util.LinkedHashMap<>(edges.delete(edge, auth.getName()));
        m.put("ok", true);
        return m;
    }

    record RevokeBody(String reason) {}

    /** 등록 꾸러미 (operator, B14 (2)): 새 토큰을 담은 EnrollPack JSON 그 자체가 본문이다 (iiot-agent enroll --pack - 에 그대로 넣는다). */
    @PostMapping("/edges/{edge}/pack")
    public ResponseEntity<Map<String, Object>> pack(@PathVariable String edge, Authentication auth) {
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store").body(edges.pack(edge, auth.getName()));
    }

    /**
     * 등록 코드 (operator): 짧은 임시 번호. 엣지에서 iiot-agent enroll 에 사이트 주소와 이 코드만 넣으면 등록된다.
     * 본문: id, edgeNodeId, code("K7QF-2M9P"), site(엣지에서 넣을 주소), command, expiresAt. 코드 원문은 이 응답에서만 나간다.
     */
    @PostMapping("/edges/{edge}/code")
    public ResponseEntity<Map<String, Object>> code(@PathVariable String edge, Authentication auth) {
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store").body(edges.issueCode(edge, auth.getName()));
    }

    @DeleteMapping("/edges/{edge}/codes/{id}")
    public Map<String, Object> revokeCode(@PathVariable long id) {
        edges.revokeCode(id);
        return Map.of("ok", true);
    }

    /** 재발급 (operator): 현재 유효 인증서 폐기 + 새 꾸러미. 본문은 꾸러미, 폐기한 일련번호는 X-Revoked-Serials 헤더. */
    @PostMapping("/edges/{edge}/reissue")
    public ResponseEntity<Map<String, Object>> reissue(@PathVariable String edge, Authentication auth) {
        EdgeService.Reissue r = edges.reissue(edge, auth.getName());
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store")
                .header("X-Revoked-Serials", String.join(",", r.revoked())).body(r.pack());
    }

    /** 엣지 단위 폐기 (operator): 인증서 전부 폐기 + 세션 종료 + 접속 금지. 등록은 남는다. */
    @PostMapping("/edges/{edge}/revoke")
    public Map<String, Object> revokeEdge(@PathVariable String edge, @RequestBody(required = false) RevokeBody b, Authentication auth) {
        return edges.revokeEdge(edge, b == null ? null : b.reason(), auth.getName());
    }

    @PostMapping("/edges/{edge}/tokens")
    public Map<String, Object> issueToken(@PathVariable String edge, Authentication auth) { return edges.issueToken(edge, auth.getName()); }

    @DeleteMapping({"/edges/{edge}/tokens/{id}", "/tokens/{id}"})
    public Map<String, Object> revokeToken(@PathVariable long id) {
        edges.revokeToken(id);
        return Map.of("ok", true);
    }

    @GetMapping("/tokens")
    public List<Map<String, Object>> tokens() { return edges.tokens(null, System.currentTimeMillis()); }

    @GetMapping("/edges/{edge}/config")
    public Map<String, Object> config(@PathVariable String edge) { return edges.config(edge); }

    @PutMapping("/edges/{edge}/config")
    public Map<String, Object> saveConfig(@PathVariable String edge, @RequestBody ConfigBody b, Authentication auth) {
        return edges.saveConfig(edge, b.yaml(), auth.getName());
    }

    @PostMapping("/edges/{edge}/config/validate")
    public EdgeConfigs.Validation validate(@PathVariable String edge, @RequestBody ConfigBody b) {
        edges.require(edge);
        return edges.validateConfig(b.yaml(), edge);
    }

    @PostMapping("/edges/{edge}/config/import-csv")
    public Map<String, Object> importCsv(@PathVariable String edge, @RequestBody ConfigBody b) {
        edges.require(edge);
        String yaml = EdgeConfigs.importCsv(b.yaml(), b.csv());
        EdgeConfigs.Validation v = edges.validateConfig(yaml, edge);
        // 저장은 하지 않는다(편집기에 초안을 돌려준다). 감사 기록에는 남긴다 (점검 B-20)
        AuditService.detail(edge, "config import-csv (저장 안 함) csvLines=" + (b.csv() == null ? 0 : b.csv().lines().count()) + " valid=" + v.valid());
        return Map.of("yaml", yaml, "valid", v.valid(), "errors", v.errors(), "issues", v.issues(), "needsMigration", v.needsMigration());
    }

    /**
     * iiot/v1 → v2 변환 (B16-8, S4-27). 본문 yaml이 없으면 저장된 설정. apply=true면 변환 실패가 없을 때 저장 (게시는 따로).
     * 응답: changed, yaml, problems(변환 실패 항목), validation(변환 결과 검증), applied.
     */
    @PostMapping("/edges/{edge}/config/migrate")
    public Map<String, Object> migrate(@PathVariable String edge, @RequestParam(defaultValue = "false") boolean apply,
                                       @RequestBody(required = false) ConfigBody b, Authentication auth) {
        return edges.migrateConfig(edge, b == null ? null : b.yaml(), apply, auth == null ? null : auth.getName());
    }

    @PostMapping("/edges/{edge}/config/publish")
    public Map<String, Object> publish(@PathVariable String edge, Authentication auth) { return edges.publish(edge, auth.getName()); }

    @PostMapping("/edges/{edge}/rebirth")
    public JsonNode rebirth(@PathVariable String edge) {
        AuditService.detail(edge, "rebirth request");
        return bridge.post("/admin/edges/{e}/rebirth", edge);
    }

    // ---- 메시지 흐름 추적 (스펙 04 §8.2.2). 브리지 관리 API를 그대로 전한다: 6번째 엣지는 브리지가 409로 거부한다 ----
    @PostMapping("/edges/{edge}/trace")
    public ResponseEntity<JsonNode> traceStart(@PathVariable String edge) {
        AuditService.detail(edge, "message trace start");
        ResponseEntity<JsonNode> r = bridge.exchange(org.springframework.http.HttpMethod.POST, "/admin/edges/{e}/trace", edge);
        if (r.getStatusCode().isError()) AuditService.detail(edge, "message trace start refused: " + (r.getBody() == null ? "" : r.getBody().path("message").asText()));
        return ResponseEntity.status(r.getStatusCode()).body(r.getBody());
    }

    @DeleteMapping("/edges/{edge}/trace")
    public ResponseEntity<JsonNode> traceStop(@PathVariable String edge) {
        AuditService.detail(edge, "message trace stop");
        ResponseEntity<JsonNode> r = bridge.exchange(org.springframework.http.HttpMethod.DELETE, "/admin/edges/{e}/trace", edge);
        return ResponseEntity.status(r.getStatusCode()).body(r.getBody());
    }

    /** 최근 200건의 머리 정보. 메트릭 이름·값과 명령 봉투 내용은 브리지가 애초에 모으지 않는다. */
    @GetMapping("/edges/{edge}/trace")
    public ResponseEntity<JsonNode> trace(@PathVariable String edge) {
        ResponseEntity<JsonNode> r = bridge.exchange(org.springframework.http.HttpMethod.GET, "/admin/edges/{e}/trace", edge);
        return ResponseEntity.status(r.getStatusCode()).body(r.getBody());
    }

    /** 접속 끊기: 브로커에서 해당 엣지의 세션을 내보낸다 (client id = edge-{E}, 스펙 00 §5.1). */
    @PostMapping("/edges/{edge}/disconnect")
    public Map<String, Object> disconnect(@PathVariable String edge) {
        AuditService.detail(edge, "kick client edge-" + edge);
        try {
            emqx.delete("/clients/{id}", "edge-" + edge);
        } catch (org.springframework.web.client.HttpClientErrorException.NotFound e) {
            throw new ApiErrors.NotFound("접속 중이 아닙니다: edge-" + edge);
        }
        return Map.of("ok", true);
    }

    @GetMapping("/registry/export")
    public ResponseEntity<Map<String, Object>> export() {
        return ResponseEntity.ok().header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"site-registry-" + props.site() + ".json\"").body(edges.export());
    }
}
