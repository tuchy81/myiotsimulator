package com.myiot.sim;

import static org.junit.jupiter.api.Assertions.*;

import com.myiot.contracts.CommandArea;
import com.myiot.sim.command.CmdField;
import com.myiot.sim.command.CommandLogEntry;
import com.myiot.sim.engine.SignalEngine;
import com.myiot.sim.engine.VirtualPlc;
import com.myiot.sim.fault.Fault;
import com.myiot.sim.fault.FaultService;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** 명령 영역 핸드셰이크와 인터록 (스펙 00 §3.3, 스펙 01 §4.3; S1-05–07). 시각은 시험이 정한다. */
class CommandProcessorTest {
    private SignalEngine engine;
    private VirtualPlc plc;
    private FaultService faults;
    private long now = 1_000_000;

    @BeforeEach
    void setUp() {
        engine = TestSupport.engine(1);
        plc = engine.plc("PLC-03");
        faults = new FaultService(engine);
        engine.step(now);
        plc.setManual(TestSupport.STATE, 1, now);          // 운전 중
    }

    private boolean flag(CmdField f) { return (Boolean) plc.readCmd(f, now); }

    private int word(CmdField f) { return (Integer) plc.readCmd(f, now); }

    private float real(CmdField f) { return (Float) plc.readCmd(f, now); }

    private void request(int seq, int code, float value) {
        plc.writeCmd(CmdField.HB_EDGE, (word(CmdField.HB_EDGE) + 1) & 0xFFFF, now);
        plc.writeCmd(CmdField.CMD_SEQ, seq, now);
        plc.writeCmd(CmdField.CMD_CODE, code, now);
        plc.writeCmd(CmdField.CMD_VALUE, value, now);
        plc.writeCmd(CmdField.CMD_REQ, true, now);
    }

    private void release() { plc.writeCmd(CmdField.CMD_REQ, false, now); }

    @Test
    void acceptFlowAckThenDoneWithinOneSecond() {          // S1-05
        request(100, 1201, 250f);
        assertFalse(flag(CmdField.CMD_ACK));
        now += 149;
        assertFalse(flag(CmdField.CMD_ACK));
        now += 1;                                           // ackDelayMs 150
        assertTrue(flag(CmdField.CMD_ACK));
        assertFalse(flag(CmdField.CMD_NAK));
        assertFalse(flag(CmdField.CMD_DONE));
        assertEquals(240f, plc.read(TestSupport.SP).value());   // 아직 적용 전
        now += 449;
        assertFalse(flag(CmdField.CMD_DONE));
        now += 1;                                           // doneDelayMs 600 (< 1초)
        assertTrue(flag(CmdField.CMD_DONE));
        assertEquals(250f, real(CmdField.CMD_RESULT));
        assertEquals(250f, plc.read(TestSupport.SP).value());   // writableByCommand 1201 → CurrentSp
        release();                                          // REQ=0 → ACK·DONE 0
        assertFalse(flag(CmdField.CMD_ACK));
        assertFalse(flag(CmdField.CMD_DONE));
        engine.step(now + 100);
        assertEquals(250f, plc.read(TestSupport.SP).value());   // 틱이 돌아도 유지

        CommandLogEntry e = plc.commandLog().get(0);
        assertEquals("ACCEPT", e.verdict);
        assertEquals(100, e.seq);
        assertEquals(1201, e.code);
        assertTrue(e.executed);
        assertEquals(150, e.ackAt.toEpochMilli() - e.receivedAt.toEpochMilli());
        assertEquals(600, e.doneAt.toEpochMilli() - e.receivedAt.toEpochMilli());
        assertNotNull(e.reqClearedAt);
    }

    @Test
    void rejectWhenNotRunning() {                           // S1-06 거부: 사유 3
        plc.setManual(TestSupport.STATE, 0, now);
        request(1, 1201, 250f);
        now += 150;
        assertTrue(flag(CmdField.CMD_NAK));
        assertFalse(flag(CmdField.CMD_ACK));
        assertEquals(CommandArea.NAK_STATE, word(CmdField.CMD_REASON));
        now += 1000;
        assertFalse(flag(CmdField.CMD_DONE));
        assertEquals(240f, plc.read(TestSupport.SP).value());
        release();
        assertFalse(flag(CmdField.CMD_NAK));
    }

