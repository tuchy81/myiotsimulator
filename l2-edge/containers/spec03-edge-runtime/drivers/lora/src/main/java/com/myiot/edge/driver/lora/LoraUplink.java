package com.myiot.edge.driver.lora;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.time.OffsetDateTime;

/**
 * LNS uplink 메시지 (ChirpStack 계열 JSON, 스펙 01 §7). v4({@code deviceInfo.devEui})와 v3({@code devEUI}) 표기를 모두 받는다.
 * 실제 LNS 제품이 정해지면 여기만 맞춘다 (아키텍처 O26).
 */
public record LoraUplink(String devEui, long lnsTs, Integer rssi, Double snr, Double battery, JsonNode object) {
    static final ObjectMapper MAPPER = new ObjectMapper();

    /** 형식이 틀리면 IllegalArgumentException. nowMs는 수신 시각이 없을 때의 대체값이다. */
    public static LoraUplink parse(byte[] payload, long nowMs) {
        JsonNode n;
        try {
            n = MAPPER.readTree(payload);
        } catch (Exception e) {
            throw new IllegalArgumentException("not JSON: " + e.getMessage());
        }
        String eui = n.path("deviceInfo").path("devEui").asText(null);
        if (eui == null) eui = n.path("devEUI").asText(null);
        if (eui == null) eui = n.path("devEui").asText(null);
        if (eui == null || !eui.matches("^[0-9a-fA-F]{16}$")) throw new IllegalArgumentException("devEUI missing or malformed");
        JsonNode rx = n.path("rxInfo").path(0);
        Integer rssi = rx.has("rssi") ? rx.get("rssi").asInt() : null;
        Double snr = rx.has("snr") ? Double.valueOf(rx.get("snr").asDouble())
                : rx.has("loRaSNR") ? Double.valueOf(rx.get("loRaSNR").asDouble()) : null;
        JsonNode obj = n.path("object");
        if (obj.isMissingNode() && n.has("objectJSON")) {
            try {
                obj = MAPPER.readTree(n.get("objectJSON").asText());
            } catch (Exception e) {
                obj = MAPPER.createObjectNode();
            }
        }
        Double battery = null;
        for (String k : new String[] {"battery", "batteryLevel", "bat"}) {
            if (obj.path(k).isNumber()) battery = obj.get(k).asDouble();
        }
        if (battery == null && n.path("batteryLevel").isNumber()) battery = n.get("batteryLevel").asDouble();
        long ts = time(n.path("time").asText(null));
        if (ts <= 0) ts = time(rx.path("time").asText(null));
        if (ts <= 0) ts = nowMs;
        return new LoraUplink(eui.toUpperCase(), ts, rssi, snr, battery, obj);
    }

    private static long time(String iso) {
        if (iso == null || iso.isBlank()) return 0;
        try {
            return OffsetDateTime.parse(iso).toInstant().toEpochMilli();
        } catch (Exception e) {
            try {
                return Instant.parse(iso).toEpochMilli();
            } catch (Exception e2) {
                return 0;
            }
        }
    }

    /** object 안의 값. "a.b" 처럼 점으로 내려간다. 없으면 null. */
    public Object field(String path) {
        JsonNode n = object;
        for (String p : path.split("\\.")) n = n.path(p);
        if (n.isMissingNode() || n.isNull()) return null;
        if (n.isBoolean()) return n.asBoolean();
        if (n.isIntegralNumber()) return n.asLong();
        if (n.isNumber()) return n.asDouble();
        return n.asText();
    }
}
