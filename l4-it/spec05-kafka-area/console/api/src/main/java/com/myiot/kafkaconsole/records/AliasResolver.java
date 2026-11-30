package com.myiot.kafkaconsole.records;

import com.myiot.contracts.sparkplug.SparkplugCodec;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.eclipse.tahu.protobuf.SparkplugBProto.DataType;
import org.eclipse.tahu.protobuf.SparkplugBProto.Payload;

/**
 * Sparkplug 메트릭을 읽기 쉬운 형태로 바꾼다 (스펙 05 §6.2 "레코드 뷰어의 raw 표시").
 * DATA 메시지는 alias 만 싣고 오므로, 같은 key 의 최신 BIRTH 에서 alias → 이름 표를 만들어 이름을 채운다.
 */
public final class AliasResolver {
    /** BIRTH 하나에서 얻은 alias 표. */
    public record AliasTable(Map<Long, String> names, int partition, long offset, long timestamp) {}

    private AliasResolver() {}

    /** BIRTH 페이로드 → alias → 이름. 이름과 alias 가 둘 다 있는 메트릭만. */
    public static Map<Long, String> aliasMap(Payload birth) {
        Map<Long, String> m = new HashMap<>();
        for (Payload.Metric x : birth.getMetricsList()) {
            if (x.hasAlias() && x.hasName() && !x.getName().isEmpty()) m.put(x.getAlias(), x.getName());
        }
        return m;
    }

    /**
     * 메트릭 목록. name 이 비어 있고 alias 가 있으면 표에서 이름을 찾는다.
     * delayMs = brokerRecvTs − 메트릭 timestamp (수집 지연). 둘 중 하나가 없으면 null.
     */
    public static List<Map<String, Object>> metrics(Payload p, Map<Long, String> aliases, Long brokerRecvTs) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Payload.Metric m : p.getMetricsList()) {
            Map<String, Object> x = new LinkedHashMap<>();
            String name = m.hasName() && !m.getName().isEmpty() ? m.getName() : null;
            boolean resolved = false;
            if (name == null && m.hasAlias() && aliases != null) {
                name = aliases.get(m.getAlias());
                resolved = name != null;
            }
            x.put("name", name);
            x.put("alias", m.hasAlias() ? m.getAlias() : null);
            x.put("nameFromBirth", resolved);
            x.put("timestamp", m.hasTimestamp() ? m.getTimestamp() : null);
            DataType dt = m.hasDatatype() ? DataType.forNumber(m.getDatatype()) : null;
            x.put("datatype", dt == null ? null : dt.name());
            Object v = SparkplugCodec.getValue(m);
            x.put("value", v instanceof byte[] b ? "(" + b.length + " bytes)" : v);
            x.put("quality", m.hasProperties() ? SparkplugCodec.quality(m).name() : null);
            x.put("engUnit", SparkplugCodec.engUnit(m));
            x.put("isHistorical", m.getIsHistorical());
            x.put("delayMs", brokerRecvTs != null && m.hasTimestamp() ? brokerRecvTs - m.getTimestamp() : null);
            out.add(x);
        }
        return out;
    }

    /** 레코드 전체의 수집 지연: brokerRecvTs − (메트릭 timestamp 중 가장 이른 값, 없으면 페이로드 timestamp). */
    public static Long collectDelayMs(Payload p, Long brokerRecvTs) {
        if (brokerRecvTs == null) return null;
        Long min = null;
        for (Payload.Metric m : p.getMetricsList()) {
            if (m.hasTimestamp() && (min == null || m.getTimestamp() < min)) min = m.getTimestamp();
        }
        if (min == null && p.hasTimestamp()) min = p.getTimestamp();
        return min == null ? null : brokerRecvTs - min;
    }
}
