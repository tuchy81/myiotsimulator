package com.myiot.site.console;

import com.fasterxml.jackson.databind.JsonNode;
import com.myiot.contracts.BundleSpec;
import com.myiot.contracts.IdRules;
import com.myiot.contracts.Json;
import com.myiot.contracts.tls.Pem;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

/** 간이 레지스트리 (스펙 04 §8.3, 1차 한정): 엣지 등록, 토큰, 엣지 설정 편집·검증·게시, JSON 내보내기. */
@Service
public class EdgeService {
    /** edge_node_id 형식: {부서코드}-EDGE-{3자리} (스펙 00 §2). */
    static final Pattern EDGE_ID = Pattern.compile("^[A-Z0-9]+(-[A-Z0-9]+)*-EDGE-[0-9]{3}$");
    static final long DAY = 86_400_000L;

    private final ConsoleProperties props;
    private final Db db;
    /** 등록 대기 화면 (B14 (6)): 남은 시간이 이보다 짧은 미사용 토큰은 "만료 임박". */
    static final long EXPIRING_MS = 4 * 3_600_000L;

    private final BridgeClient bridge;
    private final Revocation revocation;
    private final DriverService drivers;

    public EdgeService(ConsoleProperties props, Db db, BridgeClient bridge, Revocation revocation, DriverService drivers) {
        this.props = props;
        this.db = db;
        this.bridge = bridge;
        this.revocation = revocation;
        this.drivers = drivers;
    }

    public List<Map<String, Object>> list() {
        long now = System.currentTimeMillis();
        Map<String, JsonNode> live = bridge.edges();
        List<Map<String, Object>> out = new ArrayList<>();
        java.util.Set<String> known = new java.util.HashSet<>();
        for (Map<String, Object> e : db.rows("select * from edge order by edge_node_id")) {
            known.add((String) e.get("edgeNodeId"));
            out.add(row(e, live.get((String) e.get("edgeNodeId")), now));
        }
        // 등록값은 없지만 브리지가 본 엣지(개발 CA로 직접 만든 스텁, 예외 어댑터의 가상 엣지)도 보여준다
        for (Map.Entry<String, JsonNode> l : live.entrySet()) {
            if (known.contains(l.getKey())) continue;
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("edgeNodeId", l.getKey());
            e.put("status", l.getKey().startsWith("EXT-") ? "VIRTUAL" : "UNREGISTERED");
            out.add(row(e, l.getValue(), now));
        }
        return out;
    }

    public Map<String, Object> require(String edge) {
        Map<String, Object> e = db.row("select * from edge where edge_node_id = ?", edge);
        if (e == null) throw new ApiErrors.NotFound("등록되지 않은 엣지: " + edge);
        return e;
    }

    public Map<String, Object> get(String edge) {
        Map<String, Object> e = db.row("select * from edge where edge_node_id = ?", edge);
        JsonNode live = bridge.edges().get(edge);
        if (e == null) {
            if (live == null) throw new ApiErrors.NotFound("등록되지 않은 엣지: " + edge);
            e = new LinkedHashMap<>();
            e.put("edgeNodeId", edge);
            e.put("status", edge.startsWith("EXT-") ? "VIRTUAL" : "UNREGISTERED");
        }
        return row(e, live, System.currentTimeMillis());
    }

    public Map<String, Object> detail(String edge) {
        long now = System.currentTimeMillis();
        Map<String, Object> m = get(edge);
        JsonNode d = bridge.edgeOrNull(edge);
        m.put("devices", d == null ? List.of() : d.path("devices"));
        m.put("lifecycle", d == null ? List.of() : d.path("lifecycle"));
        m.put("health", d == null || d.path("health").isNull() ? null : d.path("health"));
        m.put("healthTrend", d == null ? List.of() : d.path("healthTrend"));
        m.put("tokens", tokens(edge, now));
        m.put("codes", codes(edge, now));
        m.put("publishes", db.rows("select id, digest, reference, signature_tag, published_at, published_by from config_publish where edge_node_id = ? order by id desc limit 50", edge));
        m.put("certs", certs(edge, now));
        return m;
    }

