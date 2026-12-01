package com.myiot.kafkaconsole.catalog;

import com.myiot.kafkaarea.catalog.AclCatalog;
import com.myiot.kafkaarea.catalog.AclDiff;
import com.myiot.kafkaarea.catalog.AclRule;
import com.myiot.kafkaarea.catalog.ActualTopic;
import com.myiot.kafkaarea.catalog.CatalogDiff;
import com.myiot.kafkaarea.catalog.CatalogRules;
import com.myiot.kafkaarea.catalog.ClusterInspector;
import com.myiot.kafkaarea.catalog.TopicSpec;
import com.myiot.kafkaconsole.common.ApiException;
import com.myiot.kafkaconsole.common.AuditLog;
import com.myiot.kafkaconsole.config.CatalogHolder;
import com.myiot.kafkaconsole.config.KafkaClients;
import com.myiot.kafkaconsole.site.SiteRepository;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** 토픽 카탈로그·ACL 의 차이 계산과 적용 (K3, K5). 토픽은 손으로 만들지 않고 여기서만 만든다. */
@Service
public class CatalogService {
    private final CatalogHolder catalog;
    private final KafkaClients clients;
    private final SiteRepository sites;
    private final AuditLog audit;
    private final JdbcTemplate jdbc;

    public CatalogService(CatalogHolder catalog, KafkaClients clients, SiteRepository sites, AuditLog audit, JdbcTemplate jdbc) {
        this.catalog = catalog;
        this.clients = clients;
        this.sites = sites;
        this.audit = audit;
        this.jdbc = jdbc;
    }

    // ---------- 토픽 ----------

    public List<TopicSpec> expectedTopics() {
        return catalog.topics().expand(sites.allCodes(), catalog.area().rf());
    }

    public List<CatalogDiff.Drift> topicDiff() throws Exception {
        return topicDiff(clients.inspector());
    }

    public List<CatalogDiff.Drift> topicDiff(ClusterInspector insp) throws Exception {
        return CatalogDiff.topics(expectedTopics(), insp.actualTopics());
    }

