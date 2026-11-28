package com.myiot.edge.collector.driver;

/** Modicon 주소 "HR40001" → 테이블 + 0-기반 오프셋 + 워드 수. 기준값보다 작은 숫자는 오프셋 그대로. */
public record ModbusAddress(String table, int offset, int words) {
    public static ModbusAddress parse(String s, String type) {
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
        int words = switch (type) {
            case "bool", "int16", "uint16" -> 1;
            case "int32", "uint32", "float32" -> 2;
            case "int64", "float64" -> 4;
            default -> throw new IllegalArgumentException("type " + type + " not supported for Modbus");
        };
        if ((t.equals("CO") || t.equals("DI")) && !type.equals("bool")) throw new IllegalArgumentException(s + " must be bool");
        return new ModbusAddress(t, n >= base ? n - base : n, words);
    }
}
