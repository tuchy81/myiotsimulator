package com.myiot.kafkatestkit;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 아주 단순한 명령줄 해석: --name value, --flag. 같은 이름을 여러 번 쓰면 쉼표로 이어 붙인다. */
final class Args {
    private final Map<String, String> values = new HashMap<>();
    private final List<String> used = new ArrayList<>();

    Args(String[] argv, int from) {
        for (int i = from; i < argv.length; i++) {
            String a = argv[i];
            if (!a.startsWith("--")) throw new IllegalArgumentException("unexpected argument: " + a);
            String name = a.substring(2), val = "true";
            int eq = name.indexOf('=');
            if (eq > 0) {
                val = name.substring(eq + 1);
                name = name.substring(0, eq);
            } else if (i + 1 < argv.length && !argv[i + 1].startsWith("--")) {
                val = argv[++i];
            }
            values.merge(name, val, (x, y) -> x + "," + y);
        }
    }

    String get(String name, String env, String def) {
        used.add(name);
        String v = values.get(name);
        if (v == null && env != null) v = System.getenv(env);
        return v == null || v.isBlank() ? def : v;
    }

    String get(String name, String def) {
        return get(name, null, def);
    }

    int intOf(String name, int def) {
        return Integer.parseInt(get(name, String.valueOf(def)));
    }

    long longOf(String name, long def) {
        return Long.parseLong(get(name, String.valueOf(def)));
    }

    boolean flag(String name) {
        return Boolean.parseBoolean(get(name, "false"));
    }

    List<String> list(String name, String def) {
        String v = get(name, def);
        List<String> out = new ArrayList<>();
        if (v != null) for (String s : v.split(",")) if (!s.isBlank()) out.add(s.trim());
        return out;
    }

    /** 모르는 옵션이 있으면 오류. 모든 get 뒤에 부른다. */
    void rejectUnknown() {
        for (String k : values.keySet()) if (!used.contains(k)) throw new IllegalArgumentException("unknown option --" + k);
    }
}
