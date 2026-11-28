package com.myiot.hub.asset;

import com.myiot.contracts.IdRules;
import com.myiot.hub.common.ApiException;
import com.myiot.hub.common.AuditLog;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * C13-lite: asset / std_metric / metric_binding. 장비 키 ↔ 자산 키 변환의 원본.
 * 바인딩은 메모리에 캐시하고 변경 시 다시 읽는다.
 */
@Service
public class AssetService {
    /** 유효기간 [validFrom, validTo). validTo null = 현재 유효. */
    public record Binding(long id, String edgeNodeId, String deviceId, String sourceMetric, String assetId, String metricId,
                          double scale, double offset, long validFrom, Long validTo) {
        boolean validAt(long ts) {
            return ts >= validFrom && (validTo == null || ts < validTo);
        }
    }

    public record Metric(String metricId, String unsName, String dataType, String unit, String kind) {}

    private final JdbcTemplate jdbc;
    private final AuditLog audit;
    private volatile Map<String, List<Binding>> byDeviceKey = Map.of();
    private volatile Map<String, List<Binding>> byAssetKey = Map.of();
    private final Map<String, Metric> metrics = new ConcurrentHashMap<>();
    private volatile boolean loaded;

    public AssetService(JdbcTemplate jdbc, AuditLog audit) {
        this.jdbc = jdbc;
        this.audit = audit;
    }

    // ---------- 조회 (C09·C10) ----------

    /** 장비 키 → 그 시점 유효한 바인딩 (C09). */
    public Optional<Binding> forward(String edge, String device, String sourceMetric, long ts) {
        ensureLoaded();
        List<Binding> l = byDeviceKey.getOrDefault(edge + "|" + device + "|" + sourceMetric, List.of());
        return l.stream().filter(b -> b.validAt(ts)).findFirst();
    }

    /** 자산 키 → 현재 유효한 장비 키 (C10 역조회). N:1이면 가장 최근 바인딩. */
    public Optional<Binding> reverse(String assetId, String metricId, long now) {
        ensureLoaded();
        return byAssetKey.getOrDefault(assetId + "|" + metricId, List.of()).stream()
                .filter(b -> b.validAt(now))
                .max(Comparator.comparingLong(Binding::validFrom));
    }

    public Optional<Metric> metric(String metricId) {
        ensureLoaded();
        return Optional.ofNullable(metrics.get(metricId));
    }

    private void ensureLoaded() {
        if (!loaded) reload();
    }

    public synchronized void reload() {
        List<Binding> all = jdbc.query("select * from metric_binding", (rs, i) -> new Binding(
                rs.getLong("id"), rs.getString("edge_node_id"), rs.getString("device_id"), rs.getString("source_metric"),
                rs.getString("asset_id"), rs.getString("metric_id"), rs.getDouble("value_scale"), rs.getDouble("value_offset"),
                rs.getTimestamp("valid_from").getTime(),
                rs.getTimestamp("valid_to") == null ? null : rs.getTimestamp("valid_to").getTime()));
        Map<String, List<Binding>> d = new HashMap<>();
        Map<String, List<Binding>> a = new HashMap<>();
        for (Binding b : all) {
            d.computeIfAbsent(b.edgeNodeId() + "|" + b.deviceId() + "|" + b.sourceMetric(), k -> new ArrayList<>()).add(b);
            a.computeIfAbsent(b.assetId() + "|" + b.metricId(), k -> new ArrayList<>()).add(b);
        }
        byDeviceKey = d;
        byAssetKey = a;
        metrics.clear();
        jdbc.query("select * from std_metric", rs -> {
            metrics.put(rs.getString("metric_id"), new Metric(rs.getString("metric_id"), rs.getString("uns_name"),
                    rs.getString("data_type"), rs.getString("unit"), rs.getString("kind")));
        });
        loaded = true;
    }

    // ---------- asset ----------

