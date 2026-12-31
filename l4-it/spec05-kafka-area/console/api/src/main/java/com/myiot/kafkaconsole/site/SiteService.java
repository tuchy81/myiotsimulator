package com.myiot.kafkaconsole.site;

import com.myiot.contracts.KafkaTopics;
import com.myiot.contracts.payload.ConnectionPackage;
import com.myiot.kafkaarea.catalog.AclRule;
import com.myiot.kafkaarea.catalog.ActualTopic;
import com.myiot.kafkaarea.catalog.CatalogDiff;
import com.myiot.kafkaarea.catalog.ClusterInspector;
import com.myiot.kafkaarea.catalog.ConnectionPackages;
import com.myiot.kafkaarea.catalog.SiteCode;
import com.myiot.kafkaarea.catalog.SiteList;
import com.myiot.kafkaarea.catalog.TopicSpec;
import com.myiot.kafkaconsole.common.ApiException;
import com.myiot.kafkaconsole.common.AuditLog;
import com.myiot.kafkaconsole.config.CatalogHolder;
import com.myiot.kafkaconsole.config.ConsoleProperties;
import com.myiot.kafkaconsole.config.KafkaClients;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.apache.kafka.clients.admin.ListOffsetsResult.ListOffsetsResultInfo;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.clients.admin.TopicDescription;
import org.apache.kafka.common.TopicPartition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/** 사이트 온보딩 (스펙 05 §6.3, K4). */
@Service
public class SiteService {
    private static final Logger log = LoggerFactory.getLogger(SiteService.class);
    /** 마지막 수신 뒤 이 시간이 지나면 "무수신"으로 표시한다 (§6.4 사이트 무수신 5분과 같은 창). */
    public static final long SILENT_AFTER_MS = 5 * 60_000L;

    private final SiteRepository repo;
    private final CatalogHolder catalog;
    private final KafkaClients clients;
    private final ConsoleProperties props;
    private final AuditLog audit;
    private final org.springframework.jdbc.core.JdbcTemplate jdbc;
    private final com.myiot.kafkaconsole.monitor.CertService certs;
    private final com.myiot.kafkaconsole.monitor.ClusterService cluster;

    public SiteService(SiteRepository repo, CatalogHolder catalog, KafkaClients clients, ConsoleProperties props, AuditLog audit,
                       org.springframework.jdbc.core.JdbcTemplate jdbc, com.myiot.kafkaconsole.monitor.CertService certs,
                       com.myiot.kafkaconsole.monitor.ClusterService cluster) {
        this.cluster = cluster;
        this.jdbc = jdbc;
        this.certs = certs;
        this.repo = repo;
        this.catalog = catalog;
        this.clients = clients;
        this.props = props;
        this.audit = audit;
    }

    // ---------- 원본(sites.yaml)과 DB 맞추기 ----------

    /**
     * 사이트 목록의 원본은 catalog/sites.yaml 이다 (스펙 05 §5.1). DB 의 site 표는 수신 상태를 담는 사본이다.
     * sites.yaml 이 없으면(v1.0 설치) DB 의 목록으로 처음 한 번 만든다. 있으면 DB 를 파일에 맞춘다.
     */
    @jakarta.annotation.PostConstruct
    public synchronized void syncFromSource() {
        try {
            if (!catalog.sitesFilePresent() && catalog.siteList().sites().isEmpty()) {
                SiteList l = catalog.siteList();
                for (Map<String, Object> row : repo.all()) {
                    l = l.with((String) row.get("site_code"), "STOPPED".equals(row.get("status")) ? SiteList.STOPPED : SiteList.ACTIVE);
                }
                if (!l.sites().isEmpty()) catalog.saveSites(l);
                return;
            }
            for (SiteList.Site st : catalog.siteList().sites()) {
                String want = SiteList.STOPPED.equals(st.status()) ? "STOPPED" : "ACTIVE";
                Map<String, Object> row = repo.find(st.code());
                if (row == null) {
                    repo.insert(st.code(), want, "catalog");
                    log.info("sites.yaml 의 사이트 {} 를 등록했습니다 ({})", st.code(), want);
                } else if (!want.equals(row.get("status"))) {
                    repo.setStatus(st.code(), want);
                }
            }
            for (String code : repo.allCodes()) {
                if (catalog.siteList().find(code) == null) {
                    log.warn("sites.yaml 에 없는 사이트 {} 를 목록에서 뺍니다 (토픽이 남아 있으면 카탈로그 밖 토픽으로 표시됩니다)", code);
                    repo.delete(code);
                }
            }
        } catch (Exception e) {
            log.warn("sites.yaml 과 DB 를 맞추지 못했습니다: {}", e.toString());
        }
    }

