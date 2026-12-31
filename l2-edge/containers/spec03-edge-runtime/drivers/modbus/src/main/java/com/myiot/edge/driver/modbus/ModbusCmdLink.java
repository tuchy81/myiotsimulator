package com.myiot.edge.driver.modbus;

import com.ghgande.j2mod.modbus.facade.ModbusTCPMaster;
import com.ghgande.j2mod.modbus.procimg.Register;
import com.ghgande.j2mod.modbus.procimg.SimpleRegister;
import com.myiot.edge.driver.cmdarea.CmdField;
import com.myiot.edge.driver.cmdarea.CmdLink;

/** Modbus 명령 영역 (C04 cmd-agent의 ModbusPlcLink를 옮김): 베이스 주소 + 오프셋의 holding register. Bool 0/1, REAL 2워드. */
final class ModbusCmdLink implements CmdLink {
    private final int base;
    private final int unitId;
    private ModbusTCPMaster master;

    ModbusCmdLink(String host, int port, int unitId, int base) throws Exception {
        this.base = base;
        this.unitId = unitId;
        master = new ModbusTCPMaster(host, port, 2000, false);
        master.connect();
    }

    @Override
    public synchronized void writeU16(CmdField f, int v) throws Exception {
        master.writeSingleRegister(unitId, base + f.offset, new SimpleRegister(v & 0xFFFF));
    }

    @Override
    public synchronized void writeReal(CmdField f, float v) throws Exception {
        int[] w = WordCodec.encodeFloat(v);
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
        Register[] r = master.readMultipleRegisters(unitId, base + f.offset, 2);
        return ((Number) WordCodec.decode("Float", new int[] {r[0].getValue(), r[1].getValue()})).floatValue();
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
