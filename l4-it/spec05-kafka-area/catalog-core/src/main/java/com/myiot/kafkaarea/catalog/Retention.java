package com.myiot.kafkaarea.catalog;

/** 카탈로그의 보존 기간 표기 ("7d", "12h", "30m", "45s", "1000ms") → 밀리초. */
public final class Retention {
    private Retention() {}

    public static long toMillis(String s) {
        if (s == null || s.isBlank()) throw new IllegalArgumentException("retention is empty");
        String t = s.trim().toLowerCase();
        long mul;
        String num;
        if (t.endsWith("ms")) { mul = 1; num = t.substring(0, t.length() - 2); }
        else if (t.endsWith("d")) { mul = 86_400_000L; num = t.substring(0, t.length() - 1); }
        else if (t.endsWith("h")) { mul = 3_600_000L; num = t.substring(0, t.length() - 1); }
        else if (t.endsWith("m")) { mul = 60_000L; num = t.substring(0, t.length() - 1); }
        else if (t.endsWith("s")) { mul = 1_000L; num = t.substring(0, t.length() - 1); }
        else throw new IllegalArgumentException("retention must end with d/h/m/s/ms: " + s);
        try {
            long n = Long.parseLong(num.trim());
            if (n <= 0) throw new IllegalArgumentException("retention must be positive: " + s);
            return Math.multiplyExact(n, mul);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("invalid retention: " + s);
        }
    }
}
