package com.myiot.site.console;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * EMQX 설정(HOCON)에서 이 스택이 쓰는 범위만 읽고 쓰는 작은 파서 (스펙 04 §4.4).
 * 쓰는 곳: (1) site.yaml로 채운 emqx.conf 템플릿을 읽어 "원본이 기대하는 값"을 얻는다, (2) EMQX가 GET /configs 로 돌려준 텍스트를 읽는다.
 * 지원: {@code a { b = c }}, {@code a.b.c = v}, {@code a.b { … }}, 한 줄 객체 {@code { k = v, k2 = v2 }}, 배열, 따옴표 문자열, {@code #} 주석.
 * 지원하지 않음: include, 치환(${…}는 글자 그대로 둔다), 값 이어 붙이기.
 * 값의 타입: 따옴표 없는 정수·실수·true/false는 Long·Double·Boolean, 나머지는 String ("256KB", "verify_peer" 등).
 */
public final class Hocon {
    private final String s;
    private int i;

    private Hocon(String s) {
        this.s = s;
    }

    public static Map<String, Object> parse(String text) {
        Hocon p = new Hocon(text);
        Map<String, Object> root = new LinkedHashMap<>();
        p.members(root, false);
        return root;
    }

    private void ws(boolean commas) {
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == '#' || (c == '/' && i + 1 < s.length() && s.charAt(i + 1) == '/')) {
                while (i < s.length() && s.charAt(i) != '\n') i++;
            } else if (Character.isWhitespace(c) || (commas && c == ',')) i++;
            else break;
        }
    }

    private void members(Map<String, Object> into, boolean braced) {
        while (true) {
            ws(true);
            if (i >= s.length()) {
                if (braced) throw err("'}' 가 없습니다");
                return;
            }
            if (s.charAt(i) == '}') {
                if (!braced) throw err("짝이 없는 '}'");
                i++;
                return;
            }
            List<String> path = key();
            ws(false);
            if (i >= s.length()) throw err("값이 없습니다");
            char c = s.charAt(i);
            Object value;
            if (c == '{') {
                i++;
                Map<String, Object> child = new LinkedHashMap<>();
                members(child, true);
                value = child;
            } else if (c == '=' || c == ':') {
                i++;
                ws(false);
                value = value();
            } else throw err("'=' 또는 '{' 가 와야 합니다");
            put(into, path, value);
        }
    }

    @SuppressWarnings("unchecked")
    private static void put(Map<String, Object> into, List<String> path, Object value) {
        Map<String, Object> m = into;
        for (int k = 0; k < path.size() - 1; k++) {
            Object next = m.get(path.get(k));
            if (!(next instanceof Map)) {
                next = new LinkedHashMap<String, Object>();
                m.put(path.get(k), next);
            }
            m = (Map<String, Object>) next;
        }
        String last = path.get(path.size() - 1);
        // 같은 객체 키가 두 번 나오면 합친다 (HOCON 규칙)
        if (value instanceof Map<?, ?> v && m.get(last) instanceof Map<?, ?> old) merge((Map<String, Object>) old, (Map<String, Object>) v);
        else m.put(last, value);
    }

    @SuppressWarnings("unchecked")
    private static void merge(Map<String, Object> into, Map<String, Object> from) {
        from.forEach((k, v) -> {
            if (v instanceof Map<?, ?> vm && into.get(k) instanceof Map<?, ?> im) merge((Map<String, Object>) im, (Map<String, Object>) vm);
            else into.put(k, v);
        });
    }

    private List<String> key() {
        List<String> path = new ArrayList<>();
        StringBuilder b = new StringBuilder();
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == '"') b.append(quoted());
            else if (c == '.') {
                path.add(b.toString());
                b.setLength(0);
                i++;
            } else if (Character.isLetterOrDigit(c) || c == '_' || c == '-' || c == '$') {
                b.append(c);
                i++;
            } else break;
        }
        path.add(b.toString());
        if (path.stream().anyMatch(String::isEmpty)) throw err("키가 와야 합니다");
        return path;
    }

    private Object value() {
        if (i >= s.length()) throw err("값이 없습니다");
        char c = s.charAt(i);
        if (c == '{') {
            i++;
            Map<String, Object> m = new LinkedHashMap<>();
            members(m, true);
            return m;
        }
        if (c == '[') {
            i++;
            List<Object> l = new ArrayList<>();
            while (true) {
                ws(true);
                if (i >= s.length()) throw err("']' 가 없습니다");
                if (s.charAt(i) == ']') {
                    i++;
                    return l;
                }
                l.add(value());
            }
        }
        if (c == '"') return quoted();
        int start = i;
        while (i < s.length()) {
            char d = s.charAt(i);
            if (d == '\n' || d == ',' || d == '}' || d == ']') break;
            if (d == '#' && i > start && Character.isWhitespace(s.charAt(i - 1))) break;
            i++;
        }
        return typed(s.substring(start, i).trim());
    }

    private String quoted() {
        if (s.startsWith("\"\"\"", i)) {
            int end = s.indexOf("\"\"\"", i + 3);
            if (end < 0) throw err("\"\"\" 가 닫히지 않았습니다");
            // EMQX는 """~ … ~""" 로도 쓴다
            String body = s.substring(i + 3, end);
            if (body.startsWith("~")) body = body.substring(1).stripLeading();
            if (body.endsWith("~")) body = body.substring(0, body.length() - 1).stripTrailing();
            i = end + 3;
            return body;
        }
        StringBuilder b = new StringBuilder();
        i++;
        while (i < s.length() && s.charAt(i) != '"') {
            char c = s.charAt(i++);
            if (c == '\\' && i < s.length()) {
                char e = s.charAt(i++);
                b.append(switch (e) {
                    case 'n' -> '\n';
                    case 't' -> '\t';
                    case 'r' -> '\r';
                    default -> e;
                });
            } else b.append(c);
        }
        if (i >= s.length()) throw err("따옴표가 닫히지 않았습니다");
        i++;
        return b.toString();
    }

    private static Object typed(String raw) {
        if (raw.equals("true")) return Boolean.TRUE;
        if (raw.equals("false")) return Boolean.FALSE;
        if (raw.matches("-?\\d{1,18}")) return Long.parseLong(raw);
        if (raw.matches("-?\\d+\\.\\d+")) return Double.parseDouble(raw);
        return raw;
    }

    private IllegalArgumentException err(String m) {
        int line = 1;
        for (int k = 0; k < Math.min(i, s.length()); k++) if (s.charAt(k) == '\n') line++;
        return new IllegalArgumentException("HOCON " + line + "행: " + m);
    }

    // ---- 읽은 값 다루기 ----

    /** 점 경로로 찾는다. 없으면 null. */
    public static Object at(Map<String, Object> root, String... path) {
        Object cur = root;
        for (String p : path) {
            if (!(cur instanceof Map<?, ?> m)) return null;
            cur = m.get(p);
        }
        return cur;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> mapAt(Map<String, Object> root, String... path) {
        return at(root, path) instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    /** 잎 값을 "a.b.c" → 글자 값으로 편다. 스칼라 배열은 "[x, y]", 객체 배열은 "a[0].k". */
    public static Map<String, String> flatten(Object node) {
        Map<String, String> out = new LinkedHashMap<>();
        flatten("", node, out);
        return out;
    }

    private static void flatten(String prefix, Object node, Map<String, String> out) {
        if (node instanceof Map<?, ?> m) {
            m.forEach((k, v) -> flatten(prefix.isEmpty() ? String.valueOf(k) : prefix + "." + k, v, out));
        } else if (node instanceof List<?> l) {
            if (l.stream().noneMatch(x -> x instanceof Map || x instanceof List)) {
                out.put(prefix, "[" + String.join(", ", l.stream().map(String::valueOf).toList()) + "]");
            } else {
                for (int k = 0; k < l.size(); k++) flatten(prefix + "[" + k + "]", l.get(k), out);
            }
        } else if (node != null) out.put(prefix, String.valueOf(node));
    }

    /** 다시 HOCON 글자로 (PUT /configs?mode=merge 본문). 문자열은 모두 따옴표로 감싼다. */
    public static String write(Object node) {
        StringBuilder b = new StringBuilder();
        write(node, b, 0, true);
        return b.toString();
    }

    private static void write(Object node, StringBuilder b, int depth, boolean top) {
        String pad = "  ".repeat(depth);
        if (node instanceof Map<?, ?> m) {
            if (!top) b.append("{\n");
            m.forEach((k, v) -> {
                b.append(top ? pad : pad + "  ").append(k).append(v instanceof Map ? " " : " = ");
                write(v, b, top ? depth : depth + 1, false);
                b.append('\n');
            });
            if (!top) b.append(pad).append('}');
        } else if (node instanceof List<?> l) {
            b.append('[');
            for (int k = 0; k < l.size(); k++) {
                if (k > 0) b.append(", ");
                write(l.get(k), b, depth + 1, false);
            }
            b.append(']');
        } else if (node instanceof String str) {
            b.append('"').append(str.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")).append('"');
        } else b.append(node);
    }
}
