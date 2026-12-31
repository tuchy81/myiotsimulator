package com.myiot.edge.link.demo;

import com.myiot.edge.cmdlink.CommandField;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 메모리 안 가짜 명령 영역 (PLC 한 대). 엔드포인트({@code demo://이름})마다 하나이고, 같은 엔드포인트의 링크는 같은 영역을 본다.
 * PLC 쪽 동작(스펙 01 §4.3을 줄임): REQ 상승 → ackDelay 뒤 ACK(또는 NAK) → doneDelay 뒤 대상 태그에 값 적용·RESULT·DONE,
 * REQ=0 → ACK·NAK·DONE 내림, 같은 CMD_SEQ는 다시 실행하지 않음, HB_EDGE가 5초 넘게 멈추면 NAK 9, min/max 밖이면 NAK 4.
 * 장애(fault): none | reject(NAK nakReason) | silent(무응답) | drift(적용값 + drift).
 */
final class DemoArea {
    static final long HB_STALE_MS = 5000;
    static final int NAK_RANGE = 4;
    static final int NAK_NO_HEARTBEAT = 9;
    private static final Map<String, DemoArea> AREAS = new ConcurrentHashMap<>();

    /** 링크가 연결할 때 넘기는 설정 (command.params). */
    record Config(long ackDelayMs, long doneDelayMs, String fault, int nakReason, double drift, String target, Double min, Double max) {}

    private final Map<CommandField, Object> area = new EnumMap<>(CommandField.class);
    final Map<String, Double> tags = new ConcurrentHashMap<>();
    private volatile Config cfg = new Config(100, 300, "none", 3, 3.0, null, null, null);
    private long reqAt = -1;
    private long hbAt = System.currentTimeMillis();
    private int lastSeq = -1;
    private boolean applied;
    private long executions;

    private DemoArea() {
        for (CommandField f : CommandField.values()) area.put(f, zero(f));
    }

    static DemoArea of(String endpoint) {
        return AREAS.computeIfAbsent(endpoint, k -> new DemoArea());
    }

    void configure(Config c) {
        cfg = c;
    }

    static Object zero(CommandField f) {
        return switch (f.type()) {
            case UINT16 -> 0;
            case REAL -> 0f;
            case BOOL -> false;
        };
    }

    private static boolean b(Object v) {
        return v instanceof Boolean x ? x : ((Number) v).intValue() != 0;
    }

    synchronized void write(CommandField f, Object v) {
        long now = System.currentTimeMillis();
        if (f == CommandField.HB_EDGE) hbAt = now;
        if (f == CommandField.CMD_REQ) {
            boolean was = b(area.get(CommandField.CMD_REQ));
            boolean on = b(v);
            if (!was && on) reqAt = now;
            if (!on) {
                reqAt = -1;
                area.put(CommandField.CMD_ACK, false);
                area.put(CommandField.CMD_NAK, false);
                area.put(CommandField.CMD_DONE, false);
            }
        }
        area.put(f, v);
    }

    synchronized Object read(CommandField f) {
        step();
        return area.get(f);
    }

    synchronized Double tag(String t) {
        step();
        return tags.get(t);
    }

    synchronized long executions() {
        return executions;
    }

    private void step() {
        Config c = cfg;
        if (reqAt < 0 || "silent".equals(c.fault())) return;
        long now = System.currentTimeMillis();
        long dt = now - reqAt;
        if (!b(area.get(CommandField.CMD_ACK)) && !b(area.get(CommandField.CMD_NAK)) && dt >= c.ackDelayMs()) {
            float v = ((Number) area.get(CommandField.CMD_VALUE)).floatValue();
            int reason = "reject".equals(c.fault()) ? c.nakReason()
                    : now - hbAt > HB_STALE_MS ? NAK_NO_HEARTBEAT
                    : (c.min() != null && v < c.min()) || (c.max() != null && v > c.max()) ? NAK_RANGE : 0;
            if (reason != 0) {
                area.put(CommandField.CMD_NAK, true);
                area.put(CommandField.CMD_REASON, reason);
                return;
            }
            int seq = ((Number) area.get(CommandField.CMD_SEQ)).intValue();
            area.put(CommandField.CMD_ACK, true);
            applied = seq == lastSeq; // 같은 CMD_SEQ는 다시 실행하지 않는다
            lastSeq = seq;
        }
        if (b(area.get(CommandField.CMD_ACK)) && !b(area.get(CommandField.CMD_DONE)) && dt >= c.doneDelayMs()) {
            float v = ((Number) area.get(CommandField.CMD_VALUE)).floatValue();
            String target = c.target();
            if (!applied) {
                if (target != null) tags.put(target, (double) (float) (v + ("drift".equals(c.fault()) ? c.drift() : 0)));
                executions++;
                applied = true;
            }
            area.put(CommandField.CMD_RESULT, target == null ? v : tags.getOrDefault(target, 0.0).floatValue());
            area.put(CommandField.CMD_DONE, true);
        }
    }
}