    public Map<String, Object> topicDiffView() throws Exception {
        List<TopicSpec> exp = expectedTopics();
        List<ActualTopic> act = clients.inspector().actualTopics();
        List<CatalogDiff.Drift> drift = CatalogDiff.topics(exp, act);
        Map<String, ActualTopic> by = act.stream().collect(Collectors.toMap(ActualTopic::name, a -> a));
        List<Map<String, Object>> rows = new ArrayList<>();
        for (TopicSpec s : exp) {
            Map<String, Object> m = new LinkedHashMap<>();
            ActualTopic a = by.get(s.name());
            m.put("name", s.name());
            m.put("expectedPartitions", s.partitions());
            m.put("expectedRf", s.replicationFactor());
            m.put("expectedConfigs", s.configs());
            m.put("present", a != null);
            m.put("partitions", a == null ? null : a.partitions());
            m.put("rf", a == null ? null : a.replicationFactor());
            Map<String, String> cfg = new TreeMap<>();
            if (a != null) s.configs().keySet().forEach(k -> cfg.put(k, a.configs().get(k)));
            m.put("configs", cfg);
            m.put("drift", drift.stream().filter(d -> d.topic().equals(s.name())).toList());
            rows.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("contractVer", catalog.topics().contractVer());
        out.put("source", catalog.source());
        out.put("sites", sites.allCodes());
        out.put("replicationFactor", catalog.area().rf());
        out.put("driftCount", drift.size());
        out.put("drift", drift);
        out.put("topics", rows);
        return out;
    }

    /**
     * 차이 적용. topics 가 null 이면 전부. 파티션 증가는 confirmPartitionIncrease 가 true 일 때만 한다
     * (늘리면 key 가 다른 파티션으로 재분배되고 되돌릴 수 없다. 스펙 05 §4).
     */
    public Map<String, Object> applyTopics(Collection<String> topics, boolean confirmPartitionIncrease) throws Exception {
        // 관리자 권한이 필요한 동작이다 (토픽 생성·설정 변경). 그 동안만 관리자 인증서를 연다 (스펙 05 §5.2)
        return clients.withSuperuser("CATALOG_APPLY", "topics", "토픽 카탈로그 차이 적용",
                su -> applyTopics(new ClusterInspector(su), topics, confirmPartitionIncrease));
    }

    /** 이미 연 관리자 접속으로 적용한다 (초기 설정 마법사가 토픽과 ACL 을 한 번에 적용할 때). */
    public Map<String, Object> applyTopics(ClusterInspector insp, Collection<String> topics, boolean confirmPartitionIncrease) throws Exception {
        Map<String, TopicSpec> exp = expectedTopics().stream().collect(Collectors.toMap(TopicSpec::name, s -> s));
        List<CatalogDiff.Drift> drift = CatalogDiff.topics(exp.values(), insp.actualTopics());
        List<Map<String, Object>> results = new ArrayList<>();
        int applied = 0, failed = 0, skipped = 0;
        for (CatalogDiff.Drift d : drift) {
            if (topics != null && !topics.contains(d.topic())) continue;
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("topic", d.topic());
            r.put("kind", d.kind());
            r.put("key", d.key());
            r.put("before", d.actual());      // 변경 전후 값 (스펙 05 §5.1 MUST)
            r.put("after", d.applicable() ? d.expected() : d.actual());
            try {
                if (!d.applicable()) {
                    r.put("status", "SKIPPED");
                    r.put("detail", switch (d.kind()) {
                        case EXTRA -> "카탈로그 밖 토픽은 자동으로 지우지 않습니다. 승인을 받아 '카탈로그 밖 토픽 삭제'로 지우세요";
                        case PARTITION_EXCEEDS -> "파티션은 줄일 수 없습니다. '원본을 실제에 맞추기'로 카탈로그의 파티션 수를 고치세요 (사유 필요)";
                        case RF_DIFF -> "복제 계수 변경은 파티션 재할당이 필요해 자동으로 적용하지 않습니다";
                        default -> "자동 적용 대상이 아닙니다";
                    });
                    skipped++;
                } else if (d.needsConfirm() && !confirmPartitionIncrease) {
                    r.put("status", "NEEDS_CONFIRM");
                    r.put("detail", "파티션을 늘리면 같은 key 의 레코드가 다른 파티션으로 갈 수 있고 줄일 수 없습니다. 확인 후 다시 적용하세요");
                    skipped++;
                } else {
                    switch (d.kind()) {
                        case MISSING -> insp.createTopic(exp.get(d.topic()));
                        case CONFIG_DIFF -> insp.setConfig(d.topic(), d.key(), d.expected());
                        case PARTITION_INCREASE -> insp.increasePartitions(d.topic(), Integer.parseInt(d.expected()));
                        default -> throw new IllegalStateException("unexpected " + d.kind());
                    }
                    r.put("status", "APPLIED");
                    applied++;
                }
            } catch (Exception e) {
                r.put("status", "FAILED");
                r.put("detail", ClusterInspector.rootMessage(e));
                failed++;
            }
            results.add(r);
        }
        String summary = "토픽 적용: 성공 " + applied + ", 건너뜀 " + skipped + ", 실패 " + failed;
        if (failed > 0) audit.failed("CATALOG_APPLY", "topics", results);
        else audit.ok("CATALOG_APPLY", "topics", results);
        audit.history("TOPICS", summary, results);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("applied", applied);
        out.put("skipped", skipped);
        out.put("failed", failed);
        out.put("results", results);
        // 생성·변경이 메타데이터에 보일 때까지 잠깐 기다린 뒤 남은 차이를 돌려준다
        List<CatalogDiff.Drift> remaining = CatalogDiff.topics(exp.values(), insp.actualTopics());
        for (int i = 0; i < 40 && applied > 0 && remaining.stream().anyMatch(d -> d.applicable() && !d.needsConfirm()); i++) {
            Thread.sleep(250);
            remaining = CatalogDiff.topics(exp.values(), insp.actualTopics());
        }
        out.put("remaining", remaining);
        return out;
    }

    /** 파티션 증가의 영향 (적용 전 화면에 보여준다). */
    public Map<String, Object> partitionImpact(String topic, int target) throws Exception {
        ActualTopic a = clients.inspector().actualTopics().stream().filter(t -> t.name().equals(topic)).findFirst()
                .orElseThrow(() -> ApiException.notFound("토픽 " + topic));
        TopicSpec spec = expectedTopics().stream().filter(s -> s.name().equals(topic)).findFirst().orElse(null);
        if (spec == null) throw ApiException.badRequest("NOT_IN_CATALOG", "카탈로그에 없는 토픽은 콘솔에서 바꿀 수 없습니다: " + topic);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("topic", topic);
        m.put("current", a.partitions());
        m.put("catalog", spec.partitions());
        m.put("target", target);
        m.put("allowed", target > a.partitions());
        List<String> impact = new ArrayList<>();
        if (target <= a.partitions()) {
            impact.add("파티션은 늘릴 수만 있습니다 (현재 " + a.partitions() + ").");
        } else {
            impact.add("key → 파티션 대응이 바뀝니다. 같은 key(" + keyHint(topic) + ")의 새 레코드가 이전과 다른 파티션에 들어가므로, 증가 전후로 key 단위 순서가 보장되지 않습니다.");
            if ("compact".equals(spec.configs().get("cleanup.policy"))) {
                impact.add("compact 토픽입니다. 같은 key 의 옛 레코드가 이전 파티션에 남아 key 당 최신 1건이 한동안 2건으로 보일 수 있습니다.");
            }
            impact.add("파티션 수는 다시 줄일 수 없습니다.");
            impact.add("이 토픽을 읽는 컨슈머 그룹은 리밸런스가 일어납니다.");
            if (target > spec.partitions()) {
                String entry = com.myiot.kafkaarea.catalog.TopicCatalogEditor.entryNameOf(catalog.topics(), topic);
                impact.add("원본을 먼저 고칩니다: catalog/topics.yaml 의 " + entry + " 파티션 " + spec.partitions() + " → " + target + ". 그다음 클러스터에 적용합니다.");
                if (entry != null && entry.contains("{site}")) {
                    impact.add("사이트별 항목이므로 다른 사이트의 같은 토픽도 '파티션 증가 필요'로 나옵니다. 사이트마다 확인 후 적용하세요.");
                }
            }
        }
        m.put("impact", impact);
        return m;
    }

    private static String keyHint(String topic) {
        if (topic.startsWith("iiot.raw.") || topic.startsWith("iiot.device.")) return "edgeNodeId[/deviceId]";
        if (topic.startsWith("iiot.std.")) return "assetId";
        if (topic.startsWith("iiot.cmd.request.")) return "deviceId";
        if (topic.startsWith("iiot.cmd.")) return "commandId";
        return "레코드 key";
    }

    /** 파티션 증가 요청. confirm 이 없으면 영향만 돌려주고 거부한다. */
    public Map<String, Object> increasePartitions(String topic, int target, boolean confirm) throws Exception {
        Map<String, Object> impact = partitionImpact(topic, target);
        if (!Boolean.TRUE.equals(impact.get("allowed"))) {
            throw ApiException.badRequest("PARTITIONS_INVALID", "파티션은 늘릴 수만 있습니다 (현재 " + impact.get("current") + ", 요청 " + target + ")");
        }
        if (!confirm) {
            audit.record(AuditLog.currentUser(), AuditLog.currentRole(), "PARTITION_INCREASE", topic, "DENIED", impact);
            throw ApiException.conflict("CONFIRM_REQUIRED", "파티션 증가는 영향 확인(confirm=true)이 있어야 적용합니다");
        }
        // 원본을 먼저 고친다 (스펙 05 §5.1 MUST). 원본을 못 고치면 클러스터에도 적용하지 않는다
        String entry = com.myiot.kafkaarea.catalog.TopicCatalogEditor.entryNameOf(catalog.topics(), topic);
        int catalogBefore = (Integer) impact.get("catalog");
        if (target > catalogBefore) {
            catalog.setTopicPartitions(entry, target);
            audit.ok("CATALOG_SOURCE_EDIT", "topics.yaml:" + entry, "파티션 증가 요청 " + topic,
                    Map.of("key", "partitions", "before", catalogBefore, "after", target));
        }
        try {
            clients.withSuperuser("PARTITION_INCREASE", topic, "파티션 증가 " + impact.get("current") + " → " + target, su -> {
                new ClusterInspector(su).increasePartitions(topic, target);
                return null;
            });
        } catch (Exception e) {
            audit.failed("PARTITION_INCREASE", topic, Map.of("target", target, "error", ClusterInspector.rootMessage(e)));
            throw e;
        }
        impact.put("before", impact.get("current"));
        impact.put("after", target);
        audit.ok("PARTITION_INCREASE", topic, impact);
        audit.history("PARTITIONS", topic + " 파티션 " + impact.get("current") + " → " + target, impact);
        impact.put("applied", true);
        return impact;
    }

    // ---------- ACL ----------

    public Set<AclRule> expectedAcls() {
        return catalog.acls().render(sites.activeCodes());
    }

    public List<AclDiff.Drift> aclDiff() throws Exception {
        return aclDiff(clients.inspector());
    }

    public List<AclDiff.Drift> aclDiff(ClusterInspector insp) throws Exception {
        return AclDiff.diff(expectedAcls(), insp.actualAcls());
    }

    /** 주체별 권한과 카탈로그와의 차이 (K5). */
    public Map<String, Object> aclView() throws Exception {
        Set<AclRule> exp = expectedAcls();
        Set<AclRule> act = clients.inspector().actualAcls();
        List<AclDiff.Drift> drift = AclDiff.diff(exp, act);
        Map<String, List<Map<String, Object>>> byPrincipal = new TreeMap<>();
        for (AclRule r : exp) {
            byPrincipal.computeIfAbsent(r.principal(), k -> new ArrayList<>()).add(ruleRow(r, act.contains(r) ? "OK" : "MISSING"));
        }
        for (AclRule r : act) {
            if (!exp.contains(r)) byPrincipal.computeIfAbsent(r.principal(), k -> new ArrayList<>()).add(ruleRow(r, "EXTRA"));
        }
        List<Map<String, Object>> principals = new ArrayList<>();
        List<AclCatalog.Principal> resolved = catalog.acls().resolve(sites.activeCodes());
        byPrincipal.forEach((name, rules) -> {
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("name", name);
            AclCatalog.Principal def = resolved.stream().filter(x -> x.name().equals(name)).findFirst().orElse(null);
            p.put("inCatalog", def != null);
            p.put("catalog", def);
            p.put("devOnly", def != null && catalog.productionAcls().resolve(sites.activeCodes()).stream().noneMatch(x -> x.name().equals(name)));
            p.put("missing", rules.stream().filter(r -> "MISSING".equals(r.get("status"))).count());
            p.put("extra", rules.stream().filter(r -> "EXTRA".equals(r.get("status"))).count());
            p.put("rules", rules);
            principals.add(p);
        });
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("source", catalog.source());
        out.put("overlays", catalog.overlays());
        out.put("driftCount", drift.size());
        out.put("drift", drift);
        out.put("principals", principals);
        out.put("productionViolations", CatalogRules.productionViolations(catalog.productionAcls()));
        out.put("effectiveViolations", CatalogRules.productionViolations(catalog.acls()));
        out.put("superUsers", List.of("iiot-kafka-admin"));
        out.put("consolePrincipals", Map.of("readOnly", CatalogRules.CONSOLE_PRINCIPAL, "maintenance", CatalogRules.MAINT_PRINCIPAL));
        out.put("certRotationGuide", "Kafka 주체는 인증서 CN 입니다. 같은 CN 으로 새 인증서를 발급받아 교체하면 ACL 은 그대로 유지됩니다. "
                + "CN 을 바꾸면 카탈로그(acls.yaml)의 주체 이름을 고친 뒤 차이를 적용하세요. 유출된 인증서는 사내 PKI 에서 폐기하고, "
                + "급하면 해당 사이트를 '중지'해 권한을 거둡니다.");
        return out;
    }

    private static Map<String, Object> ruleRow(AclRule r, String status) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("rule", r);
        m.put("status", status);
        return m;
    }

