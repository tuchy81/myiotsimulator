package com.myiot.hub.command;

import com.myiot.contracts.ContractVersion;
import com.myiot.contracts.IdRules;
import com.myiot.contracts.Json;
import com.myiot.contracts.KafkaHeaderNames;
import com.myiot.contracts.KafkaTopics;
import com.myiot.contracts.jws.CommandJws;
import com.myiot.contracts.payload.AuditEvent;
import com.myiot.contracts.payload.CmdAck;
import com.myiot.contracts.payload.CommandClaims;
import com.myiot.contracts.payload.DeviceState;
import com.myiot.contracts.tls.Pem;
import com.myiot.hub.asset.AssetService;
import com.myiot.hub.common.Alerts;
import com.myiot.hub.common.ApiException;
import com.myiot.hub.common.AuditLog;
import com.myiot.hub.common.HubProperties;
import com.myiot.hub.common.KafkaHeaders2;
import com.myiot.hub.common.Uuid7;
import com.myiot.hub.state.StateService;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.PrivateKey;
import java.sql.Timestamp;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * C10 명령 (01 §2.5). 게이트 체인 → Ed25519 JWS 서명 → iiot.cmd.request.{site} → 결과 수신 → 감사.
 * 서명 키는 MVP에서 로컬 파일 (2차: KMS/HSM, CommandSigner 교체).
 */
@Service
public class CommandService {
    private static final Logger log = LoggerFactory.getLogger(CommandService.class);
    static final long RECEIVED_TIMEOUT_MS = 2_000;
    static final List<String> ORDER = List.of("CREATED", "SENT", "NO_ACK", "RECEIVED", "EXECUTED", "TIMEOUT", "VERIFIED", "REJECTED", "EXPIRED");
    static final Set<String> FINAL = Set.of("VERIFIED", "REJECTED", "EXPIRED", "REJECTED_HUB");

    public record Target(String assetId, String metricId, String site, String edgeNodeId, String deviceId, String tag) {}

    public record CreateReq(Target target, String action, Object value, Integer ttlSec, String reason) {}

    private final JdbcTemplate jdbc;
    private final KafkaTemplate<String, byte[]> kafka;
    private final AssetService assets;
    private final StateService states;
    private final AuditLog auditLog;
    private final Alerts alerts;
    private final HubProperties props;
    private volatile PrivateKey signingKey;

    public CommandService(JdbcTemplate jdbc, KafkaTemplate<String, byte[]> kafka, AssetService assets, StateService states,
                          AuditLog auditLog, Alerts alerts, HubProperties props) {
        this.jdbc = jdbc;
        this.kafka = kafka;
        this.assets = assets;
        this.states = states;
        this.auditLog = auditLog;
        this.alerts = alerts;
        this.props = props;
    }

    private PrivateKey key() throws Exception {
        if (signingKey == null) signingKey = Pem.ed25519PrivateKey(Path.of(props.cmdSigningKey()));
        return signingKey;
    }

    // ---------- 생성 · 발행 ----------

