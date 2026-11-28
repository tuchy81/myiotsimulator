package com.myiot.hub.asset;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/assets")
public class AssetController {
    private final AssetService svc;

    public AssetController(AssetService svc) {
        this.svc = svc;
    }

    public record AssetReq(String assetId, String displayName, String site, String area, String line, String slug) {}

    public record MetricReq(String metricId, String unsName, String dataType, String unit, String kind) {}

    public record BindingReq(String edgeNodeId, String deviceId, String sourceMetric, String assetId, String metricId,
                             Double scale, Double offset, Instant validFrom, Instant validTo) {}

    public record TransferReq(String fromEdge, String toEdge, String deviceId) {}

    @GetMapping
    public List<Map<String, Object>> assets(@RequestParam(required = false) String site) { return svc.assets(site); }

    @GetMapping("/{id}")
    public Map<String, Object> asset(@PathVariable String id) { return svc.asset(id); }

    @PostMapping
    @PreAuthorize("hasRole('OPERATOR')")
    public Map<String, Object> create(@RequestBody AssetReq r) {
        return svc.createAsset(r.assetId(), r.displayName(), r.site(), r.area(), r.line(), r.slug());
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasRole('OPERATOR')")
    public Map<String, Object> update(@PathVariable String id, @RequestBody AssetReq r) {
        return svc.updateAsset(id, r.displayName(), r.site(), r.area(), r.line(), r.slug());
    }

    @GetMapping("/metrics")
    public List<Map<String, Object>> metrics() { return svc.metrics(); }

    @PostMapping("/metrics")
    @PreAuthorize("hasRole('OPERATOR')")
    public Map<String, Object> upsertMetric(@RequestBody MetricReq r) {
        return svc.upsertMetric(r.metricId(), r.unsName(), r.dataType(), r.unit(), r.kind());
    }

    @GetMapping("/bindings")
    public List<Map<String, Object>> bindings(@RequestParam(required = false) String edge, @RequestParam(required = false) String assetId) {
        return svc.bindings(edge, assetId);
    }

    @PostMapping("/bindings")
    @PreAuthorize("hasRole('OPERATOR')")
    public Map<String, Object> createBinding(@RequestBody BindingReq r) {
        return svc.createBinding(r.edgeNodeId(), r.deviceId(), r.sourceMetric(), r.assetId(), r.metricId(), r.scale(), r.offset(), r.validFrom(), r.validTo());
    }

    @PostMapping("/bindings/{id}/close")
    @PreAuthorize("hasRole('OPERATOR')")
    public Map<String, Object> close(@PathVariable long id) { return svc.closeBinding(id, null); }

    @PostMapping("/bindings/transfer")
    @PreAuthorize("hasRole('OPERATOR')")
    public Map<String, Object> transfer(@RequestBody TransferReq r) { return svc.transferEdge(r.fromEdge(), r.toEdge(), r.deviceId()); }
}
