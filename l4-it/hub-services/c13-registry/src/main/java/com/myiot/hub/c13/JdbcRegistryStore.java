package com.myiot.hub.c13;

import com.myiot.hub.c13.Model.AasBinding;
import com.myiot.hub.c13.Model.AssetNode;
import com.myiot.hub.c13.Model.Change;
import com.myiot.hub.c13.Model.MetricBinding;
import com.myiot.hub.c13.Model.StdMetric;
import com.myiot.hub.c13.Model.UnsPolicy;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;

/** PostgreSQL 저장소 (스키마 c13, Flyway V1__registry.sql). */
public class JdbcRegistryStore implements RegistryStore {
    private final JdbcTemplate jdbc;

    public JdbcRegistryStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static final RowMapper<AssetNode> ASSET = (r, i) -> new AssetNode(r.getString("id"), r.getString("parent_id"), r.getInt("level"),
            r.getString("name"), r.getString("segment"));
    private static final RowMapper<StdMetric> METRIC = (r, i) -> new StdMetric(r.getString("metric_id"), r.getString("name"), r.getString("unit"),
            r.getString("data_type"), r.getString("segment"), r.getString("description"));
    private static final RowMapper<MetricBinding> BINDING = (r, i) -> new MetricBinding(r.getLong("id"), r.getString("site"),
            r.getString("edge_node_id"), r.getString("device_id"), r.getString("source_metric"), r.getString("asset_id"), r.getString("metric_id"),
            r.getString("unit"), r.getLong("valid_from"), nullableLong(r, "valid_to"));
    private static final RowMapper<UnsPolicy> UNS = (r, i) -> new UnsPolicy(r.getString("metric_id"), r.getString("kind"), r.getBoolean("retain"),
            nullableInt(r, "republish_sec"), nullableInt(r, "expire_sec"));
    private static final RowMapper<AasBinding> AAS = (r, i) -> new AasBinding(r.getString("asset_id"), r.getString("metric_id"),
            r.getString("shell_id"), r.getString("submodel_id_short"), r.getString("id_short"), r.getString("semantic_id"));
    private static final RowMapper<Change> CHANGE = (r, i) -> new Change(r.getLong("id"), r.getLong("ts"), r.getString("tbl"), r.getString("op"),
            r.getString("pk"), r.getString("actor"), r.getString("data"), nullableLong(r, "published_at"));

    static Long nullableLong(ResultSet r, String c) throws SQLException {
        long v = r.getLong(c);
        return r.wasNull() ? null : v;
    }

    static Integer nullableInt(ResultSet r, String c) throws SQLException {
        int v = r.getInt(c);
        return r.wasNull() ? null : v;
    }

    private static <T> T one(List<T> l) {
        return l.isEmpty() ? null : l.get(0);
    }

    @Override public List<AssetNode> assets() { return jdbc.query("select * from asset_node order by level, id", ASSET); }
    @Override public AssetNode asset(String id) { return one(jdbc.query("select * from asset_node where id = ?", ASSET, id)); }
    @Override public void saveAsset(AssetNode a, long now, String actor) {
        jdbc.update("""
                insert into asset_node (id, parent_id, level, name, segment, updated_at, updated_by) values (?,?,?,?,?,?,?)
                on conflict (id) do update set parent_id = excluded.parent_id, level = excluded.level, name = excluded.name,
                  segment = excluded.segment, updated_at = excluded.updated_at, updated_by = excluded.updated_by""",
                a.id(), a.parentId(), a.level(), a.name(), a.segment(), now, actor);
    }
    @Override public boolean deleteAsset(String id) { return jdbc.update("delete from asset_node where id = ?", id) > 0; }
    @Override public boolean hasChildrenOrBindings(String id) {
        Integer n = jdbc.queryForObject("""
                select (select count(*) from asset_node where parent_id = ?) + (select count(*) from metric_binding where asset_id = ?)
                     + (select count(*) from aas_binding where asset_id = ?)""", Integer.class, id, id, id);
        return n != null && n > 0;
    }

    @Override public List<StdMetric> metrics() { return jdbc.query("select * from std_metric order by metric_id", METRIC); }
    @Override public StdMetric metric(String id) { return one(jdbc.query("select * from std_metric where metric_id = ?", METRIC, id)); }
    @Override public void saveMetric(StdMetric m, long now, String actor) {
        jdbc.update("""
                insert into std_metric (metric_id, name, unit, data_type, segment, description, updated_at, updated_by) values (?,?,?,?,?,?,?,?)
                on conflict (metric_id) do update set name = excluded.name, unit = excluded.unit, data_type = excluded.data_type,
                  segment = excluded.segment, description = excluded.description, updated_at = excluded.updated_at, updated_by = excluded.updated_by""",
                m.metricId(), m.name(), m.unit(), m.dataType(), m.segment(), m.description(), now, actor);
    }
    @Override public boolean deleteMetric(String id) { return jdbc.update("delete from std_metric where metric_id = ?", id) > 0; }
    @Override public boolean metricInUse(String id) {
        Integer n = jdbc.queryForObject("""
                select (select count(*) from metric_binding where metric_id = ?) + (select count(*) from uns_policy where metric_id = ?)
                     + (select count(*) from aas_binding where metric_id = ?)""", Integer.class, id, id, id);
        return n != null && n > 0;
    }