    public List<Map<String, Object>> assets(String site) {
        String sql = """
                select a.*, (select count(*) from metric_binding b where b.asset_id = a.asset_id and b.valid_to is null) as active_bindings
                from asset a""";
        return site == null ? jdbc.queryForList(sql + " order by a.asset_id")
                : jdbc.queryForList(sql + " where a.site = ? order by a.asset_id", site);
    }

    public Map<String, Object> asset(String id) {
        var l = jdbc.queryForList("select * from asset where asset_id = ?", id);
        if (l.isEmpty()) throw ApiException.notFound("asset " + id);
        Map<String, Object> m = new LinkedHashMap<>(l.get(0));
        m.put("bindings", bindings(null, id));
        return m;
    }

    /** assetId가 null이면 시퀀스로 채번한다 (AST-000733 …). */
    public Map<String, Object> createAsset(String assetId, String displayName, String site, String area, String line, String slug) {
        String id = assetId != null && !assetId.isBlank() ? assetId
                : String.format("AST-%06d", jdbc.queryForObject("select nextval('asset_seq')", Long.class));
        if (!IdRules.isAssetId(id)) throw ApiException.badRequest("BAD_ASSET_ID", "asset_id must match AST-000000");
        if (displayName == null || displayName.isBlank()) throw ApiException.badRequest("NAME_REQUIRED", "display_name is required");
        jdbc.update("insert into asset(asset_id, display_name, site, area, line, slug) values (?,?,?,?,?,?)", id, displayName, site, area, line, slug);
        audit.record("ASSET_CREATE", id, Map.of("name", displayName));
        return asset(id);
    }

    public Map<String, Object> updateAsset(String id, String displayName, String site, String area, String line, String slug) {
        asset(id);
        jdbc.update("update asset set display_name = coalesce(?, display_name), site = coalesce(?, site), area = coalesce(?, area), line = coalesce(?, line), slug = coalesce(?, slug) where asset_id = ?",
                displayName, site, area, line, slug, id);
        return asset(id);
    }

    // ---------- std_metric ----------

    public List<Map<String, Object>> metrics() {
        return jdbc.queryForList("select * from std_metric order by metric_id");
    }

    public Map<String, Object> upsertMetric(String id, String unsName, String dataType, String unit, String kind) {
        if (!IdRules.isMetricId(id)) throw ApiException.badRequest("BAD_METRIC_ID", "metric_id must match " + IdRules.METRIC_ID.pattern());
        jdbc.update("""
                insert into std_metric(metric_id, uns_name, data_type, unit, kind) values (?,?,coalesce(?,'float'),?,coalesce(?,'state'))
                on conflict (metric_id) do update set uns_name = excluded.uns_name, data_type = excluded.data_type, unit = excluded.unit, kind = excluded.kind""",
                id, unsName, dataType, unit, kind);
        reload();
        return jdbc.queryForMap("select * from std_metric where metric_id = ?", id);
    }

    // ---------- metric_binding ----------

    public List<Map<String, Object>> bindings(String edge, String assetId) {
        StringBuilder sql = new StringBuilder("select * from metric_binding where 1=1");
        List<Object> args = new ArrayList<>();
        if (edge != null) {
            sql.append(" and edge_node_id = ?");
            args.add(edge);
        }
        if (assetId != null) {
            sql.append(" and asset_id = ?");
            args.add(assetId);
        }
        sql.append(" order by edge_node_id, device_id, source_metric, valid_from desc");
        return jdbc.queryForList(sql.toString(), args.toArray());
    }

