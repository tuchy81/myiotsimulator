package com.myiot.hub.stub;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** stub 조회 API. AAS 쪽은 AAS Part 2 REST의 모양만 흉내 낸다 (id는 base64url 대신 원문을 쓴다). */
@RestController
public class ApiController {
    private final IngestStub ingest;
    private final ConsumeStub consume;
    private final Bindings bindings;

    public ApiController(IngestStub ingest, ConsumeStub consume, Bindings bindings) {
        this.ingest = ingest;
        this.consume = consume;
        this.bindings = bindings;
    }

    @GetMapping("/api/overview")
    public Map<String, Object> overview() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("bindings", bindings.size());
        m.put("rawConsumed", ingest.raw.get());
        m.put("stdProduced", ingest.std.get());
        m.put("unmappedProduced", ingest.unmapped.get());
        m.put("dlqProduced", ingest.dlq.get());
        m.put("stdConsumed", consume.consumed.get());
        return m;
    }

    /** C14 자리: 자산 키별 최신 StdRecord. */
    @GetMapping("/api/std/latest")
    public Object latest() { return consume.latest.values(); }

    /** C17 자리: UNS 경로 → 현재값. */
    @GetMapping("/api/uns")
    public Object uns() { return consume.uns; }

    /** C19 자리: Shell 목록. */
    @GetMapping("/api/aas/shells")
    public Object shells() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (String id : consume.aas.keySet()) {
            out.add(Map.of("modelType", "AssetAdministrationShell", "id", id,
                    "submodels", List.of(Map.of("idShort", ConsumeStub.SUBMODEL, "id", id + ":" + ConsumeStub.SUBMODEL))));
        }
        return Map.of("result", out);
    }

    @GetMapping("/api/aas/shells/{shellId}/submodels/" + ConsumeStub.SUBMODEL)
    public ResponseEntity<Object> submodel(@PathVariable String shellId) {
        Map<String, Map<String, Object>> props = consume.aas.get(shellId);
        if (props == null) return ResponseEntity.notFound().build();
        return ResponseEntity.ok(Map.of("modelType", "Submodel", "idShort", ConsumeStub.SUBMODEL,
                "id", shellId + ":" + ConsumeStub.SUBMODEL, "submodelElements", props.values()));
    }
}
