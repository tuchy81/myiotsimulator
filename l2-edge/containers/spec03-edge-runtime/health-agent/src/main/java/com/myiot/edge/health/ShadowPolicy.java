package com.myiot.edge.health;

import com.fasterxml.jackson.databind.JsonNode;
import com.myiot.contracts.IdRules;
import com.myiot.contracts.Json;
import com.myiot.edge.common.InternalApi;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 섀도 desired 판정 (스펙 03 §9). 허용 항목은 수집 주기(scanIntervalMs: {deviceId: ms})와 로그 수준(logLevel)뿐이다.
 * 소프트웨어 버전, 신뢰 키, 화이트리스트, 로컬 스위치를 포함해 그 밖의 키는 모두 거부한다 (MUST).
 *
 * <pre>
 * desired : { "version": 3, "scanIntervalMs": { "PLC-03": 500 }, "logLevel": "DEBUG" }
 * reported: { "version": 3, "ts": …, "applied": { "scanIntervalMs": {…}, "logLevel": "DEBUG" },
 *             "rejected": [ { "key": "trustKeys", "reason": "NOT_ALLOWED" } ], "agentVersion": "1.0.0" }
 * </pre>
 */
public final class ShadowPolicy {
    public static final String KEY_SCAN = "scanIntervalMs";
    public static final String KEY_LOG = "logLevel";
    public static final String NOT_ALLOWED = "NOT_ALLOWED";
    public static final String INVALID = "INVALID";
    private static final Set<String> META = Set.of("version", "ts");
    private static final Set<String> LEVELS = Set.of("TRACE", "DEBUG", "INFO", "WARN", "ERROR");
    public static final int MIN_SCAN_MS = 100;
    public static final int MAX_SCAN_MS = 3_600_000;

    public record Rejected(String key, String reason) {}

    public record Decision(Long version, InternalApi.Settings settings, List<Rejected> rejected) {
        /** shadow/reported 페이로드. */
        public Map<String, Object> reported(long ts, String agentVersion) {
            Map<String, Object> applied = new LinkedHashMap<>();
            if (settings.scanIntervalMs() != null && !settings.scanIntervalMs().isEmpty()) applied.put(KEY_SCAN, settings.scanIntervalMs());
            if (settings.logLevel() != null) applied.put(KEY_LOG, settings.logLevel());
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("version", version);
            r.put("ts", ts);
            r.put("applied", applied);
            r.put("rejected", rejected);
            r.put("agentVersion", agentVersion);
            return r;
        }
    }

    private ShadowPolicy() {}

    public static Decision evaluate(byte[] desiredJson) {
        JsonNode root;
        try {
            root = Json.MAPPER.readTree(desiredJson);
        } catch (Exception e) {
            return new Decision(null, new InternalApi.Settings(null, null), List.of(new Rejected("*", INVALID)));
        }
        if (root == null || !root.isObject()) return new Decision(null, new InternalApi.Settings(null, null), List.of(new Rejected("*", INVALID)));
        Long version = root.path("version").isNumber() ? root.get("version").asLong() : null;
        Map<String, Integer> scan = new LinkedHashMap<>();
        String level = null;
        List<Rejected> rejected = new ArrayList<>();
        for (Iterator<Map.Entry<String, JsonNode>> it = root.fields(); it.hasNext(); ) {
            Map.Entry<String, JsonNode> e = it.next();
            String k = e.getKey();
            JsonNode v = e.getValue();
            if (META.contains(k)) continue;
            if (k.equals(KEY_LOG)) {
                if (v.isTextual() && LEVELS.contains(v.asText().toUpperCase())) level = v.asText().toUpperCase();
                else rejected.add(new Rejected(k, INVALID));
            } else if (k.equals(KEY_SCAN)) {
                if (!v.isObject()) {
                    rejected.add(new Rejected(k, INVALID));
                    continue;
                }
                for (Iterator<Map.Entry<String, JsonNode>> d = v.fields(); d.hasNext(); ) {
                    Map.Entry<String, JsonNode> de = d.next();
                    JsonNode ms = de.getValue();
                    if (IdRules.isNodeId(de.getKey()) && ms.isIntegralNumber() && ms.asInt() >= MIN_SCAN_MS && ms.asInt() <= MAX_SCAN_MS) {
                        scan.put(de.getKey(), ms.asInt());
                    } else {
                        rejected.add(new Rejected(k + "." + de.getKey(), INVALID));
                    }
                }
            } else {
                rejected.add(new Rejected(k, NOT_ALLOWED));
            }
        }
        return new Decision(version, new InternalApi.Settings(scan.isEmpty() ? null : scan, level), rejected);
    }
}
