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

    /** 경보 문구에 넣는 시각의 시간대. 화면이 한국 시간으로 보여 주므로 문구도 KST 로 쓰고 시간대를 적는다 (컨테이너 시간대는 UTC). */
    public static final java.time.ZoneId ALERT_ZONE = java.time.ZoneId.of("Asia/Seoul");
    private static final java.time.format.DateTimeFormatter ALERT_TIME = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss 'KST'");

    /** 경보 문구용 시각: "2026-12-31 16:26:27 KST". */
    public static String fmtTime(long epochMs) {
        return ALERT_TIME.format(java.time.Instant.ofEpochMilli(epochMs).atZone(ALERT_ZONE));
    }

    private final ClusterService cluster;
    private final GroupService groups;
    private final HealthWatcher health;
    private final CatalogService catalog;
    private final SiteRepository sites;
    private final JdbcTemplate jdbc;
    private final AuditLog audit;
    private final com.myiot.kafkaconsole.drift.DriftService drift;
    private final CertService certs;
    private final UsageService usage;
    private final AdminUseDetector adminUse;
    private volatile long urpSince;
    private volatile int topicDrift = -1, aclDrift = -1, clusterDrift = -1;
    private volatile long evaluatedAt;
    /** 긴급 변경은 24시간 안에 원본에 반영하거나 되돌려야 한다 (스펙 05 §5.2). 그보다 오래된 어긋남 경보는 CRIT 로 올린다. */
    public static final long DRIFT_GRACE_MS = 24 * 3_600_000L;
    private static final java.util.Set<String> DRIFT_RULES = java.util.Set.of("CATALOG_DRIFT", "CLUSTER_BASELINE_DRIFT");

    public AlertService(ClusterService cluster, GroupService groups, HealthWatcher health, CatalogService catalog,
                        SiteRepository sites, JdbcTemplate jdbc, AuditLog audit, com.myiot.kafkaconsole.drift.DriftService drift,
                        CertService certs, UsageService usage, AdminUseDetector adminUse) {
        this.drift = drift;
        this.certs = certs;
        this.usage = usage;
        this.adminUse = adminUse;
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

    public int clusterDrift() { return clusterDrift; }

    public Long driftCheckedAt() {
        var r = drift.latest();
        return r == null ? null : r.checkedAt();
    }

    public long evaluatedAt() { return evaluatedAt; }

    /** 어긋남 검사 결과가 달라지면 30초 주기를 기다리지 않고 바로 평가한다 (스펙 05 §5.1 "5분 이내 경보"). */
    @org.springframework.context.event.EventListener
    public void onDriftChanged(com.myiot.kafkaconsole.drift.DriftService.Changed e) {
        evaluate();
    }

    @Scheduled(fixedDelay = 30_000, initialDelay = 20_000)
    public synchronized void evaluate() {
        long now = System.currentTimeMillis();
        Map<String, Cond> firing = new LinkedHashMap<>();
        ClusterService.Snapshot s = cluster.snapshot();
        // 평소 계정(kafka-console)에 읽기 권한이 없다: 카탈로그를 적용하기 전이면 정상이고, 적용한 뒤라면 누가 권한을 거둔 것이다.
        // (브로커 목록은 권한 없이도 보이므로 어긋남 검사의 결과로 판단한다)
        com.myiot.kafkaconsole.drift.DriftService.Result probe = drift.latest();
        if ((!s.ok() && s.unauthorized()) || (probe != null && !probe.ok() && probe.unauthorized())) {
            Integer installed = jdbc.queryForObject("select count(*) from apply_history where kind = 'INSTALL'", Integer.class);
            if (installed != null && installed > 0) {
                firing.put("CONSOLE_UNAUTHORIZED|kafka-console", new Cond("CRIT", "콘솔의 읽기 전용 계정(kafka-console)에 권한이 없습니다. 계정·ACL 화면에서 차이를 적용하세요: "
                        + (probe != null && probe.error() != null ? probe.error() : s.error())));
            }
        }
        if (!s.ok() && s.unauthorized()) {
            // 위에서 처리했다
        } else if (!s.ok()) {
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
            // 원본과의 어긋남 (스펙 05 §5.1): 어긋남 검사(DriftService)가 주기마다 본 결과를 쓴다
            com.myiot.kafkaconsole.drift.DriftService.Result dr = drift.latest();
            if (dr != null && dr.ok()) {
                List<CatalogDiff.Drift> td = dr.topics();
                topicDrift = td.size();
                if (!td.isEmpty()) {
                    firing.put("CATALOG_DRIFT|topics", new Cond("WARN", "토픽 카탈로그 차이 " + td.size() + "건: "
                            + String.join(", ", td.stream().limit(5).map(d -> d.topic() + "(" + d.kind() + (d.key() == null ? "" : " " + d.key()) + ")").toList())));
                }
                List<AclDiff.Drift> ad = dr.acls();
                aclDrift = ad.size();
                if (!ad.isEmpty()) {
                    firing.put("CATALOG_DRIFT|acls", new Cond("WARN", "ACL 카탈로그 차이 " + ad.size() + "건: "
                            + String.join(", ", ad.stream().limit(5).map(d -> d.rule().principal() + "(" + (d.category() == null ? d.kind() : d.category()) + ")").distinct().toList())));
                }
                // 클러스터 기준 어긋남: 1건 이상 (§6.4)
                clusterDrift = dr.cluster().size();
                if (!dr.cluster().isEmpty()) {
                    firing.put("CLUSTER_BASELINE_DRIFT|cluster", new Cond("CRIT", "클러스터 기준 어긋남 " + dr.cluster().size() + "건: "
                            + String.join(", ", dr.cluster().stream().map(d -> d.key() + "=" + d.actual() + " (기준 " + d.expected() + ")").distinct().limit(5).toList())));
                }
            }
            // 토픽 크기 급증: 7일 평균의 2배 초과 (§6.4)
            try {
                for (Map<String, Object> u : usage.usage()) {
                    if (Boolean.TRUE.equals(u.get("surge"))) {
                        firing.put("TOPIC_SIZE_SURGE|" + u.get("topic"), new Cond("WARN", "토픽 " + u.get("topic") + " 크기 " + u.get("sizeBytes")
                                + " 바이트 — 7일 평균(" + u.get("avg7dBytes") + ")의 " + u.get("ratio") + "배"));
                    }
                }
            } catch (Exception e) {
                log.debug("usage evaluation failed: {}", e.toString());
            }
        }
        // 인증서 만료: 30일 전부터 (브로커 리스너, 브리지. 콘솔 자신의 인증서도 같이 본다) (§6.4)
        try {
            for (Map<String, Object> c : certs.list(false)) {
                String st = String.valueOf(c.get("state"));
                if (!"WARN".equals(st) && !"EXPIRED".equals(st)) continue;
                firing.put("CERT_EXPIRY|" + c.get("name"), new Cond("EXPIRED".equals(st) ? "CRIT" : "WARN",
                        "인증서 " + c.get("name") + ("EXPIRED".equals(st) ? " 가 만료됐습니다" : " 만료 " + c.get("daysLeft") + "일 전")
                                + " (만료 " + fmtTime(((Number) c.get("notAfter")).longValue()) + ", " + c.get("subject") + ")"));
            }
        } catch (Exception e) {
            log.debug("cert evaluation failed: {}", e.toString());
        }
        // 관리자 계정 사용: 콘솔 밖에서 1회 이상 (§5.2, §6.4)
        try {
            Map<String, Object> au = adminUse.recent();
            long hits = ((Number) au.get("hits")).longValue();
            if (hits > 0) {
                firing.put("ADMIN_ACCOUNT_USE|cluster", new Cond("CRIT", "관리자 계정이 콘솔 밖에서 쓰였습니다: 요청 " + hits + "건, 마지막 "
                        + fmtTime(((Number) au.get("lastAt")).longValue()) + ", 주소 " + au.get("hosts") + ", 요청 종류 " + au.get("requests")
                        + ". 사용자·사유를 확인해 기록하세요"));
            }
        } catch (Exception e) {
            log.debug("admin use evaluation failed: {}", e.toString());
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
                            + (last == null ? "" : " (마지막 " + fmtTime(last) + ")")));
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
            List<Map<String, Object>> open = jdbc.queryForList("select id, rule, target, first_at from alert where state = 'FIRING'");
            for (Map<String, Object> row : open) {
                String key = row.get("rule") + "|" + row.get("target");
                Cond c = firing.remove(key);
                if (c != null && DRIFT_RULES.contains(String.valueOf(row.get("rule"))) && row.get("first_at") instanceof Timestamp f
                        && System.currentTimeMillis() - f.getTime() > DRIFT_GRACE_MS) {
                    c = new Cond("CRIT", c.message() + " — 24시간이 넘었습니다. 원본에 반영하거나 되돌리세요 (스펙 05 §5.2)");
                }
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
                Map.of("rule", "CATALOG_DRIFT", "label", "카탈로그 차이", "condition", "1건 이상 (24시간 넘으면 CRIT)"),
                Map.of("rule", "CLUSTER_BASELINE_DRIFT", "label", "클러스터 기준 어긋남", "condition", "1건 이상"),
                Map.of("rule", "CERT_EXPIRY", "label", "인증서 만료 (브로커 리스너, 브리지)", "condition", "30일 전부터"),
                Map.of("rule", "ADMIN_ACCOUNT_USE", "label", "관리자 계정 사용", "condition", "콘솔 밖에서 1회 이상 (24시간 유지)"),
                Map.of("rule", "TOPIC_SIZE_SURGE", "label", "토픽 크기 급증", "condition", "7일 평균의 2배 초과"),
                Map.of("rule", "CONSOLE_UNAUTHORIZED", "label", "콘솔 계정 권한 없음", "condition", "카탈로그 적용 뒤 kafka-console 의 읽기 권한이 사라짐"),
                Map.of("rule", "CLUSTER_UNREACHABLE", "label", "클러스터 연결", "condition", "AdminClient 연결 실패"));
    }
}