    // ---------- 온보딩 ----------

    /** 사이트 추가: 형식 검사 → 원본(sites.yaml) → 사이트 토픽 8개 → bridge-{site} 계정·ACL (컨슈머 그룹 포함). 이미 있으면 빠진 것만 채운다. */
    public Map<String, Object> onboard(String site) throws Exception {
        String problem = SiteCode.problem(site, catalog.area().division());
        if (problem != null) throw ApiException.badRequest("SITE_CODE_INVALID", problem);
        Map<String, Object> row = repo.find(site);
        if (row != null && "STOPPED".equals(row.get("status"))) {
            throw ApiException.conflict("SITE_STOPPED", "중지된 사이트입니다. 다시 쓰려면 '재개'를 누르세요: " + site);
        }
        // 원본을 먼저 고친다 (스펙 05 §5.1 MUST)
        SiteList before = catalog.siteList();
        if (before.find(site) == null) {
            catalog.saveSites(before.with(site, SiteList.ACTIVE));
            audit.ok("CATALOG_SOURCE_EDIT", "sites.yaml", "사이트 온보딩 " + site, Map.of("before", before.codes(), "after", catalog.siteList().codes()));
        }
        List<Map<String, Object>> steps = new ArrayList<>();
        try {
            // 토픽·ACL 생성은 관리자 권한이 필요하다. 그 동안만 관리자 인증서를 연다 (§5.2)
            clients.withSuperuser("SITE_ONBOARD", site, "사이트 온보딩", su -> {
                ClusterInspector insp = new ClusterInspector(su);
                Set<String> existing = insp.actualTopics().stream().map(ActualTopic::name).collect(Collectors.toSet());
                for (TopicSpec s : catalog.topics().siteTopics(site, catalog.area().rf())) {
                    if (existing.contains(s.name())) {
                        steps.add(step("TOPIC", s.name(), "EXISTS"));
                    } else {
                        insp.createTopic(s);
                        steps.add(step("TOPIC", s.name(), "CREATED"));
                    }
                }
                Set<AclRule> rules = catalog.acls().renderSite(site);
                Set<AclRule> actual = insp.actualAcls();
                List<AclRule> missing = rules.stream().filter(r -> !actual.contains(r)).toList();
                insp.createAcls(missing);
                steps.add(step("ACL", SiteCode.bridgePrincipal(site), missing.isEmpty() ? "EXISTS" : "CREATED " + missing.size()));
                awaitVisible(insp, site, rules);
                return null;
            });
        } catch (Exception e) {
            audit.failed("SITE_ONBOARD", site, Map.of("steps", steps, "error", ClusterInspector.rootMessage(e)));
            throw e;
        }
        if (row == null) repo.insert(site, AuditLog.currentUser());
        audit.ok("SITE_ONBOARD", site, steps);
        audit.history("SITE", "사이트 추가 " + site, steps);
        Map<String, Object> out = detailOrBasic(site);
        out.put("steps", steps);
        return out;
    }

