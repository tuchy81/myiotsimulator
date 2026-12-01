package com.myiot.kafkaconsole.drift;

import com.myiot.kafkaarea.catalog.AclDiff;
import com.myiot.kafkaarea.catalog.CatalogDiff;
import com.myiot.kafkaarea.catalog.ClusterBaseline;
import com.myiot.kafkaarea.catalog.ClusterInspector;
import com.myiot.kafkaconsole.catalog.CatalogService;
import com.myiot.kafkaconsole.common.AuditLog;
import com.myiot.kafkaconsole.config.CatalogHolder;
import com.myiot.kafkaconsole.config.KafkaClients;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * 설정의 원본과 실제의 어긋남 검사 (스펙 05 §5.1). 5분마다(설정) 읽기 전용 계정으로 실제 상태를 읽어 세 원본과 비교한다:
 * 클러스터 기준(kafka-area.yaml), 토픽(catalog/topics.yaml × sites.yaml), 계정·권한(catalog/acls.yaml).
 * 결과는 경보(AlertService)와 대시보드가 쓴다. 화면의 차이 조회는 그때그때 다시 계산한다.
 */
@Service
public class DriftService {
    private static final Logger log = LoggerFactory.getLogger(DriftService.class);

    public record Result(long checkedAt, boolean ok, String error, boolean unauthorized, List<CatalogDiff.Drift> topics,
                         List<AclDiff.Drift> acls, List<ClusterBaseline.Drift> cluster) {}

    private final CatalogHolder catalog;
    private final CatalogService catalogService;
    private final KafkaClients clients;
    private final AuditLog audit;
    private final org.springframework.context.ApplicationEventPublisher events;
    private volatile Result latest;

    /** 어긋남 건수가 달라졌을 때 알린다. 경보 평가가 다음 주기를 기다리지 않고 바로 돈다. */
    public record Changed(int topics, int acls, int cluster) {}

    public DriftService(CatalogHolder catalog, CatalogService catalogService, KafkaClients clients, AuditLog audit,
                        org.springframework.context.ApplicationEventPublisher events) {
        this.events = events;
        this.catalog = catalog;
        this.catalogService = catalogService;
        this.clients = clients;
        this.audit = audit;
    }

    /** 가장 최근 검사 결과. 아직 한 번도 못 했으면 null. */
    public Result latest() {
        return latest;
    }

    @Scheduled(fixedDelayString = "${iiot.console.drift-interval-seconds:300}", initialDelay = 15, timeUnit = TimeUnit.SECONDS)
    public synchronized Result check() {
        Result prev = latest;
        try {
            return check0();
        } finally {
            Result cur = latest;
            if (cur != null && cur.ok() && (prev == null || !prev.ok() || prev.topics().size() != cur.topics().size()
                    || prev.acls().size() != cur.acls().size() || prev.cluster().size() != cur.cluster().size())) {
                try {
                    events.publishEvent(new Changed(cur.topics().size(), cur.acls().size(), cur.cluster().size()));
                } catch (Exception e) {
                    log.debug("drift event failed: {}", e.toString());
                }
            }
        }
    }

    private Result check0() {
        long now = System.currentTimeMillis();
        try {
            ClusterInspector insp = clients.inspector();
            latest = new Result(now, true, null, false, catalogService.topicDiff(insp), catalogService.aclDiff(insp), clusterDiff(insp));
        } catch (Exception e) {
            // 카탈로그 적용 전에는 읽기 전용 계정에 권한이 없다
            latest = new Result(now, false, ClusterInspector.rootMessage(e), KafkaClients.isUnauthorized(e), List.of(), List.of(), List.of());
            log.debug("drift check failed: {}", latest.error());
        }
        return latest;
    }

    public List<ClusterBaseline.Drift> clusterDiff(ClusterInspector insp) throws Exception {
        return ClusterBaseline.diff(ClusterBaseline.expected(catalog.area()), insp.brokerConfigs());
    }

