package com.myiot.site.console;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * 경보 (스펙 04 §4.3 감시 항목, D10). 같은 종류·같은 대상의 열린 경보가 있으면 횟수만 올린다.
 * 조건: 브리지 세션 큐 50% 초과, 큐 드롭 1건 이상, 인증 실패 분당 10회 초과, ACL 거부(엣지별), STATE offline, 브리지 불통, 인증서 만료 30일 이내,
 * 라이선스 만료 30일 전부터(LICENSE_EXPIRY), 접속 수가 라이선스 한도의 80% 초과(CONN_LIMIT). 설정 어긋남(CONFIG_DRIFT)은 DriftService가 올린다.
 */
@Service
public class AlertService {
    private static final Logger log = LoggerFactory.getLogger(AlertService.class);

    private final Db db;
    private final ConsoleProperties props;
    private final EmqxClient emqx;
    private final BridgeClient bridge;
    private final BrokerOpsService ops;
    private long lastQueueDropped = -1;
    private long lastAuthFail = -1;
    private long lastAuthFailAt;
    private long lastRateLimited = -1;

    public AlertService(Db db, ConsoleProperties props, EmqxClient emqx, BridgeClient bridge, BrokerOpsService ops) {
        this.db = db;
        this.props = props;
        this.emqx = emqx;
        this.bridge = bridge;
        this.ops = ops;
    }

    public synchronized void raise(String severity, String kind, String source, String message) {
        long now = System.currentTimeMillis();
        Map<String, Object> open = db.row("select id from alert where kind = ? and coalesce(source,'') = coalesce(?,'') and acked_at is null order by id desc limit 1", kind, source);
        if (open != null) db.update("update alert set count = count + 1, last_ts = ?, message = ? where id = ?", now, message, open.get("id"));
        else {
            db.update("insert into alert(ts, last_ts, severity, kind, source, message) values (?,?,?,?,?,?)", now, now, severity, kind, source, message);
            log.warn("[alert] {} {} {} {}", severity, kind, source, message);
        }
    }

    public List<Map<String, Object>> list(Boolean open, int limit) {
        return db.rows("select * from alert where (?::boolean is null or (acked_at is null) = ?) order by last_ts desc limit ?", open, open, limit);
    }

    public long openCount() {
        return db.count("select count(*) from alert where acked_at is null");
    }

    public Map<String, Object> ack(long id, String actor) {
        if (db.update("update alert set acked_by = ?, acked_at = ? where id = ? and acked_at is null", actor, System.currentTimeMillis(), id) == 0
                && db.row("select 1 from alert where id = ?", id) == null) throw new ApiErrors.NotFound("unknown alert " + id);
        Map<String, Object> a = db.row("select * from alert where id = ?", id);
        AuditService.detail(String.valueOf(a.get("kind")) + "/" + a.get("source"), "alert acked id=" + id);
        return a;
    }

    @Scheduled(fixedDelay = 15000, initialDelay = 20000)
    void evaluate() {
        try {
            brokerChecks();
        } catch (RuntimeException e) {
            log.debug("broker alert checks skipped: {}", e.toString());
        }
        try {
            licenseChecks(ops.license());
        } catch (RuntimeException e) {
            log.debug("license alert checks skipped: {}", e.toString());
        }
        try {
            JsonNode st = bridge.statusOrNull();
            if (st == null) raise("CRIT", "BRIDGE_DOWN", props.bridgeId(), "브리지 관리 API에 닿지 않습니다");
            else if ("RUNNING".equals(st.path("phase").asText()) && !st.path("state").path("online").asBoolean())
                raise("CRIT", "STATE_OFFLINE", props.bridgeId(), "STATE offline: " + st.path("state").path("reason").asText(""));
            long now = System.currentTimeMillis();
            for (Map<String, Object> c : db.rows("select edge_node_id from cert where revoked_at is null group by edge_node_id "
                    + "having max(not_after) > ? and max(not_after) < ?", now, now + 30 * EdgeService.DAY)) {
                raise("WARN", "CERT_EXPIRING", (String) c.get("edgeNodeId"), "인증서 만료 30일 이내");
            }
        } catch (RuntimeException e) {
            log.debug("alert checks skipped: {}", e.toString());
        }
    }

    /** 라이선스 만료 30일 전부터, 접속 수 80% 초과 (스펙 04 §4.3). 판단 규칙은 License에 있다. */
    void licenseChecks(License l) {
        if (l.expiryAlarm()) {
            boolean expired = l.daysLeft() != null && l.daysLeft() < 0;
            raise(expired ? "CRIT" : "WARN", "LICENSE_EXPIRY", "broker",
                    expired ? "브로커 라이선스가 만료되었습니다" : "브로커 라이선스 만료 " + l.daysLeft() + "일 전 (" + java.time.Instant.ofEpochMilli(l.expiryAt()).toString().substring(0, 10) + ")");
        }
        if (l.connectionAlarm()) {
            raise("WARN", "CONN_LIMIT", "broker", "접속 수 " + l.connections() + " / 라이선스 한도 " + l.maxConnections() + " (" + l.usagePct() + "%, 80% 초과)");
        }
    }

    private void brokerChecks() {
        JsonNode c = emqx.getOrNull("/clients/{id}", props.bridgeId());
        if (c != null) {
            // 한도는 그 세션이 실제로 받은 값이다
            long limit = c.path("mqueue_max").asLong(0);
            long len = c.path("mqueue_len").asLong(0);
            long dropped = c.path("mqueue_dropped").asLong(0);
            if (limit > 0 && len > limit / 2) raise("WARN", "BRIDGE_QUEUE", props.bridgeId(), "브리지 세션 큐 " + len + " / " + limit + " (50% 초과)");
            if (lastQueueDropped >= 0 && dropped > lastQueueDropped) raise("CRIT", "QUEUE_DROP", props.bridgeId(), "브리지 세션 큐 드롭 " + (dropped - lastQueueDropped) + "건");
            lastQueueDropped = dropped;
        }
        JsonNode m = emqx.aggregate("/metrics");
        long now = System.currentTimeMillis();
        long authFail = m.path("authentication.failure").asLong(0) + m.path("packets.connack.auth_error").asLong(0);
        if (lastAuthFail >= 0 && now > lastAuthFailAt) {
            double perMin = (authFail - lastAuthFail) * 60000.0 / (now - lastAuthFailAt);
            if (perMin > 10) raise("WARN", "AUTH_FAILURE", "broker", "인증 실패 분당 " + Math.round(perMin) + "회");
        }
        lastAuthFail = authFail;
        lastAuthFailAt = now;
        long limited = m.path("messages.dropped.await_pubrel_timeout").asLong(0) + m.path("olp.delay.timeout").asLong(0);
        if (lastRateLimited >= 0 && limited > lastRateLimited) raise("WARN", "RATE_LIMIT", "broker", "발행률 한도 도달");
        lastRateLimited = limited;
    }
}