    /** 만든 토픽과 ACL 이 메타데이터에 보일 때까지 잠깐 기다린다 (KRaft 는 생성 응답 뒤에 전파된다). */
    private void awaitVisible(ClusterInspector insp, String site, Set<AclRule> rules) throws Exception {
        Set<String> names = catalog.topics().siteTopics(site, catalog.area().rf()).stream().map(TopicSpec::name).collect(Collectors.toSet());
        for (int i = 0; i < 40; i++) {
            Set<String> have = insp.actualTopics().stream().map(ActualTopic::name).collect(Collectors.toSet());
            if (have.containsAll(names) && insp.actualAcls().containsAll(rules)) return;
            Thread.sleep(250);
        }
    }

    private static Map<String, Object> step(String kind, String name, String status) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("kind", kind);
        m.put("name", name);
        m.put("status", status);
        return m;
    }

    /** 사이트 중지: 원본에 중지로 적고, 계정의 권한을 거둔다. 토픽은 보존 기간이 지날 때까지 남긴다 (§6.3). */
    public Map<String, Object> stop(String site) throws Exception {
        require(site);
        catalog.saveSites(catalog.siteList().with(site, SiteList.STOPPED));
        String principal = SiteCode.bridgePrincipal(site);
        List<AclRule> mine = clients.withSuperuser("SITE_STOP", site, "사이트 중지: bridge 계정의 ACL 회수", su -> {
            ClusterInspector insp = new ClusterInspector(su);
            List<AclRule> l = insp.actualAcls().stream().filter(r -> r.principal().equals(principal)).toList();
            insp.deleteAcls(l);
            for (int i = 0; i < 40 && insp.actualAcls().stream().anyMatch(r -> r.principal().equals(principal)); i++) Thread.sleep(250);
            return l;
        });
        repo.setStatus(site, "STOPPED");
        audit.ok("SITE_STOP", site, Map.of("revokedAcls", mine.size(), "before", "active", "after", "stopped"));
        audit.history("SITE", "사이트 중지 " + site + " (ACL " + mine.size() + "건 회수)", mine);
        return detail(site);
    }

    /** 중지한 사이트 재개: 원본에 다시 사용으로 적고 ACL 을 다시 준다. */
    public Map<String, Object> resume(String site) throws Exception {
        require(site);
        catalog.saveSites(catalog.siteList().with(site, SiteList.ACTIVE));
        Set<AclRule> rules = catalog.acls().renderSite(site);
        List<AclRule> missing = clients.withSuperuser("SITE_RESUME", site, "사이트 재개: bridge 계정의 ACL 부여", su -> {
            ClusterInspector insp = new ClusterInspector(su);
            Set<AclRule> actual = insp.actualAcls();
            List<AclRule> l = rules.stream().filter(r -> !actual.contains(r)).toList();
            insp.createAcls(l);
            for (int i = 0; i < 40 && !insp.actualAcls().containsAll(rules); i++) Thread.sleep(250);
            return l;
        });
        repo.setStatus(site, "ACTIVE");
        audit.ok("SITE_RESUME", site, Map.of("grantedAcls", missing.size(), "before", "stopped", "after", "active"));
        audit.history("SITE", "사이트 재개 " + site, missing);
        return detail(site);
    }

    // ---------- 사이트 폐기 (스펙 05 §6.3, admin) ----------

    /** 사이트별 토픽 가운데 가장 긴 보존 기간 (카탈로그 기준 30일). compact 토픽은 보존 기간이 없어 빼고 본다. */
    public long longestRetentionMs() {
        long max = 0;
        for (var d : catalog.topics().perSite()) {
            if (d.retention() != null) max = Math.max(max, com.myiot.kafkaarea.catalog.Retention.toMillis(d.retention()));
        }
        return max;
    }

    /**
     * 사이트 폐기. 조건: 중지 상태, iiot.raw.{site} 유입 0. 가장 긴 보존 기간이 지나기 전이면 사유와 승인자가 있어야 한다.
     * 확인 토큰 없이 부르면 영향 범위(지워질 토픽과 레코드 수)를 409 로 돌려준다.
     * 실행 순서: 원본(sites.yaml)에서 빼기 → 사이트 토픽(8개) 삭제 → bridge-{site} ACL 삭제 → PKI 폐기 요청을 후속 조치로 기록.
     */
    public Map<String, Object> decommission(String site, String reason, String approver, String confirmToken,
                                            com.myiot.kafkaconsole.ops.ConfirmTokens tokens) throws Exception {
        Map<String, Object> row = require(site);
        com.myiot.kafkaconsole.ops.ConfirmTokens.requireReason(reason);
        boolean stopped = "STOPPED".equals(row.get("status"));
        String rawTopic = KafkaTopics.raw(site);
        String principal = SiteCode.bridgePrincipal(site);
        var admin = clients.admin();
        ClusterInspector ro = clients.inspector();
        List<String> siteTopics = catalog.topics().siteTopics(site, catalog.area().rf()).stream().map(TopicSpec::name).toList();
        Set<String> existing = ro.actualTopics().stream().map(ActualTopic::name).filter(siteTopics::contains).collect(Collectors.toSet());
        // 1. 유입 0 확인: 끝 오프셋을 간격을 두고 두 번 보고, 마지막 레코드 시각도 본다
        long delta = 0;
        Long lastAge = null;
        Map<String, Long> records = new LinkedHashMap<>();
        if (!existing.isEmpty()) {
            Map<String, Long> first = endOffsets(admin, existing);
            records.putAll(first);
            if (existing.contains(rawTopic)) {
                Thread.sleep(2_000);
                delta = endOffsets(admin, Set.of(rawTopic)).getOrDefault(rawTopic, 0L) - first.getOrDefault(rawTopic, 0L);
                Long last = maxTimestamp(admin, rawTopic);
                lastAge = last == null ? null : System.currentTimeMillis() - last;
            }
        }
        String problem = SiteRules.decommissionProblem(stopped, delta, lastAge, props.decommissionQuietSeconds() * 1000);
        if (problem != null) {
            audit.denied("SITE_DECOMMISSION", site, reason, Map.of("problem", problem));
            throw ApiException.conflict(stopped ? "SITE_HAS_INFLOW" : "SITE_NOT_STOPPED", problem);
        }
        // 2. 가장 긴 보존 기간(30일)이 지나기 전이면 승인 필요
        long longest = longestRetentionMs(), now = System.currentTimeMillis();
        Long stoppedAt = ms(row.get("stopped_at"));
        boolean early = SiteRules.beforeRetentionEnd(stoppedAt, longest, now);
        String approval = SiteRules.approvalProblem(early, AuditLog.currentUser(), approver);
        List<AclRule> acls = ro.actualAcls().stream().filter(r -> r.principal().equals(principal)).toList();
        Map<String, Object> impact = new LinkedHashMap<>();
        impact.put("site", site);
        impact.put("topics", siteTopics);
        impact.put("topicsPresent", existing.size());
        impact.put("records", records);
        impact.put("recordsTotal", records.values().stream().mapToLong(Long::longValue).sum());
        impact.put("acls", acls.size());
        impact.put("stoppedAt", stoppedAt);
        impact.put("longestRetentionDays", longest / 86_400_000L);
        impact.put("retentionEndsAt", stoppedAt == null ? null : stoppedAt + longest);
        impact.put("beforeRetentionEnd", early);
        impact.put("approvalRequired", early);
        impact.put("approver", approver == null ? null : approver.trim());
        impact.put("warning", early ? "가장 긴 보존 기간(" + longest / 86_400_000L + "일)이 지나기 전입니다. 남아 있는 레코드가 함께 사라집니다. 사유와 승인자가 필요합니다"
                : "토픽 " + siteTopics.size() + "개와 bridge 계정의 ACL 이 지워지고 되돌릴 수 없습니다");
        if (approval != null) {
            audit.denied("SITE_DECOMMISSION", site, reason, Map.of("problem", approval, "impact", impact));
            throw ApiException.conflict("APPROVAL_REQUIRED", approval);
        }
        String opKey = "SITE_DECOMMISSION|" + site + "|" + (approver == null ? "" : approver.trim());
        if (confirmToken == null || confirmToken.isBlank()) {
            throw new com.myiot.kafkaconsole.ops.ConfirmRequiredException("폐기 영향을 확인한 뒤 confirmToken 을 붙여 다시 요청하세요", impact, tokens.issue(opKey));
        }
        tokens.consume(confirmToken, opKey);
        // 3. 원본을 먼저 고친다 → 사이트 토픽(8개) 삭제 → 계정(ACL) 삭제
        SiteList before = catalog.siteList();
        catalog.saveSites(before.without(site));
        audit.ok("CATALOG_SOURCE_EDIT", "sites.yaml", "사이트 폐기 " + site, Map.of("before", before.codes(), "after", catalog.siteList().codes()));
        List<String> notes = new ArrayList<>();
        try {
            clients.withSuperuser("SITE_DECOMMISSION", site, reason, su -> {
                ClusterInspector insp = new ClusterInspector(su);
                insp.deleteTopics(existing);
                List<AclRule> mine = insp.actualAcls().stream().filter(r -> r.principal().equals(principal)).toList();
                insp.deleteAcls(mine);
                // B03: 리더 선출 그룹 bridge-{site}-leader 도 같이 지운다
                for (String g : List.of(principal, principal + "-leader")) {
                    try {
                        su.deleteConsumerGroups(List.of(g)).all().get(10, TimeUnit.SECONDS);
                        notes.add("컨슈머 그룹 " + g + " 삭제");
                    } catch (Exception e) {
                        // 그룹이 없으면 지울 것도 없다
                    }
                }
                for (int i = 0; i < 60; i++) {
                    Set<String> left = insp.actualTopics().stream().map(ActualTopic::name).filter(siteTopics::contains).collect(Collectors.toSet());
                    if (left.isEmpty() && insp.actualAcls().stream().noneMatch(r -> r.principal().equals(principal))) break;
                    Thread.sleep(250);
                }
                return null;
            });
        } catch (Exception e) {
            audit.failed("SITE_DECOMMISSION", site, reason, Map.of("error", ClusterInspector.rootMessage(e), "impact", impact));
            throw e;
        }
        repo.delete(site);
        cluster.refresh();      // 토픽 목록·대시보드가 지워진 토픽을 바로 빼도록
        // 4. 브리지 인증서 폐기는 콘솔이 하지 않는다. 사내 PKI 에 요청해야 하는 일로 남긴다
        String note = "사내 PKI 에 브리지 인증서 폐기를 요청하세요: CN=" + principal + ", OU=" + site;
        Long followId = jdbc.queryForObject("insert into followup(kind, target, note, created_by) values ('PKI_REVOKE', ?, ?, ?) returning id",
                Long.class, principal, note, AuditLog.currentUser());
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("approver", approver == null ? null : approver.trim());
        detail.put("before", impact);
        detail.put("after", Map.of("topics", 0, "acls", 0, "inSiteList", false));
        detail.put("notes", notes);
        detail.put("followUp", Map.of("id", followId, "kind", "PKI_REVOKE", "note", note));
        audit.ok("SITE_DECOMMISSION", site, reason, detail);
        audit.history("SITE", "사이트 폐기 " + site + " (토픽 " + existing.size() + "개, ACL " + acls.size() + "건 삭제)", detail);
        Map<String, Object> out = new LinkedHashMap<>(detail);
        out.put("site", site);
        out.put("deletedTopics", existing.stream().sorted().toList());
        out.put("deletedAcls", acls.size());
        out.put("decommissioned", true);
        return out;
    }

    private static Map<String, Long> endOffsets(org.apache.kafka.clients.admin.Admin admin, java.util.Collection<String> topics) throws Exception {
        Map<TopicPartition, OffsetSpec> req = new HashMap<>();
        ClusterInspector.describeTopics(admin, topics).forEach((t, td) -> td.partitions().forEach(p -> req.put(new TopicPartition(t, p.partition()), OffsetSpec.latest())));
        Map<String, Long> out = new LinkedHashMap<>();
        topics.stream().sorted().forEach(t -> out.put(t, 0L));
        if (!req.isEmpty()) admin.listOffsets(req).all().get(10, TimeUnit.SECONDS).forEach((tp, i) -> out.merge(tp.topic(), i.offset(), Long::sum));
        return out;
    }

    /** 토픽에서 가장 최근 레코드의 시각. 레코드가 없으면 null. */
    private static Long maxTimestamp(org.apache.kafka.clients.admin.Admin admin, String topic) throws Exception {
        Map<TopicPartition, OffsetSpec> req = new HashMap<>();
        ClusterInspector.describeTopics(admin, List.of(topic)).forEach((t, td) -> td.partitions().forEach(p -> req.put(new TopicPartition(t, p.partition()), OffsetSpec.maxTimestamp())));
        Long last = null;
        if (req.isEmpty()) return null;
        for (ListOffsetsResultInfo i : admin.listOffsets(req).all().get(10, TimeUnit.SECONDS).values()) {
            if (i.timestamp() > 0 && (last == null || i.timestamp() > last)) last = i.timestamp();
        }
        return last;
    }

    public List<Map<String, Object>> followUps() {
        return jdbc.queryForList("select * from followup order by (done_at is null) desc, id desc limit 200");
    }

    public Map<String, Object> followUpDone(long id) {
        int n = jdbc.update("update followup set done_at = now(), done_by = ? where id = ? and done_at is null", AuditLog.currentUser(), id);
        if (n == 0) throw ApiException.notFound("후속 조치 " + id);
        Map<String, Object> row = jdbc.queryForMap("select * from followup where id = ?", id);
        audit.ok("FOLLOWUP_DONE", String.valueOf(row.get("target")), Map.of("id", id, "kind", row.get("kind")));
        return row;
    }

    /** 화면에 보여줄 사이트 상세. 평소 계정에 아직 권한이 없으면(카탈로그 적용 전) 클러스터 상태 없이 돌려준다. */
    private Map<String, Object> detailOrBasic(String site) throws Exception {
        try {
            return detail(site);
        } catch (Exception e) {
            if (!KafkaClients.isUnauthorized(e)) throw e;
            return view(require(site), null, null, false);
        }
    }

    /** 접속 패키지 (스펙 00 §6.5). caCert 는 Kafka 서버 인증서를 발급한 CA. */
    public ConnectionPackage connectionPackage(String site) throws Exception {
        Map<String, Object> row = require(site);
        if ("STOPPED".equals(row.get("status"))) throw ApiException.conflict("SITE_STOPPED", "중지된 사이트는 접속 패키지를 내보낼 수 없습니다");
        String ca = Files.readString(Path.of(props.caCert()));
        ConnectionPackage p = ConnectionPackages.forSite(site, catalog.area().bootstrap(), catalog.area().authMode(), ca);
        audit.ok("PACKAGE_EXPORT", site, Map.of("principal", p.principal(), "bootstrapServers", p.bootstrapServers()));
        return p;
    }

    private Map<String, Object> require(String site) {
        Map<String, Object> row = repo.find(site);
        if (row == null) throw ApiException.notFound("사이트 " + site);
        return row;
    }

    // ---------- 조회 ----------

    public List<Map<String, Object>> list() {
        List<ActualTopic> topics = null;
        Set<AclRule> acls = null;
        try {
            ClusterInspector insp = clients.inspector();
            topics = insp.actualTopics();
            acls = insp.actualAcls();
        } catch (Exception e) {
            log.warn("cluster not reachable for site list: {}", ClusterInspector.rootMessage(e));
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : repo.all()) out.add(view(row, topics, acls, false));
        return out;
    }

    public Map<String, Object> detail(String site) throws Exception {
        ClusterInspector insp = clients.inspector();
        return view(require(site), insp.actualTopics(), insp.actualAcls(), true);
    }

    private Map<String, Object> view(Map<String, Object> row, List<ActualTopic> actualTopics, Set<AclRule> actualAcls, boolean full) {
        String site = (String) row.get("site_code");
        boolean stopped = "STOPPED".equals(row.get("status"));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("site", site);
        m.put("principal", SiteCode.bridgePrincipal(site));
        m.put("consumerGroup", SiteCode.bridgePrincipal(site));
        m.put("createdAt", ms(row.get("created_at")));
        m.put("createdBy", row.get("created_by"));
        m.put("stoppedAt", ms(row.get("stopped_at")));
        Long first = ms(row.get("first_received_at")), last = ms(row.get("last_received_at"));
        m.put("firstReceivedAt", first);
        m.put("lastReceivedAt", last);
        m.put("rawRecords", row.get("raw_records"));
        String status = stopped ? "STOPPED" : first == null ? "WAITING"
                : last != null && System.currentTimeMillis() - last > SILENT_AFTER_MS ? "SILENT" : "RECEIVING";
        m.put("bridgeCert", certs.bridgeCert(site, row));     // 브리지 인증서 만료일 (K4, v1.1)
        m.put("status", status);
        m.put("statusLabel", switch (status) {
            case "STOPPED" -> "중지";
            case "WAITING" -> "대기";
            case "SILENT" -> "무수신";
            default -> "수신 중";
        });
        if (actualTopics != null) {
            List<TopicSpec> exp = catalog.topics().siteTopics(site, catalog.area().rf());
            Set<String> names = exp.stream().map(TopicSpec::name).collect(Collectors.toSet());
            List<ActualTopic> mine = actualTopics.stream().filter(a -> names.contains(a.name())).toList();
            List<CatalogDiff.Drift> drift = CatalogDiff.topics(exp, mine);
            long present = mine.size();
            m.put("topicsExpected", exp.size());
            m.put("topicsPresent", present);
            m.put("topicsOk", drift.isEmpty());
            if (full) {
                Map<String, ActualTopic> by = mine.stream().collect(Collectors.toMap(ActualTopic::name, a -> a));
                List<Map<String, Object>> tl = new ArrayList<>();
                for (TopicSpec s : exp) {
                    Map<String, Object> t = new LinkedHashMap<>();
                    t.put("name", s.name());
                    t.put("expectedPartitions", s.partitions());
                    ActualTopic a = by.get(s.name());
                    t.put("present", a != null);
                    t.put("partitions", a == null ? null : a.partitions());
                    t.put("drift", drift.stream().filter(d -> d.topic().equals(s.name())).toList());
                    tl.add(t);
                }
                m.put("topics", tl);
            }
        }
        if (actualAcls != null) {
            Set<AclRule> exp = catalog.acls().renderSite(site);
            long present = exp.stream().filter(actualAcls::contains).count();
            m.put("aclsExpected", stopped ? 0 : exp.size());
            m.put("aclsPresent", actualAcls.stream().filter(r -> r.principal().equals(SiteCode.bridgePrincipal(site))).count());
            m.put("aclsOk", stopped ? m.get("aclsPresent").equals(0L) : present == exp.size());
            if (full) {
                List<Map<String, Object>> al = new ArrayList<>();
                for (AclRule r : exp) {
                    Map<String, Object> a = new LinkedHashMap<>();
                    a.put("rule", r);
                    a.put("present", actualAcls.contains(r));
                    al.add(a);
                }
                m.put("acls", al);
            }
        }
        if (full) {
            m.put("certGuide", certGuide(site));
        }
        return m;
    }

    /** 브리지 인증서 발급 안내 (§6.3-3). 콘솔은 인증서를 발급하지 않는다. */
    private Map<String, Object> certGuide(String site) {
        Map<String, Object> g = new LinkedHashMap<>();
        g.put("subjectCn", SiteCode.bridgePrincipal(site));
        g.put("subjectOu", site);
        g.put("keyFormat", "PKCS#8 PEM");
        g.put("production", "사내 PKI 에 CN=" + SiteCode.bridgePrincipal(site) + ", OU=" + site
                + " 로 클라이언트 인증서(clientAuth)를 신청합니다. Kafka 주체 이름은 인증서 CN 입니다.");
        g.put("dev", "개발 환경에서는 shared/dev-pki 가 만든 bridge/client.{crt,key} (CN=bridge-HHI-D01-P03) 를 씁니다. "
                + "다른 사이트는 shared/dev-pki/out/ca.{crt,key} 로 같은 형식의 인증서를 발급합니다.");
        g.put("rotation", "인증서를 바꿔도 CN 이 같으면 ACL 은 그대로입니다. 새 인증서를 브리지에 넣고 다시 연결하면 됩니다.");
        return g;
    }

    private static Long ms(Object ts) {
        return ts instanceof Timestamp t ? t.getTime() : null;
    }

    // ---------- 수신 상태 ----------

    /** iiot.raw.{site} 의 끝 오프셋과 가장 최근 레코드 시각을 본다. 첫 레코드가 오면 "수신 중"이 된다 (§6.3-5). */
    @Scheduled(fixedDelay = 5_000, initialDelay = 8_000)
    public void refreshReceiving() {
        try {
            List<Map<String, Object>> rows = repo.all().stream().filter(r -> "ACTIVE".equals(r.get("status"))).toList();
            if (rows.isEmpty()) return;
            var admin = clients.admin();
            Set<String> existing = admin.listTopics().names().get(10, TimeUnit.SECONDS);
            List<String> topics = rows.stream().map(r -> KafkaTopics.raw((String) r.get("site_code"))).filter(existing::contains).toList();
            if (topics.isEmpty()) return;
            Map<String, TopicDescription> d = ClusterInspector.describeTopics(admin, topics);
            Map<TopicPartition, OffsetSpec> latest = new HashMap<>(), maxTs = new HashMap<>();
            d.forEach((t, td) -> td.partitions().forEach(p -> {
                latest.put(new TopicPartition(t, p.partition()), OffsetSpec.latest());
                maxTs.put(new TopicPartition(t, p.partition()), OffsetSpec.maxTimestamp());
            }));
            Map<TopicPartition, ListOffsetsResultInfo> end = admin.listOffsets(latest).all().get(10, TimeUnit.SECONDS);
            Map<String, Long> sum = new HashMap<>();
            end.forEach((tp, i) -> sum.merge(tp.topic(), i.offset(), Long::sum));
            Map<TopicPartition, ListOffsetsResultInfo> mx = null;
            for (Map<String, Object> row : rows) {
                String site = (String) row.get("site_code");
                long total = sum.getOrDefault(KafkaTopics.raw(site), 0L);
                long known = ((Number) row.get("raw_records")).longValue();
                if (total == 0 || (total == known && row.get("first_received_at") != null)) continue;
                if (mx == null) mx = admin.listOffsets(maxTs).all().get(10, TimeUnit.SECONDS);
                Long last = null;
                for (var e : mx.entrySet()) {
                    if (e.getKey().topic().equals(KafkaTopics.raw(site)) && e.getValue().timestamp() > 0
                            && (last == null || e.getValue().timestamp() > last)) last = e.getValue().timestamp();
                }
                if (row.get("first_received_at") == null) log.info("사이트 {} 첫 레코드 수신 → 수신 중", site);
                repo.received(site, total, last);
            }
        } catch (Exception e) {
            log.debug("receive refresh failed: {}", ClusterInspector.rootMessage(e));
        }
    }
}
