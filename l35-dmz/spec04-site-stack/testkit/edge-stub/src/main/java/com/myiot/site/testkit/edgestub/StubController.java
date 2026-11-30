package com.myiot.site.testkit.edgestub;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** 스텁 제어 API (스펙 04 §9: seq 누락 주입, 접속 폭주, 버퍼 재전송 흉내, ACL 시험). */
@RestController
@RequestMapping("/stub")
public class StubController {
    public record LoadRequest(Integer edges, Integer devices, Integer tags, Long periodMs) {}

    private final StubManager manager;

    public StubController(StubManager manager) {
        this.manager = manager;
    }

    @GetMapping("/status")
    public Map<String, Object> status() {
        return manager.status();
    }

    @PostMapping("/start")
    public Map<String, Object> start() {
        manager.start();
        return manager.status();
    }

    @PostMapping("/stop")
    public Map<String, Object> stop() {
        manager.stop();
        return manager.status();
    }

    @PostMapping("/load")
    public Map<String, Object> load(@RequestBody LoadRequest r) {
        @SuppressWarnings("unchecked")
        Map<String, Object> cur = (Map<String, Object>) manager.status().get("shape");
        manager.reload(new LoadShape(
                r.edges() != null ? r.edges() : (Integer) cur.get("edges"),
                r.devices() != null ? r.devices() : (Integer) cur.get("devices"),
                r.tags() != null ? r.tags() : (Integer) cur.get("tags"),
                r.periodMs() != null ? r.periodMs() : (Long) cur.get("periodMs")));
        return manager.status();
    }

    @PostMapping("/storm")
    public Map<String, Object> storm() {
        return Map.of("dropped", manager.storm());
    }

    @PostMapping("/edges/{edge}/seq-gap")
    public Map<String, Object> seqGap(@PathVariable String edge, @RequestParam(defaultValue = "1") int skip) {
        if (skip < 1 || skip > 255) throw new IllegalArgumentException("skip must be 1..255");
        if (!manager.seqGap(edge, skip)) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "unknown edge " + edge);
        return Map.of("edge", edge, "skipped", skip);
    }

    @PostMapping("/edges/{edge}/probe")
    public CompletableFuture<Map<String, Object>> probe(@PathVariable String edge, @RequestParam String kind,
            @RequestParam(required = false) String target) {
        CompletableFuture<Map<String, Object>> f = manager.probe(edge, kind, target);
        if (f == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "unknown or not started edge " + edge);
        return f;
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, Object>> badRequest(IllegalArgumentException e) {
        return ResponseEntity.badRequest().body(Map.of("error", String.valueOf(e.getMessage())));
    }
}
