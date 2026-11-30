package com.myiot.edge.testkit;

import com.ghgande.j2mod.modbus.procimg.SimpleProcessImage;
import com.ghgande.j2mod.modbus.procimg.SimpleRegister;
import com.ghgande.j2mod.modbus.slave.ModbusSlave;
import com.ghgande.j2mod.modbus.slave.ModbusSlaveFactory;
import com.myiot.contracts.CommandArea;
import com.myiot.edge.common.ModbusCodec;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 가짜 PLC (Modbus TCP). 스펙 01 시뮬레이터가 없을 때 엣지 단독 시험에 쓴다. 스펙 01의 PLC-03과 같은 주소를 쓴다:
 * holding register 100 Current(REAL), 102 Voltage(REAL), 104 CurrentSp(REAL), 110 Run.State(Int32 2워드), 명령 영역 베이스 2000 (스펙 00 §3.3).
 * 인터록: 하트비트 5초 정지 → NAK 9, 코드 1201 외 → NAK 5, 값 80–320 밖 → NAK 4, 같은 CMD_SEQ는 다시 실행하지 않음.
 * 장애: POST /fakeplc/fault/{none|timeout|reject|drift}.
 */
@RestController
@ConditionalOnProperty(name = "testkit.mode", havingValue = "fake-plc")
public class FakePlcServer {
    private static final Logger log = LoggerFactory.getLogger(FakePlcServer.class);
    private static final int UNIT = 1;
    private static final int SIZE = 2100;
    static final int CURRENT = 100, VOLTAGE = 102, CURRENT_SP = 104, RUN_STATE = 110;

    @Value("${testkit.fake-plc.port}") int port;
    @Value("${testkit.fake-plc.command-base}") int base;

    private final SimpleProcessImage image = new SimpleProcessImage(UNIT);
    private final ScheduledExecutorService exec = Executors.newSingleThreadScheduledExecutor();
    private ModbusSlave slave;
    private volatile String fault = "none";
    private long tick;
    private int lastHbEdge = -1;
    private long hbEdgeAt;
    private long reqAt = -1;
    private int lastSeq = -1;
    private boolean applied;
    private long executions;
    private long naks;

    @PostConstruct
    void start() throws Exception {
        for (int i = 0; i < SIZE; i++) image.addRegister(new SimpleRegister(0));
        setFloat(CURRENT_SP, 240f);
        set(RUN_STATE + 1, 1); // Int32 2워드, 상위 워드 먼저
        slave = ModbusSlaveFactory.createTCPSlave(port, 5);
        slave.addProcessImage(UNIT, image);
        slave.open();
        hbEdgeAt = System.currentTimeMillis();
        exec.scheduleAtFixedRate(this::step, 50, 50, TimeUnit.MILLISECONDS);
        log.info("fake PLC listening on Modbus TCP {} (command base {})", port, base);
    }

    private int get(int ref) {
        return image.getRegister(ref).getValue() & 0xFFFF;
    }

    private void set(int ref, int v) {
        image.getRegister(ref).setValue(v & 0xFFFF);
    }

    private float getFloat(int ref) {
        return (Float) ModbusCodec.decode(com.myiot.contracts.payload.TagType.FLOAT, new int[] {get(ref), get(ref + 1)});
    }

    private void setFloat(int ref, float v) {
        int[] w = ModbusCodec.encodeFloat(v);
        set(ref, w[0]);
        set(ref + 1, w[1]);
    }

    private synchronized void step() {
        try {
            long now = System.currentTimeMillis();
            tick++;
            if (tick % 20 == 0) { // 1초마다 신호 갱신, HB_PLC 증가
                double t = now / 1000.0;
                setFloat(CURRENT, (float) (220 + 40 * Math.sin(2 * Math.PI * t / 30)));
                setFloat(VOLTAGE, (float) (24 + 2 * Math.sin(2 * Math.PI * t / 47)));
                set(base + CommandArea.HB_PLC, get(base + CommandArea.HB_PLC) + 1);
            }
            int hb = get(base + CommandArea.HB_EDGE);
            if (hb != lastHbEdge) {
                lastHbEdge = hb;
                hbEdgeAt = now;
            }
            boolean req = get(base + CommandArea.CMD_REQ) != 0;
            if (!req) { // REQ=0 → ACK·NAK·DONE을 0으로
                reqAt = -1;
                set(base + CommandArea.CMD_ACK, 0);
                set(base + CommandArea.CMD_NAK, 0);
                set(base + CommandArea.CMD_DONE, 0);
                return;
            }
            if (reqAt < 0) reqAt = now;
            if (fault.equals("timeout")) return;
            boolean ack = get(base + CommandArea.CMD_ACK) != 0;
            boolean nak = get(base + CommandArea.CMD_NAK) != 0;
            float value = getFloat(base + CommandArea.CMD_VALUE);
            if (!ack && !nak && now - reqAt >= 150) {
                int seq = get(base + CommandArea.CMD_SEQ);
                int reason = fault.equals("reject") ? CommandArea.NAK_STATE
                        : now - hbEdgeAt > CommandArea.HB_STALE_MS ? CommandArea.NAK_NO_HEARTBEAT
                        : get(base + CommandArea.CMD_CODE) != 1201 ? CommandArea.NAK_UNKNOWN_CODE
                        : value < 80 || value > 320 ? CommandArea.NAK_RANGE : 0;
                if (reason != 0) {
                    set(base + CommandArea.CMD_REASON, reason);
                    set(base + CommandArea.CMD_NAK, 1);
                    naks++;
                    log.info("command seq={} value={} → NAK {}", seq, value, reason);
                    return;
                }
                applied = seq == lastSeq;
                lastSeq = seq;
                set(base + CommandArea.CMD_ACK, 1);
            }
            if (get(base + CommandArea.CMD_ACK) != 0 && get(base + CommandArea.CMD_DONE) == 0 && now - reqAt >= 600) {
                if (!applied) {
                    setFloat(CURRENT_SP, fault.equals("drift") ? value + 3f : value);
                    executions++;
                    applied = true;
                    log.info("command seq={} applied: CurrentSp = {}", lastSeq, getFloat(CURRENT_SP));
                }
                setFloat(base + CommandArea.CMD_RESULT, getFloat(CURRENT_SP));
                set(base + CommandArea.CMD_DONE, 1);
            }
        } catch (RuntimeException e) {
            log.error("fake PLC step failed", e);
        }
    }

    @PostMapping("/fakeplc/fault/{kind}")
    public Map<String, Object> fault(@PathVariable String kind) {
        fault = kind;
        return status();
    }

    @GetMapping("/fakeplc")
    public synchronized Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("fault", fault);
        m.put("currentSp", getFloat(CURRENT_SP));
        m.put("current", getFloat(CURRENT));
        m.put("hbEdge", get(base + CommandArea.HB_EDGE));
        m.put("hbEdgeAgeMs", System.currentTimeMillis() - hbEdgeAt);
        m.put("hbPlc", get(base + CommandArea.HB_PLC));
        m.put("executions", executions);
        m.put("naks", naks);
        return m;
    }

    @PreDestroy
    void stop() {
        exec.shutdownNow();
        if (slave != null) slave.close();
    }
}
