package com.myiot.sim.fault;

import com.myiot.sim.engine.SignalEngine;
import com.myiot.sim.engine.VirtualPlc;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/** 장애 주입의 시작·해제·만료 (스펙 01 §5). 바뀔 때마다 가상 PLC에 다시 적용한다. */
public final class FaultService {
    private final SignalEngine engine;
    private final Map<String, Fault> active = new LinkedHashMap<>();
    private final AtomicLong ids = new AtomicLong();
    private Runnable onChange = () -> {};

    public FaultService(SignalEngine engine) { this.engine = engine; }

    /** 접속 끊기 상태가 바뀌었을 수 있을 때 부른다 (서버 열기·닫기). */
    public void setOnChange(Runnable r) { this.onChange = r; }

    public synchronized Fault start(Fault f, String source) {
        if (f == null || f.kind == null || !Fault.KINDS.contains(f.kind))
            throw new IllegalArgumentException("kind는 " + Fault.KINDS + " 중 하나여야 한다");
        if (f.plc == null || f.plc.isBlank()) throw new IllegalArgumentException("plc 가 필요하다 ('*'는 전체)");
        if (!"*".equals(f.plc)) {
            VirtualPlc p = engine.plc(f.plc);
            if (p == null) throw new IllegalArgumentException("가상 PLC가 없다: " + f.plc);
            if (Fault.TAG_KINDS.contains(f.kind)) {
                List<String> names = new ArrayList<>();
                if (f.tag != null) names.add(f.tag);
                else if (f.tags != null) names.addAll(f.tags);
                for (String n : names) if (!p.hasTag(n)) throw new IllegalArgumentException("태그가 없다: " + n);
            }
        }
        if (f.quality != null && !f.quality.equalsIgnoreCase("BAD") && !f.quality.equalsIgnoreCase("UNCERTAIN"))
            throw new IllegalArgumentException("quality는 BAD 또는 UNCERTAIN");
        long now = System.currentTimeMillis();
        f.id = "f-" + ids.incrementAndGet();
        f.startedAt = Instant.ofEpochMilli(now);
        f.endsAt = f.durationSec != null && f.durationSec > 0 ? Instant.ofEpochMilli(now + (long) (f.durationSec * 1000)) : null;
        f.source = source;
        active.put(f.id, f);
        reapply();
        return f;
    }

    public synchronized boolean stop(String id) {
        if (active.remove(id) == null) return false;
        reapply();
        return true;
    }

    public synchronized int stopAll(String plc) {
        int before = active.size();
        active.values().removeIf(f -> plc == null || "*".equals(plc) || plc.equals(f.plc));
        if (before != active.size()) reapply();
        return before - active.size();
    }

    /** 시간이 다 된 장애를 푼다. 엔진 틱마다 부른다. */
    public synchronized void expire(long nowMs) {
        if (active.isEmpty()) return;
        if (active.values().removeIf(f -> f.endsAt != null && f.endsAt.toEpochMilli() <= nowMs)) reapply();
    }

    public synchronized List<Fault> list() { return new ArrayList<>(active.values()); }

    public synchronized Fault get(String id) { return active.get(id); }

    private void reapply() {
        List<Fault> snap = new ArrayList<>(active.values());
        for (VirtualPlc p : engine.plcs()) p.applyFaults(snap);
        onChange.run();
    }
}
