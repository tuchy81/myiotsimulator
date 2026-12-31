package com.myiot.contracts.connector;

import com.fasterxml.jackson.databind.JsonNode;
import com.myiot.contracts.Json;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * 커넥터 스키마 프로파일 v1 검증기 (B16-2, D-5). JSON Schema의 정해진 부분집합만 지원한다.
 * Go(C15 internal/connschema)가 같은 규칙을 구현하고, 둘 다 schemas/test-vectors/connector-schema/ 벡터를 통과해야 한다.
 * 정의: schemas/connector-schema-profile-v1.md.
 */
public final class ConnectorSchema {
    /** 검사에 쓰는 키워드. */
    public static final Set<String> KEYWORDS = Set.of("type", "properties", "required", "additionalProperties", "enum", "const",
            "pattern", "minimum", "maximum", "minLength", "maxLength", "items", "minItems", "maxItems", "anyOf", "oneOf", "not");
    /** 무시하는 주석 키워드. */
    public static final Set<String> ANNOTATIONS = Set.of("$schema", "$id", "title", "description", "examples", "default", "$comment");
    private static final Set<String> TYPES = Set.of("object", "array", "string", "integer", "number", "boolean", "null");

    private final JsonNode root;

    private ConnectorSchema(JsonNode root) { this.root = root; }

    /** 스키마 문자열을 읽고 프로파일을 지키는지 검사한다. 어기면 IllegalArgumentException(사유 목록). */
    public static ConnectorSchema parse(String json) {
        JsonNode n;
        try {
            n = Json.MAPPER.readTree(json);
        } catch (Exception e) {
            throw new IllegalArgumentException("connector schema is not valid JSON: " + e.getMessage(), e);
        }
        List<String> errs = new ArrayList<>();
        checkSchema(n, "#", errs);
        if (!errs.isEmpty()) throw new IllegalArgumentException("connector schema violates profile v1: " + String.join("; ", errs));
        return new ConnectorSchema(n);
    }

    /** 프로파일 위반 목록 (비어 있으면 통과). */
    public static List<String> profileErrors(String json) {
        try {
            parse(json);
            return List.of();
        } catch (IllegalArgumentException e) {
            return List.of(e.getMessage());
        }
    }

    /** 값 검사. path는 오류 앞에 붙는 경로 (예: "devices[PLC-03]"). 오류 형식 "{경로}: {사유}". */
    public List<String> validate(JsonNode value, String path) {
        List<String> errs = new ArrayList<>();
        check(root, value, path, errs);
        return errs;
    }

    public List<String> validate(Object value, String path) {
        return validate(Json.MAPPER.valueToTree(value), path);
    }

    // ---- 프로파일 검사 ----

    private static void checkSchema(JsonNode s, String at, List<String> errs) {
        if (s.isBoolean()) return;
        if (!s.isObject()) { errs.add(at + ": schema must be an object or boolean"); return; }
        for (Iterator<String> it = s.fieldNames(); it.hasNext(); ) {
            String k = it.next();
            if (!KEYWORDS.contains(k) && !ANNOTATIONS.contains(k)) errs.add(at + ": keyword '" + k + "' is not in profile v1");
        }
        JsonNode t = s.get("type");
        if (t != null) {
            if (t.isTextual()) { if (!TYPES.contains(t.asText())) errs.add(at + ": unknown type " + t.asText()); }
            else if (t.isArray()) { for (JsonNode x : t) if (!x.isTextual() || !TYPES.contains(x.asText())) errs.add(at + ": unknown type " + x); }
            else errs.add(at + ": type must be string or array");
        }
        if (s.has("properties")) {
            if (!s.get("properties").isObject()) errs.add(at + ": properties must be an object");
            else s.get("properties").fields().forEachRemaining(e -> checkSchema(e.getValue(), at + "/properties/" + e.getKey(), errs));
        }
        if (s.has("required") && (!s.get("required").isArray() || !allText(s.get("required")))) errs.add(at + ": required must be a string array");
        if (s.has("additionalProperties") && !s.get("additionalProperties").isBoolean()) errs.add(at + ": additionalProperties must be boolean in profile v1");
        if (s.has("enum") && !s.get("enum").isArray()) errs.add(at + ": enum must be an array");
        if (s.has("pattern")) {
            if (!s.get("pattern").isTextual()) errs.add(at + ": pattern must be a string");
            else try { Pattern.compile(s.get("pattern").asText()); } catch (PatternSyntaxException e) { errs.add(at + ": bad pattern " + e.getDescription()); }
        }
        for (String k : List.of("minimum", "maximum")) if (s.has(k) && !s.get(k).isNumber()) errs.add(at + ": " + k + " must be a number");
        for (String k : List.of("minLength", "maxLength", "minItems", "maxItems"))
            if (s.has(k) && !(s.get(k).isIntegralNumber() && s.get(k).asLong() >= 0)) errs.add(at + ": " + k + " must be a non-negative integer");
        if (s.has("items")) checkSchema(s.get("items"), at + "/items", errs);
        for (String k : List.of("anyOf", "oneOf")) if (s.has(k)) {
            if (!s.get(k).isArray() || s.get(k).isEmpty()) errs.add(at + ": " + k + " must be a non-empty array");
            else { int i = 0; for (JsonNode x : s.get(k)) checkSchema(x, at + "/" + k + "/" + i++, errs); }
        }
        if (s.has("not")) checkSchema(s.get("not"), at + "/not", errs);
    }

