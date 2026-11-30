package com.myiot.kafkaconsole.catalog;

import com.myiot.kafkaconsole.common.AuditLog;
import com.myiot.kafkaconsole.config.CatalogHolder;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.*;

/** K3 토픽 카탈로그, K5 계정·ACL (admin). */
@RestController
public class CatalogController {
    private final CatalogService service;
    private final CatalogHolder holder;
    private final AuditLog audit;

    public CatalogController(CatalogService service, CatalogHolder holder, AuditLog audit) {
        this.service = service;
        this.holder = holder;
        this.audit = audit;
    }

    public record ApplyRequest(List<String> topics, Boolean confirmPartitionIncrease) {}

    public record PartitionRequest(String topic, int partitions, Boolean confirm) {}

    public record AclApplyRequest(Boolean removeExtra) {}

    @GetMapping("/api/catalog/diff")
    public Map<String, Object> diff() throws Exception {
        return service.topicDiffView();
    }

    @PostMapping("/api/catalog/apply")
    public Map<String, Object> apply(@RequestBody(required = false) ApplyRequest body) throws Exception {
        return service.applyTopics(body == null ? null : body.topics(), body != null && Boolean.TRUE.equals(body.confirmPartitionIncrease()));
    }

    /** 파티션 증가의 영향 미리 보기. */
    @GetMapping("/api/catalog/partitions/impact")
    public Map<String, Object> impact(@RequestParam String topic, @RequestParam int partitions) throws Exception {
        return service.partitionImpact(topic, partitions);
    }

    /** 파티션 증가 요청. confirm=true 가 없으면 409. */
    @PostMapping("/api/catalog/partitions")
    public Map<String, Object> partitions(@RequestBody PartitionRequest body) throws Exception {
        return service.increasePartitions(body.topic(), body.partitions(), Boolean.TRUE.equals(body.confirm()));
    }

    @GetMapping("/api/catalog/history")
    public List<Map<String, Object>> history(@RequestParam(defaultValue = "100") int limit) {
        return service.history(limit);
    }

    /** 카탈로그 파일을 다시 읽는다. */
    @PostMapping("/api/catalog/reload")
    public Map<String, Object> reload() throws Exception {
        holder.reload();
        audit.ok("CATALOG_RELOAD", holder.source(), Map.of("overlays", holder.overlays()));
        return Map.of("source", holder.source(), "overlays", holder.overlays(), "loadedAt", holder.loadedAt());
    }

    @GetMapping("/api/acls")
    public Map<String, Object> acls() throws Exception {
        return service.aclView();
    }

    @GetMapping("/api/acls/diff")
    public Object aclDiff() throws Exception {
        return service.aclDiff();
    }

    @PostMapping("/api/acls/apply")
    public Map<String, Object> aclApply(@RequestBody(required = false) AclApplyRequest body) throws Exception {
        return service.applyAcls(body != null && Boolean.TRUE.equals(body.removeExtra()));
    }
}