    /** ACL 차이 적용. 없는 것은 만들고, removeExtra 가 true 이면 카탈로그 밖 ACL 을 지운다. */
    public Map<String, Object> applyAcls(boolean removeExtra) throws Exception {
        return clients.withSuperuser("ACL_APPLY", "acls", removeExtra ? "ACL 차이 적용 (원본에 없는 ACL 회수 포함)" : "ACL 차이 적용",
                su -> applyAcls(new ClusterInspector(su), removeExtra));
    }

    public Map<String, Object> applyAcls(ClusterInspector insp, boolean removeExtra) throws Exception {
        Set<AclRule> exp = expectedAcls();
        List<AclDiff.Drift> drift = AclDiff.diff(exp, insp.actualAcls());
        List<AclRule> create = drift.stream().filter(d -> d.kind() == AclDiff.Kind.MISSING).map(AclDiff.Drift::rule).toList();
        List<AclRule> delete = removeExtra ? drift.stream().filter(d -> d.kind() == AclDiff.Kind.EXTRA).map(AclDiff.Drift::rule).toList() : List.of();
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("created", create);
        detail.put("deleted", delete);
        detail.put("before", Map.of("missing", create.size(), "extra", drift.size() - create.size()));
        try {
            insp.createAcls(create);
            insp.deleteAcls(delete);
        } catch (Exception e) {
            detail.put("error", ClusterInspector.rootMessage(e));
            audit.failed("ACL_APPLY", "acls", detail);
            throw e;
        }
        audit.ok("ACL_APPLY", "acls", detail);
        audit.history("ACLS", "ACL 적용: 생성 " + create.size() + ", 삭제 " + delete.size(), detail);
        Map<String, Object> out = new LinkedHashMap<>(detail);
        out.put("createdCount", create.size());
        out.put("deletedCount", delete.size());
        List<AclDiff.Drift> remaining = AclDiff.diff(exp, insp.actualAcls());
        for (int i = 0; i < 40 && remaining.stream().anyMatch(d -> d.kind() == AclDiff.Kind.MISSING || removeExtra); i++) {
            Thread.sleep(250);
            remaining = AclDiff.diff(exp, insp.actualAcls());
        }
        out.put("remaining", remaining);
        return out;
    }