    /** 같은 장비 키에 대해 유효기간이 겹치면 거부한다 (01 §2.2). */
    @Transactional
    public Map<String, Object> createBinding(String edge, String device, String sourceMetric, String assetId, String metricId,
                                             Double scale, Double offset, Instant validFrom, Instant validTo) {
        IdRules.requireNodeId(edge, "edge_node_id");
        IdRules.requireNodeId(device, "device_id");
        if (!IdRules.isMetricName(sourceMetric)) throw ApiException.badRequest("BAD_METRIC_NAME", "invalid source_metric " + sourceMetric);
        asset(assetId);
        if (jdbc.queryForList("select 1 from std_metric where metric_id = ?", metricId).isEmpty()) throw ApiException.notFound("metric " + metricId);
        Instant from = validFrom == null ? Instant.now() : validFrom;
        if (validTo != null && !validTo.isAfter(from)) throw ApiException.badRequest("BAD_PERIOD", "valid_to must be after valid_from");
        Integer overlap = jdbc.queryForObject("""
                select count(*) from metric_binding
                where edge_node_id = ? and device_id = ? and source_metric = ?
                  and valid_from < coalesce(?, 'infinity'::timestamptz) and coalesce(valid_to, 'infinity'::timestamptz) > ?""",
                Integer.class, edge, device, sourceMetric, validTo == null ? null : Timestamp.from(validTo), Timestamp.from(from));
        if (overlap != null && overlap > 0) {
            throw ApiException.conflict("BINDING_OVERLAP", "binding period overlaps an existing binding for " + edge + "/" + device + "/" + sourceMetric);
        }
        Long id = jdbc.queryForObject("""
                insert into metric_binding(edge_node_id, device_id, source_metric, asset_id, metric_id, value_scale, value_offset, valid_from, valid_to)
                values (?,?,?,?,?,?,?,?,?) returning id""", Long.class,
                edge, device, sourceMetric, assetId, metricId, scale == null ? 1.0 : scale, offset == null ? 0.0 : offset,
                Timestamp.from(from), validTo == null ? null : Timestamp.from(validTo));
        audit.record("BINDING_CREATE", edge + "/" + device + "/" + sourceMetric, Map.of("asset", assetId, "metric", metricId));
        reload();
        return jdbc.queryForMap("select * from metric_binding where id = ?", id);
    }

    public Map<String, Object> closeBinding(long id, Instant at) {
        int n = jdbc.update("update metric_binding set valid_to = ? where id = ? and valid_to is null", Timestamp.from(at == null ? Instant.now() : at), id);
        if (n == 0) throw ApiException.notFound("open binding " + id);
        audit.record("BINDING_CLOSE", String.valueOf(id), null);
        reload();
        return jdbc.queryForMap("select * from metric_binding where id = ?", id);
    }

    /** 엣지 교체: 구 엣지의 현재 바인딩을 닫고 같은 내용으로 신 엣지에 연다 (같은 시각). */
    @Transactional
    public Map<String, Object> transferEdge(String fromEdge, String toEdge, String deviceOrNull) {
        IdRules.requireNodeId(toEdge, "edge_node_id");
        Timestamp now = Timestamp.from(Instant.now());
        List<Map<String, Object>> open = deviceOrNull == null
                ? jdbc.queryForList("select * from metric_binding where edge_node_id = ? and valid_to is null", fromEdge)
                : jdbc.queryForList("select * from metric_binding where edge_node_id = ? and device_id = ? and valid_to is null", fromEdge, deviceOrNull);
        for (Map<String, Object> b : open) {
            jdbc.update("update metric_binding set valid_to = ? where id = ?", now, b.get("id"));
            jdbc.update("""
                    insert into metric_binding(edge_node_id, device_id, source_metric, asset_id, metric_id, value_scale, value_offset, valid_from)
                    values (?,?,?,?,?,?,?,?)""",
                    toEdge, b.get("device_id"), b.get("source_metric"), b.get("asset_id"), b.get("metric_id"),
                    b.get("value_scale"), b.get("value_offset"), now);
        }
        audit.record("BINDING_TRANSFER", fromEdge + "->" + toEdge, Map.of("count", open.size()));
        reload();
        return Map.of("transferred", open.size());
    }
}
