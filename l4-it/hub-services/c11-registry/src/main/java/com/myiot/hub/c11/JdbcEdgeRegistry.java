package com.myiot.hub.c11;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;

/** C11 엣지 레지스트리 (스키마 c11). Registry(C20 모양) + 관리 동작. */
public class JdbcEdgeRegistry implements Registry {
    private final JdbcTemplate jdbc;

    public JdbcEdgeRegistry(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    static Long l(ResultSet r, String c) throws SQLException {
        long v = r.getLong(c);
        return r.wasNull() ? null : v;
    }

    private static <T> T one(List<T> l) {
        return l.isEmpty() ? null : l.get(0);
    }

    @Override public Edge findEdge(String e) {
        return one(jdbc.query("select edge_node_id, group_id, status from edge where edge_node_id = ?",
                (r, i) -> new Edge(r.getString(1), r.getString(2), r.getString(3)), e));
    }
    @Override public Token findToken(String hash) {
        return one(jdbc.query("select id, edge_node_id, expires_at, used_at, revoked_at from enroll_token where token_hash = ?",
                (r, i) -> new Token(r.getLong(1), r.getString(2), r.getLong(3), l(r, "used_at"), l(r, "revoked_at")), hash));
    }
    @Override public boolean claimToken(long id, long now) {
        return jdbc.update("update enroll_token set used_at = ? where id = ? and used_at is null and revoked_at is null", now, id) == 1;
    }
    @Override public void releaseToken(long id) { jdbc.update("update enroll_token set used_at = null where id = ?", id); }
    @Override public boolean hasValidCert(String e, long now) {
        Integer n = jdbc.queryForObject("select count(*) from cert where edge_node_id = ? and revoked_at is null and not_after > ? and replaced_by is null",
                Integer.class, e, now);
        return n != null && n > 0;
    }
    @Override public CertRow findCert(String serial) {
        return one(jdbc.query("select serial, edge_node_id, not_after, revoked_at from cert where serial = ?",
                (r, i) -> new CertRow(r.getString(1), r.getString(2), r.getLong(3), l(r, "revoked_at")), serial));
    }
    @Override public void saveCert(String serial, String e, String subject, long nb, long na, String via) {
        jdbc.update("insert into cert (serial, edge_node_id, subject, not_before, not_after, issued_via) values (?,?,?,?,?,?)",
                serial, e, subject, nb, na, via);
    }
    @Override public void markEnrolled(String e) {
        jdbc.update("update edge set status = 'ENROLLED' where edge_node_id = ? and status <> 'DISABLED'", e);
    }
    @Override public void recordEvent(long ts, String e, String action, String result, int http, String reason, String serial, Long notAfter,
                                      String remote) {
        jdbc.update("insert into cert_event (ts, edge_node_id, action, result, http_status, reason, serial, not_after, remote_addr) "
                + "values (?,?,?,?,?,?,?,?,?)", ts, e, action, result, http, reason, serial, notAfter, remote);
    }

    // ---------- 관리 ----------

    public List<Map<String, Object>> edges(String site) {
        return site == null ? jdbc.queryForList("select * from edge order by group_id, edge_node_id")
                : jdbc.queryForList("select * from edge where group_id = ? order by edge_node_id", site);
    }

    public Map<String, Object> edgeRow(String e) {
        return one(jdbc.queryForList("select * from edge where edge_node_id = ?", e));
    }

    public void register(String e, String site, String ring, String org, String description, long now, String actor) {
        jdbc.update("insert into edge (edge_node_id, group_id, ring, org, description, registered_at, registered_by) values (?,?,?,?,?,?,?)",
                e, site, ring, org, description, now, actor);
    }

    public int update(String e, String ring, String org, String description, String status) {
        return jdbc.update("update edge set ring = coalesce(?, ring), org = coalesce(?, org), description = coalesce(?, description), "
                + "status = coalesce(?, status) where edge_node_id = ?", ring, org, description, status, e);
    }

    public long issueToken(String e, String hash, long now, long expiresAt, String actor) {
        jdbc.update("update enroll_token set revoked_at = ? where edge_node_id = ? and used_at is null and revoked_at is null", now, e);
        jdbc.update("insert into enroll_token (edge_node_id, token_hash, created_at, created_by, expires_at) values (?,?,?,?,?)",
                e, hash, now, actor, expiresAt);
        Long id = jdbc.queryForObject("select id from enroll_token where token_hash = ?", Long.class, hash);
        return id == null ? 0 : id;
    }

    public List<Map<String, Object>> certs(String e) {
        return jdbc.queryForList("select * from cert where edge_node_id = ? order by not_before desc", e);
    }

    public int revokeCert(String serial, String reason, long now) {
        return jdbc.update("update cert set revoked_at = ?, revoke_reason = ? where serial = ? and revoked_at is null", now, reason, serial);
    }

    public void audit(long ts, String actor, String action, String target, String detail) {
        jdbc.update("insert into audit (ts, actor, action, target, detail) values (?,?,?,?,?)", ts, actor, action, target, detail);
    }

    public List<Map<String, Object>> auditLog(int limit) {
        return jdbc.queryForList("select * from audit order by id desc limit ?", limit);
    }

}
