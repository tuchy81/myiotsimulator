package com.myiot.kafkaconsole.monitor;

import com.myiot.contracts.KafkaTopics;
import com.myiot.kafkaarea.catalog.KafkaAreaConfig;
import com.myiot.kafkaconsole.common.AuditLog;
import com.myiot.kafkaconsole.config.CatalogHolder;
import com.myiot.kafkaconsole.site.SiteService;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.*;

/** K2 대시보드, K6 컨슈머 그룹, K10 경보·감사, 토픽 목록. */
@RestController
public class MonitorController {
    private final ClusterService cluster;
    private final GroupService groups;
    private final AlertService alerts;
    private final SiteService sites;
    private final CatalogHolder catalog;
    private final AuditLog audit;
    private final com.myiot.kafkaconsole.drift.DriftService drift;
    private final UsageService usage;
    private final AdminUseDetector adminUse;

    public MonitorController(ClusterService cluster, GroupService groups, AlertService alerts, SiteService sites,
                             CatalogHolder catalog, AuditLog audit, com.myiot.kafkaconsole.drift.DriftService drift, UsageService usage,
                             AdminUseDetector adminUse) {
        this.drift = drift;
        this.usage = usage;
        this.adminUse = adminUse;
        this.cluster = cluster;
        this.groups = groups;
        this.alerts = alerts;
        this.sites = sites;
        this.catalog = catalog;
        this.audit = audit;
    }