    /** K1: 클러스터 기준과 실제의 차이 (지금 다시 읽는다). */
    public Map<String, Object> clusterDiffView() throws Exception {
        ClusterInspector insp = clients.inspector();
        Map<String, String> expected = ClusterBaseline.expected(catalog.area());
        Map<Integer, Map<String, ClusterBaseline.Entry>> actual = insp.brokerConfigs();
        List<ClusterBaseline.Drift> drift = ClusterBaseline.diff(expected, actual);
        List<Map<String, Object>> rows = new ArrayList<>();
        expected.forEach((k, want) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", k);
            m.put("expected", want);
            Map<String, Object> per = new LinkedHashMap<>();
            actual.forEach((id, cfg) -> per.put(String.valueOf(id), cfg.get(k)));
            m.put("actual", per);
            m.put("ok", drift.stream().noneMatch(d -> d.key().equals(k)));
            rows.add(m);
        });
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("source", catalog.areaFile());
        out.put("checkedAt", System.currentTimeMillis());
        out.put("brokers", actual.keySet());
        out.put("driftCount", drift.size());
        out.put("drift", drift);
        out.put("items", rows);
        return out;
    }

    /**
     * 차이를 원본으로 되돌린다 (admin). 동적 설정(명령줄 도구로 바꾼 값)은 지워서 설치 기준으로 돌린다.
     * 정적 설정(server.properties)이 다른 것은 콘솔이 되돌릴 수 없어 notRevertible 로 돌려준다.
     */
    public Map<String, Object> revertCluster(List<String> keys, String reason) throws Exception {
        List<ClusterBaseline.Drift> before = clusterDiff(clients.inspector());
        List<ClusterBaseline.Drift> targets = before.stream().filter(d -> keys == null || keys.isEmpty() || keys.contains(d.key())).toList();
        List<ClusterBaseline.Drift> revertible = targets.stream().filter(ClusterBaseline.Drift::revertible).toList();
        List<Map<String, Object>> reverted = new ArrayList<>();
        String why = reason == null || reason.isBlank() ? "클러스터 기준 되돌리기" : reason;
        if (!revertible.isEmpty()) {
            try {
                clients.withSuperuser("CLUSTER_REVERT", "cluster", why, su -> {
                    ClusterInspector insp = new ClusterInspector(su);
                    // 브로커별 값을 지우면 그 밑의 클러스터 기본값이 드러날 수 있어 몇 번 되풀이한다
                    List<ClusterBaseline.Drift> todo = revertible;
                    for (int pass = 0; pass < 3 && !todo.isEmpty(); pass++) {
                        java.util.Set<String> done = new java.util.HashSet<>();
                        for (ClusterBaseline.Drift d : todo) {
                            Integer broker = "BROKER".equals(d.scope()) ? d.brokerId() : null;
                            if (!done.add(d.key() + "|" + broker)) continue;
                            insp.deleteBrokerConfig(broker, d.key());
                            Map<String, Object> r = new LinkedHashMap<>();
                            r.put("key", d.key());
                            r.put("scope", d.scope());
                            r.put("brokerId", broker);
                            r.put("before", d.actual());
                            r.put("after", d.expected());
                            reverted.add(r);
                        }
                        for (int i = 0; i < 20; i++) {
                            Thread.sleep(250);
                            todo = clusterDiff(insp).stream().filter(x -> x.revertible() && targets.stream().anyMatch(t -> t.key().equals(x.key()))).toList();
                            if (todo.isEmpty()) break;
                        }
                    }
                    return null;
                });
            } catch (Exception e) {
                audit.failed("CLUSTER_REVERT", "cluster", why, Map.of("error", ClusterInspector.rootMessage(e), "before", before, "reverted", reverted));
                throw e;
            }
        }
        List<ClusterBaseline.Drift> after = clusterDiff(clients.inspector());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("reverted", reverted);
        out.put("notRevertible", targets.stream().filter(d -> !d.revertible()).toList());
        out.put("before", before);
        out.put("remaining", after);
        out.put("driftCount", after.size());
        if (!targets.isEmpty()) {
            audit.record(AuditLog.currentUser(), AuditLog.currentRole(), "CLUSTER_REVERT", "cluster",
                    reverted.isEmpty() ? "FAILED" : "OK", why, Map.of("before", before, "after", after, "reverted", reverted));
            audit.history("CLUSTER", "클러스터 기준 되돌리기: " + reverted.size() + "건, 되돌릴 수 없음 "
                    + targets.stream().filter(d -> !d.revertible()).count() + "건", out);
        }
        check();
        return out;
    }
}
