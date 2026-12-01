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

    @DeleteMapping("/edges/{edge}")
    public Map<String, Object> delete(@PathVariable String edge) {
        edges.delete(edge);
        return Map.of("ok", true);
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
        return EdgeConfigs.validate(b.yaml(), edge, props.site());
    }

    @PostMapping("/edges/{edge}/config/import-csv")
    public Map<String, Object> importCsv(@PathVariable String edge, @RequestBody ConfigBody b) {
        edges.require(edge);
        String yaml = EdgeConfigs.importCsv(b.yaml(), b.csv());
        EdgeConfigs.Validation v = EdgeConfigs.validate(yaml, edge, props.site());
        return Map.of("yaml", yaml, "valid", v.valid(), "errors", v.errors());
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
