package com.myiot.edge.testkit;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 번들 템플릿 검사용 Go text/template 부분 구현 (시험 키트 전용). C15(Go)는 진짜 text/template을 쓴다.
 * 지원: {@code {{.X}}}, {@code {{- … -}}} 공백 제거, {@code if/else/end}(조건: .X 목록이 비었는지, $i가 0인지),
 * {@code range .Links}, {@code range $i, $l := .Links}, {@code $l.X}. 그 밖의 액션은 IllegalArgumentException.
 */
final class MiniTemplate {
    private static final Pattern ACTION = Pattern.compile("\\{\\{(-?)\\s*(.*?)\\s*(-?)}}", Pattern.DOTALL);

    private sealed interface Node permits Text, Expr, If, Range {}

    private record Text(String s) implements Node {}

    private record Expr(String e) implements Node {}

    private record If(String cond, List<Node> then, List<Node> otherwise) implements Node {}

    private record Range(String idx, String var, String list, List<Node> body) implements Node {}

    private MiniTemplate() {}

    /** vars: 최상위 변수. 목록 값은 List<Map<String, Object>>. */
    static String render(String tmpl, Map<String, Object> vars) {
        List<Object> toks = tokens(tmpl);
        int[] pos = {0};
        List<Node> nodes = parse(toks, pos, false);
        if (pos[0] != toks.size()) throw new IllegalArgumentException("unexpected " + toks.get(pos[0]));
        StringBuilder sb = new StringBuilder();
        exec(nodes, vars, Map.of(), sb);
        return sb.toString();
    }

    /** 문자열(본문)과 String[]{액션}의 목록. 공백 제거 표시를 적용한다. */
    private static List<Object> tokens(String t) {
        List<Object> out = new ArrayList<>();
        Matcher m = ACTION.matcher(t);
        int last = 0;
        boolean trimNext = false;
        while (m.find()) {
            String text = t.substring(last, m.start());
            if (trimNext) text = text.replaceFirst("^\\s+", "");
            if (!m.group(1).isEmpty()) text = text.replaceFirst("\\s+$", "");
            out.add(text);
            out.add(new String[] {m.group(2)});
            trimNext = !m.group(3).isEmpty();
            last = m.end();
        }
        String text = t.substring(last);
        if (trimNext) text = text.replaceFirst("^\\s+", "");
        out.add(text);
        return out;
    }

    private static List<Node> parse(List<Object> toks, int[] pos, boolean nested) {
        List<Node> out = new ArrayList<>();
        while (pos[0] < toks.size()) {
            Object o = toks.get(pos[0]);
            if (o instanceof String s) {
                if (!s.isEmpty()) out.add(new Text(s));
                pos[0]++;
                continue;
            }
            String a = ((String[]) o)[0];
            if (a.equals("end") || a.equals("else")) {
                if (!nested) throw new IllegalArgumentException("unexpected {{" + a + "}}");
                return out;
            }
            pos[0]++;
            if (a.startsWith("if ")) {
                List<Node> then = parse(toks, pos, true);
                List<Node> otherwise = List.of();
                if (((String[]) toks.get(pos[0]))[0].equals("else")) {
                    pos[0]++;
                    otherwise = parse(toks, pos, true);
                }
                pos[0]++; // end
                out.add(new If(a.substring(3).trim(), then, otherwise));
            } else if (a.startsWith("range ")) {
                String r = a.substring(6).trim();
                String idx = null, var = null, list = r;
                Matcher m = Pattern.compile("^\\$(\\w+)\\s*,\\s*\\$(\\w+)\\s*:=\\s*(\\S+)$").matcher(r);
                if (m.matches()) {
                    idx = m.group(1);
                    var = m.group(2);
                    list = m.group(3);
                }
                List<Node> body = parse(toks, pos, true);
                pos[0]++; // end
                out.add(new Range(idx, var, list, body));
            } else if (a.matches("\\.[A-Za-z]\\w*|\\$\\w+\\.[A-Za-z]\\w*")) {
                out.add(new Expr(a));
            } else {
                throw new IllegalArgumentException("template action not supported: {{" + a + "}}");
            }
        }
        if (nested) throw new IllegalArgumentException("missing {{end}}");
        return out;
    }

    private static Object value(String e, Map<String, Object> dot, Map<String, Object> locals) {
        if (e.startsWith("$")) {
            int d = e.indexOf('.');
            Object base = locals.get(d < 0 ? e.substring(1) : e.substring(1, d));
            if (d < 0) return base;
            return base instanceof Map<?, ?> m ? m.get(e.substring(d + 1)) : null;
        }
        return dot.get(e.substring(1));
    }

    private static boolean truthy(Object v) {
        if (v == null) return false;
        if (v instanceof List<?> l) return !l.isEmpty();
        if (v instanceof Number n) return n.longValue() != 0;
        if (v instanceof Boolean b) return b;
        return !String.valueOf(v).isEmpty();
    }

    @SuppressWarnings("unchecked")
    private static void exec(List<Node> nodes, Map<String, Object> dot, Map<String, Object> locals, StringBuilder sb) {
        for (Node n : nodes) {
            switch (n) {
                case Text t -> sb.append(t.s());
                case Expr x -> sb.append(value(x.e(), dot, locals));
                case If i -> exec(truthy(value(i.cond(), dot, locals)) ? i.then() : i.otherwise(), dot, locals, sb);
                case Range r -> {
                    Object v = value(r.list(), dot, locals);
                    List<Object> items = v instanceof List<?> l ? (List<Object>) l : List.of();
                    for (int k = 0; k < items.size(); k++) {
                        Map<String, Object> loc = new java.util.HashMap<>(locals);
                        if (r.idx() != null) loc.put(r.idx(), k);
                        if (r.var() != null) loc.put(r.var(), items.get(k));
                        exec(r.body(), (Map<String, Object>) items.get(k), loc, sb);
                    }
                }
            }
        }
    }
}
