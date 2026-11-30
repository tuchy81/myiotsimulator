package com.myiot.edge.cmd;

import com.myiot.contracts.CommandArea;
import com.myiot.contracts.edgeconfig.EdgeConfig;
import com.myiot.edge.cmd.plc.CmdField;
import com.myiot.edge.cmd.plc.PlcLink;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 시험용 가짜 PLC. 스펙 00 §3.3의 명령 영역과 스펙 01 §4.3의 인터록(범위 80–320, 하트비트 5초, 같은 SEQ 재실행 안 함)을 흉내 낸다.
 * 시계는 시험이 돌린다. REQ 상승 뒤 ackDelay에 ACK(또는 NAK), doneDelay에 DONE.
 */
class FakePlc implements PlcLink {
    final AtomicLong clock;
    final Map<CmdField, Number> area = new EnumMap<>(CmdField.class);
    final Map<String, Double> tags = new HashMap<>();
    final List<String> writes = new ArrayList<>();
    long ackDelay = 150;
    long doneDelay = 600;
    boolean silent;          // cmdTimeout: ACK·NAK를 내지 않는다
    int forceNak;            // cmdReject: 지정 사유로 NAK
    double drift;            // readbackDrift: 적용값을 목표와 다르게
    String writableTag = "weld/current_sp";
    private long reqAt = -1;
    private long hbAt;
    private int lastSeq = -1;
    private boolean applied;
    int executions;

    FakePlc(AtomicLong clock) {
        this.clock = clock;
        for (CmdField f : CmdField.values()) area.put(f, 0);
        tags.put("weld/current_sp", 240.0);
        hbAt = clock.get();
    }

    /** 시간이 흐른 만큼 PLC 로직을 돌린다. */
    private void step() {
        if (reqAt < 0 || silent) return;
        long dt = clock.get() - reqAt;
        if (area.get(CmdField.CMD_ACK).intValue() == 0 && area.get(CmdField.CMD_NAK).intValue() == 0 && dt >= ackDelay) {
            float v = area.get(CmdField.CMD_VALUE).floatValue();
            int seq = area.get(CmdField.CMD_SEQ).intValue();
            int reason = forceNak != 0 ? forceNak
                    : clock.get() - hbAt > CommandArea.HB_STALE_MS ? CommandArea.NAK_NO_HEARTBEAT
                    : area.get(CmdField.CMD_CODE).intValue() != 1201 ? CommandArea.NAK_UNKNOWN_CODE
                    : v < 80 || v > 320 ? CommandArea.NAK_RANGE : 0;
            if (reason != 0) {
                area.put(CmdField.CMD_NAK, 1);
                area.put(CmdField.CMD_REASON, reason);
                return;
            }
            area.put(CmdField.CMD_ACK, 1);
            applied = seq == lastSeq; // 같은 CMD_SEQ는 다시 실행하지 않는다
            lastSeq = seq;
        }
        if (area.get(CmdField.CMD_ACK).intValue() == 1 && area.get(CmdField.CMD_DONE).intValue() == 0 && dt >= doneDelay) {
            float v = area.get(CmdField.CMD_VALUE).floatValue();
            if (!applied) {
                tags.put(writableTag, v + drift);
                executions++;
                applied = true;
            }
            area.put(CmdField.CMD_RESULT, tags.get(writableTag).floatValue());
            area.put(CmdField.CMD_DONE, 1);
        }
    }

    private void write(CmdField f, Number v) {
        writes.add(f.name() + "=" + v);
        if (f == CmdField.HB_EDGE) hbAt = clock.get();
        if (f == CmdField.CMD_REQ) {
            boolean was = area.get(CmdField.CMD_REQ).intValue() != 0;
            boolean now = v.intValue() != 0;
            if (!was && now) reqAt = clock.get();
            if (!now) { // REQ=0 → PLC가 ACK·NAK·DONE을 0으로
                reqAt = -1;
                area.put(CmdField.CMD_ACK, 0);
                area.put(CmdField.CMD_NAK, 0);
                area.put(CmdField.CMD_DONE, 0);
            }
        }
        area.put(f, v);
    }

    @Override
    public void connect() { }

    @Override
    public void writeU16(CmdField f, int v) {
        write(f, v);
    }

    @Override
    public void writeReal(CmdField f, float v) {
        write(f, v);
    }

    @Override
    public void writeBool(CmdField f, boolean v) {
        write(f, v ? 1 : 0);
    }

    @Override
    public int readU16(CmdField f) {
        step();
        return area.get(f).intValue();
    }

    @Override
    public boolean readBool(CmdField f) {
        step();
        return area.get(f).intValue() != 0;
    }

    @Override
    public float readReal(CmdField f) {
        step();
        return area.get(f).floatValue();
    }

    @Override
    public double readTag(EdgeConfig.Tag tag) {
        step();
        return tags.get(tag.tag());
    }

    @Override
    public void close() { }

    /** 명령 영역에 쓴 적이 있는가 (하트비트 제외). */
    boolean commandWritten() {
        return writes.stream().anyMatch(w -> w.startsWith("CMD_SEQ") || w.startsWith("CMD_REQ=1"));
    }
}