    // ---------- v1.1: 원본을 실제에 맞추기, 카탈로그 밖 토픽 삭제 ----------

    /**
     * 실제 파티션 수가 원본보다 많을 때: 줄일 수 없으므로 원본(topics.yaml)을 실제에 맞춰 고치고 사유를 남긴다 (스펙 05 §5.1).
     * 클러스터는 건드리지 않는다.
     */
    public Map<String, Object> acceptPartitions(String topic, String reason) throws Exception {
        com.myiot.kafkaconsole.ops.ConfirmTokens.requireReason(reason);
        CatalogDiff.Drift d = topicDiff().stream().filter(x -> x.topic().equals(topic) && x.kind() == CatalogDiff.Kind.PARTITION_EXCEEDS)
                .findFirst().orElseThrow(() -> ApiException.conflict("NO_PARTITION_EXCESS", "이 토픽의 파티션 수는 원본보다 많지 않습니다: " + topic));
        String entry = com.myiot.kafkaarea.catalog.TopicCatalogEditor.entryNameOf(catalog.topics(), topic);
        int actual = Integer.parseInt(d.actual());
        int before = catalog.setTopicPartitions(entry, actual);
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("file", "topics.yaml");
        detail.put("entry", entry);
        detail.put("key", "partitions");
        detail.put("before", before);
        detail.put("after", actual);
        audit.ok("CATALOG_SOURCE_EDIT", "topics.yaml:" + entry, reason, detail);
        audit.history("PARTITIONS", "원본을 실제에 맞춤: " + entry + " 파티션 " + before + " → " + actual + " (사유: " + reason + ")", detail);
        detail.put("remaining", topicDiff());
        return detail;
    }