    /** DB 등록값 + 브리지가 본 상태(온라인, BIRTH, seq 오류, 저널, 배포 리비전) + 인증서·토큰 상태. */
    private Map<String, Object> row(Map<String, Object> e, JsonNode live, long now) {
        String id = (String) e.get("edgeNodeId");
        Map<String, Object> m = new LinkedHashMap<>();
        for (String k : List.of("edgeNodeId", "ring", "org", "description", "status", "registeredAt", "registeredBy")) m.put(k, e.get(k));
        m.put("online", live != null && live.path("online").asBoolean(false));
        m.put("lastBirthTs", num(live, "lastBirthTs"));
        m.put("lastSeenTs", num(live, "lastSeenTs"));
        m.put("seqErrors", live == null ? 0 : live.path("seqErrors").asLong(0));
        m.put("deviceCount", live == null ? 0 : live.path("deviceCount").asInt(0));
        m.put("journalState", text(live, "journalState"));
        m.put("deployRev", text(live, "deployRev"));
        Map<String, Object> cert = db.row("select not_after from cert where edge_node_id = ? and revoked_at is null order by not_after desc limit 1", id);
        Long notAfter = cert == null ? null : (Long) cert.get("notAfter");
        Long daysFromHealth = num(live, "certDaysLeft");
        m.put("certNotAfter", notAfter);
        m.put("certDaysLeft", daysFromHealth != null ? daysFromHealth : notAfter == null ? null : Math.floorDiv(notAfter - now, DAY));
        m.put("configValid", e.get("configValid"));
        m.put("configUpdatedAt", e.get("configUpdatedAt"));
        m.put("publishedDigest", e.get("publishedDigest"));
        m.put("publishedAt", e.get("publishedAt"));
        Map<String, Object> t = db.row("select used_at, revoked_at, expires_at from enroll_token where edge_node_id = ? order by id desc limit 1", id);
        m.put("tokenStatus", t == null ? "NONE" : Tokens.status((Long) t.get("usedAt"), (Long) t.get("revokedAt"), (Long) t.get("expiresAt"), now));
        // 등록 대기 (B14 (6)): 토큰 발급 후 미사용(PENDING)·만료 임박(EXPIRING)·사용 완료(USED)
        m.put("enrollState", t == null ? "NONE" : enrollState((Long) t.get("usedAt"), (Long) t.get("revokedAt"), (Long) t.get("expiresAt"), now));
        m.put("tokenExpiresAt", t == null ? null : t.get("expiresAt"));
        m.put("tokenUsedAt", t == null ? null : t.get("usedAt"));
        // 아직 쓰지 않은 등록 코드가 있으면 등록 대기로 본다 (코드는 엣지가 낼 때까지 토큰이 없다)
        Map<String, Object> c = db.row("select expires_at from enroll_code where edge_node_id = ? and used_at is null and revoked_at is null and expires_at > ? "
                + "order by id desc limit 1", id, now);
        m.put("codeExpiresAt", c == null ? null : c.get("expiresAt"));
        if (c != null && !List.of("PENDING", "EXPIRING").contains(m.get("enrollState"))) {
            long exp = (Long) c.get("expiresAt");
            m.put("enrollState", enrollState(null, null, exp, now));
            m.put("tokenExpiresAt", exp);
        }
        m.put("brokerBanned", id != null && db.row("select 1 from edge_ban where edge_node_id = ?", id) != null);
        return m;
    }

    private static Long num(JsonNode n, String f) {
        return n == null || !n.path(f).isNumber() ? null : n.path(f).asLong();
    }

    private static String text(JsonNode n, String f) {
        return n == null || n.path(f).isNull() || n.path(f).isMissingNode() ? null : n.path(f).asText();
    }

