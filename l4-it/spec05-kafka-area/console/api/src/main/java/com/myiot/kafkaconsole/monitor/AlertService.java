package com.myiot.kafkaconsole.monitor;

import com.myiot.contracts.KafkaTopics;
import com.myiot.kafkaarea.catalog.AclDiff;
import com.myiot.kafkaarea.catalog.CatalogDiff;
import com.myiot.kafkaarea.catalog.ClusterInspector;
import com.myiot.kafkaconsole.catalog.CatalogService;
import com.myiot.kafkaconsole.common.ApiException;
import com.myiot.kafkaconsole.common.AuditLog;
import com.myiot.kafkaconsole.site.SiteRepository;
import java.sql.Timestamp;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/** 경보 규칙 평가 (스펙 05 §6.4). 30초마다 평가해 alert 테이블에 발생·해소를 남긴다. */
@Service
public class AlertService {
    private static final Logger log = LoggerFactory.getLogger(AlertService.class);
    public static final long URP_HOLD_MS = 5 * 60_000L;          // 복제 부족 5분 지속
    public static final double DISK_PCT = 70.0;                  // 디스크 사용률 70% 초과
    public static final long LAG_SECONDS = 60;                   // 컨슈머 랙 60초 초과
    public static final long SITE_SILENT_MS = 5 * 60_000L;       // health 5분 무수신
    public static final long RATIO_WINDOW_MS = 5 * 60_000L;      // DLQ·미매핑 비율 창
    public static final double RATIO_PCT = 1.0;                  // 1% 초과

    private record Cond(String severity, String message) {}

    private final ClusterService cluster;
    private final GroupService groups;
    private final HealthWatcher health;
    private final CatalogService catalog;
    private final SiteRepository sites;
    private final JdbcTemplate jdbc;
    private final AuditLog audit;
    private volatile long urpSince;
    private volatile int topicDrift = -1, aclDrift = -1;
    private volatile long evaluatedAt;

    public AlertService(ClusterService cluster, GroupService groups, HealthWatcher health, CatalogService catalog,
                        SiteRepository sites, JdbcTemplate jdbc, AuditLog audit) {
        this.cluster = cluster;
        this.groups = groups;
        this.health = health;
        this.catalog = catalog;
        this.sites = sites;
        this.jdbc = jdbc;
        this.audit = audit;
    }

    public int topicDrift() { return topicDrift; }

    public int aclDrift() { return aclDrift; }

    public long evaluatedAt() { return evaluatedAt; }

    @Scheduled(fixedDelay = 30_000, initialDelay = 20_000)
    public synchronized void evaluate() {
        long now = System.currentTimeMillis();
        Map<String, Cond> firing = new LinkedHashMap<>();
        ClusterService.Snapshot s = cluster.snapshot();
        if (!s.ok()) {
            firing.put("CLUSTER_UNREACHABLE|cluster", new Cond("CRIT", "클러스터에 연결할 수 없습니다: " + s.error()));
        } else {
            // 브로커 중단: 1대 이상
            int down = s.expectedBrokers() - s.brokers().size();
            if (down > 0) firing.put("BROKER_DOWN|cluster", new Cond("CRIT", "브로커 " + down + "대 중단 (정상 " + s.brokers().size() + "/" + s.expectedBrokers() + ")"));
            // 복제 부족 파티션: 1개 이상 5분 지속
            if (s.underReplicated() > 0) {
                if (urpSince == 0) urpSince = now;
                if (now - urpSince >= URP_HOLD_MS) {
                    firing.put("UNDER_REPLICATED|cluster", new Cond("CRIT", "복제 부족 파티션 " + s.underReplicated() + "개가 5분 넘게 지속 ("
                            + String.join(", ", s.underReplicatedPartitions().stream().limit(5).toList()) + " …)"));
                }
            } else {
                urpSince = 0;
            }
            // 디스크 사용률 70% 초과
            for (ClusterService.Broker b : s.brokers()) {
                if (b.diskUsedPct() != null && b.diskUsedPct() > DISK_PCT) {
                    firing.put("DISK_USAGE|broker-" + b.id(), new Cond("WARN", "브로커 " + b.id() + " 디스크 사용률 " + b.diskUsedPct() + "%"));
                }
            }
            // DLQ·미매핑 비율: 5분 창에서 1% 초과 (2차부터 의미 있음)
            for (String site : sites.activeCodes()) {
                long[] raw = cluster.delta(KafkaTopics.raw(site), RATIO_WINDOW_MS);
                if (raw == null || raw[1] <= 0) continue;
                ratio(firing, "DLQ_RATIO", "DLQ", site, cluster.delta(KafkaTopics.dlq(site), RATIO_WINDOW_MS), raw[1]);
                ratio(firing, "UNMAPPED_RATIO", "미매핑", site, cluster.delta(KafkaTopics.unmapped(site), RATIO_WINDOW_MS), raw[1]);
            }
            // 카탈로그 차이: 1건 이상
            try {
                List<CatalogDiff.Drift> td = catalog.topicDiff();
                topicDrift = td.size();
                if (!td.isEmpty()) {
                    firing.put("CATALOG_DRIFT|topics", new Cond("WARN", "토픽 카탈로그 차이 " + td.size() + "건: "
                            + String.join(", ", td.stream().limit(5).map(d -> d.topic() + "(" + d.kind() + ")").toList())));
                }
                List<AclDiff.Drift> ad = catalog.aclDiff();
                aclDrift = ad.size();
                if (!ad.isEmpty()) {
                    firing.put("CATALOG_DRIFT|acls", new Cond("WARN", "ACL 카탈로그 차이 " + ad.size() + "건: "
                            + String.join(", ", ad.stream().limit(5).map(d -> d.rule().principal() + "(" + d.kind() + ")").distinct().toList())));
                }
            } catch (Exception e) {
                log.debug("drift evaluation failed: {}", ClusterInspector.rootMessage(e));
            }
        }
        // 컨슈머 랙 60초 초과
        for (Map<String, Object> g : groups.cached()) {
            Number sec = (Number) g.get("lagSeconds");
            if (sec != null && sec.longValue() > LAG_SECONDS) {
                firing.put("CONSUMER_LAG|" + g.get("groupId"), new Cond("WARN", "컨슈머 그룹 " + g.get("groupId") + " 랙 " + sec + "초 (" + g.get("totalLag") + "건)"));
            }
        }
        // 사이트 무수신: iiot.device.health 에 5분간 그 사이트 레코드 없음 (한 번이라도 수신한 사이트만)
        long since = health.watchingSince();
        if (since > 0 && now - since > SITE_SILENT_MS) {
            for (Map<String, Object> row : sites.all()) {
                if (!"ACTIVE".equals(row.get("status")) || row.get("first_received_at") == null) continue;
                String site = (String) row.get("site_code");
                Long last = health.lastHealth(site);
                if (last == null || now - last > SITE_SILENT_MS) {
                    firing.put("SITE_SILENT|" + site, new Cond("WARN", "사이트 " + site + " 의 health 레코드가 5분 넘게 없습니다"
                            + (last == null ? "" : " (마지막 " + new Timestamp(last) + ")")));
                }
            }
        }
        sync(firing);
        evaluatedAt = now;
    }

