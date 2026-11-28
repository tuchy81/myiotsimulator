package com.myiot.site.admin;

import com.myiot.contracts.Json;
import com.myiot.contracts.MsgType;
import com.myiot.contracts.Topics;
import com.myiot.contracts.jws.CommandJws;
import com.myiot.contracts.sparkplug.SparkplugCodec;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.eclipse.tahu.protobuf.SparkplugBProto.DataType;
import org.eclipse.tahu.protobuf.SparkplugBProto.Payload;

/** 추적 화면(S5)용 디코드. Sparkplug는 DecodedSparkplug 형태(콘솔 공통 UI 계약), cmd/req는 JWS 헤더·클레임만(검증 안 함). */
public final class SparkplugJson {
    private SparkplugJson() {}

    public static Map<String, Object> decodeSparkplug(byte[] bytes) throws Exception {
        Payload p = SparkplugCodec.decode(bytes);
        List<Map<String, Object>> metrics = new ArrayList<>();
        for (Payload.Metric m : p.getMetricsList()) {
            Map<String, Object> mm = new LinkedHashMap<>();
            mm.put("name", m.hasName() ? m.getName() : null);
            mm.put("alias", m.hasAlias() ? m.getAlias() : null);
            mm.put("timestamp", m.hasTimestamp() ? m.getTimestamp() : null);
            DataType dt = DataType.forNumber(m.getDatatype());
            mm.put("datatype", m.hasDatatype() ? (dt == null ? String.valueOf(m.getDatatype()) : dt.name()) : null);
            Object v = SparkplugCodec.getValue(m);
            mm.put("value", v instanceof byte[] b ? Base64.getEncoder().encodeToString(b) : v);
            mm.put("quality", m.hasProperties() ? SparkplugCodec.quality(m).name() : null);
            mm.put("engUnit", SparkplugCodec.engUnit(m));
            mm.put("isHistorical", m.getIsHistorical());
            metrics.add(mm);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("timestamp", p.hasTimestamp() ? p.getTimestamp() : null);
        out.put("seq", p.hasSeq() ? p.getSeq() : null);
        out.put("metrics", metrics);
        return out;
    }

    /** 토픽 유형에 맞게 디코드한 추적 항목. */
    public static Map<String, Object> traceItem(String topic, byte[] payload, int qos, boolean retain) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("ts", System.currentTimeMillis());
        item.put("topic", topic);
        item.put("size", payload.length);
        item.put("qos", qos);
        item.put("retain", retain);
        try {
            var sp = Topics.Sparkplug.parse(topic);
            if (sp.isPresent()) {
                var t = sp.get();
                item.put("msgType", t.type().name());
                item.put("edgeNodeId", t.edgeNodeId());
                item.put("deviceId", t.deviceId());
                if (t.type() == MsgType.STATE) {
                    item.put("kind", "json");
                    item.put("decoded", Json.MAPPER.readValue(payload, Map.class));
                } else {
                    Map<String, Object> d = decodeSparkplug(payload);
                    item.put("kind", "sparkplug");
                    item.put("seq", d.get("seq"));
                    item.put("decoded", d);
                }
                return item;
            }
            var it = Topics.Iiot.parse(topic);
            if (it.isPresent()) {
                item.put("msgType", it.get().type().name());
                item.put("edgeNodeId", it.get().edgeNodeId());
                if (it.get().type() == MsgType.CMD_REQ) {
                    item.put("kind", "jws");
                    item.put("decoded", CommandJws.decodeUnverified(new String(payload, StandardCharsets.US_ASCII)));
                } else {
                    item.put("kind", "json");
                    item.put("decoded", Json.MAPPER.readValue(payload, Map.class));
                }
                return item;
            }
            item.put("kind", "raw");
            item.put("decoded", new String(payload, StandardCharsets.UTF_8));
        } catch (Exception e) {
            item.put("kind", "raw");
            item.put("error", e.getClass().getSimpleName() + ": " + e.getMessage());
            item.put("decoded", Base64.getEncoder().encodeToString(payload));
        }
        return item;
    }
}
