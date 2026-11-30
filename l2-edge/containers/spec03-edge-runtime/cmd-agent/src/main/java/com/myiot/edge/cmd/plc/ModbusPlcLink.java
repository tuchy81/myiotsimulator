package com.myiot.edge.cmd.plc;

import com.ghgande.j2mod.modbus.facade.ModbusTCPMaster;
import com.ghgande.j2mod.modbus.procimg.Register;
import com.ghgande.j2mod.modbus.procimg.SimpleRegister;
import com.myiot.contracts.edgeconfig.EdgeConfig;
import com.myiot.contracts.payload.TagType;
import com.myiot.edge.common.ModbusCodec;
import java.net.URI;

/** Modbus TCP 명령 영역: 베이스 주소 + 오프셋의 holding register. Bool은 0/1, REAL은 2워드(상위 워드 먼저). */
public final class ModbusPlcLink implements PlcLink {
    private final EdgeConfig.Device cfg;
    private final int base;
    private ModbusTCPMaster master;
    private int unitId;

    public ModbusPlcLink(EdgeConfig.Device cfg) {
        this.cfg = cfg;
        Object mb = cfg.command().options() == null ? null : cfg.command().options().get("modbusBase");
        this.base = Integer.parseInt(String.valueOf(mb != null ? mb : cfg.command().base()).trim());
    }

    @Override
    public synchronized void connect() throws Exception {
        String host = cfg.host();
        int port = cfg.port() == null ? 502 : cfg.port();
        if (host == null && cfg.endpoint() != null) {
            URI u = URI.create(cfg.endpoint());
            host = u.getHost();
            if (u.getPort() > 0) port = u.getPort();
        }
        unitId = cfg.unitId() == null ? 1 : cfg.unitId();
        master = new ModbusTCPMaster(host, port, 2000, false);
        master.connect();
    }

    @Override
    public synchronized void writeU16(CmdField f, int v) throws Exception {
        master.writeSingleRegister(unitId, base + f.offset, new SimpleRegister(v & 0xFFFF));
    }

    @Override
    public synchronized void writeReal(CmdField f, float v) throws Exception {
        int[] w = ModbusCodec.encodeFloat(v);
        master.writeMultipleRegisters(unitId, base + f.offset, new Register[] {new SimpleRegister(w[0]), new SimpleRegister(w[1])});
    }

    @Override
    public void writeBool(CmdField f, boolean v) throws Exception {
        writeU16(f, v ? 1 : 0);
    }

    @Override
    public synchronized int readU16(CmdField f) throws Exception {
        return master.readMultipleRegisters(unitId, base + f.offset, 1)[0].getValue() & 0xFFFF;
    }

    @Override
    public boolean readBool(CmdField f) throws Exception {
        return readU16(f) != 0;
    }

    @Override
    public synchronized float readReal(CmdField f) throws Exception {
        return ((Number) ModbusCodec.decode(TagType.FLOAT, words(base + f.offset, 2))).floatValue();
    }

    @Override
    public synchronized double readTag(EdgeConfig.Tag tag) throws Exception {
        TagType type = TagType.of(tag.type());
        int n = tag.words() == null ? ModbusCodec.defaultWords(type) : tag.words();
        Object v = ModbusCodec.decode(type, words(tag.address(), n));
        if (v instanceof Boolean b) return b ? 1 : 0;
        return ((Number) v).doubleValue();
    }

    private int[] words(int ref, int n) throws Exception {
        Register[] r = master.readMultipleRegisters(unitId, ref, n);
        int[] w = new int[n];
        for (int i = 0; i < n; i++) w[i] = r[i].getValue();
        return w;
    }

    @Override
    public synchronized void close() {
        if (master != null) {
            try {
                master.disconnect();
            } catch (Exception ignored) {
                // 이미 끊김
            }
            master = null;
        }
    }
}
