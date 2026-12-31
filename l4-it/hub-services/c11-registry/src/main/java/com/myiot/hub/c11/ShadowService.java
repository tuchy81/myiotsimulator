package com.myiot.hub.c11;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.myiot.contracts.IdRules;
import com.myiot.contracts.Json;
import com.myiot.contracts.KafkaTopics;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;
import org.apache.kafka.clients.producer.ProducerRecord;

/**
 * 섀도 규칙 (B09 C11). desired 문서 형식은 엣지 C05 의 ShadowPolicy(스펙 03 §9)와 같다:
 * {@code {"version": 3, "ts": …, "scanIntervalMs": {"PLC-03": 500}, "logLevel": "DEBUG"}}.
 * 허용 키 밖은 C11 이 먼저 거부한다 (엣지도 거부하지만 운영자에게 바로 알린다). version 은 C11 이 1씩 올린다.
 * reported 의 version 이 desired 와 같으면 반영됨(inSync).
 */
public class ShadowService {
    public static final Set<String> DEFAULT_ALLOWED = Set.of("scanIntervalMs", "logLevel");
    private static final Set<String> LEVELS = Set.of("TRACE", "DEBUG", "INFO", "WARN", "ERROR");

    private final ShadowStore store;
    private final Set<String> allowed;
    private final LongSupplier clock;

    public ShadowService(ShadowStore store, Set<String> allowed, LongSupplier clock) {
        this.store = store;
        this.allowed = allowed;
        this.clock = clock;
    }

    /** desired 검사. 위반 사유 목록. */
    public List<String> validate(JsonNode doc) {
        List<String> e = new ArrayList<>();
        if (doc == null || !doc.isObject()) return List.of("desired 는 JSON 객체여야 합니다");
        for (Iterator<Map.Entry<String, JsonNode>> it = doc.fields(); it.hasNext(); ) {
            Map.Entry<String, JsonNode> f = it.next();
            String k = f.getKey();
            if (k.equals("version") || k.equals("ts")) continue;
            if (!allowed.contains(k)) {
                e.add("허용하지 않는 키: " + k + " (허용 " + allowed + ")");
                continue;
            }
            JsonNode v = f.getValue();
            if (k.equals("logLevel") && (!v.isTextual() || !LEVELS.contains(v.asText().toUpperCase()))) e.add("logLevel 은 " + LEVELS + " 중 하나");
            if (k.equals("scanIntervalMs")) {
                if (!v.isObject()) e.add("scanIntervalMs 는 {deviceId: ms} 객체");
                else for (Iterator<Map.Entry<String, JsonNode>> d = v.fields(); d.hasNext(); ) {
                    Map.Entry<String, JsonNode> x = d.next();
                    if (!IdRules.isNodeId(x.getKey())) e.add("scanIntervalMs 의 장치 ID 형식: " + x.getKey());
                    if (!x.getValue().canConvertToInt() || x.getValue().asInt() < 100 || x.getValue().asInt() > 3_600_000)
                        e.add("scanIntervalMs." + x.getKey() + " 는 100–3600000 ms");
                }
            }
        }
        return e;
    }

    /** desired 바꾸기 → 새 version. 발행은 publishPending 이 한다 (아웃박스). */
    public Map<String, Object> putDesired(String site, String edge, JsonNode doc, String actor) {
        IdRules.requireNodeId(site, "site");
        IdRules.requireNodeId(edge, "edgeNodeId");
        List<String> e = validate(doc);
        if (!e.isEmpty()) throw new IllegalArgumentException(String.join("; ", e));
        ShadowStore.Shadow cur = store.get(edge);
        if (cur != null && !cur.site().equals(site)) throw new IllegalArgumentException("엣지 " + edge + " 는 사이트 " + cur.site() + " 소속입니다");
        long version = (cur == null ? 0 : cur.desiredVersion()) + 1;
        long now = clock.getAsLong();
        ObjectNode out = Json.MAPPER.createObjectNode();
        out.put("version", version);
        out.put("ts", now);
        doc.fields().forEachRemaining(f -> {
            if (!f.getKey().equals("version") && !f.getKey().equals("ts")) out.set(f.getKey(), f.getValue());
        });
        store.saveDesired(edge, site, out.toString(), version, now, actor);
        return view(store.get(edge));
    }

    /** iiot.device.shadow.reported 1건 (key = edgeNodeId, 사이트는 헤더). */
    public void onReported(String siteHeader, String key, byte[] value) {
        if (key == null || value == null) return;
        JsonNode r = Json.read(value, JsonNode.class);
        Long version = r.path("version").isNumber() ? r.get("version").asLong() : null;
        ShadowStore.Shadow cur = store.get(key);
        String site = siteHeader != null ? siteHeader : cur == null ? null : cur.site();
        if (site == null) return;
        store.saveReported(key, site, r.toString(), version, clock.getAsLong());
    }

    /** 미발행 desired → iiot.device.shadow.desired.{site} (compact, key = edgeNodeId, 브리지가 retain 으로 엣지에 전달). */
    public List<ProducerRecord<String, byte[]>> pending() {
        List<ProducerRecord<String, byte[]>> out = new ArrayList<>();
        for (ShadowStore.Shadow s : store.unpublished()) {
            out.add(new ProducerRecord<>(KafkaTopics.shadowDesired(s.site()), s.edgeNodeId(), s.desired().getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        }
        return out;
    }

    public void published(String edge, long version) {
        store.markPublished(edge, version, clock.getAsLong());
    }

    public Map<String, Object> view(ShadowStore.Shadow s) {
        if (s == null) return null;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("edgeNodeId", s.edgeNodeId());
        m.put("site", s.site());
        m.put("desired", s.desired() == null ? null : Json.read(s.desired().getBytes(java.nio.charset.StandardCharsets.UTF_8), JsonNode.class));
        m.put("desiredVersion", s.desiredVersion());
        m.put("desiredAt", s.desiredAt());
        m.put("desiredBy", s.desiredBy());
        m.put("desiredPublished", s.desiredPublishedAt() != null || s.desired() == null);
        JsonNode rep = s.reported() == null ? null : Json.read(s.reported().getBytes(java.nio.charset.StandardCharsets.UTF_8), JsonNode.class);
        m.put("reported", rep);
        m.put("reportedVersion", s.reportedVersion());
        m.put("reportedAt", s.reportedAt());
        m.put("inSync", s.desired() == null || (s.reportedVersion() != null && s.reportedVersion() == s.desiredVersion()));
        m.put("rejected", rep == null ? List.of() : rep.path("rejected"));
        return m;
    }

    public ShadowStore store() { return store; }
}
