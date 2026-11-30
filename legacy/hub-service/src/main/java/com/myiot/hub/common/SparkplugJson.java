package com.myiot.hub.common;

import com.myiot.contracts.sparkplug.SparkplugCodec;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.eclipse.tahu.protobuf.SparkplugBProto.DataType;
import org.eclipse.tahu.protobuf.SparkplugBProto.Payload;

/** Sparkplug 페이로드 → 콘솔 DecodedSparkplug JSON 형태. */
public final class SparkplugJson {
    private SparkplugJson() {}

    public static Map<String, Object> toMap(Payload p) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("timestamp", p.hasTimestamp() ? p.getTimestamp() : null);
        out.put("seq", p.hasSeq() ? p.getSeq() : null);
        List<Map<String, Object>> metrics = new ArrayList<>();
        for (Payload.Metric m : p.getMetricsList()) {
            Map<String, Object> x = new LinkedHashMap<>();
            x.put("name", m.hasName() ? m.getName() : null);
            x.put("alias", m.hasAlias() ? m.getAlias() : null);
            x.put("timestamp", m.hasTimestamp() ? m.getTimestamp() : null);
            DataType dt = m.hasDatatype() ? DataType.forNumber(m.getDatatype()) : null;
            x.put("datatype", dt == null ? null : dt.name());
            Object v = SparkplugCodec.getValue(m);
            x.put("value", v instanceof byte[] b ? "(" + b.length + " bytes)" : v);
            x.put("quality", m.hasProperties() ? SparkplugCodec.quality(m).name() : null);
            x.put("engUnit", SparkplugCodec.engUnit(m));
            x.put("isHistorical", m.getIsHistorical());
            metrics.add(x);
        }
        out.put("metrics", metrics);
        return out;
    }
}
