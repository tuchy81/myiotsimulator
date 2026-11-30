package com.myiot.sim.command;

import com.myiot.contracts.CommandArea;
import com.myiot.sim.engine.VirtualPlc;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 시험용 "가상 엣지": 명령 영역에 스펙 00 §3.3 순서대로 쓰고 결과를 기다린다.
 * 시나리오의 command 단계와 화면의 시험 명령이 쓴다. 실제 엣지(C04)는 OPC UA나 Modbus로 같은 일을 한다.
 */
public final class CommandDriver {
    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() & 0x7FFF) + 1);
    private static final AtomicInteger HB = new AtomicInteger(1);
    private static final long DONE_TIMEOUT_MS = 5000;

    private CommandDriver() {}

    public static int nextSeq() {
        int v = SEQ.incrementAndGet() & 0xFFFF;
        return v == 0 ? SEQ.incrementAndGet() & 0xFFFF : v;
    }

    /**
     * @param seq       null이면 새 순번
     * @param heartbeat false면 HB_EDGE를 쓰지 않는다 (사유 9 시험)
     */
    public static Map<String, Object> send(VirtualPlc plc, int code, float value, Integer seq, boolean heartbeat) throws InterruptedException {
        int s = seq == null ? nextSeq() : seq & 0xFFFF;
        long t0 = System.currentTimeMillis();
        if (heartbeat) plc.writeCmd(CmdField.HB_EDGE, HB.incrementAndGet() & 0xFFFF, t0);
        plc.writeCmd(CmdField.CMD_REQ, false, t0);       // 앞선 요청이 남아 있으면 정리
        plc.writeCmd(CmdField.CMD_SEQ, s, t0);
        plc.writeCmd(CmdField.CMD_CODE, code, t0);
        plc.writeCmd(CmdField.CMD_VALUE, value, t0);
        plc.writeCmd(CmdField.CMD_REQ, true, t0);

        Map<String, Object> r = new LinkedHashMap<>();
        r.put("plc", plc.deviceId);
        r.put("seq", s);
        r.put("code", code);
        r.put("value", value);
        String outcome = "TIMEOUT";
        long ackMs = -1;
        while (System.currentTimeMillis() - t0 <= CommandArea.ACK_TIMEOUT_MS) {     // ACK 또는 NAK 2초 대기
            long now = System.currentTimeMillis();
            if ((Boolean) plc.readCmd(CmdField.CMD_NAK, now)) {
                outcome = "NAK";
                r.put("reason", plc.readCmd(CmdField.CMD_REASON, now));
                r.put("nakMs", now - t0);
                break;
            }
            if ((Boolean) plc.readCmd(CmdField.CMD_ACK, now)) {
                outcome = "ACK";
                ackMs = now - t0;
                r.put("ackMs", ackMs);
                break;
            }
            Thread.sleep(5);
        }
        if (outcome.equals("ACK")) {
            outcome = "NO_DONE";
            while (System.currentTimeMillis() - t0 <= DONE_TIMEOUT_MS) {
                long now = System.currentTimeMillis();
                if ((Boolean) plc.readCmd(CmdField.CMD_DONE, now)) {
                    outcome = "DONE";
                    r.put("result", plc.readCmd(CmdField.CMD_RESULT, now));
                    r.put("doneMs", now - t0);
                    break;
                }
                Thread.sleep(5);
            }
        }
        r.put("outcome", outcome);
        long end = System.currentTimeMillis();
        plc.writeCmd(CmdField.CMD_REQ, false, end);      // REQ=0 → PLC가 ACK·DONE을 0으로
        r.put("ackCleared", !(Boolean) plc.readCmd(CmdField.CMD_ACK, end) && !(Boolean) plc.readCmd(CmdField.CMD_DONE, end));
        List<CommandLogEntry> log = plc.commandLog();
        if (!log.isEmpty() && log.get(0).seq == s) {
            r.put("verdict", log.get(0).verdict);
            r.put("executed", log.get(0).executed);
            r.put("detail", log.get(0).detail);
        }
        return r;
    }
}