    @Test
    void rejectOutOfRangeUnknownCodeAndNoHeartbeat() {
        request(1, 1201, 500f);                             // 범위 밖: 사유 4
        now += 150;
        assertEquals(CommandArea.NAK_RANGE, word(CmdField.CMD_REASON));
        release();

        request(2, 9999, 1f);                               // 알 수 없는 명령: 사유 5
        now += 150;
        assertTrue(flag(CmdField.CMD_NAK));
        assertEquals(CommandArea.NAK_UNKNOWN_CODE, word(CmdField.CMD_REASON));
        release();

        now += CommandArea.HB_STALE_MS + 1;                 // HB_EDGE가 5초 넘게 멈춤: 사유 9
        plc.writeCmd(CmdField.CMD_SEQ, 3, now);
        plc.writeCmd(CmdField.CMD_CODE, 1201, now);
        plc.writeCmd(CmdField.CMD_VALUE, 250f, now);
        plc.writeCmd(CmdField.CMD_REQ, true, now);
        now += 150;
        assertTrue(flag(CmdField.CMD_NAK));
        assertEquals(CommandArea.NAK_NO_HEARTBEAT, word(CmdField.CMD_REASON));
        assertEquals(240f, plc.read(TestSupport.SP).value());
    }

    @Test
    void sameSeqIsNotExecutedAgain() {                      // S1-07
        request(77, 1201, 250f);
        now += 600;
        assertTrue(flag(CmdField.CMD_DONE));
        release();
        plc.setModel(TestSupport.SP, java.util.Map.of("kind", "constant", "value", 200));   // 그 사이 다른 값이 됨
        engine.step(now);
        assertEquals(200f, plc.read(TestSupport.SP).value());

        request(77, 1201, 300f);                            // 같은 SEQ
        now += 600;
        assertTrue(flag(CmdField.CMD_ACK));
        assertTrue(flag(CmdField.CMD_DONE));
        assertEquals(250f, real(CmdField.CMD_RESULT));      // 직전 결과
        assertEquals(200f, plc.read(TestSupport.SP).value());   // 다시 실행하지 않음
        List<CommandLogEntry> log = plc.commandLog();
        assertEquals("DUPLICATE", log.get(0).verdict);
        assertFalse(log.get(0).executed);
        release();

        request(78, 1201, 300f);                            // 새 SEQ는 실행
        now += 600;
        assertTrue(flag(CmdField.CMD_DONE));
        assertEquals(300f, plc.read(TestSupport.SP).value());
    }

    @Test
    void faultsTimeoutRejectAndReadbackDrift() {            // S1-06 무응답·재읽기 불일치
        Fault t = new Fault();
        t.kind = "cmdTimeout";
        t.plc = "PLC-03";
        String id = faults.start(t, "test").id;
        request(1, 1201, 250f);
        now += 3000;
        assertFalse(flag(CmdField.CMD_ACK));
        assertFalse(flag(CmdField.CMD_NAK));
        assertFalse(flag(CmdField.CMD_DONE));
        assertEquals("TIMEOUT", plc.commandLog().get(0).verdict);
        release();
        faults.stop(id);

        Fault rj = new Fault();
        rj.kind = "cmdReject";
        rj.plc = "PLC-03";
        rj.reason = 4;
        id = faults.start(rj, "test").id;
        request(2, 1201, 250f);
        now += 150;
        assertTrue(flag(CmdField.CMD_NAK));
        assertEquals(4, word(CmdField.CMD_REASON));
        release();
        faults.stop(id);

        Fault d = new Fault();
        d.kind = "readbackDrift";
        d.plc = "PLC-03";
        d.drift = 7.5;
        faults.start(d, "test");
        request(3, 1201, 250f);
        now += 600;
        assertTrue(flag(CmdField.CMD_DONE));
        assertEquals(257.5f, real(CmdField.CMD_RESULT));    // 목표값과 다른 RESULT
    }

    @Test
    void plcHeartbeatIncrementsEverySecond() {
        int hb0 = word(CmdField.HB_PLC);
        now += 3500;
        assertEquals(hb0 + 3, word(CmdField.HB_PLC));
    }

