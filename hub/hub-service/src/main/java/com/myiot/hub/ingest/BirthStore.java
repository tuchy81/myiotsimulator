package com.myiot.hub.ingest;

import com.fasterxml.jackson.core.type.TypeReference;
import com.myiot.contracts.Json;
import com.myiot.contracts.sparkplug.SparkplugCodec;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.eclipse.tahu.protobuf.SparkplugBProto.Payload;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * BIRTH 메트릭 정의 (alias → name, datatype, engUnit). DDATA는 alias만 싣기 때문에 필요하다.
 * 허브 재기동 후에도 매핑할 수 있도록 device_birth 테이블에 영속한다.
 */
@Component
public class BirthStore {
    public record Def(String name, Long alias, Integer datatype, String engUnit) {}

    private record Defs(Map<Long, Def> byAlias, Map<String, Def> byName) {}

    private final JdbcTemplate jdbc;
    private final Map<String, Optional<Defs>> cache = new ConcurrentHashMap<>();

    public BirthStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static String key(String site, String edge, String device) {
        return site + "|" + edge + "|" + (device == null ? "" : device);
    }

    public void store(String site, String edge, String device, Payload p, long ts) {
        List<Def> defs = new ArrayList<>();
        for (Payload.Metric m : p.getMetricsList()) {
            if (!m.hasName()) continue;
            defs.add(new Def(m.getName(), m.hasAlias() ? m.getAlias() : null, m.hasDatatype() ? m.getDatatype() : null, SparkplugCodec.engUnit(m)));
        }
        jdbc.update("""
                insert into device_birth(site_code, edge_node_id, device_id, metrics, birth_ts, updated_at) values (?,?,?,?::jsonb,?, now())
                on conflict (site_code, edge_node_id, device_id) do update set metrics = excluded.metrics, birth_ts = excluded.birth_ts, updated_at = now()""",
                site, edge, device == null ? "" : device, Json.writeString(defs), ts);
        cache.put(key(site, edge, device), Optional.of(index(defs)));
    }

    public Def byAlias(String site, String edge, String device, long alias) {
        return load(site, edge, device).map(d -> d.byAlias().get(alias)).orElse(null);
    }

    public Def byName(String site, String edge, String device, String name) {
        return load(site, edge, device).map(d -> d.byName().get(name)).orElse(null);
    }

    public boolean hasBirth(String site, String edge, String device) {
        return load(site, edge, device).isPresent();
    }

    private Optional<Defs> load(String site, String edge, String device) {
        return cache.computeIfAbsent(key(site, edge, device), k -> {
            List<String> rows = jdbc.queryForList(
                    "select metrics::text from device_birth where site_code = ? and edge_node_id = ? and device_id = ?",
                    String.class, site, edge, device == null ? "" : device);
            if (rows.isEmpty()) return Optional.empty();
            try {
                return Optional.of(index(Json.MAPPER.readValue(rows.get(0), new TypeReference<List<Def>>() {})));
            } catch (Exception e) {
                return Optional.empty();
            }
        });
    }

    private static Defs index(List<Def> defs) {
        Map<Long, Def> a = new HashMap<>();
        Map<String, Def> n = new HashMap<>();
        for (Def d : defs) {
            if (d.alias() != null) a.put(d.alias(), d);
            n.put(d.name(), d);
        }
        return new Defs(a, n);
    }
}
