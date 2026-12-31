package com.myiot.hub.c09;

import com.myiot.contracts.sparkplug.SparkplugCodec;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.eclipse.tahu.protobuf.SparkplugBProto.Payload;
import org.eclipse.tahu.protobuf.SparkplugBProto.Payload.Metric;

/**
 * alias → 이름 표 (아키텍처 §5.1 T2: DDATA 는 alias 만, 이름은 DBIRTH). iiot.device.birth.{site}(compact)와 raw 의 DBIRTH 로 채운다.
 * 키 = "{site}|{edgeNodeId}/{deviceId}".
 */
public final class AliasTable {
    public record MetricDef(String name, String unit, int dataType) {}

    private final Map<String, Map<Long, MetricDef>> tables = new ConcurrentHashMap<>();

    public static String key(String site, String deviceKey) {
        return site + "|" + deviceKey;
    }

    /** DBIRTH 하나로 그 장치의 표를 통째로 바꾼다 (Sparkplug: 새 BIRTH 가 이전 alias 를 무효화). */
    public void applyBirth(String site, String deviceKey, Payload birth) {
        Map<Long, MetricDef> t = new HashMap<>();
        for (Metric m : birth.getMetricsList()) {
            if (m.hasAlias() && m.hasName()) t.put(m.getAlias(), new MetricDef(m.getName(), SparkplugCodec.engUnit(m), m.getDatatype()));
        }
        tables.put(key(site, deviceKey), Map.copyOf(t));
    }

    public void remove(String site, String deviceKey) {
        tables.remove(key(site, deviceKey));
    }

    public MetricDef lookup(String site, String deviceKey, long alias) {
        Map<Long, MetricDef> t = tables.get(key(site, deviceKey));
        return t == null ? null : t.get(alias);
    }

    public boolean hasDevice(String site, String deviceKey) {
        return tables.containsKey(key(site, deviceKey));
    }

    public int devices() { return tables.size(); }
}