    /** 대시보드 요약: 브로커 상태, 복제 부족 파티션, 디스크, 초당 유입, 랙 상위 5개, 경보. */
    @GetMapping("/api/overview")
    public Map<String, Object> overview() {
        ClusterService.Snapshot s = cluster.snapshot();
        KafkaAreaConfig area = catalog.area();
        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("division", area.division());
        a.put("bootstrap", area.bootstrap());
        a.put("replicationFactor", area.rf());
        a.put("minInsyncReplicas", area.cluster().defaults().minInsyncReplicas());
        a.put("contractVer", area.contractVer());
        a.put("authMode", area.authMode());
        out.put("area", a);

        Map<String, Object> c = new LinkedHashMap<>();
        c.put("ok", s.ok());
        c.put("error", s.error());
        c.put("sampledAt", s.ts());
        c.put("clusterId", s.clusterId());
        c.put("controllerId", s.controllerId());
        c.put("brokers", s.brokers());
        c.put("expectedBrokers", s.expectedBrokers());
        c.put("brokersDown", Math.max(0, s.expectedBrokers() - s.brokers().size()));
        c.put("topics", s.topics());
        c.put("partitions", s.partitions());
        c.put("underReplicatedPartitions", s.underReplicated());
        c.put("offlinePartitions", s.offline());
        c.put("underReplicatedList", s.underReplicatedPartitions());
        out.put("cluster", c);

        // 초당 유입: iiot.raw.* 합계와 사이트별
        double rec = 0, bytes = 0;
        boolean any = false;
        List<Map<String, Object>> bySite = new ArrayList<>();
        for (String t : cluster.sampledTopics()) {
            if (!KafkaTopics.RAW_PATTERN.matcher(t).matches()) continue;
            Double r = cluster.recordsPerSec(t, 60_000), b = cluster.bytesPerSec(t, 60_000);
            if (r == null) continue;
            any = true;
            rec += r;
            bytes += b == null ? 0 : b;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("site", KafkaTopics.siteOf(t));
            m.put("recordsPerSec", r);
            m.put("bytesPerSec", b);
            bySite.add(m);
        }
        Map<String, Object> inflow = new LinkedHashMap<>();
        inflow.put("recordsPerSec", any ? Math.round(rec * 10) / 10.0 : null);
        inflow.put("bytesPerSec", any ? Math.round(bytes) : null);
        inflow.put("bySite", bySite);
        out.put("inflow", inflow);

        List<Map<String, Object>> top = new ArrayList<>(groups.cached());
        top.sort(Comparator.comparingLong((Map<String, Object> g) -> ((Number) g.get("totalLag")).longValue()).reversed());
        out.put("lagTop", top.stream().limit(5).map(g -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("groupId", g.get("groupId"));
            m.put("state", g.get("state"));
            m.put("totalLag", g.get("totalLag"));
            m.put("lagSeconds", g.get("lagSeconds"));
            return m;
        }).toList());
        out.put("alerts", alerts.firing());
        Map<String, Object> drift = new LinkedHashMap<>();
        drift.put("topics", alerts.topicDrift());
        drift.put("acls", alerts.aclDrift());
        drift.put("cluster", alerts.clusterDrift());
        drift.put("checkedAt", alerts.driftCheckedAt());
        drift.put("evaluatedAt", alerts.evaluatedAt());
        out.put("drift", drift);
        List<Map<String, Object>> sl = sites.list();
        Map<String, Object> sm = new LinkedHashMap<>();
        sm.put("total", sl.size());
        for (String st : List.of("RECEIVING", "WAITING", "SILENT", "STOPPED")) {
            sm.put(st.toLowerCase(), sl.stream().filter(x -> st.equals(x.get("status"))).count());
        }
        sm.put("list", sl.stream().map(x -> {
            Map<String, Object> m = new LinkedHashMap<>();
            for (String k : List.of("site", "status", "statusLabel", "lastReceivedAt")) m.put(k, x.get(k));
            return m;
        }).toList());
        out.put("sites", sm);
        return out;
    }

    @GetMapping("/api/topics")
    public List<Map<String, Object>> topics() throws Exception {
        return cluster.topics();
    }

    /** 토픽별 크기와 7일 추세 (K3). */
    @GetMapping("/api/topics/usage")
    public List<Map<String, Object>> usage() {
        return usage.usage();
    }

    @GetMapping("/api/topics/{name}")
    public Map<String, Object> topic(@PathVariable String name) throws Exception {
        return cluster.topic(name);
    }

    @GetMapping("/api/groups")
    public List<Map<String, Object>> groups(@RequestParam(defaultValue = "false") boolean fresh) throws Exception {
        return groups.groups(fresh);
    }

    /** 그룹의 랙: 건수와 초, 파티션별, 멤버, 추세. */
    @GetMapping("/api/groups/{id}/lag")
    public Map<String, Object> lag(@PathVariable String id) throws Exception {
        return groups.lag(id);
    }

    @GetMapping("/api/alerts")
    public Map<String, Object> alerts(@RequestParam(required = false) String state, @RequestParam(defaultValue = "200") int limit) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("alerts", alerts.list(state, limit));
        out.put("rules", AlertService.rules());
        out.put("evaluatedAt", alerts.evaluatedAt());
        return out;
    }

    /** 경보 확인 처리 (operator 이상). */
    @PostMapping("/api/alerts/{id}/ack")
    public Map<String, Object> ack(@PathVariable long id) {
        return alerts.ack(id);
    }

    /** 지금 바로 규칙을 다시 평가한다 (operator 이상). */
    @PostMapping("/api/alerts/evaluate")
    public Map<String, Object> evaluate() {
        cluster.refresh();
        drift.check();          // 어긋남 검사도 지금 한 번 더 한다 (평소에는 주기마다)
        adminUse.scan();
        alerts.evaluate();
        audit.ok("ALERT_EVALUATE", "alerts", Map.of("firing", alerts.firing().size()));
        return Map.of("evaluatedAt", alerts.evaluatedAt(), "firing", alerts.firing().size());
    }

    @GetMapping("/api/audit")
    public List<Map<String, Object>> audit(@RequestParam(defaultValue = "200") int limit, @RequestParam(required = false) String action,
                                           @RequestParam(required = false) String actor) {
        return audit.list(limit, action, actor);
    }
}
