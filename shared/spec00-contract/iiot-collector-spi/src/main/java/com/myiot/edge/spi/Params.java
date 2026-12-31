package com.myiot.edge.spi;

import java.util.Map;

/** params 값 꺼내기 도우미 (B16-5). 형식이 틀리거나 필수 값이 없으면 DriverException("config", …). */
public final class Params {
    private Params() {}

    public static String string(Map<String, Object> p, String key, String def) {
        Object v = p == null ? null : p.get(key);
        return v == null ? def : String.valueOf(v);
    }

    public static String requiredString(Map<String, Object> p, String key) throws DriverException {
        String v = string(p, key, null);
        if (v == null || v.isBlank()) throw new DriverException("config", "params." + key + " is required");
        return v;
    }

    public static Integer integer(Map<String, Object> p, String key, Integer def) throws DriverException {
        Object v = p == null ? null : p.get(key);
        if (v == null) return def;
        if (v instanceof Number n) return n.intValue();
        try {
            return Integer.parseInt(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            throw new DriverException("config", "params." + key + " must be an integer: " + v);
        }
    }

    public static Double number(Map<String, Object> p, String key, Double def) throws DriverException {
        Object v = p == null ? null : p.get(key);
        if (v == null) return def;
        if (v instanceof Number n) return n.doubleValue();
        try {
            return Double.parseDouble(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            throw new DriverException("config", "params." + key + " must be a number: " + v);
        }
    }

    public static boolean bool(Map<String, Object> p, String key, boolean def) {
        Object v = p == null ? null : p.get(key);
        if (v == null) return def;
        if (v instanceof Boolean b) return b;
        return Boolean.parseBoolean(String.valueOf(v).trim());
    }
}