    public Map<String, Object> register(String edge, String ring, String org, String description, String actor) {
        if (edge == null || !IdRules.isNodeId(edge) || !EDGE_ID.matcher(edge).matches())
            throw new IllegalArgumentException("edgeNodeId 형식이 틀립니다 ({부서코드}-EDGE-{3자리}, 예: WELD-EDGE-012)");
        if (ring == null || !BundleSpec.RINGS.contains(ring)) throw new IllegalArgumentException("ring은 " + BundleSpec.RINGS + " 중 하나여야 합니다");
        if (db.row("select 1 from edge where edge_node_id = ?", edge) != null) throw new ApiErrors.Conflict("이미 등록된 엣지입니다: " + edge);
        db.update("insert into edge(edge_node_id, group_id, ring, org, description, status, registered_at, registered_by) values (?,?,?,?,?,'REGISTERED',?,?)",
                edge, props.site(), ring, org, description, System.currentTimeMillis(), actor);
        AuditService.detail(edge, "register ring=" + ring + " org=" + org);
        return get(edge);
    }

    public Map<String, Object> update(String edge, String ring, String org, String description, String status) {
        Map<String, Object> e = require(edge);
        if (ring != null && !BundleSpec.RINGS.contains(ring)) throw new IllegalArgumentException("ring은 " + BundleSpec.RINGS + " 중 하나여야 합니다");
        if (status != null && !List.of("REGISTERED", "ENROLLED", "DISABLED").contains(status)) throw new IllegalArgumentException("unknown status " + status);
        db.update("update edge set ring = ?, org = ?, description = ?, status = ? where edge_node_id = ?",
                ring != null ? ring : e.get("ring"), org != null ? org : e.get("org"),
                description != null ? description : e.get("description"), status != null ? status : e.get("status"), edge);
        AuditService.detail(edge, "update ring=" + ring + " status=" + status);
        return get(edge);
    }

    /** NONE | PENDING | EXPIRING | USED | EXPIRED | REVOKED. */
    static String enrollState(Long usedAt, Long revokedAt, long expiresAt, long now) {
        String s = Tokens.status(usedAt, revokedAt, expiresAt, now);
        if (!"ACTIVE".equals(s)) return s;
        return expiresAt - now < EXPIRING_MS ? "EXPIRING" : "PENDING";
    }

    /**
     * 엣지 삭제 (I-22): 살아 있는 인증서를 먼저 모두 폐기하고 브로커 세션 종료·접속 금지를 건 뒤 등록을 지운다.
     * 그래서 같은 ID로 다시 등록하면 409 없이 새 인증서를 받는다. 인증서 이력(cert, cert_event)은 남는다.
     */
    public Map<String, Object> delete(String edge, String actor) {
        require(edge);
        Map<String, Object> r = revocation.revokeEdge(edge, "edge deleted", actor);
        db.update("delete from edge where edge_node_id = ?", edge);
        AuditService.detail(edge, "delete; revoked certs " + r.get("revoked") + " banned=" + r.get("banned") + " kicked=" + r.get("kicked"));
        return r;
    }

    /** 엣지 단위 폐기 (iiot-site edge revoke): 인증서 전부 폐기 + 세션 종료 + 접속 금지. */
    public Map<String, Object> revokeEdge(String edge, String reason, String actor) {
        require(edge);
        String why = reason == null || reason.isBlank() ? "revoked by " + actor : reason;
        Map<String, Object> r = revocation.revokeEdge(edge, why, actor);
        AuditService.detail(edge, "edge revoke; certs " + r.get("revoked") + " banned=" + r.get("banned") + " kicked=" + r.get("kicked") + " reason=" + why);
        return r;
    }

    // ---- 등록 꾸러미 (B14 (2), INTERFACES §5) ----

    /** 새 토큰을 발급해 꾸러미로 돌려준다. 토큰 원문은 이 응답에서 한 번만 나간다. */
    public Map<String, Object> pack(String edge, String actor) {
        Map<String, Object> e = require(edge);
        String ca = EnrollPacks.caSha256(Path.of(props.est().caCert()));
        EnrollPacks.Endpoints ep = EnrollPacks.endpoints(Path.of(props.siteFile()), props.registry().refHost(), props.est().url());
        Map<String, Object> t = issueToken(edge, actor);
        AuditService.detail(edge, "enroll pack issued token id=" + t.get("id") + " registry=" + ep.registry() + " ra=" + ep.ra());
        return EnrollPacks.build(edge, (String) e.get("groupId"), ep, ca, (String) t.get("token"), (Long) t.get("expiresAt"));
    }