    private static void ratio(Map<String, Cond> firing, String rule, String label, String site, long[] d, long rawDelta) {
        if (d == null || d[1] <= 0) return;
        double pct = d[1] * 100.0 / rawDelta;
        if (pct > RATIO_PCT) {
            firing.put(rule + "|" + site, new Cond("WARN", "사이트 " + site + " " + label + " 비율 " + Math.round(pct * 10) / 10.0 + "% (5분, "
                    + d[1] + "/" + rawDelta + "건)"));
        }
    }

    private void sync(Map<String, Cond> firing) {
        try {
            List<Map<String, Object>> open = jdbc.queryForList("select id, rule, target from alert where state = 'FIRING'");
            for (Map<String, Object> row : open) {
                String key = row.get("rule") + "|" + row.get("target");
                Cond c = firing.remove(key);
                if (c == null) {
                    jdbc.update("update alert set state = 'RESOLVED', resolved_at = now() where id = ?", row.get("id"));
                } else {
                    jdbc.update("update alert set last_at = now(), message = ?, severity = ? where id = ?", c.message(), c.severity(), row.get("id"));
                }
            }
            firing.forEach((key, c) -> {
                int i = key.indexOf('|');
                jdbc.update("insert into alert(rule, target, severity, message, state) values (?,?,?,?, 'FIRING')",
                        key.substring(0, i), key.substring(i + 1), c.severity(), c.message());
                log.warn("경보 발생 {}: {}", key, c.message());
            });
        } catch (Exception e) {
            log.warn("alert sync failed: {}", e.toString());
        }
    }

    public List<Map<String, Object>> list(String state, int limit) {
        if (state == null || state.isBlank()) {
            return jdbc.queryForList("select * from alert order by (state = 'FIRING') desc, last_at desc limit ?", Math.min(Math.max(limit, 1), 1000));
        }
        return jdbc.queryForList("select * from alert where state = ? order by last_at desc limit ?", state, Math.min(Math.max(limit, 1), 1000));
    }

    public List<Map<String, Object>> firing() {
        return jdbc.queryForList("select * from alert where state = 'FIRING' order by severity, first_at");
    }

    /** 경보 확인 처리. 확인해도 조건이 풀릴 때까지 FIRING 으로 남는다. */
    public Map<String, Object> ack(long id) {
        int n = jdbc.update("update alert set acked_by = ?, acked_at = now() where id = ?", AuditLog.currentUser(), id);
        if (n == 0) throw ApiException.notFound("경보 " + id);
        Map<String, Object> row = jdbc.queryForMap("select * from alert where id = ?", id);
        audit.ok("ALERT_ACK", row.get("rule") + "|" + row.get("target"), Map.of("id", id));
        return row;
    }

    /** 규칙 표 (화면 안내용). */
    public static List<Map<String, String>> rules() {
        return List.of(
                Map.of("rule", "UNDER_REPLICATED", "label", "복제 부족 파티션", "condition", "1개 이상 5분 지속"),
                Map.of("rule", "BROKER_DOWN", "label", "브로커 중단", "condition", "1대 이상"),
                Map.of("rule", "DISK_USAGE", "label", "디스크 사용률", "condition", "70% 초과"),
                Map.of("rule", "CONSUMER_LAG", "label", "컨슈머 랙", "condition", "60초 초과"),
                Map.of("rule", "SITE_SILENT", "label", "사이트 무수신", "condition", "iiot.device.health 에 5분간 그 사이트 레코드 없음"),
                Map.of("rule", "DLQ_RATIO", "label", "DLQ 비율", "condition", "5분 창에서 1% 초과 (2차부터 의미 있음)"),
                Map.of("rule", "UNMAPPED_RATIO", "label", "미매핑 비율", "condition", "5분 창에서 1% 초과 (2차부터 의미 있음)"),
                Map.of("rule", "CATALOG_DRIFT", "label", "카탈로그 차이", "condition", "1건 이상"),
                Map.of("rule", "CLUSTER_UNREACHABLE", "label", "클러스터 연결", "condition", "AdminClient 연결 실패"));
    }
}
