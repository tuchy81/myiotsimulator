package com.myiot.edge.linktck;

import com.myiot.contracts.CommandArea;
import com.myiot.edge.cmdlink.CommandField;
import com.myiot.edge.cmdlink.CommandLink;
import com.myiot.edge.cmdlink.LinkException;
import com.myiot.edge.cmdlink.LinkHealth;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * 프로토콜 중립 가짜 PLC (시험용). 아키텍처 §10.1 명령 영역과 스펙 01 §4.3 인터록(코드 1201, 범위 80–320, 하트비트 5초 정지 → NAK 9,
 * 같은 CMD_SEQ는 다시 실행하지 않음)을 흉내 낸다. REQ 상승 뒤 ackDelay에 ACK(또는 NAK), doneDelay에 DONE.
 * 상태는 읽을 때({@link #get}) 시계를 보고 진행한다. 시험은 시계를 직접 돌리거나 실시간 시계를 쓴다.
 * <p>프로토콜 하네스(Modbus·OPC UA 서버)가 이 영역을 바깥에 노출하고, {@link #link()}는 메모리 안에서 바로 붙는 {@link CommandLink}다.
 */
public final class FakePlc {
    private final LongSupplier clock;
    private final Map<CommandField, Object> area = new EnumMap<>(CommandField.class);
    /** 태그 현재값 (재읽기 대상). */
    public final Map<String, Double> tags = new ConcurrentHashMap<>();
    /** 명령 영역 쓰기 기록 ("CMD_REQ=1", "CMD_VALUE=245.0" …). */
    public final List<String> writes = Collections.synchronizedList(new ArrayList<>());
    public volatile long ackDelay = 150;
    public volatile long doneDelay = 600;
    /** 무응답: ACK·NAK를 내지 않는다. */
    public volatile boolean silent;
    /** 거부: 지정 사유로 NAK (0이면 끔). */
    public volatile int forceNak;
    /** 재읽기 불일치: 적용값을 목표와 다르게. */
    public volatile double drift;
    public volatile Set<Integer> codes = Set.of(1201);
    public volatile double min = 80;
    public volatile double max = 320;
    /** 명령이 바꾸는 태그. */
    public volatile String writableTag = "weld/current_sp";
    public volatile int executions;
    private long reqAt = -1;
    private long hbAt;
    private int lastSeq = -1;
    private boolean applied;

    public FakePlc(LongSupplier clock) {
        this.clock = clock;
        for (CommandField f : CommandField.values()) area.put(f, zero(f));
        tags.put(writableTag, 240.0);
        hbAt = clock.getAsLong();
    }

    /** 실시간 시계. */
    public FakePlc() {
        this(System::currentTimeMillis);
    }

    /** 장애를 모두 끈다. */
    public void healthy() {
        silent = false;
        forceNak = 0;
        drift = 0;
    }

    static Object zero(CommandField f) {
        return switch (f.type()) {
            case UINT16 -> 0;
            case REAL -> 0f;
            case BOOL -> false;
        };
    }

    private static int i(Object v) {
        return v instanceof Boolean b ? (b ? 1 : 0) : ((Number) v).intValue();
    }

    private static boolean b(Object v) {
        return v instanceof Boolean x ? x : ((Number) v).intValue() != 0;
    }

    private static float f(Object v) {
        return v instanceof Boolean x ? (x ? 1 : 0) : ((Number) v).floatValue();
    }

    /** 값을 필드 타입으로 바꾼다 (UINT16 → Integer, REAL → Float, BOOL → Boolean). */
    public static Object typed(CommandField fld, Object v) {
        return switch (fld.type()) {
            case UINT16 -> i(v) & 0xFFFF;
            case REAL -> f(v);
            case BOOL -> b(v);
        };
    }

    /** 시간이 흐른 만큼 PLC 로직을 돌린다. */
    private void step() {
        if (reqAt < 0 || silent) return;
        long now = clock.getAsLong();
        long dt = now - reqAt;
        if (!b(area.get(CommandField.CMD_ACK)) && !b(area.get(CommandField.CMD_NAK)) && dt >= ackDelay) {
            float v = f(area.get(CommandField.CMD_VALUE));
            int seq = i(area.get(CommandField.CMD_SEQ));
            int reason = forceNak != 0 ? forceNak
                    : now - hbAt > CommandArea.HB_STALE_MS ? CommandArea.NAK_NO_HEARTBEAT
                    : !codes.contains(i(area.get(CommandField.CMD_CODE))) ? CommandArea.NAK_UNKNOWN_CODE
                    : v < min || v > max ? CommandArea.NAK_RANGE : 0;
            if (reason != 0) {
                area.put(CommandField.CMD_NAK, true);
                area.put(CommandField.CMD_REASON, reason);
                return;
            }
            area.put(CommandField.CMD_ACK, true);
            applied = seq == lastSeq; // 같은 CMD_SEQ는 다시 실행하지 않는다
            lastSeq = seq;
        }
        if (b(area.get(CommandField.CMD_ACK)) && !b(area.get(CommandField.CMD_DONE)) && dt >= doneDelay) {
            float v = f(area.get(CommandField.CMD_VALUE));
            if (!applied) {
                tags.put(writableTag, (double) (float) (v + drift));
                executions++;
                applied = true;
            }
            area.put(CommandField.CMD_RESULT, tags.getOrDefault(writableTag, 0.0).floatValue());
            area.put(CommandField.CMD_DONE, true);
        }
    }

    /** 엣지 쪽 쓰기 (HB_EDGE, CMD_SEQ, CMD_CODE, CMD_VALUE, CMD_REQ). */
    public synchronized void set(CommandField fld, Object value) {
        Object v = typed(fld, value);
        writes.add(fld.name() + "=" + (v instanceof Boolean x ? (x ? "1" : "0") : v));
        long now = clock.getAsLong();
        if (fld == CommandField.HB_EDGE) hbAt = now;
        if (fld == CommandField.CMD_REQ) {
            boolean was = b(area.get(CommandField.CMD_REQ));
            boolean on = b(v);
            if (!was && on) reqAt = now;
            if (!on) { // REQ=0 → PLC가 ACK·NAK·DONE을 0으로
                reqAt = -1;
                area.put(CommandField.CMD_ACK, false);
                area.put(CommandField.CMD_NAK, false);
                area.put(CommandField.CMD_DONE, false);
            }
        }
        area.put(fld, v);
    }

    /** 필드 현재값 (읽기 필드는 PLC 로직을 진행한 뒤). */
    public synchronized Object get(CommandField fld) {
        step();
        return area.get(fld);
    }

    public synchronized double tag(String t) {
        step();
        Double v = tags.get(t);
        if (v == null) throw new IllegalArgumentException("unknown tag " + t);
        return v;
    }

    /** 명령 영역에 쓴 적이 있는가 (하트비트 제외). */
    public boolean commandWritten() {
        synchronized (writes) {
            return writes.stream().anyMatch(w -> w.startsWith("CMD_SEQ") || w.startsWith("CMD_REQ=1"));
        }
    }

    /** 메모리 안에서 바로 붙는 링크 (프로토콜 없음). 시험용. */
    public CommandLink link() {
        FakePlc plc = this;
        return new CommandLink() {
            @Override
            public void connect() { }

            @Override
            public void write(CommandField field, Object value) throws LinkException {
                if (field.dir() != CommandField.Dir.WRITE) throw new LinkException("config", field + " is not writable");
                plc.set(field, value);
            }

            @Override
            public Object read(CommandField field) {
                return plc.get(field);
            }

            @Override
            public Object readTag(String tag) throws LinkException {
                try {
                    return plc.tag(tag);
                } catch (IllegalArgumentException e) {
                    throw new LinkException("config", e.getMessage());
                }
            }

            @Override
            public LinkHealth health() {
                return new LinkHealth(true, null, 0, "fake");
            }

            @Override
            public void close() { }
        };
    }
}