    /** 카탈로그 밖 토픽 삭제의 조건 (스펙 05 §6.6): 카탈로그에 없는 토픽만, 승인자는 요청자와 다른 사람. 문제가 없으면 null. */
    public static String extraTopicDeleteProblem(String topic, boolean inCatalog, boolean exists, String requester, String approver) {
        if (topic == null || topic.isBlank()) return "토픽을 지정하세요";
        if (topic.startsWith("__")) return "Kafka 내부 토픽은 지울 수 없습니다: " + topic;
        if (inCatalog) return "카탈로그에 있는 토픽은 지울 수 없습니다 (사이트 토픽은 사이트 폐기로 지웁니다): " + topic;
        if (!exists) return "그런 토픽이 없습니다: " + topic;
        if (approver == null || approver.isBlank()) return "승인자를 지정하세요 (카탈로그 밖 토픽은 승인 후에만 지웁니다)";
        if (approver.trim().equalsIgnoreCase(requester)) return "승인자는 요청자와 다른 사람이어야 합니다";
        return null;
    }

    /** 카탈로그 밖 토픽 삭제 (admin, 사유·승인자 필수, 영향 확인 후). 자동으로는 지우지 않는다. */
    public Map<String, Object> deleteExtraTopic(String topic, String reason, String approver, String confirmToken,
                                                com.myiot.kafkaconsole.ops.ConfirmTokens tokens,
                                                com.myiot.kafkaconsole.monitor.ClusterService cluster) throws Exception {
        com.myiot.kafkaconsole.ops.ConfirmTokens.requireReason(reason);
        List<ActualTopic> actual = clients.inspector().actualTopics();
        ActualTopic a = actual.stream().filter(t -> t.name().equals(topic)).findFirst().orElse(null);
        boolean inCatalog = expectedTopics().stream().anyMatch(t -> t.name().equals(topic))
                || com.myiot.kafkaarea.catalog.TopicCatalogEditor.entryNameOf(catalog.topics(), topic) != null && sites.allCodes().contains(
                        com.myiot.contracts.KafkaTopics.siteOf(topic));
        String problem = extraTopicDeleteProblem(topic, inCatalog, a != null, AuditLog.currentUser(), approver);
        if (problem != null) {
            audit.denied("TOPIC_DELETE", topic, reason, Map.of("problem", problem));
            throw ApiException.conflict("TOPIC_DELETE_REFUSED", problem);
        }
        var snap = cluster.refresh();
        Map<String, Object> impact = new LinkedHashMap<>();
        impact.put("topic", topic);
        impact.put("partitions", a.partitions());
        impact.put("records", snap.topicEndOffsets().getOrDefault(topic, 0L));
        impact.put("sizeBytes", snap.topicBytes().getOrDefault(topic, 0L));
        impact.put("approver", approver.trim());
        impact.put("warning", "토픽과 그 안의 레코드가 모두 사라지고 되돌릴 수 없습니다");
        String opKey = "TOPIC_DELETE|" + topic + "|" + approver.trim();
        if (confirmToken == null || confirmToken.isBlank()) {
            throw new com.myiot.kafkaconsole.ops.ConfirmRequiredException("삭제 영향을 확인한 뒤 confirmToken 을 붙여 다시 요청하세요", impact, tokens.issue(opKey));
        }
        tokens.consume(confirmToken, opKey);
        try {
            clients.withSuperuser("TOPIC_DELETE", topic, reason, su -> {
                new ClusterInspector(su).deleteTopics(List.of(topic));
                return null;
            });
        } catch (Exception e) {
            audit.failed("TOPIC_DELETE", topic, reason, Map.of("error", ClusterInspector.rootMessage(e), "impact", impact));
            throw e;
        }
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("approver", approver.trim());
        detail.put("before", impact);
        detail.put("after", "삭제됨");
        audit.ok("TOPIC_DELETE", topic, reason, detail);
        audit.history("TOPICS", "카탈로그 밖 토픽 삭제 " + topic + " (승인 " + approver.trim() + ")", detail);
        for (int i = 0; i < 40 && clients.inspector().actualTopics().stream().anyMatch(t -> t.name().equals(topic)); i++) Thread.sleep(250);
        cluster.refresh();
        detail.put("deleted", true);
        return detail;
    }

    public List<Map<String, Object>> history(int limit) {
        return jdbc.queryForList("select id, ts, actor, kind, summary, detail from apply_history order by id desc limit ?",
                Math.min(Math.max(limit, 1), 500));
    }
}