    /**
     * 재발급 (B14 (4)(6)): 살아 있는 인증서를 모두 폐기(→ 세션 종료·접속 금지)한 뒤 새 꾸러미. 로컬 인증서가 없는 엣지도 409 없이 받는다.
     * 접속 금지는 새 꾸러미의 토큰 등록(simpleenroll)으로 인증서가 발급되면 {@link Revocation#sweep()}이 푼다 (갱신으로는 풀리지 않는다). 응답의 revoked는 컨트롤러가 헤더로 옮긴다.
     */
    public Reissue reissue(String edge, String actor) {
        require(edge);
        EnrollPacks.caSha256(Path.of(props.est().caCert())); // 꾸러미를 못 만들 상황이면 폐기 전에 멈춘다
        Map<String, Object> r = revocation.revokeEdge(edge, "reissue by " + actor, actor);
        Map<String, Object> pack = pack(edge, actor);
        AuditService.detail(edge, "reissue; revoked certs " + r.get("revoked") + " banned=" + r.get("banned") + " kicked=" + r.get("kicked") + "; new pack issued");
        @SuppressWarnings("unchecked") List<String> revoked = (List<String>) r.get("revoked");
        return new Reissue(pack, revoked);
    }

    public record Reissue(Map<String, Object> pack, List<String> revoked) {}

    // ---- 등록 코드 (짧은 임시 번호) ----

    /**
     * 등록 코드를 발급한다. 엣지에서는 {@code iiot-agent enroll} 에 사이트 주소와 이 코드만 넣으면 된다:
     * 에이전트가 C20에 코드를 내고 등록 꾸러미(주소·RA CA 지문·hosts + 그때 새로 만든 1회용 토큰)를 받아 그대로 등록한다.
     * 코드 원문은 이 응답에서 한 번만 나가고 해시만 저장한다. 엣지당 유효 코드는 1개 (이전 코드는 무효).
     * 유효기간은 토큰과 같다(tokenTtlHours). 인증서가 발급되면 C20이 코드를 닫는다.
     */
    public Map<String, Object> issueCode(String edge, String actor) {
        Map<String, Object> e = require(edge);
        if ("DISABLED".equals(e.get("status"))) throw new IllegalArgumentException("비활성 엣지에는 등록 코드를 발급할 수 없습니다");
        String ca = EnrollPacks.caSha256(Path.of(props.est().caCert()));
        EnrollPacks.Endpoints ep = EnrollPacks.endpoints(Path.of(props.siteFile()), props.registry().refHost(), props.est().url());
        String packJson;
        try {
            packJson = com.myiot.contracts.Json.MAPPER.writeValueAsString(EnrollPacks.base(edge, (String) e.get("groupId"), ep, ca));
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            throw new IllegalStateException(ex);
        }
        long now = System.currentTimeMillis();
        db.update("update enroll_code set revoked_at = ? where edge_node_id = ? and used_at is null and revoked_at is null", now, edge);
        String code = Tokens.newCode();
        long expires = now + props.tokenTtlHours() * 3_600_000L;
        db.update("insert into enroll_code(edge_node_id, code_hash, pack_json, created_at, created_by, expires_at) values (?,?,?,?,?,?)",
                edge, Tokens.hash(code), packJson, now, actor, expires);
        Long id = (Long) db.row("select id from enroll_code where code_hash = ?", Tokens.hash(code)).get("id");
        AuditService.detail(edge, "enroll code issued id=" + id + " ttlHours=" + props.tokenTtlHours() + " ra=" + ep.ra());
        String site = EnrollPacks.siteAddress(ep);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("edgeNodeId", edge);
        m.put("code", Tokens.formatCode(code));
        m.put("site", site);
        m.put("command", "sudo iiot-agent enroll --site " + site);
        m.put("expiresAt", expires);
        return m;
    }

