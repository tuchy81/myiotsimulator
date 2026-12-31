package com.myiot.edge.linktck;

import com.ghgande.j2mod.modbus.procimg.SimpleProcessImage;
import com.ghgande.j2mod.modbus.procimg.SimpleRegister;
import com.ghgande.j2mod.modbus.slave.ModbusSlave;
import com.ghgande.j2mod.modbus.slave.ModbusSlaveFactory;
import com.myiot.contracts.edgeconfig.EdgeConfig;
import com.myiot.edge.cmdlink.CommandField;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Modbus TCP 가짜 PLC: holding register에 명령 영역(base + {@link CommandField#offset()})과 태그(addr, Float는 2워드 상위 먼저)를 둔다.
 * 20ms마다 레지스터 ↔ {@link FakePlc}를 맞춘다 (testkit FakePlcServer와 같은 방식). REQ를 먼저 읽어, REQ=1을 봤으면 SEQ·CODE·VALUE도 이미 쓰인 값이다.
 */
public final class ModbusHarness extends Harness.FakePlcHarness {
    private static final int UNIT = 1;
    private SimpleProcessImage image;
    private ModbusSlave slave;
    private ScheduledExecutorService exec;
    private int base;
    private final List<Object[]> tagRefs = new ArrayList<>(); // {tag, ref, words}
    private final Map<CommandField, Object> lastIn = new java.util.EnumMap<>(CommandField.class);

    @Override
    protected String start(EdgeConfig.Device dev) throws Exception {
        base = Integer.parseInt(dev.command().base().trim());
        int top = base + CommandField.WORDS;
        for (EdgeConfig.Tag t : dev.tags()) {
            int ref = Integer.parseInt(t.addr().trim());
            int words = "Float".equalsIgnoreCase(t.type()) || "Real".equalsIgnoreCase(t.type()) ? 2 : 1;
            tagRefs.add(new Object[] {t.tag(), ref, words});
            top = Math.max(top, ref + words);
        }
        int unit = UNIT;
        Map<String, Object> dp = dev.params();
        Map<String, Object> p = dev.command().params();
        if (p != null && p.get("unitId") instanceof Number n) unit = n.intValue();
        else if (dp != null && dp.get("unitId") instanceof Number n) unit = n.intValue();
        image = new SimpleProcessImage(unit);
        for (int i = 0; i < top + 4; i++) image.addRegister(new SimpleRegister(0));
        int port;
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        slave = ModbusSlaveFactory.createTCPSlave(port, 5);
        slave.addProcessImage(unit, image);
        slave.open();
        sync();
        exec = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "tck-modbus-plc");
            t.setDaemon(true);
            return t;
        });
        exec.scheduleAtFixedRate(this::sync, 20, 20, TimeUnit.MILLISECONDS);
        return "tcp://127.0.0.1:" + port;
    }

    private int reg(int ref) {
        return image.getRegister(ref).getValue() & 0xFFFF;
    }

    private void put(int ref, int v) {
        image.getRegister(ref).setValue(v & 0xFFFF);
    }

    private synchronized void sync() {
        try {
            // 엣지 쓰기 필드: REQ를 먼저 읽고, 나머지를 FakePlc에 넣은 뒤 REQ를 넣는다
            Object req = reg(base + CommandField.CMD_REQ.offset()) != 0;
            for (CommandField f : CommandField.values()) {
                if (f.dir() != CommandField.Dir.WRITE || f == CommandField.CMD_REQ) continue;
                Object v = f.type() == CommandField.Type.REAL ? Float.intBitsToFloat((reg(base + f.offset()) << 16) | reg(base + f.offset() + 1))
                        : (Object) reg(base + f.offset());
                if (!v.equals(lastIn.get(f))) {
                    lastIn.put(f, v);
                    plc.set(f, v);
                }
            }
            if (!req.equals(lastIn.get(CommandField.CMD_REQ))) {
                lastIn.put(CommandField.CMD_REQ, req);
                plc.set(CommandField.CMD_REQ, req);
            }
            // PLC 쪽 필드와 태그
            for (CommandField f : CommandField.values()) {
                if (f.dir() != CommandField.Dir.READ) continue;
                Object v = plc.get(f);
                switch (f.type()) {
                    case REAL -> {
                        int bits = Float.floatToIntBits(((Number) v).floatValue());
                        put(base + f.offset(), bits >>> 16);
                        put(base + f.offset() + 1, bits);
                    }
                    case BOOL -> put(base + f.offset(), Boolean.TRUE.equals(v) ? 1 : 0);
                    case UINT16 -> put(base + f.offset(), ((Number) v).intValue());
                }
            }
            for (Object[] t : tagRefs) {
                double v = plc.tags.getOrDefault((String) t[0], 0.0);
                int ref = (Integer) t[1];
                if ((Integer) t[2] == 2) {
                    int bits = Float.floatToIntBits((float) v);
                    put(ref, bits >>> 16);
                    put(ref + 1, bits);
                } else {
                    put(ref, (int) Math.round(v));
                }
            }
        } catch (RuntimeException e) {
            // 다음 주기에 다시
        }
    }

    @Override
    public void close() {
        if (exec != null) exec.shutdownNow();
        if (slave != null) ModbusSlaveFactory.close(slave);
    }
}
