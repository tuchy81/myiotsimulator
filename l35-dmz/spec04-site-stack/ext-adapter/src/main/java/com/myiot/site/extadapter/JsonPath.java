package com.myiot.site.extadapter;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;

/**
 * 간단한 JSON 경로: {@code $.a.b}, {@code $.a[0].b}, {@code $[1]}, {@code $['a b']}. 와일드카드·필터는 없다.
 */
public final class JsonPath {
    private final String text;
    /** String이면 객체 필드, Integer면 배열 인덱스. */
    private final List<Object> steps;

    private JsonPath(String text, List<Object> steps) {
        this.text = text;
        this.steps = steps;
    }

    public static JsonPath parse(String path) {
        if (path == null || !path.startsWith("$")) throw new IllegalArgumentException("JSON path must start with $: " + path);
        List<Object> steps = new ArrayList<>();
        int i = 1;
        int n = path.length();
        while (i < n) {
            char c = path.charAt(i);
            if (c == '.') {
                int j = i + 1;
                while (j < n && path.charAt(j) != '.' && path.charAt(j) != '[') j++;
                if (j == i + 1) throw new IllegalArgumentException("empty field name in JSON path: " + path);
                steps.add(path.substring(i + 1, j));
                i = j;
            } else if (c == '[') {
                int j = path.indexOf(']', i);
                if (j < 0) throw new IllegalArgumentException("missing ] in JSON path: " + path);
                String in = path.substring(i + 1, j).trim();
                if (in.length() >= 2 && (in.charAt(0) == '\'' || in.charAt(0) == '"') && in.charAt(in.length() - 1) == in.charAt(0)) {
                    steps.add(in.substring(1, in.length() - 1));
                } else {
                    try {
                        int idx = Integer.parseInt(in);
                        if (idx < 0) throw new NumberFormatException();
                        steps.add(idx);
                    } catch (NumberFormatException e) {
                        throw new IllegalArgumentException("bad array index in JSON path: " + path);
                    }
                }
                i = j + 1;
            } else {
                throw new IllegalArgumentException("unexpected '" + c + "' in JSON path: " + path);
            }
        }
        return new JsonPath(path, List.copyOf(steps));
    }

    /** 경로가 없으면 null. JSON null 값은 NullNode로 돌려준다. */
    public JsonNode eval(JsonNode root) {
        JsonNode cur = root;
        for (Object s : steps) {
            if (cur == null) return null;
            cur = s instanceof Integer idx ? (cur.isArray() ? cur.get(idx) : null) : (cur.isObject() ? cur.get((String) s) : null);
        }
        return cur;
    }

    @Override
    public String toString() {
        return text;
    }
}
