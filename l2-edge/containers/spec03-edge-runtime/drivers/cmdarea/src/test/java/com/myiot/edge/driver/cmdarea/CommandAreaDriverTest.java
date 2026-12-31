package com.myiot.edge.driver.cmdarea;

import static org.junit.jupiter.api.Assertions.*;

import com.myiot.edge.spi.CommandWrite;
import com.myiot.edge.spi.DriverException;
import com.myiot.edge.spi.WriteOutcome;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * 쓰기 권한 드라이버의 명령 영역 핸드셰이크 (B05 (6)): 핸드셰이크 5종 — 수락, 거부, 무응답, 재읽기 불일치, SEQ 재전송.
 * 판정(VERIFIED·E_READBACK)은 C04가 하므로 드라이버는 PLC가 돌려준 결과만 넘긴다.
 */
class CommandAreaDriverTest {
    /** 실시간으로 도는 가짜 PLC (인터록: 범위 80–320, 같은 SEQ 재실행 안 함). REQ 상승 30ms 뒤 ACK·NAK, 80ms 뒤 DONE. */
    static final class Plc implements CmdLink {
        final Map<CmdField, Number> area = new EnumMap<>(CmdField.class);
        final List<String> writes = new ArrayList<>();
        double sp = 240;
        double drift;
        boolean silent;
        int forceNak;
        int executions;
        long reqAt = -1;
        int lastSeq = -1;
        boolean applied;
        boolean closed;

        Plc() {
            for (CmdField f : CmdField.values()) area.put(f, 0);
        }

        synchronized void step() {
            if (reqAt < 0 || silent) return;
            long dt = System.currentTimeMillis() - reqAt;
            if (area.get(CmdField.CMD_ACK).intValue() == 0 && area.get(CmdField.CMD_NAK).intValue() == 0 && dt >= 30) {
                float v = area.get(CmdField.CMD_VALUE).floatValue();
                int reason = forceNak != 0 ? forceNak : v < 80 || v > 320 ? 4 : 0;
                if (reason != 0) {
                    area.put(CmdField.CMD_NAK, 1);
                    area.put(CmdField.CMD_REASON, reason);
                    return;
                }
                area.put(CmdField.CMD_ACK, 1);
                int seq = area.get(CmdField.CMD_SEQ).intValue();
                applied = seq == lastSeq;
                lastSeq = seq;
            }
            if (area.get(CmdField.CMD_ACK).intValue() == 1 && area.get(CmdField.CMD_DONE).intValue() == 0 && dt >= 80) {
                if (!applied) {
                    sp = area.get(CmdField.CMD_VALUE).floatValue() + drift;
                    executions++;
                    applied = true;
                }
                area.put(CmdField.CMD_RESULT, (float) sp);
                area.put(CmdField.CMD_DONE, 1);
            }
        }

        synchronized void w(CmdField f, Number v) {
            writes.add(f + "=" + v);
            if (f == CmdField.CMD_REQ) {
                boolean was = area.get(CmdField.CMD_REQ).intValue() != 0;
                boolean now = v.intValue() != 0;
                if (!was && now) reqAt = System.currentTimeMillis();
                if (!now) {
                    reqAt = -1;
                    area.put(CmdField.CMD_ACK, 0);
                    area.put(CmdField.CMD_NAK, 0);
                    area.put(CmdField.CMD_DONE, 0);
                }
            }
            area.put(f, v);
        }

        public void writeU16(CmdField f, int v) { w(f, v); }

        public void writeReal(CmdField f, float v) { w(f, v); }

        public void writeBool(CmdField f, boolean v) { w(f, v ? 1 : 0); }

        public int readU16(CmdField f) { step(); return area.get(f).intValue(); }

        public boolean readBool(CmdField f) { step(); return area.get(f).intValue() != 0; }

        public float readReal(CmdField f) { step(); return area.get(f).floatValue(); }

        public void close() { closed = true; }
    }

    static CommandWrite cmd(long seq, double value, long ackMs, long deadlineInMs) {
        return new CommandWrite("w/" + seq, "w", seq, 1201, value, "Float", ackMs, System.currentTimeMillis() + deadlineInMs);
    }

    @Test
    void acceptWritesInSpecOrderAndReturnsPlcResult() throws Exception {
        Plc plc = new Plc();
        CommandAreaDriver d = new CommandAreaDriver(() -> plc);
        WriteOutcome o = d.write(cmd(77, 245.0, 500, 3000));
        assertEquals("DONE", o.outcome());
        assertEquals(245.0f, ((Number) o.result()).floatValue());
        int i = plc.writes.indexOf("CMD_SEQ=77");
        assertEquals(List.of("CMD_SEQ=77", "CMD_CODE=1201", "CMD_VALUE=245.0", "CMD_REQ=1", "CMD_REQ=0"), plc.writes.subList(i, i + 5));
    }

    @Test
    void rejectTimeoutDriftAndSeqRetransmit() throws Exception {
        Plc plc = new Plc();
        CommandAreaDriver d = new CommandAreaDriver(() -> plc);
        // 거부: 범위 밖 → NAK 4
        WriteOutcome nak = d.write(cmd(1, 500.0, 500, 3000));
        assertEquals("NAK", nak.outcome());
        assertEquals("4", nak.plcReason());
        // 재읽기 불일치: 드라이버는 판정하지 않고 PLC 결과(248)를 그대로 넘긴다
        plc.drift = 3;
        WriteOutcome drift = d.write(cmd(2, 245.0, 500, 3000));
        assertEquals("DONE", drift.outcome());
        assertEquals(248.0f, ((Number) drift.result()).floatValue());
        plc.drift = 0;
        // SEQ 재전송: 같은 CMD_SEQ는 PLC가 다시 실행하지 않는다
        int n = plc.executions;
        d.write(cmd(3, 250.0, 500, 3000));
        d.write(cmd(3, 260.0, 500, 3000));
        assertEquals(n + 1, plc.executions);
        assertEquals(250.0, plc.sp);
        // 무응답: ACK·NAK가 없으면 ackTimeout 뒤 TIMEOUT, REQ는 내린다
        plc.silent = true;
        long t0 = System.currentTimeMillis();
        assertEquals("TIMEOUT", d.write(cmd(4, 245.0, 300, 3000)).outcome());
        assertTrue(System.currentTimeMillis() - t0 >= 300);
        assertEquals("CMD_REQ=0", plc.writes.get(plc.writes.size() - 1));
    }

    @Test
    void heartbeatAndReconnect() throws Exception {
        List<Plc> made = new ArrayList<>();
        boolean[] fail = {false};
        CommandAreaDriver d = new CommandAreaDriver(() -> {
            if (fail[0]) throw new IllegalStateException(new DriverException("refused", "connection refused"));
            Plc p = new Plc();
            made.add(p);
            return p;
        });
        d.heartbeat(65537);
        assertEquals("HB_EDGE=1", made.get(0).writes.get(0), "16비트로 감는다");
        d.close();
        assertTrue(made.get(0).closed);
        fail[0] = true;
        DriverException e = assertThrows(DriverException.class, () -> d.heartbeat(2));
        assertEquals("refused", e.reason());
        fail[0] = false;
        d.heartbeat(3);
        assertEquals(2, made.size(), "끊긴 뒤 다음 호출에서 다시 붙는다");
        assertEquals("NAK", d.write(new CommandWrite("x", "x", 5, 1201, "abc", "String", 500, 0)).outcome(), "숫자가 아닌 값");
    }
}
