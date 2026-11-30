package com.myiot.site.console;

import java.util.List;

/** 점검 항목 하나의 결과. status: PASS | WARN | FAIL. */
public record Check(String name, String status, String detail) {
    public static Check pass(String name, String detail) { return new Check(name, "PASS", detail); }
    public static Check warn(String name, String detail) { return new Check(name, "WARN", detail); }
    public static Check fail(String name, String detail) { return new Check(name, "FAIL", detail); }

    /** 하나라도 FAIL이면 FAIL, 아니고 WARN이 있으면 WARN, 그 외 PASS. */
    public static String overall(List<Check> checks) {
        if (checks.stream().anyMatch(c -> c.status().equals("FAIL"))) return "FAIL";
        return checks.stream().anyMatch(c -> c.status().equals("WARN")) ? "WARN" : "PASS";
    }

    @FunctionalInterface
    public interface Probe {
        String run() throws Exception;
    }

    /** probe가 돌려준 문자열이 detail. 예외는 FAIL. */
    public static Check of(String name, Probe p) {
        try {
            return pass(name, p.run());
        } catch (Exception e) {
            return fail(name, e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }
}