    public void revokeCode(long id) {
        Map<String, Object> c = db.row("select edge_node_id from enroll_code where id = ?", id);
        if (c == null) throw new ApiErrors.NotFound("unknown code " + id);
        db.update("update enroll_code set revoked_at = ? where id = ? and revoked_at is null", System.currentTimeMillis(), id);
        AuditService.detail((String) c.get("edgeNodeId"), "enroll code revoked id=" + id);
    }

    /** 코드 이력 (원문 없음). status: ACTIVE | USED | EXPIRED | REVOKED. */
    public List<Map<String, Object>> codes(String edge, long now) {
        List<Map<String, Object>> l = db.rows("select id, edge_node_id, created_at, created_by, expires_at, used_at, revoked_at, redeem_count, last_redeem_at, last_redeem_addr "
                + "from enroll_code where edge_node_id = ? order by id desc limit 50", edge);
        for (Map<String, Object> c : l) c.put("status", Tokens.status((Long) c.get("usedAt"), (Long) c.get("revokedAt"), (Long) c.get("expiresAt"), now));
        return l;
    }

    // ---- 토큰 ----

    /** 토큰 원문은 이 응답에서 한 번만 나간다. */
    public Map<String, Object> issueToken(String edge, String actor) {
        Map<String, Object> e = require(edge);
        if ("DISABLED".equals(e.get("status"))) throw new IllegalArgumentException("비활성 엣지에는 토큰을 발급할 수 없습니다");
        long now = System.currentTimeMillis();
        // 엣지당 유효 토큰은 1개: 이전 미사용 토큰은 무효화한다
        db.update("update enroll_token set revoked_at = ? where edge_node_id = ? and used_at is null and revoked_at is null", now, edge);
        String token = Tokens.newToken();
        long expires = now + props.tokenTtlHours() * 3_600_000L;
        db.update("insert into enroll_token(edge_node_id, token_hash, created_at, created_by, expires_at) values (?,?,?,?,?)",
                edge, Tokens.hash(token), now, actor, expires);
        Long id = (Long) db.row("select id from enroll_token where token_hash = ?", Tokens.hash(token)).get("id");
        AuditService.detail(edge, "token issued id=" + id + " ttlHours=" + props.tokenTtlHours());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("token", token);
        m.put("expiresAt", expires);
        return m;
    }

    public void revokeToken(long id) {
        Map<String, Object> t = db.row("select edge_node_id from enroll_token where id = ?", id);
        if (t == null) throw new ApiErrors.NotFound("unknown token " + id);
        db.update("update enroll_token set revoked_at = ? where id = ? and revoked_at is null", System.currentTimeMillis(), id);
        AuditService.detail((String) t.get("edgeNodeId"), "token revoked id=" + id);
    }

    public List<Map<String, Object>> tokens(String edge, long now) {
        List<Map<String, Object>> l = db.rows("select id, edge_node_id, created_at, created_by, expires_at, used_at, revoked_at from enroll_token "
                + "where (?::text is null or edge_node_id = ?) order by id desc limit 500", edge, edge);
        for (Map<String, Object> t : l) t.put("status", Tokens.status((Long) t.get("usedAt"), (Long) t.get("revokedAt"), (Long) t.get("expiresAt"), now));
        return l;
    }

    public List<Map<String, Object>> certs(String edge, long now) {
        List<Map<String, Object>> l = db.rows("select serial, edge_node_id, subject, not_before, not_after, issued_via, revoked_at, revoke_reason, replaced_by, replaced_at from cert "
                + "where (?::text is null or edge_node_id = ?) order by not_before desc limit 500", edge, edge);
        for (Map<String, Object> c : l) c.put("daysLeft", Math.floorDiv((Long) c.get("notAfter") - now, DAY));
        return l;
    }

    // ---- 엣지 설정 ----

    /** 검증·저장용: 미러를 읽을 수 있으면 팩 카탈로그(스키마)까지, 못 읽으면 팩 쪽 검사 없이 (게시 때 다시 엄격히 검사한다). */
    public EdgeConfigs.Validation validateConfig(String yaml, String edge) {
        Map<String, Object> e = db.row("select ring from edge where edge_node_id = ?", edge);
        String ring = e == null ? null : (String) e.get("ring");
        return EdgeConfigs.validate(yaml, edge, props.site(), drivers.resolve(yaml, ring));
    }

