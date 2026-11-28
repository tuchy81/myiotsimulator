package com.myiot.sim.plc;

/** Modicon 주소 "HR40001" → 테이블(HR/IR/CO/DI) + 0-기반 오프셋. 기준값보다 작은 숫자는 오프셋 그대로. */
public record Address(String table, int offset) {
    public static Address parse(String s) {
        if (s == null || s.length() < 3) throw new IllegalArgumentException("bad address " + s);
        String t = s.substring(0, 2).toUpperCase();
        int n = Integer.parseInt(s.substring(2));
        int base = switch (t) {
            case "HR" -> 40001;
            case "IR" -> 30001;
            case "CO" -> 1;
            case "DI" -> 10001;
            default -> throw new IllegalArgumentException("unknown table in " + s);
        };
        return new Address(t, n >= base ? n - base : n);
    }

    public static int words(String type) {
        return switch (type) {
            case "bool", "int16", "uint16" -> 1;
            case "int32", "uint32", "float32" -> 2;
            case "int64", "float64" -> 4;
            default -> throw new IllegalArgumentException("unsupported type " + type);
        };
    }
}
