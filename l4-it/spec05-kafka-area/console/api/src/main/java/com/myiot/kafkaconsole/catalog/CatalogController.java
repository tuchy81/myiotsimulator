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
    private final com.myiot.kafkaconsole.site.SiteService sites;
    private final com.myiot.kafkaconsole.ops.ConfirmTokens tokens;
    private final com.myiot.kafkaconsole.monitor.ClusterService cluster;

    public CatalogController(CatalogService service, CatalogHolder holder, AuditLog audit, com.myiot.kafkaconsole.site.SiteService sites,
                             com.myiot.kafkaconsole.ops.ConfirmTokens tokens, com.myiot.kafkaconsole.monitor.ClusterService cluster) {
        this.service = service;
        this.holder = holder;
        this.audit = audit;
        this.sites = sites;
        this.tokens = tokens;
        this.cluster = cluster;
    }

    public record AcceptRequest(String topic, String reason) {}

    public record DeleteRequest(String reason, String approver, String confirmToken) {}

    /** 실제 파티션 수가 원본보다 많을 때 원본을 실제에 맞춘다 (사유 필수. 스펙 05 §5.1). */
    @PostMapping("/api/catalog/partitions/accept")
    public Map<String, Object> accept(@RequestBody AcceptRequest body) throws Exception {
        return service.acceptPartitions(body.topic(), body.reason());
    }

    /** 카탈로그 밖 토픽 삭제 (reason, 승인자). 처음에는 409 CONFIRM_REQUIRED 로 영향과 confirmToken 을 돌려준다. */
    @DeleteMapping("/api/topics/{name}")
    public Map<String, Object> deleteTopic(@PathVariable String name, @RequestBody(required = false) DeleteRequest body,
                                           @RequestParam(required = false) String reason, @RequestParam(required = false) String approver,
                                           @RequestParam(required = false) String confirmToken) throws Exception {
        return service.deleteExtraTopic(name, body != null && body.reason() != null ? body.reason() : reason,
                body != null && body.approver() != null ? body.approver() : approver,
                body != null && body.confirmToken() != null ? body.confirmToken() : confirmToken, tokens, cluster);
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
        sites.syncFromSource();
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
