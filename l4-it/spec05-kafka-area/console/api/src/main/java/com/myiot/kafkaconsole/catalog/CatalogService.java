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
        return CatalogDiff.topics(expectedTopics(), clients.inspector().actualTopics());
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
        ClusterInspector insp = clients.inspector();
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
            try {
                if (!d.applicable()) {
                    r.put("status", "SKIPPED");
                    r.put("detail", switch (d.kind()) {
                        case EXTRA -> "카탈로그 밖 토픽은 콘솔이 지우지 않습니다. 필요 없으면 관리자가 직접 지우거나 카탈로그에 넣으세요";
                        case PARTITION_EXCEEDS -> "파티션은 줄일 수 없습니다. 카탈로그 파일의 파티션 수를 실제 값으로 고치세요";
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
            if (target != spec.partitions()) impact.add("카탈로그 값(" + spec.partitions() + ")과 달라집니다. catalog/topics.yaml 도 같은 값으로 고쳐야 차이가 사라집니다.");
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
        try {
            clients.inspector().increasePartitions(topic, target);
        } catch (Exception e) {
            audit.failed("PARTITION_INCREASE", topic, Map.of("target", target, "error", ClusterInspector.rootMessage(e)));
            throw e;
        }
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
        return AclDiff.diff(expectedAcls(), clients.inspector().actualAcls());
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
        ClusterInspector insp = clients.inspector();
        Set<AclRule> exp = expectedAcls();
        List<AclDiff.Drift> drift = AclDiff.diff(exp, insp.actualAcls());
        List<AclRule> create = drift.stream().filter(d -> d.kind() == AclDiff.Kind.MISSING).map(AclDiff.Drift::rule).toList();
        List<AclRule> delete = removeExtra ? drift.stream().filter(d -> d.kind() == AclDiff.Kind.EXTRA).map(AclDiff.Drift::rule).toList() : List.of();
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("created", create);
        detail.put("deleted", delete);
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

    public List<Map<String, Object>> history(int limit) {
        return jdbc.queryForList("select id, ts, actor, kind, summary, detail from apply_history order by id desc limit ?",
                Math.min(Math.max(limit, 1), 500));
    }
}