    public Map<String, Object> config(String edge) {
        Map<String, Object> e = require(edge);
        Map<String, Object> m = new LinkedHashMap<>();
        String yaml = (String) e.get("configYaml");
        if (yaml == null) {
            yaml = EdgeConfigs.template(edge, props.site(), (String) e.get("ring"), props.mqtt().edgeUrl());
            EdgeConfigs.Validation v = validateConfig(yaml, edge);
            m.put("yaml", yaml);
            m.put("valid", v.valid());
            m.put("errors", v.errors());
            m.put("issues", v.issues());
            m.put("template", true);
        } else {
            List<String> errors = e.get("configErrors") == null ? List.of() : Json.readList(((String) e.get("configErrors")).getBytes(StandardCharsets.UTF_8), String.class);
            m.put("yaml", yaml);
            m.put("valid", Boolean.TRUE.equals(e.get("configValid")));
            m.put("errors", errors);
            m.put("issues", EdgeConfigs.issues(errors));
            m.put("template", false);
        }
        // S4-27: 계약 1.x 때 저장한 설정(iiot/v1)은 그대로 읽히고, 게시 대신 "2.0으로 변환"을 안내한다
        m.put("needsMigration", EdgeConfigs.isV1(yaml));
        m.put("updatedAt", e.get("configUpdatedAt"));
        m.put("updatedBy", e.get("configUpdatedBy"));
        m.put("publishedDigest", e.get("publishedDigest"));
        m.put("publishedAt", e.get("publishedAt"));
        return m;
    }

    /** 검증 결과와 함께 저장한다. 틀린 설정도 저장은 되지만 게시할 수 없다. */
    public Map<String, Object> saveConfig(String edge, String yaml, String actor) {
        require(edge);
        EdgeConfigs.Validation v = validateConfig(yaml, edge);
        db.update("update edge set config_yaml = ?, config_valid = ?, config_errors = ?, config_updated_at = ?, config_updated_by = ? where edge_node_id = ?",
                yaml, v.valid(), Json.writeString(v.errors()), System.currentTimeMillis(), actor, edge);
        AuditService.detail(edge, "config saved valid=" + v.valid() + " bytes=" + (yaml == null ? 0 : yaml.length()));
        return config(edge);
    }

    /**
     * iiot/v1 → iiot/v2 변환 (B16-8, S4-27, INTERFACES-v2.3 §8). yaml이 없으면 저장된 설정을 쓴다.
     * apply=false: 미리보기 (변환 결과, 변환 실패 항목, 변환 결과의 검증). apply=true: 변환 실패가 없을 때만 저장한다 (게시는 따로).
     * 변환 실패가 있으면 결과를 편집기로 가져가 고친 뒤 보통 저장으로 저장한다.
     */
    public Map<String, Object> migrateConfig(String edge, String yaml, boolean apply, String actor) {
        Map<String, Object> e = require(edge);
        String src = yaml != null && !yaml.isBlank() ? yaml : (String) e.get("configYaml");
        if (src == null) throw new IllegalArgumentException("저장된 설정이 없습니다");
        com.myiot.contracts.edgeconfig.EdgeConfigMigrator.Result r = EdgeConfigs.migrate(src);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("changed", r.changed());
        m.put("yaml", r.yaml());
        m.put("problems", r.problems());
        EdgeConfigs.Validation v = r.changed() || !EdgeConfigs.isV1(src) ? validateConfig(r.yaml(), edge) : null;
        m.put("validation", v);
        m.put("applied", false);
        if (apply) {
            if (!r.changed()) {
                if (!r.problems().isEmpty()) throw new IllegalArgumentException("변환할 수 없습니다: " + r.problems());
                m.put("message", "이미 iiot/v2 설정입니다. 바꿀 것이 없습니다");
                return m;
            }
            if (!r.problems().isEmpty())
                throw new IllegalArgumentException("변환 실패 항목이 있어 저장하지 않았습니다. 미리보기 결과를 편집기에서 고친 뒤 저장하세요: " + r.problems());
            saveConfig(edge, r.yaml(), actor);
            AuditService.detail(edge, "config migrated iiot/v1 -> iiot/v2 valid=" + (v != null && v.valid()));
            m.put("applied", true);
        }
        return m;
    }