    public Map<String, Object> create(CreateReq req, String user) {
        if (req.target() == null) throw ApiException.badRequest("TARGET_REQUIRED", "target is required");
        String action = req.action() == null ? "WRITE" : req.action();
        int ttl = req.ttlSec() == null ? 10 : req.ttlSec();
        if (ttl < 1 || ttl > 300) throw ApiException.badRequest("BAD_TTL", "ttlSec must be 1..300");
        UUID id = Uuid7.next();
        Target t = req.target();
        jdbc.update("""
                insert into command(command_id, site, edge_node_id, device_id, tag, asset_id, metric_id, action, value_json, ttl_sec, status, reason, requested_by)
                values (?,?,?,?,?,?,?,?,?,?, 'CREATED', ?, ?)""",
                id, t.site(), t.edgeNodeId(), t.deviceId(), t.tag(), t.assetId(), t.metricId(), action, Json.writeString(req.value()), ttl, req.reason(), user);
        audit(id, "CREATED", user, Map.of("target", String.valueOf(t), "value", String.valueOf(req.value())));

        long now = System.currentTimeMillis();
        String reject = null, detail = null;
        String site = t.site(), edge = t.edgeNodeId(), device = t.deviceId(), tag = t.tag(), assetId = t.assetId(), metricId = t.metricId();
        try {
            // 1) G1 권한은 컨트롤러 @PreAuthorize(OPERATOR)
            // 3) 역조회 (자산 키 → 장비 키). 장비 키 대상이면 정방향으로 자산 키를 찾는다(write_policy 검사용)
            if (assetId != null) {
                var b = assets.reverse(assetId, metricId, now).orElseThrow(() -> new Gate("E_NO_BINDING", "no current binding for " + t.assetId() + "/" + t.metricId()));
                edge = b.edgeNodeId();
                device = b.deviceId();
                tag = b.sourceMetric();
                site = jdbc.queryForList("select site_code from edge_node where edge_node_id = ?", String.class, edge).stream().findFirst()
                        .orElseThrow(() -> new Gate("E_NO_BINDING", "edge " + b.edgeNodeId() + " is not registered"));
            } else {
                if (!IdRules.isNodeId(site) || !IdRules.isNodeId(edge) || !IdRules.isNodeId(device) || !IdRules.isMetricName(tag)) {
                    throw new Gate("E_TARGET", "target must be {assetId, metricId} or valid {site, edgeNodeId, deviceId, tag}");
                }
                var b = assets.forward(edge, device, tag, now);
                if (b.isPresent()) {
                    assetId = b.get().assetId();
                    metricId = b.get().metricId();
                }
            }
            // 2) 킬 스위치
            if (killSwitchOn("GLOBAL") || killSwitchOn(site)) throw new Gate("E_KILL_SWITCH", "kill switch is on");
            // 4) write_policy
            if (assetId == null) throw new Gate("E_POLICY", "no asset binding for target, write_policy cannot be evaluated");
            var pol = jdbc.queryForList("select * from write_policy where asset_id = ? and metric_id = ? and enabled", assetId, metricId);
            if (pol.isEmpty()) throw new Gate("E_POLICY", assetId + "/" + metricId + " is not writable");
            if (req.value() instanceof Number n) {
                Double min = (Double) pol.get(0).get("min_value"), max = (Double) pol.get(0).get("max_value");
                if ((min != null && n.doubleValue() < min) || (max != null && n.doubleValue() > max)) {
                    throw new Gate("E_POLICY", "value " + n + " outside " + min + "~" + max);
                }
            } else if (pol.get(0).get("min_value") != null || pol.get(0).get("max_value") != null) {
                throw new Gate("E_POLICY", "numeric value required");
            }
            // 5) 대상 상태
            Optional<DeviceState> st = states.edge(site, edge);
            if (st.isEmpty() || st.get().state() != DeviceState.State.ONLINE) {
                throw new Gate("E_TARGET_OFFLINE", "edge " + edge + " is " + st.map(s -> s.state().name()).orElse("UNKNOWN"));
            }
        } catch (Gate g) {
            reject = g.code;
            detail = g.getMessage();
        }
        jdbc.update("update command set site = ?, edge_node_id = ?, device_id = ?, tag = ?, asset_id = ?, metric_id = ?, updated_at = now() where command_id = ?",
                site, edge, device, tag, assetId, metricId, id);
        if (reject != null) {
            jdbc.update("update command set status = 'REJECTED_HUB', reason_code = ?, updated_at = now() where command_id = ?", reject, id);
            audit(id, "REJECTED_HUB", user, Map.of("reasonCode", reject, "detail", detail));
            return get(id);
        }

        // 6) 서명 · 7) 발행
        long iat = now / 1000;
        CommandClaims claims = new CommandClaims(id.toString(), site, edge, device, tag, action, req.value(), assetId, metricId, iat, iat + ttl, user);
        String jws;
        try {
            jws = CommandJws.sign(claims, key(), props.cmdKid());
            ProducerRecord<String, byte[]> rec = new ProducerRecord<>(KafkaTopics.cmdRequest(site), device, jws.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            rec.headers().add(KafkaHeaderNames.EDGE_NODE_ID, KafkaHeaders2.utf8(edge));
            rec.headers().add(KafkaHeaderNames.COMMAND_ID, KafkaHeaders2.utf8(id));
            rec.headers().add(KafkaHeaderNames.CONTRACT_VER, KafkaHeaders2.utf8(ContractVersion.CURRENT));
            kafka.send(rec).get(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            log.error("command {} publish failed", id, e);
            jdbc.update("update command set status = 'REJECTED_HUB', reason_code = 'E_PUBLISH', updated_at = now() where command_id = ?", id);
            audit(id, "REJECTED_HUB", user, Map.of("reasonCode", "E_PUBLISH", "detail", e.toString()));
            return get(id);
        }
        jdbc.update("update command set status = 'SENT', jws = ?, sent_at = now(), updated_at = now() where command_id = ?", jws, id);
        audit(id, "SENT", user, Map.of("site", site, "target", (assetId == null ? edge + "/" + device + "/" + tag : assetId + "/" + metricId), "value", String.valueOf(req.value())));
        return get(id);
    }

    private static final class Gate extends Exception {
        final String code;

        Gate(String code, String msg) {
            super(msg);
            this.code = code;
        }
    }

    // ---------- 결과 수신 ----------

    @KafkaListener(id = "hub-c10-result", groupId = "hub-c10-result", topics = KafkaTopics.CMD_RESULT)
    public void onResult(ConsumerRecord<String, byte[]> rec) {
        try {
            CmdAck ack = Json.read(rec.value(), CmdAck.class);
            UUID id = UUID.fromString(ack.commandId());
            var rows = jdbc.queryForList("select status from command where command_id = ?", id);
            if (rows.isEmpty()) {
                log.warn("ack for unknown command {}", id);
                return;
            }
            int n = jdbc.update("""
                    insert into command_stage(command_id, stage, reason_code, readback_value, edge_ts, plc_ts) values (?,?,?,?,?,?)
                    on conflict (command_id, stage) do nothing""",
                    id, ack.stage().name(), ack.reasonCode(), ack.readbackValue() == null ? null : String.valueOf(ack.readbackValue()), ack.edgeTs(), ack.plcTs());
            if (n == 0) return; // 중복 ACK (멱등)
            String cur = (String) rows.get(0).get("status");
            String next = ack.stage().name();
            if (!FINAL.contains(cur) && ORDER.indexOf(next) > ORDER.indexOf(cur)) {
                jdbc.update("update command set status = ?, reason_code = coalesce(?, reason_code), updated_at = now() where command_id = ?", next, ack.reasonCode(), id);
            }
            audit(id, "ACK_" + next, "edge", ack.reasonCode() == null ? Map.of() : Map.of("reasonCode", ack.reasonCode()));
            if ("REJECTED".equals(next)) alerts.add("warning", "C10", "command " + id + " rejected by edge: " + ack.reasonCode());
        } catch (Exception e) {
            log.warn("bad cmd.result {}-{}@{}: {}", rec.topic(), rec.partition(), rec.offset(), e.toString());
        }
    }

    /** SENT 2초 내 RECEIVED 없으면 NO_ACK, RECEIVED 후 ttl+5초 내 최종 stage 없으면 TIMEOUT. */
    @Scheduled(fixedDelay = 1_000)
    public void timeouts() {
        List<UUID> noAck = jdbc.queryForList(
                "select command_id from command where status = 'SENT' and sent_at < now() - (? * interval '1 millisecond')", UUID.class, RECEIVED_TIMEOUT_MS);
        for (UUID id : noAck) {
            if (jdbc.update("update command set status = 'NO_ACK', updated_at = now() where command_id = ? and status = 'SENT'", id) > 0) {
                audit(id, "NO_ACK", "system", Map.of());
                alerts.add("warning", "C10", "command " + id + " NO_ACK");
            }
        }
        List<UUID> timeout = jdbc.queryForList(
                "select command_id from command where status in ('RECEIVED','EXECUTED') and sent_at < now() - ((ttl_sec + 5) * interval '1 second')", UUID.class);
        for (UUID id : timeout) {
            if (jdbc.update("update command set status = 'TIMEOUT', updated_at = now() where command_id = ? and status in ('RECEIVED','EXECUTED')", id) > 0) {
                audit(id, "TIMEOUT", "system", Map.of());
            }
        }
    }

    // ---------- 조회 ----------

    public List<Map<String, Object>> list(String site, String status, Timestamp from, Timestamp to, int limit) {
        StringBuilder sql = new StringBuilder("select command_id, site, edge_node_id, device_id, tag, asset_id, metric_id, action, value_json, ttl_sec, status, reason_code, requested_by, created_at, sent_at, updated_at from command where 1=1");
        List<Object> args = new ArrayList<>();
        if (site != null) { sql.append(" and site = ?"); args.add(site); }
        if (status != null) { sql.append(" and status = ?"); args.add(status); }
        if (from != null) { sql.append(" and created_at >= ?"); args.add(from); }
        if (to != null) { sql.append(" and created_at < ?"); args.add(to); }
        sql.append(" order by created_at desc limit ?");
        args.add(Math.min(Math.max(limit, 1), 500));
        return jdbc.queryForList(sql.toString(), args.toArray());
    }

    public Map<String, Object> get(UUID id) {
        var l = jdbc.queryForList("select * from command where command_id = ?", id);
        if (l.isEmpty()) throw ApiException.notFound("command " + id);
        Map<String, Object> m = new LinkedHashMap<>(l.get(0));
        m.put("stages", jdbc.queryForList("select stage, reason_code, readback_value, edge_ts, plc_ts, received_at from command_stage where command_id = ? order by received_at, id", id));
        if (m.get("jws") != null) m.put("jwsDecoded", CommandJws.decodeUnverified((String) m.get("jws")));
        return m;
    }

    /** 최근 24시간 명령 결과 집계 (대시보드). */
    public Map<String, Object> stats24h() {
        Map<String, Object> m = new LinkedHashMap<>();
        jdbc.query("select status, count(*) c from command where created_at > now() - interval '24 hours' group by status",
                rs -> { m.put(rs.getString("status"), rs.getLong("c")); });
        return m;
    }

    // ---------- 킬 스위치 · write_policy ----------

    public boolean killSwitchOn(String scope) {
        var l = jdbc.queryForList("select enabled from kill_switch where scope = ?", Boolean.class, scope);
        return !l.isEmpty() && Boolean.TRUE.equals(l.get(0));
    }

    public List<Map<String, Object>> killSwitches() {
        return jdbc.queryForList("select * from kill_switch order by scope");
    }

    public Map<String, Object> setKillSwitch(String scope, boolean enabled, String user) {
        if (!"GLOBAL".equals(scope) && !IdRules.isNodeId(scope)) throw ApiException.badRequest("BAD_SCOPE", "scope must be GLOBAL or a site code");
        jdbc.update("""
                insert into kill_switch(scope, enabled, updated_by, updated_at) values (?,?,?, now())
                on conflict (scope) do update set enabled = excluded.enabled, updated_by = excluded.updated_by, updated_at = now()""",
                scope, enabled, user);
        auditLog.record("KILL_SWITCH", scope, Map.of("enabled", enabled));
        alerts.add(enabled ? "warning" : "info", "C10", "kill switch " + scope + (enabled ? " ON" : " OFF") + " by " + user);
        return jdbc.queryForMap("select * from kill_switch where scope = ?", scope);
    }

    public List<Map<String, Object>> writePolicies() {
        return jdbc.queryForList("select * from write_policy order by asset_id, metric_id");
    }

    public Map<String, Object> upsertWritePolicy(String assetId, String metricId, Double min, Double max, boolean enabled) {
        jdbc.update("""
                insert into write_policy(asset_id, metric_id, min_value, max_value, enabled) values (?,?,?,?,?)
                on conflict (asset_id, metric_id) do update set min_value = excluded.min_value, max_value = excluded.max_value, enabled = excluded.enabled""",
                assetId, metricId, min, max, enabled);
        auditLog.record("WRITE_POLICY", assetId + "/" + metricId, Map.of("min", String.valueOf(min), "max", String.valueOf(max), "enabled", enabled));
        return jdbc.queryForMap("select * from write_policy where asset_id = ? and metric_id = ?", assetId, metricId);
    }

    public Map<String, Object> signingKey() throws Exception {
        Path pub = Path.of(props.cmdPublicKeyPath());
        return Map.of("kid", props.cmdKid(), "alg", "EdDSA", "publicKeyPem", Files.exists(pub) ? Files.readString(pub) : "(public key file not found: " + pub + ")");
    }

    private void audit(UUID id, String event, String actor, Map<String, Object> detail) {
        AuditEvent e = new AuditEvent(id.toString(), event, actor, System.currentTimeMillis(), detail);
        kafka.send(KafkaTopics.CMD_AUDIT, id.toString(), Json.write(e));
    }
}
