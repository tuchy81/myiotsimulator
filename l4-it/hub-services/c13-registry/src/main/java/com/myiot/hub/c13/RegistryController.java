package com.myiot.hub.c13;

import com.myiot.hub.common.DevAuthFilter;
import com.myiot.hub.c13.Model.AasBinding;
import com.myiot.hub.c13.Model.AssetNode;
import com.myiot.hub.c13.Model.Change;
import com.myiot.hub.c13.Model.ExportedBinding;
import com.myiot.hub.c13.Model.MetricBinding;
import com.myiot.hub.c13.Model.StdMetric;
import com.myiot.hub.c13.Model.UnsPolicy;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** C13 REST (B09). 조회는 viewer, 변경은 operator 이상 (개발용 인증, DevAuthFilter). */
@RestController
@RequestMapping("/api")
public class RegistryController {
    private final RegistryService svc;

    public RegistryController(RegistryService svc) {
        this.svc = svc;
    }

    private static String actor(HttpServletRequest r) {
        return DevAuthFilter.actor(r);
    }

    // asset_node
    @GetMapping("/assets") public List<AssetNode> assets() { return svc.store().assets(); }
    @GetMapping("/assets/{id}") public AssetNode asset(@PathVariable String id) {
        AssetNode a = svc.store().asset(id);
        if (a == null) throw RegistryException.notFound(id);
        return a;
    }
    @PostMapping("/assets") public AssetNode addAsset(@RequestBody AssetNode a, HttpServletRequest r) { return svc.saveAsset(a, actor(r)); }
    @PutMapping("/assets/{id}") public AssetNode putAsset(@PathVariable String id, @RequestBody AssetNode a, HttpServletRequest r) {
        return svc.saveAsset(new AssetNode(id, a.parentId(), a.level(), a.name(), a.segment()), actor(r));
    }
    @DeleteMapping("/assets/{id}") public ResponseEntity<Void> delAsset(@PathVariable String id, HttpServletRequest r) {
        svc.deleteAsset(id, actor(r));
        return ResponseEntity.noContent().build();
    }

    // std_metric
    @GetMapping("/metrics") public List<StdMetric> metrics() { return svc.store().metrics(); }
    @PostMapping("/metrics") public StdMetric addMetric(@RequestBody StdMetric m, HttpServletRequest r) { return svc.saveMetric(m, actor(r)); }
    @PutMapping("/metrics/{id}") public StdMetric putMetric(@PathVariable String id, @RequestBody StdMetric m, HttpServletRequest r) {
        return svc.saveMetric(new StdMetric(id, m.name(), m.unit(), m.dataType(), m.segment(), m.description()), actor(r));
    }
    @DeleteMapping("/metrics/{id}") public ResponseEntity<Void> delMetric(@PathVariable String id, HttpServletRequest r) {
        svc.deleteMetric(id, actor(r));
        return ResponseEntity.noContent().build();
    }

    // metric_binding
    @GetMapping("/bindings") public List<MetricBinding> bindings(@RequestParam(required = false) String site,
                                                                 @RequestParam(required = false) String assetId) {
        return svc.store().bindings().stream().filter(b -> site == null || site.equals(b.site()))
                .filter(b -> assetId == null || assetId.equals(b.assetId())).toList();
    }
    /** C09·C16·C18 캐시용: UNS 경로·AAS 참조·표준 단위까지 풀어 쓴 목록. */
    @GetMapping("/bindings/export") public List<ExportedBinding> export() { return svc.export(); }
    @GetMapping("/bindings/{id}") public MetricBinding binding(@PathVariable long id) {
        MetricBinding b = svc.store().binding(id);
        if (b == null) throw RegistryException.notFound("binding " + id);
        return b;
    }
    @PostMapping("/bindings") public MetricBinding addBinding(@RequestBody MetricBinding b, HttpServletRequest r) {
        return svc.saveBinding(new MetricBinding(null, b.site(), b.edgeNodeId(), b.deviceId(), b.sourceMetric(), b.assetId(), b.metricId(),
                b.unit(), b.validFrom(), b.validTo()), actor(r));
    }
    @PutMapping("/bindings/{id}") public MetricBinding putBinding(@PathVariable long id, @RequestBody MetricBinding b, HttpServletRequest r) {
        return svc.saveBinding(new MetricBinding(id, b.site(), b.edgeNodeId(), b.deviceId(), b.sourceMetric(), b.assetId(), b.metricId(),
                b.unit(), b.validFrom(), b.validTo()), actor(r));
    }
    /** 유효기간 닫기 (지우지 않는다). */
    @PostMapping("/bindings/{id}/close") public MetricBinding close(@PathVariable long id, @RequestParam long validTo, HttpServletRequest r) {
        return svc.closeBinding(id, validTo, actor(r));
    }
    @DeleteMapping("/bindings/{id}") public ResponseEntity<Void> delBinding(@PathVariable long id, HttpServletRequest r) {
        svc.deleteBinding(id, actor(r));
        return ResponseEntity.noContent().build();
    }

    // uns_policy
    @GetMapping("/uns-policies") public List<UnsPolicy> uns() { return svc.store().unsPolicies(); }
    @PutMapping("/uns-policies/{metricId}") public UnsPolicy putUns(@PathVariable String metricId, @RequestBody UnsPolicy p, HttpServletRequest r) {
        return svc.saveUnsPolicy(new UnsPolicy(metricId, p.kind(), p.retain(), p.republishSec(), p.expireSec()), actor(r));
    }
    @DeleteMapping("/uns-policies/{metricId}") public ResponseEntity<Void> delUns(@PathVariable String metricId, HttpServletRequest r) {
        svc.deleteUnsPolicy(metricId, actor(r));
        return ResponseEntity.noContent().build();
    }

    // aas_binding
    @GetMapping("/aas-bindings") public List<AasBinding> aas() { return svc.store().aasBindings(); }
    @PutMapping("/aas-bindings/{assetId}/{metricId}") public AasBinding putAas(@PathVariable String assetId, @PathVariable String metricId,
                                                                               @RequestBody AasBinding b, HttpServletRequest r) {
        return svc.saveAas(new AasBinding(assetId, metricId, b.shellId(), b.submodelIdShort(), b.idShort(), b.semanticId()), actor(r));
    }
    @DeleteMapping("/aas-bindings/{assetId}/{metricId}") public ResponseEntity<Void> delAas(@PathVariable String assetId,
                                                                                            @PathVariable String metricId, HttpServletRequest r) {
        svc.deleteAas(assetId, metricId, actor(r));
        return ResponseEntity.noContent().build();
    }

    // 변경 기록 (iiot.registry.change 와 같은 내용, 감사·디버깅)
    @GetMapping("/changes") public List<Change> changes(@RequestParam(defaultValue = "0") long after, @RequestParam(defaultValue = "100") int limit) {
        return svc.store().changesSince(after, Math.min(limit, 1000));
    }

    @ExceptionHandler(RegistryException.class)
    public ResponseEntity<Map<String, Object>> error(RegistryException e) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("message", e.getMessage());
        m.put("errors", e.errors);
        return ResponseEntity.status(e.status).body(m);
    }
}
