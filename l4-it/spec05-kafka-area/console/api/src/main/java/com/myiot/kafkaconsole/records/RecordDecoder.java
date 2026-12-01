package com.myiot.kafkaconsole.records;

import com.myiot.contracts.Json;
import com.myiot.contracts.KafkaHeaderNames;
import com.myiot.contracts.KafkaTopics;
import com.myiot.contracts.MsgType;
import com.myiot.contracts.jws.CommandJws;
import com.myiot.contracts.payload.StdRecord;
import com.myiot.contracts.sparkplug.SparkplugCodec;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import org.eclipse.tahu.protobuf.SparkplugBProto.Payload;

/** 레코드 값을 화면용으로 푼다: Sparkplug, StdRecord, 명령 JWS, JSON, 글자, base64. */
public final class RecordDecoder {
    private RecordDecoder() {}

    public static boolean isSparkplugTopic(String topic) {
        return topic.startsWith("iiot.raw.") || topic.startsWith("iiot.device.birth.");
    }

    public static boolean isBirthType(String msgType) {
        return MsgType.NBIRTH.name().equals(msgType) || MsgType.DBIRTH.name().equals(msgType);
    }

    /** 결과 키: format, value, (sparkplug 일 때) collectDelayMs, aliasResolved. */
    public static Map<String, Object> decode(String topic, Map<String, String> headers, byte[] v, AliasResolver.AliasTable aliases) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (v == null) {
            out.put("format", "tombstone");
            out.put("value", null);
            return out;
        }
        String msgType = headers.get(KafkaHeaderNames.MSG_TYPE);
        if (isSparkplugTopic(topic) || isSparkplugType(msgType)) {
            try {
                Payload p = SparkplugCodec.decode(v);
                Long recv = parseLong(headers.get(KafkaHeaderNames.BROKER_RECV_TS));
                Map<String, Object> val = new LinkedHashMap<>();
                val.put("timestamp", p.hasTimestamp() ? p.getTimestamp() : null);
                val.put("seq", p.hasSeq() ? p.getSeq() : null);
                val.put("metrics", AliasResolver.metrics(p, aliases == null ? null : aliases.names(), recv));
                out.put("format", "sparkplug");
                out.put("value", val);
                out.put("collectDelayMs", AliasResolver.collectDelayMs(p, recv));
                if (aliases != null) {
                    out.put("birth", Map.of("partition", aliases.partition(), "offset", aliases.offset(), "timestamp", aliases.timestamp()));
                } else {
                    out.put("birth", null);
                }
                return out;
            } catch (Exception e) {
                // Sparkplug 가 아니면 아래로 내려가 다른 형식으로 본다
            }
        }
        String s = new String(v, StandardCharsets.UTF_8);
        if (topic.startsWith("iiot.cmd.request.") && s.chars().filter(ch -> ch == '.').count() == 2) {
            out.put("format", "jws");
            out.put("value", CommandJws.decodeUnverified(s));
            return out;
        }
        if (KafkaTopics.STD_PATTERN.matcher(topic).matches()) {
            try {
                out.put("value", Json.read(v, StdRecord.class));
                out.put("format", "std");
                return out;
            } catch (Exception e) {
                // 아래에서 일반 JSON 으로 시도
            }
        }
        try {
            Object json = Json.MAPPER.readTree(v);
            out.put("format", "json");
            out.put("value", json);
            return out;
        } catch (Exception e) {
            // JSON 아님
        }
        boolean printable = s.chars().allMatch(ch -> ch >= 0x20 || ch == '\n' || ch == '\r' || ch == '\t') && !s.contains("�");
        out.put("format", printable ? "text" : "base64");
        out.put("value", printable ? s : Base64.getEncoder().encodeToString(v));
        return out;
    }

    private static boolean isSparkplugType(String t) {
        if (t == null) return false;
        try {
            MsgType x = MsgType.valueOf(t);
            return x.isSparkplug() && x != MsgType.STATE;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    public static Long parseLong(String s) {
        try {
            return s == null ? null : Long.parseLong(s.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
