package com.myiot.hub.c14;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

/**
 * PostgreSQL(또는 TimescaleDB) 구현. 방언 POSTGRES 는 INSERT … ON CONFLICT DO UPDATE, H2 는 MERGE … KEY (단위 시험용).
 * 한 배치 안의 같은 키는 마지막 값만 쓴다.
 */
public class JdbcTimeSeriesSink implements TimeSeriesSink {
    public enum Dialect { POSTGRES, H2 }

    private static final String COLS = "asset_id, metric_id, ts_ms, value_d, value_i, value_b, value_s, quality, unit, is_historical, "
            + "site, edge_node_id, device_id, source_metric, ingested_at";
    static final String UPSERT_PG = "insert into std_value (" + COLS + ") values (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?) "
            + "on conflict (asset_id, metric_id, ts_ms) do update set value_d = excluded.value_d, value_i = excluded.value_i, "
            + "value_b = excluded.value_b, value_s = excluded.value_s, quality = excluded.quality, unit = excluded.unit, "
            + "is_historical = excluded.is_historical, site = excluded.site, edge_node_id = excluded.edge_node_id, "
            + "device_id = excluded.device_id, source_metric = excluded.source_metric, ingested_at = excluded.ingested_at";
    static final String UPSERT_H2 = "merge into std_value (" + COLS + ") key (asset_id, metric_id, ts_ms) values (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)";

    private final JdbcTemplate jdbc;
    private final String upsert;
    private final LongSupplier clock;

    public JdbcTimeSeriesSink(JdbcTemplate jdbc, Dialect dialect, LongSupplier clock) {
        this.jdbc = jdbc;
        this.upsert = dialect == Dialect.H2 ? UPSERT_H2 : UPSERT_PG;
        this.clock = clock;
    }

    @Override
    public int upsert(List<StdRow> rows) {
        if (rows.isEmpty()) return 0;
        Map<String, StdRow> dedup = new LinkedHashMap<>();
        for (StdRow r : rows) dedup.put(r.key(), r);
        List<StdRow> list = List.copyOf(dedup.values());
        long now = clock.getAsLong();
        jdbc.batchUpdate(upsert, list, 500, (ps, r) -> bind(ps, r, now));
        return list.size();
    }

    private static void bind(PreparedStatement ps, StdRow r, long now) throws SQLException {
        ps.setString(1, r.assetId());
        ps.setString(2, r.metricId());
        ps.setLong(3, r.tsMs());
        if (r.valueD() == null) ps.setNull(4, Types.DOUBLE); else ps.setDouble(4, r.valueD());
        if (r.valueI() == null) ps.setNull(5, Types.BIGINT); else ps.setLong(5, r.valueI());
        if (r.valueB() == null) ps.setNull(6, Types.BOOLEAN); else ps.setBoolean(6, r.valueB());
        ps.setString(7, r.valueS());
        ps.setString(8, r.quality());
        ps.setString(9, r.unit());
        ps.setBoolean(10, r.historical());
        ps.setString(11, r.site());
        ps.setString(12, r.edgeNodeId());
        ps.setString(13, r.deviceId());
        ps.setString(14, r.sourceMetric());
        ps.setLong(15, now);
    }

    private static final RowMapper<StdRow> ROW = (rs, i) -> {
        double d = rs.getDouble("value_d");
        Double vd = rs.wasNull() ? null : d;
        long l = rs.getLong("value_i");
        Long vi = rs.wasNull() ? null : l;
        boolean b = rs.getBoolean("value_b");
        Boolean vb = rs.wasNull() ? null : b;
        return new StdRow(rs.getString("asset_id"), rs.getString("metric_id"), rs.getLong("ts_ms"), vd, vi, vb, rs.getString("value_s"),
                rs.getString("quality"), rs.getString("unit"), rs.getBoolean("is_historical"), rs.getString("site"),
                rs.getString("edge_node_id"), rs.getString("device_id"), rs.getString("source_metric"));
    };

    @Override
    public long count() {
        Long n = jdbc.queryForObject("select count(*) from std_value", Long.class);
        return n == null ? 0 : n;
    }

    @Override
    public List<StdRow> query(String assetId, String metricId, long fromTs, long toTs, int limit) {
        return jdbc.query("select * from std_value where asset_id = ? and metric_id = ? and ts_ms >= ? and ts_ms < ? order by ts_ms limit ?",
                ROW, assetId, metricId, fromTs, toTs, limit);
    }

    /** TimescaleDB 가 있으면 hypertable 로 (정수 시각 열, 청크 1일). 없으면 일반 테이블로 둔다. */
    public String tryTimescale() {
        try {
            jdbc.execute("create extension if not exists timescaledb");
            jdbc.queryForList("select create_hypertable('std_value', 'ts_ms', chunk_time_interval => 86400000, if_not_exists => true, "
                    + "migrate_data => true)");
            return "TimescaleDB hypertable";
        } catch (Exception e) {
            return "PostgreSQL 일반 테이블 (TimescaleDB 없음: " + e.getMessage().lines().findFirst().orElse("") + ")";
        }
    }
}