    @Override public List<MetricBinding> bindings() { return jdbc.query("select * from metric_binding order by id", BINDING); }
    @Override public MetricBinding binding(long id) { return one(jdbc.query("select * from metric_binding where id = ?", BINDING, id)); }
    @Override public List<MetricBinding> bindingsFor(MetricBinding b) {
        return jdbc.query("""
                select * from metric_binding where (site = ? and edge_node_id = ? and device_id = ? and source_metric = ?)
                   or (asset_id = ? and metric_id = ?) order by id""", BINDING,
                b.site(), b.edgeNodeId(), b.deviceId(), b.sourceMetric(), b.assetId(), b.metricId());
    }
    @Override public MetricBinding saveBinding(MetricBinding b, long now, String actor) {
        if (b.id() != null) {
            jdbc.update("""
                    update metric_binding set site = ?, edge_node_id = ?, device_id = ?, source_metric = ?, asset_id = ?, metric_id = ?, unit = ?,
                      valid_from = ?, valid_to = ?, updated_at = ?, updated_by = ? where id = ?""",
                    b.site(), b.edgeNodeId(), b.deviceId(), b.sourceMetric(), b.assetId(), b.metricId(), b.unit(), b.validFrom(), b.validTo(),
                    now, actor, b.id());
            return b;
        }
        GeneratedKeyHolder kh = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement("""
                    insert into metric_binding (site, edge_node_id, device_id, source_metric, asset_id, metric_id, unit, valid_from, valid_to,
                      updated_at, updated_by) values (?,?,?,?,?,?,?,?,?,?,?)""", new String[] {"id"});
            ps.setString(1, b.site());
            ps.setString(2, b.edgeNodeId());
            ps.setString(3, b.deviceId());
            ps.setString(4, b.sourceMetric());
            ps.setString(5, b.assetId());
            ps.setString(6, b.metricId());
            ps.setString(7, b.unit());
            ps.setLong(8, b.validFrom());
            ps.setObject(9, b.validTo());
            ps.setLong(10, now);
            ps.setString(11, actor);
            return ps;
        }, kh);
        return b.withId(kh.getKey().longValue());
    }
    @Override public boolean deleteBinding(long id) { return jdbc.update("delete from metric_binding where id = ?", id) > 0; }
    @Override public long countBindings() {
        Long n = jdbc.queryForObject("select count(*) from metric_binding", Long.class);
        return n == null ? 0 : n;
    }

    @Override public List<UnsPolicy> unsPolicies() { return jdbc.query("select * from uns_policy order by metric_id", UNS); }
    @Override public UnsPolicy unsPolicy(String id) { return one(jdbc.query("select * from uns_policy where metric_id = ?", UNS, id)); }
    @Override public void saveUnsPolicy(UnsPolicy p, long now, String actor) {
        jdbc.update("""
                insert into uns_policy (metric_id, kind, retain, republish_sec, expire_sec, updated_at, updated_by) values (?,?,?,?,?,?,?)
                on conflict (metric_id) do update set kind = excluded.kind, retain = excluded.retain, republish_sec = excluded.republish_sec,
                  expire_sec = excluded.expire_sec, updated_at = excluded.updated_at, updated_by = excluded.updated_by""",
                p.metricId(), p.kind(), p.retain(), p.republishSec(), p.expireSec(), now, actor);
    }
    @Override public boolean deleteUnsPolicy(String id) { return jdbc.update("delete from uns_policy where metric_id = ?", id) > 0; }

    @Override public List<AasBinding> aasBindings() { return jdbc.query("select * from aas_binding order by asset_id, metric_id", AAS); }
    @Override public AasBinding aasBinding(String a, String m) {
        return one(jdbc.query("select * from aas_binding where asset_id = ? and metric_id = ?", AAS, a, m));
    }
    @Override public void saveAasBinding(AasBinding b, long now, String actor) {
        jdbc.update("""
                insert into aas_binding (asset_id, metric_id, shell_id, submodel_id_short, id_short, semantic_id, updated_at, updated_by)
                values (?,?,?,?,?,?,?,?)
                on conflict (asset_id, metric_id) do update set shell_id = excluded.shell_id, submodel_id_short = excluded.submodel_id_short,
                  id_short = excluded.id_short, semantic_id = excluded.semantic_id, updated_at = excluded.updated_at, updated_by = excluded.updated_by""",
                b.assetId(), b.metricId(), b.shellId(), b.submodelIdShort(), b.idShort(), b.semanticId(), now, actor);
    }
    @Override public boolean deleteAasBinding(String a, String m) {
        return jdbc.update("delete from aas_binding where asset_id = ? and metric_id = ?", a, m) > 0;
    }

    @Override public long appendChange(long ts, String table, String op, String pk, String actor, String data) {
        GeneratedKeyHolder kh = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement("insert into change_log (ts, tbl, op, pk, actor, data) values (?,?,?,?,?,?)",
                    new String[] {"id"});
            ps.setLong(1, ts);
            ps.setString(2, table);
            ps.setString(3, op);
            ps.setString(4, pk);
            ps.setString(5, actor);
            ps.setString(6, data);
            return ps;
        }, kh);
        return kh.getKey().longValue();
    }
    @Override public List<Change> unpublishedChanges(int limit) {
        return jdbc.query("select * from change_log where published_at is null order by id limit ?", CHANGE, limit);
    }
    @Override public void markPublished(List<Long> ids, long now) {
        jdbc.batchUpdate("update change_log set published_at = ? where id = ?", ids, ids.size(), (ps, id) -> {
            ps.setLong(1, now);
            ps.setLong(2, id);
        });
    }
    @Override public List<Change> changesSince(long afterId, int limit) {
        return jdbc.query("select * from change_log where id > ? order by id limit ?", CHANGE, afterId, limit);
    }

}
