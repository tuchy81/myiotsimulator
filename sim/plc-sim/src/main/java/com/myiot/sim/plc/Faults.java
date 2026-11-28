package com.myiot.sim.plc;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** 장애 주입 상태. 응답 지연, 특정 레지스터 오류 응답, 연결 끊기(서버 리스너 중단). */
public class Faults {
    volatile long delayMs;
    final Set<String> errorAddresses = ConcurrentHashMap.newKeySet(); // "HR:4"
    volatile long disconnectedUntil;

    boolean isError(String table, int from, int count) {
        for (int i = from; i < from + count; i++) if (errorAddresses.contains(table + ":" + i)) return true;
        return false;
    }

    void sleepIfDelayed() {
        long d = delayMs;
        if (d <= 0) return;
        try {
            Thread.sleep(d);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