    /** 서명해서 미러에 올린다 (iiot/edge-config/{edge 소문자}:current + 서명 태그). */
    public Map<String, Object> publish(String edge, String actor) {
        Map<String, Object> e = require(edge);
        String yaml = (String) e.get("configYaml");
        if (yaml == null) throw new IllegalArgumentException("저장된 설정이 없습니다");
        // S4-27: 계약 1.x 설정은 게시하지 않는다 (먼저 변환)
        if (EdgeConfigs.isV1(yaml))
            throw new IllegalArgumentException("iiot/v1 설정은 계약 2.0에서 게시할 수 없습니다. 먼저 \"2.0으로 변환\"하세요 (iiot-site edge config migrate " + edge + ")");
        // S4-25·S4-26: 팩 카탈로그(미러)를 반드시 새로 읽어 스키마까지 검사한다. 미러를 못 읽으면 게시하지 않는다
        EdgeConfigs.Validation v = EdgeConfigs.validate(yaml, edge, props.site(), drivers.resolveStrict(yaml, (String) e.get("ring")));
        if (!v.valid()) {
            db.update("update edge set config_valid = false, config_errors = ? where edge_node_id = ?", Json.writeString(v.errors()), edge);
            throw new IllegalArgumentException("검증에 실패한 설정은 게시할 수 없습니다: " + v.errors());
        }
        OciPublisher.Result r;
        try {
            OciPublisher pub = new OciPublisher(new OciPublisher.HttpTransport(props.registry().url()), props.registry().refHost());
            r = pub.publishConfig(edge, yaml.getBytes(StandardCharsets.UTF_8), Pem.privateKey(Path.of(props.signing().key())));
        } catch (IllegalStateException | IllegalArgumentException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException("signing key unreadable: " + ex.getMessage());
        }
        long now = System.currentTimeMillis();
        db.update("insert into config_publish(edge_node_id, digest, reference, signature_tag, published_at, published_by) values (?,?,?,?,?,?)",
                edge, r.digest(), r.reference(), r.signatureTag(), now, actor);
        db.update("update edge set published_digest = ?, published_at = ? where edge_node_id = ?", r.digest(), now, edge);
        AuditService.detail(edge, "config published " + r.reference() + " " + r.digest());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("digest", r.digest());
        m.put("reference", r.reference());
        m.put("signatureTag", r.signatureTag());
        m.put("publishedAt", now);
        return m;
    }

    /** C11로 옮길 수 있게 등록 정보를 JSON으로 내보낸다 (스펙 04 §8.3 MUST). 토큰 해시와 비밀값은 넣지 않는다. */
    public Map<String, Object> export() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("apiVersion", "iiot/v1");
        m.put("kind", "SiteRegistryExport");
        m.put("site", props.site());
        m.put("exportedAt", System.currentTimeMillis());
        List<Map<String, Object>> edges = db.rows("select edge_node_id, group_id, ring, org, description, status, registered_at, registered_by, "
                + "config_yaml, config_valid, config_updated_at, published_digest, published_at from edge order by edge_node_id");
        for (Map<String, Object> e : edges) {
            e.put("certificates", db.rows("select serial, subject, not_before, not_after, issued_via, revoked_at, revoke_reason from cert where edge_node_id = ? order by not_before", e.get("edgeNodeId")));
            e.put("publishes", db.rows("select digest, reference, signature_tag, published_at, published_by from config_publish where edge_node_id = ? order by id", e.get("edgeNodeId")));
        }
        m.put("edges", edges);
        m.put("extSources", db.rows("select name, username, virtual_edge, device_id, enabled, mapping, created_at from ext_source order by name"));
        return m;
    }
}
