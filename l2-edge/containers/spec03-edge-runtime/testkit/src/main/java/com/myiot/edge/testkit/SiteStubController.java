package com.myiot.edge.testkit;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 사이트 스텁 조작 API (개발 모드에서 호스트 8185로 게시). */
@RestController
@ConditionalOnProperty(name = "testkit.mode", havingValue = "site-stub", matchIfMissing = true)
public class SiteStubController {
    private final SiteStub stub;
    @Value("${testkit.stub.site}") String site;
    @Value("${testkit.stub.cmd-key}") String cmdKey;

    public SiteStubController(SiteStub stub) {
        this.stub = stub;
    }

    @PostMapping("/state/{value}")
    public Map<String, Object> state(@PathVariable String value) {
        return Map.of("online", stub.setOnline("online".equalsIgnoreCase(value)));
    }

    @PostMapping("/rebirth/{edge}")
    public Map<String, Object> rebirth(@PathVariable String edge) {
        stub.rebirth(edge);
        return Map.of("sent", "NCMD Rebirth", "edge", edge);
    }

    /** B02: data/ack 켜기·끄기(F16 차단, N-1 흉내)와 backfill.maxKBps (음수 = 항목 없음, 0 = 허가 안 함). */
    @PostMapping("/data-ack")
    public Map<String, Object> dataAck(@RequestParam boolean on, @RequestParam(required = false) Integer backfillKbps) {
        return stub.setDataAck(on, backfillKbps);
    }

    @PostMapping("/auto-rebirth")
    public Map<String, Object> autoRebirth(@RequestParam boolean on) {
        stub.setAutoRebirth(on);
        return Map.of("autoRebirth", on);
    }

    /** 명령 시험 서명기: 개발 키로 서명해 iiot/v1/{G}/{E}/cmd/req로 발행한다. */
    @PostMapping("/cmd")
    public CommandSigner.Signed cmd(@RequestBody CommandSigner.Request r) throws Exception {
        CommandSigner.Request full = new CommandSigner.Request(r.commandId(), r.site() == null ? site : r.site(),
                r.edgeNodeId() == null ? "WELD-EDGE-012" : r.edgeNodeId(), r.deviceId() == null ? "PLC-03" : r.deviceId(),
                r.commandCode() == null ? 1201 : r.commandCode(), r.tag(), r.value(), r.ttlMs(), r.precondition(), r.mutate());
        CommandSigner.Signed s = CommandSigner.sign(full, Path.of(cmdKey), System.currentTimeMillis());
        // wrongEdge 변조는 토픽은 그대로 두고 봉투의 대상만 바꾼다 (엣지의 E_TARGET 검사 시험)
        stub.publishCommand(full.edgeNodeId(), s.jws());
        return s;
    }

    /** 이미 만든 JWS를 그대로 다시 발행한다 (같은 commandId 재전송 → E_DUP 시험). */
    @PostMapping(value = "/cmd/raw/{edge}", consumes = MediaType.TEXT_PLAIN_VALUE)
    public Map<String, Object> raw(@PathVariable String edge, @RequestBody String jws) {
        stub.publishCommand(edge, jws.trim());
        return Map.of("published", true);
    }

    @PostMapping("/shadow/{edge}")
    public Map<String, Object> shadow(@PathVariable String edge, @RequestBody String json) {
        stub.publishShadowDesired(edge, json.getBytes(StandardCharsets.UTF_8));
        return Map.of("published", "shadow/desired", "edge", edge);
    }

    @PostMapping("/reset")
    public Map<String, Object> reset() {
        stub.reset();
        return Map.of("reset", true);
    }

    @GetMapping("/stats")
    public Map<String, Object> stats() {
        return stub.stats();
    }

    @GetMapping("/messages")
    public List<Map<String, Object>> messages(@RequestParam(defaultValue = "50") int limit) {
        return stub.recent(limit);
    }

    @GetMapping("/acks")
    public List<Map<String, Object>> acks() {
        return stub.acks();
    }

    @GetMapping("/shadow")
    public Map<String, String> shadowReported() {
        return stub.shadowReported();
    }

    @GetMapping(value = "/received", produces = MediaType.TEXT_PLAIN_VALUE)
    public String received() {
        return stub.receivedLines();
    }
}