    private static boolean allText(JsonNode a) {
        for (JsonNode x : a) if (!x.isTextual()) return false;
        return true;
    }

    // ---- 값 검사 ----

    private static void check(JsonNode s, JsonNode v, String path, List<String> errs) {
        if (s.isBoolean()) { if (!s.asBoolean()) errs.add(path + ": not allowed"); return; }
        if (v == null || v.isMissingNode()) v = com.fasterxml.jackson.databind.node.NullNode.getInstance();
        JsonNode t = s.get("type");
        if (t != null) {
            boolean ok = false;
            if (t.isTextual()) ok = isType(v, t.asText());
            else for (JsonNode x : t) ok |= isType(v, x.asText());
            if (!ok) { errs.add(path + ": must be " + (t.isTextual() ? t.asText() : t.toString())); return; }
        }
        if (s.has("const") && !equal(s.get("const"), v)) errs.add(path + ": must be " + s.get("const"));
        if (s.has("enum")) {
            boolean in = false;
            for (JsonNode e : s.get("enum")) in |= equal(e, v);
            if (!in) errs.add(path + ": must be one of " + enumText(s.get("enum")));
        }
        if (v.isTextual()) {
            String str = v.asText();
            int len = str.codePointCount(0, str.length());
            if (s.has("minLength") && len < s.get("minLength").asInt()) errs.add(path + ": shorter than " + s.get("minLength").asInt());
            if (s.has("maxLength") && len > s.get("maxLength").asInt()) errs.add(path + ": longer than " + s.get("maxLength").asInt());
            if (s.has("pattern") && !Pattern.compile(s.get("pattern").asText()).matcher(str).find())
                errs.add(path + ": does not match " + s.get("pattern").asText());
        }
        if (v.isNumber()) {
            if (s.has("minimum") && v.decimalValue().compareTo(s.get("minimum").decimalValue()) < 0) errs.add(path + ": less than " + s.get("minimum").asText());
            if (s.has("maximum") && v.decimalValue().compareTo(s.get("maximum").decimalValue()) > 0) errs.add(path + ": greater than " + s.get("maximum").asText());
        }
        if (v.isObject()) {
            JsonNode props = s.get("properties");
            if (s.has("required")) for (JsonNode r : s.get("required"))
                if (!v.has(r.asText()) || v.get(r.asText()).isNull()) errs.add(path + "." + r.asText() + ": is required");
            for (Iterator<Map.Entry<String, JsonNode>> it = v.fields(); it.hasNext(); ) {
                Map.Entry<String, JsonNode> e = it.next();
                if (props != null && props.has(e.getKey())) check(props.get(e.getKey()), e.getValue(), path + "." + e.getKey(), errs);
                else if (s.has("additionalProperties") && !s.get("additionalProperties").asBoolean()) errs.add(path + "." + e.getKey() + ": is not allowed");
            }
        }
        if (v.isArray()) {
            if (s.has("minItems") && v.size() < s.get("minItems").asInt()) errs.add(path + ": fewer than " + s.get("minItems").asInt() + " items");
            if (s.has("maxItems") && v.size() > s.get("maxItems").asInt()) errs.add(path + ": more than " + s.get("maxItems").asInt() + " items");
            if (s.has("items")) for (int i = 0; i < v.size(); i++) check(s.get("items"), v.get(i), path + "[" + itemKey(v.get(i), i) + "]", errs);
        }
        if (s.has("anyOf")) {
            boolean any = false;
            for (JsonNode x : s.get("anyOf")) { List<String> e = new ArrayList<>(); check(x, v, path, e); any |= e.isEmpty(); }
            if (!any) errs.add(path + ": must match at least one of anyOf");
        }
        if (s.has("oneOf")) {
            int n = 0;
            for (JsonNode x : s.get("oneOf")) { List<String> e = new ArrayList<>(); check(x, v, path, e); if (e.isEmpty()) n++; }
            if (n != 1) errs.add(path + ": must match exactly one of oneOf (matched " + n + ")");
        }
        if (s.has("not")) {
            List<String> e = new ArrayList<>();
            check(s.get("not"), v, path, e);
            if (e.isEmpty()) errs.add(path + ": must not match not");
        }
    }

    /** 배열 원소의 경로 표시: tag·deviceId가 있으면 그 값, 없으면 번호. */
    private static String itemKey(JsonNode x, int i) {
        if (x != null && x.isObject()) {
            if (x.hasNonNull("tag")) return x.get("tag").asText();
            if (x.hasNonNull("deviceId")) return x.get("deviceId").asText();
        }
        return String.valueOf(i);
    }

    private static boolean isType(JsonNode v, String t) {
        return switch (t) {
            case "object" -> v.isObject();
            case "array" -> v.isArray();
            case "string" -> v.isTextual();
            case "integer" -> v.isIntegralNumber() || (v.isNumber() && v.decimalValue().stripTrailingZeros().scale() <= 0);
            case "number" -> v.isNumber();
            case "boolean" -> v.isBoolean();
            case "null" -> v.isNull();
            default -> false;
        };
    }

    /** 숫자는 값으로 비교 (1 == 1.0). */
    private static boolean equal(JsonNode a, JsonNode b) {
        if (a.isNumber() && b.isNumber()) return a.decimalValue().compareTo(b.decimalValue()) == 0;
        return a.equals(b);
    }

    private static String enumText(JsonNode e) {
        List<String> out = new ArrayList<>();
        for (JsonNode x : e) out.add(x.isTextual() ? x.asText() : x.toString());
        return out.toString();
    }
}
