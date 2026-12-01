package com.myiot.kafkaconsole.site;

import com.myiot.contracts.Json;
import com.myiot.contracts.payload.ConnectionPackage;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** K4 사이트 온보딩 (operator 이상). */
@RestController
@RequestMapping("/api/sites")
public class SiteController {
    private final SiteService service;
    private final com.myiot.kafkaconsole.ops.ConfirmTokens tokens;
    private final com.myiot.kafkaconsole.monitor.CertService certs;

    public SiteController(SiteService service, com.myiot.kafkaconsole.ops.ConfirmTokens tokens, com.myiot.kafkaconsole.monitor.CertService certs) {
        this.service = service;
        this.tokens = tokens;
        this.certs = certs;
    }

    public record Decommission(String reason, String approver, String confirmToken) {}

    public record BridgeCert(String pem) {}

    /**
     * 사이트 폐기 (admin, 스펙 05 §6.3). 중지 상태이고 iiot.raw.{site} 유입이 0 이어야 한다. 가장 긴 보존 기간(30일) 전이면 approver 필수.
     * 처음에는 409 CONFIRM_REQUIRED 로 영향 범위와 confirmToken 을 돌려준다.
     */
    @DeleteMapping("/{site}")
    public Map<String, Object> decommission(@PathVariable String site, @RequestBody(required = false) Decommission body,
                                            @RequestParam(required = false) String reason, @RequestParam(required = false) String approver,
                                            @RequestParam(required = false) String confirmToken) throws Exception {
        return service.decommission(site, body != null && body.reason() != null ? body.reason() : reason,
                body != null && body.approver() != null ? body.approver() : approver,
                body != null && body.confirmToken() != null ? body.confirmToken() : confirmToken, tokens);
    }

    /** 브리지 인증서 등록 (만료일을 보려는 것. 콘솔은 인증서를 발급하지 않는다). CN 은 bridge-{site} 여야 한다. */
    @PostMapping("/{site}/bridge-cert")
    public Map<String, Object> bridgeCert(@PathVariable String site, @RequestBody BridgeCert body) {
        return certs.registerBridgeCert(site, body.pem());
    }

    /** 사람이 해야 하는 후속 조치 (사이트 폐기 뒤 PKI 폐기 요청 등). */
    @GetMapping("/followups")
    public List<Map<String, Object>> followUps() {
        return service.followUps();
    }

    @PostMapping("/followups/{id}/done")
    public Map<String, Object> followUpDone(@PathVariable long id) {
        return service.followUpDone(id);
    }

    public record AddSite(String site) {}

    @GetMapping
    public List<Map<String, Object>> list() {
        return service.list();
    }

    @GetMapping("/{site}")
    public Map<String, Object> get(@PathVariable String site) throws Exception {
        return service.detail(site);
    }

    /** 사이트 추가. 토픽 7개와 bridge-{site} 계정·ACL 을 만든다. 다시 불러도 안전하다 (빠진 것만 채움). */
    @PostMapping
    public Map<String, Object> add(@RequestBody AddSite body) throws Exception {
        return service.onboard(body.site() == null ? null : body.site().trim());
    }

    /** 접속 패키지 (스펙 00 §6.5). download=true 이면 파일로 받는다. */
    @GetMapping("/{site}/package")
    public ResponseEntity<byte[]> pkg(@PathVariable String site, @RequestParam(defaultValue = "false") boolean download) throws Exception {
        ConnectionPackage p = service.connectionPackage(site);
        ResponseEntity.BodyBuilder b = ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON);
        if (download) b.header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"kafka-connection-" + site + ".json\"");
        return b.body(Json.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsBytes(p));
    }

    @PostMapping("/{site}/stop")
    public Map<String, Object> stop(@PathVariable String site) throws Exception {
        return service.stop(site);
    }

    @PostMapping("/{site}/resume")
    public Map<String, Object> resume(@PathVariable String site) throws Exception {
        return service.resume(site);
    }
}
