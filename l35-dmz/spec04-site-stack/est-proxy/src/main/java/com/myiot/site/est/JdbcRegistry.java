package com.myiot.site.est;

import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** 콘솔 DB(PostgreSQL) 구현. 스키마는 콘솔 API의 Flyway가 만든다 (console/api/.../db/migration). */
@Component
public class JdbcRegistry implements Registry {
    private final JdbcTemplate jdbc;

    public JdbcRegistry(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Edge findEdge(String id) {
        List<Edge> l = jdbc.query("select edge_node_id, group_id, status from edge where edge_node_id = ?",
                (rs, i) -> new Edge(rs.getString(1), rs.getString(2), rs.getString(3)), id);
        return l.isEmpty() ? null : l.get(0);
    }

    @Override
    public Token findToken(String hash) {
        List<Token> l = jdbc.query("select id, edge_node_id, expires_at, used_at, revoked_at from enroll_token where token_hash = ?",
                (rs, i) -> new Token(rs.getLong(1), rs.getString(2), rs.getLong(3), (Long) rs.getObject(4), (Long) rs.getObject(5)), hash);
        return l.isEmpty() ? null : l.get(0);
    }

    @Override
    public boolean claimToken(long id, long now) {
        return jdbc.update("update enroll_token set used_at = ? where id = ? and used_at is null and revoked_at is null", now, id) == 1;
    }

    @Override
    public void releaseToken(long id) {
        jdbc.update("update enroll_token set used_at = null where id = ?", id);
    }

    @Override
    public Code findCode(String hash) {
        List<Code> l = jdbc.query("select id, edge_node_id, pack_json, expires_at, used_at, revoked_at, redeem_count from enroll_code where code_hash = ?",
                (rs, i) -> new Code(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getLong(4), (Long) rs.getObject(5), (Long) rs.getObject(6), rs.getInt(7)), hash);
        return l.isEmpty() ? null : l.get(0);
    }

    @Override
    public boolean redeemCode(long id, long now, String remote, int max) {
        return jdbc.update("update enroll_code set redeem_count = redeem_count + 1, last_redeem_at = ?, last_redeem_addr = ? "
                + "where id = ? and used_at is null and revoked_at is null and expires_at > ? and redeem_count < ?", now, remote, id, now, max) == 1;
    }

    @Override
    public long issueToken(String edge, String hash, long now, long expiresAt, String by) {
        jdbc.update("update enroll_token set revoked_at = ? where edge_node_id = ? and used_at is null and revoked_at is null", now, edge);
        jdbc.update("insert into enroll_token(edge_node_id, token_hash, created_at, created_by, expires_at) values (?,?,?,?,?)", edge, hash, now, by, expiresAt);
        Long id = jdbc.queryForObject("select id from enroll_token where token_hash = ?", Long.class, hash);
        return id == null ? 0 : id;
    }

    @Override
    public void closeCodes(String edge, long now) {
        jdbc.update("update enroll_code set used_at = ? where edge_node_id = ? and used_at is null and revoked_at is null", now, edge);
    }

    @Override
    public boolean hasValidCert(String edge, long now) {
        Integer n = jdbc.queryForObject("select count(*) from cert where edge_node_id = ? and revoked_at is null and not_after > ?", Integer.class, edge, now);
        return n != null && n > 0;
    }

    @Override
    public CertRow findCert(String serial) {
        List<CertRow> l = jdbc.query("select serial, edge_node_id, not_after, revoked_at from cert where serial = ?",
                (rs, i) -> new CertRow(rs.getString(1), rs.getString(2), rs.getLong(3), (Long) rs.getObject(4)), serial);
        return l.isEmpty() ? null : l.get(0);
    }

    @Override
    public boolean isBanned(String edge) {
        Integer n = jdbc.queryForObject("select count(*) from edge_ban where edge_node_id = ?", Integer.class, edge);
        return n != null && n > 0;
    }

    @Override
    public void saveCert(String serial, String edge, String subject, long notBefore, long notAfter, String via) {
        jdbc.update("insert into cert(serial, edge_node_id, subject, not_before, not_after, issued_via) values (?,?,?,?,?,?)",
                serial, edge, subject, notBefore, notAfter, via);
    }

    @Override
    public void markEnrolled(String edge) {
        jdbc.update("update edge set status = 'ENROLLED' where edge_node_id = ? and status = 'REGISTERED'", edge);
    }

    @Override
    public void recordEvent(Event e) {
        jdbc.update("insert into cert_event(ts, edge_node_id, action, result, http_status, reason, serial, not_after, remote_addr, token_id, key_fp, replaced_serial) "
                        + "values (?,?,?,?,?,?,?,?,?,?,?,?)",
                e.ts(), e.edgeNodeId(), e.action(), e.result(), e.httpStatus(), e.reason(), e.serial(), e.notAfter(), e.remoteAddr(),
                e.tokenId(), e.keyFp(), e.replacedSerial());
    }

    @Override
    public void markReplaced(String oldSerial, String newSerial, long ts) {
        jdbc.update("update cert set replaced_by = ?, replaced_at = ? where serial = ? and replaced_by is null", newSerial, ts, oldSerial);
    }

    @Override
    public List<Long> successTimes(String edge, String action, long since) {
        return jdbc.queryForList("select ts from cert_event where edge_node_id = ? and action = ? and result = 'OK' and ts > ? order by ts",
                Long.class, edge, action, since);
    }
}
