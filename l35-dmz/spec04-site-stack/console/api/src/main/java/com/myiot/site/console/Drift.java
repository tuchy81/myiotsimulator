package com.myiot.site.console;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 원본(site.yaml에서 만든 설정)과 브로커의 실제 설정을 비교하는 규칙 (스펙 04 §4.4). 상태가 없는 순수 함수다.
 * 차이의 종류: VALUE(값이 다름) → 원본으로 되돌리기, EXTRA(원본에 없는 항목) → 삭제, MISSING(실제에 없는 항목) → 재적용.
 */
public final class Drift {
    public static final String VALUE = "VALUE", EXTRA = "EXTRA", MISSING = "MISSING";
    public static final String REVERT = "REVERT", DELETE = "DELETE", REAPPLY = "REAPPLY";

    /**
     * @param id     되돌리기에서 쓰는 식별자. "{area}:{대상}[:{경로}]"
     * @param area   listener | zone | mqtt | authz | acl
     * @param action 화면의 조작: REVERT | DELETE | REAPPLY
     */
    public record Item(String id, String kind, String area, String path, String expected, String actual, String action, String note) {}

    private Drift() {}

    public static Item value(String area, String id, String path, String expected, String actual, String note) {
        return new Item(id, VALUE, area, path, expected, actual, REVERT, note);
    }

    public static Item extra(String area, String id, String path, String actual, String note) {
        return new Item(id, EXTRA, area, path, null, actual, DELETE, note);
    }

    public static Item missing(String area, String id, String path, String expected, String note) {
        return new Item(id, MISSING, area, path, expected, null, REAPPLY, note);
    }

    /**
     * 원본에 적힌 잎 값만 비교한다 (원본이 정하지 않은 값은 브로커 기본값이라 보지 않는다).
     * 실제에 그 경로가 없으면 MISSING, 값이 다르면 VALUE.
     */
    public static List<Item> compare(String area, String target, Map<String, String> expected, Map<String, String> actual, Set<String> ignore) {
        List<Item> out = new ArrayList<>();
        expected.forEach((path, exp) -> {
            if (ignore.contains(path)) return;
            String act = actual.get(path);
            String id = area + ":" + target + ":" + path;
            String shown = target + "." + path;
            if (act == null) out.add(missing(area, id, shown, exp, null));
            else if (!same(path, exp, act)) out.add(value(area, id, shown, exp, act, null));
        });
        return out;
    }

    /** 표기만 다른 값은 같다고 본다: 따옴표, 숫자 표기, bind의 "0.0.0.0:8883" = ":8883" = "8883". */
    public static boolean same(String path, String expected, String actual) {
        String a = norm(expected), b = norm(actual);
        if (a.equals(b)) return true;
        if (path.equals("bind") || path.endsWith(".bind")) return bind(a).equals(bind(b));
        try {
            return new BigDecimal(a).compareTo(new BigDecimal(b)) == 0;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static String norm(String v) {
        String t = v == null ? "" : v.trim();
        if (t.length() >= 2 && t.startsWith("\"") && t.endsWith("\"")) t = t.substring(1, t.length() - 1);
        return t;
    }

    private static String bind(String v) {
        if (v.startsWith("0.0.0.0:")) return v.substring(8);
        return v.startsWith(":") ? v.substring(1) : v;
    }

    // ---- ACL (acl.conf, Erlang term) ----

    /** 주석(%%)을 빼고 규칙 단위(마침표로 끝나는 term)로 나눈다. 공백 차이는 없앤다. */
    public static List<String> aclRules(String text) {
        List<String> rules = new ArrayList<>();
        if (text == null) return rules;
        StringBuilder cur = new StringBuilder();
        boolean quote = false;
        int depth = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (quote) {
                cur.append(c);
                if (c == '\\' && i + 1 < text.length()) cur.append(text.charAt(++i));
                else if (c == '"') quote = false;
                continue;
            }
            if (c == '%') {
                while (i < text.length() && text.charAt(i) != '\n') i++;
                continue;
            }
            if (c == '"') {
                quote = true;
                cur.append(c);
            } else if (Character.isWhitespace(c)) {
                // term 사이 공백은 버린다
            } else if (c == '.' && depth == 0) {
                if (cur.length() > 0) rules.add(cur.toString());
                cur.setLength(0);
            } else {
                if (c == '{' || c == '[') depth++;
                else if (c == '}' || c == ']') depth--;
                cur.append(c);
                if (c == ',') cur.append(' ');
            }
        }
        if (cur.length() > 0) rules.add(cur.toString());
        return rules;
    }

    /**
     * 규칙 단위 비교. 실제에만 있으면 EXTRA(삭제), 원본에만 있으면 MISSING(재적용), 규칙은 같은데 순서가 다르면 VALUE 하나.
     * ACL은 순서대로 평가하므로 순서도 설정의 일부다.
     */
    public static List<Item> aclDiff(String expectedAcl, String actualAcl) {
        List<String> exp = aclRules(expectedAcl), act = aclRules(actualAcl);
        List<Item> out = new ArrayList<>();
        List<String> rest = new ArrayList<>(exp);
        for (int k = 0; k < act.size(); k++) {
            String r = act.get(k);
            if (!rest.remove(r)) out.add(extra("acl", "acl:extra:" + hash(r), "acl.conf 규칙 " + (k + 1) + "번째", r, "원본(site.yaml·템플릿)에 없는 규칙"));
        }
        for (String r : rest) out.add(missing("acl", "acl:missing:" + hash(r), "acl.conf", r, "적용이 빠진 규칙"));
        if (out.isEmpty() && !exp.equals(act)) {
            out.add(value("acl", "acl:order", "acl.conf 규칙 순서", exp.size() + "개 규칙(원본 순서)", "순서가 다름", "ACL은 순서대로 평가한다"));
        }
        return out;
    }

    static String hash(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8))).substring(0, 12);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
