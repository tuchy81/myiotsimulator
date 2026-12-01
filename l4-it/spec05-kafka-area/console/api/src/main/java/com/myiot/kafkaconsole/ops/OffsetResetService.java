package com.myiot.kafkaconsole.ops;

import com.myiot.kafkaarea.catalog.ClusterInspector;
import com.myiot.kafkaconsole.common.ApiException;
import com.myiot.kafkaconsole.common.AuditLog;
import com.myiot.kafkaconsole.config.KafkaClients;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.ConsumerGroupDescription;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.springframework.stereotype.Service;

/**
 * 컨슈머 그룹 오프셋 재설정 (스펙 05 §6.6, admin). 멤버가 0명인 그룹만, bridge-* 그룹은 대상이 아니다.
 * 조회와 영향 계산은 읽기 전용 계정으로 하고, 실제 변경은 관리자 인증서를 그 동안만 열어서 한다
 * (kafka-console·kafka-console-maint 의 ACL 로는 그룹 오프셋을 바꿀 수 없다).
 */
@Service
public class OffsetResetService {
    private static final int TIMEOUT_S = 10;

    /** toTimestamp(epoch ms) 또는 toOffset 중 하나. toOffset 은 topic 과 partition 을 함께 지정해야 한다. */
    public record Request(String topic, Integer partition, Long toTimestamp, Long toOffset, String reason, String confirmToken) {}

    private final KafkaClients clients;
    private final ConfirmTokens tokens;
    private final AuditLog audit;

    public OffsetResetService(KafkaClients clients, ConfirmTokens tokens, AuditLog audit) {
        this.clients = clients;
        this.tokens = tokens;
        this.audit = audit;
    }

    private static String opKey(String groupId, Request r) {
        return "OFFSET_RESET|" + groupId + "|" + r.topic() + "|" + r.partition() + "|" + r.toTimestamp() + "|" + r.toOffset();
    }

    /** 미리 보기: 파티션별 현재 위치와 옮길 위치, 다시 읽을 건수 또는 건너뛸 건수(유실). 확인 토큰을 함께 준다. */
    public Map<String, Object> preview(String groupId, Request req) throws Exception {
        Map<String, Object> out = compute(groupId, req);
        out.put("confirmToken", tokens.issue(opKey(groupId, req)));
        return out;
    }