    @Test
    void commandAreaOverModbusRegisters() {                 // 스펙 00 §3.3 오프셋 그대로
        int base = plc.commandModbusBase;
        assertEquals(2000, base);
        int bits = Float.floatToIntBits(260f);
        plc.writeHolding(base + CommandArea.HB_EDGE, new int[] {42}, now);
        // SEQ, CODE, VALUE(상위 워드 먼저), REQ 를 한 번에 쓴다
        plc.writeHolding(base + CommandArea.CMD_SEQ, new int[] {555, 1201, bits >>> 16, bits & 0xFFFF, 1}, now);
        now += 600;
        int[] w = plc.readHolding(base, CommandArea.WORDS, now);
        assertEquals(42, w[CommandArea.HB_EDGE]);
        assertEquals(555, w[CommandArea.CMD_SEQ]);
        assertEquals(1, w[CommandArea.CMD_ACK]);
        assertEquals(0, w[CommandArea.CMD_NAK]);
        assertEquals(1, w[CommandArea.CMD_DONE]);
        assertEquals(bits >>> 16, w[CommandArea.CMD_RESULT]);
        assertEquals(bits & 0xFFFF, w[CommandArea.CMD_RESULT + 1]);
        assertEquals(260f, plc.read(TestSupport.SP).value());
        plc.writeHolding(base + CommandArea.CMD_ACK, new int[] {0, 1, 99}, now);   // 읽기 전용 항목은 무시
        w = plc.readHolding(base, CommandArea.WORDS, now);
        assertEquals(1, w[CommandArea.CMD_ACK]);
        assertEquals(0, w[CommandArea.CMD_NAK]);
        assertThrows(VirtualPlc.IllegalAddress.class, () -> plc.readHolding(60000, 2, now));
    }

    @Test
    void tagFaultsQualityFreezeBurstAndClockSkew() {
        Fault q = new Fault();
        q.kind = "quality";
        q.plc = "PLC-03";
        q.tag = TestSupport.CUR;
        q.quality = "UNCERTAIN";
        String qid = faults.start(q, "test").id;
        assertEquals("UNCERTAIN", plc.read(TestSupport.CUR).quality().name());
        assertEquals("GOOD", plc.read(TestSupport.VOLT).quality().name());
        faults.stop(qid);
        assertEquals("GOOD", plc.read(TestSupport.CUR).quality().name());

        Fault fz = new Fault();
        fz.kind = "freeze";
        fz.plc = "PLC-03";
        fz.tag = TestSupport.CUR;
        String fid = faults.start(fz, "test").id;
        Object frozen = plc.read(TestSupport.CUR).value();
        long ts = plc.read(TestSupport.CUR).sourceTsMs();
        for (int i = 1; i <= 20; i++) engine.step(now + i * 100);
        assertEquals(frozen, plc.read(TestSupport.CUR).value());
        assertEquals(ts, plc.read(TestSupport.CUR).sourceTsMs());       // SourceTimestamp도 멈춘다
        faults.stop(fid);

        Fault b = new Fault();
        b.kind = "burst";
        b.plc = "PLC-03";
        faults.start(b, "test");
        Object prev = plc.read(TestSupport.SP).value();                 // constant 태그도 100ms마다 바뀐다
        for (int i = 21; i <= 30; i++) {
            engine.step(now + i * 100);
            Object cur = plc.read(TestSupport.SP).value();
            assertNotEquals(prev, cur);
            prev = cur;
        }

        Fault s = new Fault();
        s.kind = "clockSkew";
        s.plc = "PLC-03";
        s.skewMs = -60000L;
        faults.start(s, "test");
        engine.step(now + 5000);
        assertEquals(now + 5000 - 60000, plc.read(TestSupport.VOLT).sourceTsMs());

        Fault dis = new Fault();
        dis.kind = "disconnect";
        dis.plc = "*";
        dis.durationSec = 0.05;
        faults.start(dis, "test");
        assertTrue(plc.isDisconnected());
        faults.expire(System.currentTimeMillis() + 1000);
        assertFalse(plc.isDisconnected());
        assertThrows(IllegalArgumentException.class, () -> faults.start(new Fault(), "test"));
    }
}
