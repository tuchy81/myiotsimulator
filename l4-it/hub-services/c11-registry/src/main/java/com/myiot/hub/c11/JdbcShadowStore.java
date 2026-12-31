package com.myiot.hub.c11;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

/** PostgreSQL 섀도 저장소 (스키마 c11). */
public class JdbcShadowStore implements ShadowStore {
    private final JdbcTemplate jdbc;

    public JdbcShadowStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    static Long l(ResultSet r, String c) throws SQLException {
        long v = r.getLong(c);
        return r.wasNull() ? null : v;
    }

    private static final RowMapper<Shadow> ROW = (r, i) -> new Shadow(r.getString("edge_node_id"), r.getString("site"), r.getString("desired"),
            r.getLong("desired_version"), l(r, "desired_at"), r.getString("desired_by"), l(r, "desired_published_at"), r.getString("reported"),
            l(r, "reported_version"), l(r, "reported_at"));

    @Override public Shadow get(String e) {
        List<Shadow> l = jdbc.query("select * from shadow where edge_node_id = ?", ROW, e);
        return l.isEmpty() ? null : l.get(0);
    }
    @Override public List<Shadow> all() { return jdbc.query("select * from shadow order by site, edge_node_id", ROW); }
    @Override public void saveDesired(String e, String site, String json, long v, long now, String actor) {
        jdbc.update("""
                insert into shadow (edge_node_id, site, desired, desired_version, desired_at, desired_by, desired_published_at)
                values (?,?,?,?,?,?,null)
                on conflict (edge_node_id) do update set desired = excluded.desired, desired_version = excluded.desired_version,
                  desired_at = excluded.desired_at, desired_by = excluded.desired_by, desired_published_at = null""", e, site, json, v, now, actor);
    }
    @Override public void saveReported(String e, String site, String json, Long v, long now) {
        jdbc.update("""
                insert into shadow (edge_node_id, site, reported, reported_version, reported_at) values (?,?,?,?,?)
                on conflict (edge_node_id) do update set reported = excluded.reported, reported_version = excluded.reported_version,
                  reported_at = excluded.reported_at""", e, site, json, v, now);
    }
    @Override public List<Shadow> unpublished() {
        return jdbc.query("select * from shadow where desired is not null and desired_published_at is null", ROW);
    }
    @Override public void markPublished(String e, long v, long now) {
        jdbc.update("update shadow set desired_published_at = ? where edge_node_id = ? and desired_version = ?", now, e, v);
    }
}