    private Map<String, Object> compute(String groupId, Request req) throws Exception {
        if (req == null) throw ApiException.badRequest("TARGET_REQUIRED", "옮길 시각(toTimestamp) 또는 오프셋(toOffset)을 지정하세요");
        // 이름만으로 알 수 있는 거부는 클러스터를 보기 전에 한다
        refuse(groupId, OffsetResetRules.problemCode(groupId, 0), 0, req);
        if ((req.toTimestamp() == null) == (req.toOffset() == null)) {
            throw ApiException.badRequest("TARGET_REQUIRED", "옮길 시각(toTimestamp)과 오프셋(toOffset) 중 하나만 지정하세요");
        }
        if (req.toOffset() != null && (req.topic() == null || req.partition() == null)) {
            throw ApiException.badRequest("PARTITION_REQUIRED", "오프셋으로 옮기려면 토픽과 파티션을 지정하세요");
        }
        if (req.toOffset() != null && req.toOffset() < 0) throw ApiException.badRequest("OFFSET_INVALID", "offset 은 0 이상이어야 합니다");
        Admin admin = clients.admin();
        ConsumerGroupDescription d = admin.describeConsumerGroups(List.of(groupId)).all().get(TIMEOUT_S, TimeUnit.SECONDS).get(groupId);
        int members = d.members().size();
        refuse(groupId, OffsetResetRules.problemCode(groupId, members), members, req);
        Map<TopicPartition, OffsetAndMetadata> committed = admin.listConsumerGroupOffsets(groupId).partitionsToOffsetAndMetadata().get(TIMEOUT_S, TimeUnit.SECONDS);
        List<TopicPartition> tps = committed.entrySet().stream().filter(e -> e.getValue() != null).map(Map.Entry::getKey)
                .filter(tp -> req.topic() == null || req.topic().isBlank() || tp.topic().equals(req.topic()))
                .filter(tp -> req.partition() == null || tp.partition() == req.partition())
                .sorted(Comparator.comparing(TopicPartition::topic).thenComparingInt(TopicPartition::partition)).toList();
        if (committed.isEmpty()) throw ApiException.notFound("컨슈머 그룹 " + groupId + " (커밋한 오프셋이 없습니다)");
        if (tps.isEmpty()) throw ApiException.badRequest("NO_PARTITIONS", "그 토픽·파티션에 이 그룹이 커밋한 오프셋이 없습니다");
        Map<TopicPartition, OffsetSpec> eReq = new HashMap<>(), lReq = new HashMap<>(), tReq = new HashMap<>();
        for (TopicPartition tp : tps) {
            eReq.put(tp, OffsetSpec.earliest());
            lReq.put(tp, OffsetSpec.latest());
            if (req.toTimestamp() != null) tReq.put(tp, OffsetSpec.forTimestamp(req.toTimestamp()));
        }
        var begin = admin.listOffsets(eReq).all().get(TIMEOUT_S, TimeUnit.SECONDS);
        var end = admin.listOffsets(lReq).all().get(TIMEOUT_S, TimeUnit.SECONDS);
        var at = tReq.isEmpty() ? null : admin.listOffsets(tReq).all().get(TIMEOUT_S, TimeUnit.SECONDS);
        List<Map<String, Object>> parts = new ArrayList<>();
        long reread = 0, skipped = 0;
        for (TopicPartition tp : tps) {
            long e = end.get(tp).offset();
            // 그 시각 이후의 레코드가 없으면 끝으로 간다
            long requested = req.toOffset() != null ? req.toOffset() : at.get(tp).offset() < 0 ? e : at.get(tp).offset();
            OffsetResetRules.Plan p = OffsetResetRules.plan(committed.get(tp).offset(), begin.get(tp).offset(), e, requested);
            reread += p.reread();
            skipped += p.skipped();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("topic", tp.topic());
            m.put("partition", tp.partition());
            m.put("committed", p.committed());
            m.put("beginOffset", p.begin());
            m.put("endOffset", p.end());
            m.put("target", p.target());
            m.put("reread", p.reread());
            m.put("skipped", p.skipped());
            parts.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("groupId", groupId);
        out.put("state", String.valueOf(d.state()));
        out.put("members", members);
        out.put("toTimestamp", req.toTimestamp());
        out.put("toOffset", req.toOffset());
        out.put("partitions", parts);
        out.put("rereadTotal", reread);
        out.put("skippedTotal", skipped);
        // 건너뛰는 건수는 유실로 표시한다 (MUST)
        out.put("lossTotal", skipped);
        List<String> impact = new ArrayList<>();
        if (reread > 0) impact.add("다시 읽게 될 레코드 " + reread + "건. 적재가 upsert 여서 중복은 남지 않지만 처리량이 한동안 늘어납니다.");
        if (skipped > 0) impact.add("건너뛰는 레코드 " + skipped + "건 — 유실입니다. 이 레코드는 이 그룹에서 처리되지 않습니다.");
        if (reread == 0 && skipped == 0) impact.add("위치가 바뀌지 않습니다.");
        out.put("impact", impact);
        return out;
    }

    private void refuse(String groupId, String code, int members, Request req) {
        if (code == null) return;
        String msg = OffsetResetRules.problemMessage(code, groupId, members);
        audit.denied("OFFSET_RESET", groupId, req == null ? null : req.reason(), Map.of("code", code, "members", members));
        throw ApiException.conflict(code, msg);
    }

    /** 실행. 사유와 미리 보기에서 받은 확인 토큰이 있어야 한다. 실행 직전에 조건을 다시 확인한다. */
    @SuppressWarnings("unchecked")
    public Map<String, Object> reset(String groupId, Request req) throws Exception {
        ConfirmTokens.requireReason(req == null ? null : req.reason());
        Map<String, Object> plan = compute(groupId, req);
        if (req.confirmToken() == null || req.confirmToken().isBlank()) {
            throw new ConfirmRequiredException("영향 범위를 확인한 뒤 confirmToken 을 붙여 다시 요청하세요 (미리 보기: /offsets/preview)", plan, tokens.issue(opKey(groupId, req)));
        }
        tokens.consume(req.confirmToken(), opKey(groupId, req));
        Map<TopicPartition, OffsetAndMetadata> target = new HashMap<>();
        List<Map<String, Object>> changes = new ArrayList<>();
        for (Map<String, Object> p : (List<Map<String, Object>>) plan.get("partitions")) {
            target.put(new TopicPartition((String) p.get("topic"), (Integer) p.get("partition")), new OffsetAndMetadata((Long) p.get("target")));
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("topic", p.get("topic"));
            c.put("partition", p.get("partition"));
            c.put("before", p.get("committed"));
            c.put("after", p.get("target"));
            changes.add(c);
        }
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("toTimestamp", req.toTimestamp());
        detail.put("toOffset", req.toOffset());
        detail.put("rereadTotal", plan.get("rereadTotal"));
        detail.put("skippedTotal", plan.get("skippedTotal"));
        detail.put("lossTotal", plan.get("lossTotal"));
        detail.put("changes", changes);
        try {
            clients.withSuperuser("OFFSET_RESET", groupId, req.reason(), su -> {
                su.alterConsumerGroupOffsets(groupId, target).all().get(TIMEOUT_S * 2, TimeUnit.SECONDS);
                return null;
            });
        } catch (Exception e) {
            detail.put("error", ClusterInspector.rootMessage(e));
            audit.failed("OFFSET_RESET", groupId, req.reason(), detail);
            throw e;
        }
        audit.ok("OFFSET_RESET", groupId, req.reason(), detail);
        plan.put("applied", true);
        plan.put("changes", changes);
        return plan;
    }
}
