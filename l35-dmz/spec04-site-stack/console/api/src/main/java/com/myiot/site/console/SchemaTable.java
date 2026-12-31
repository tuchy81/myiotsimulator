package com.myiot.site.console;

import com.fasterxml.jackson.databind.JsonNode;
import com.myiot.contracts.Json;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * D11 상세의 스키마 표 (B16-8): 팩의 connector.schema.json(프로파일 v1)을 필드 한 줄씩 펼친다.
 * 경로 표기는 검증 오류와 같게 객체 속성 {@code .키}, 배열 원소 {@code []} (예: {@code params.security}, {@code tags[].addr}).
 * anyOf·oneOf·not은 분기 안의 속성을 "(anyOf 2)"처럼 표시해 함께 펼친다. 화면 표시용이라 검증 규칙을 바꾸지 않는다.
 */
public final class SchemaTable {
    private SchemaTable() {}

    /** 스키마 원문 → 행 목록. 읽지 못하면 빈 목록. */
    public static List<Map<String, Object>> rows(String schemaJson) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (schemaJson == null) return out;
        try {
            JsonNode root = Json.MAPPER.readTree(schemaJson);
            walk(root, "", false, null, out);
        } catch (Exception e) {
            return List.of();
        }
        return out;
    }

    private static void walk(JsonNode s, String path, boolean required, String branch, List<Map<String, Object>> out) {
        if (s == null || !s.isObject()) return;
        if (!path.isEmpty()) out.add(row(s, path, required, branch));
        Set<String> req = new HashSet<>();
        for (JsonNode r : s.path("required")) req.add(r.asText());
        JsonNode props = s.path("properties");
        Set<String> listed = new HashSet<>();
        for (Iterator<Map.Entry<String, JsonNode>> it = props.fields(); it.hasNext(); ) {
            Map.Entry<String, JsonNode> p = it.next();
            listed.add(p.getKey());
            walk(p.getValue(), join(path, p.getKey()), req.contains(p.getKey()), branch, out);
        }
        // properties에 없지만 required인 키 (값 제약 없이 존재만 요구)
        for (String r : req) if (!listed.contains(r)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("path", join(path, r));
            m.put("type", "-");
            m.put("required", true);
            m.put("allowed", null);
            m.put("pattern", null);
            m.put("range", null);
            m.put("description", null);
            m.put("branch", branch);
            out.add(m);
        }
        if (s.has("items")) walk(s.get("items"), path + "[]", false, branch, out);
        for (String comb : List.of("anyOf", "oneOf")) {
            int i = 1;
            for (JsonNode b : s.path(comb)) walk(b, path, false, (branch == null ? "" : branch + " / ") + comb + " " + i++, out);
        }
    }

    private static String join(String path, String key) { return path.isEmpty() ? key : path + "." + key; }

    private static Map<String, Object> row(JsonNode s, String path, boolean required, String branch) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("path", path);
        m.put("type", s.has("type") ? (s.get("type").isArray() ? join(s.get("type")) : s.get("type").asText()) : "-");
        m.put("required", required);
        String allowed = null;
        if (s.has("const")) allowed = "= " + s.get("const").toString();
        else if (s.has("enum")) allowed = join(s.get("enum"));
        if (s.has("not")) allowed = (allowed == null ? "" : allowed + "; ") + "not " + s.get("not").toString();
        m.put("allowed", allowed);
        m.put("pattern", s.path("pattern").asText(null));
        List<String> range = new ArrayList<>();
        for (String[] k : new String[][] {{"minimum", "≥ "}, {"maximum", "≤ "}, {"minLength", "길이 ≥ "}, {"maxLength", "길이 ≤ "},
                {"minItems", "개수 ≥ "}, {"maxItems", "개수 ≤ "}})
            if (s.has(k[0])) range.add(k[1] + s.get(k[0]).asText());
        if (s.path("additionalProperties").isBoolean() && !s.get("additionalProperties").asBoolean()) range.add("추가 키 금지");
        m.put("range", range.isEmpty() ? null : String.join(", ", range));
        String desc = s.path("description").asText(null);
        if (desc == null) desc = s.path("title").asText(null);
        m.put("description", desc);
        m.put("branch", branch);
        return m;
    }

    private static String join(JsonNode arr) {
        List<String> l = new ArrayList<>();
        for (JsonNode x : arr) l.add(x.isTextual() ? x.asText() : x.toString());
        return String.join(", ", l);
    }
}
