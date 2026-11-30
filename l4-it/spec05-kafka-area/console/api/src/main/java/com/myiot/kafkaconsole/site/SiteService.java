package com.myiot.kafkaconsole.site;

import com.myiot.contracts.KafkaTopics;
import com.myiot.contracts.payload.ConnectionPackage;
import com.myiot.kafkaarea.catalog.AclRule;
import com.myiot.kafkaarea.catalog.ActualTopic;
import com.myiot.kafkaarea.catalog.CatalogDiff;
import com.myiot.kafkaarea.catalog.ClusterInspector;
import com.myiot.kafkaarea.catalog.ConnectionPackages;
import com.myiot.kafkaarea.catalog.SiteCode;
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

    public SiteService(SiteRepository repo, CatalogHolder catalog, KafkaClients clients, ConsoleProperties props, AuditLog audit) {
        this.repo = repo;
        this.catalog = catalog;
        this.clients = clients;
        this.props = props;
        this.audit = audit;
    }

    // ---------- 온보딩 ----------

    /** 사이트 추가: 형식 검사 → 토픽 7개 → bridge-{site} 계정·ACL (컨슈머 그룹 포함). 이미 있으면 빠진 것만 채운다. */
    public Map<String, Object> onboard(String site) throws Exception {
        String problem = SiteCode.problem(site, catalog.area().division());
        if (problem != null) throw ApiException.badRequest("SITE_CODE_INVALID", problem);
        Map<String, Object> row = repo.find(site);
        if (row != null && "STOPPED".equals(row.get("status"))) {
            throw ApiException.conflict("SITE_STOPPED", "중지된 사이트입니다. 다시 쓰려면 '재개'를 누르세요: " + site);
        }
        ClusterInspector insp = clients.inspector();
        List<Map<String, Object>> steps = new ArrayList<>();
        try {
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
        } catch (Exception e) {
            audit.failed("SITE_ONBOARD", site, Map.of("steps", steps, "error", ClusterInspector.rootMessage(e)));
            throw e;
        }
        if (row == null) repo.insert(site, AuditLog.currentUser());
        audit.ok("SITE_ONBOARD", site, steps);
        audit.history("SITE", "사이트 추가 " + site, steps);
        Map<String, Object> out = detail(site);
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

    /** 사이트 중지: 계정의 권한을 거둔다. 토픽은 보존 기간이 지날 때까지 남긴다 (§6.3). */
    public Map<String, Object> stop(String site) throws Exception {
        require(site);
        ClusterInspector insp = clients.inspector();
        String principal = SiteCode.bridgePrincipal(site);
        List<AclRule> mine = insp.actualAcls().stream().filter(r -> r.principal().equals(principal)).toList();
        insp.deleteAcls(mine);
        repo.setStatus(site, "STOPPED");
        audit.ok("SITE_STOP", site, Map.of("revokedAcls", mine.size()));
        audit.history("SITE", "사이트 중지 " + site + " (ACL " + mine.size() + "건 회수)", mine);
        return detail(site);
    }

    /** 중지한 사이트 재개: ACL 을 다시 준다. */
    public Map<String, Object> resume(String site) throws Exception {
        require(site);
        ClusterInspector insp = clients.inspector();
        Set<AclRule> rules = catalog.acls().renderSite(site);
        Set<AclRule> actual = insp.actualAcls();
        List<AclRule> missing = rules.stream().filter(r -> !actual.contains(r)).toList();
        insp.createAcls(missing);
        repo.setStatus(site, "ACTIVE");
        audit.ok("SITE_RESUME", site, Map.of("grantedAcls", missing.size()));
        audit.history("SITE", "사이트 재개 " + site, missing);
        return detail(site);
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
