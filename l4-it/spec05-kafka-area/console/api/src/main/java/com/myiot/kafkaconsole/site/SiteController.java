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

    public SiteController(SiteService service) {
        this.service = service;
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
