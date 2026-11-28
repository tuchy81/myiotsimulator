package com.myiot.sim.plc;

import com.ghgande.j2mod.modbus.procimg.DigitalIn;
import com.ghgande.j2mod.modbus.procimg.DigitalOut;
import com.ghgande.j2mod.modbus.procimg.IllegalAddressException;
import com.ghgande.j2mod.modbus.procimg.InputRegister;
import com.ghgande.j2mod.modbus.procimg.Register;
import com.ghgande.j2mod.modbus.procimg.SimpleDigitalIn;
import com.ghgande.j2mod.modbus.procimg.SimpleDigitalOut;
import com.ghgande.j2mod.modbus.procimg.SimpleInputRegister;
import com.ghgande.j2mod.modbus.procimg.SimpleProcessImage;
import com.ghgande.j2mod.modbus.procimg.SimpleRegister;

/**
 * 장애 주입과 일관된 읽기를 지원하는 프로세스 이미지.
 * 범위 읽기는 값을 복사해 돌려준다(갱신 스레드와 읽기가 겹쳐도 다중 워드 값이 찢어지지 않게).
 */
public class SimProcessImage extends SimpleProcessImage {
    private final Faults faults;

    public SimProcessImage(int unitId, Faults faults, int size) {
        super(unitId);
        this.faults = faults;
        for (int i = 0; i < size; i++) {
            addRegister(new SimpleRegister(0));
            addInputRegister(new SimpleInputRegister(0));
            addDigitalOut(new SimpleDigitalOut(false));
            addDigitalIn(new SimpleDigitalIn(false));
        }
    }

    /** 갱신 스레드 전용. 같은 모니터로 묶어 범위 읽기와 겹치지 않게 한다. */
    public synchronized void write(String table, int offset, int[] words) {
        for (int i = 0; i < words.length; i++) {
            switch (table) {
                case "HR" -> super.getRegister(offset + i).setValue(words[i]);
                case "IR" -> ((SimpleInputRegister) super.getInputRegister(offset + i)).setValue(words[i]);
                case "CO" -> super.getDigitalOut(offset + i).set(words[i] != 0);
                case "DI" -> ((SimpleDigitalIn) super.getDigitalIn(offset + i)).set(words[i] != 0);
                default -> throw new IllegalArgumentException(table);
            }
        }
    }

    @Override
    public Register[] getRegisterRange(int offset, int count) {
        check("HR", offset, count);
        synchronized (this) {
            Register[] src = super.getRegisterRange(offset, count);
            Register[] out = new Register[src.length];
            for (int i = 0; i < src.length; i++) out[i] = new SimpleRegister(src[i].getValue());
            return out;
        }
    }

    @Override
    public InputRegister[] getInputRegisterRange(int offset, int count) {
        check("IR", offset, count);
        synchronized (this) {
            InputRegister[] src = super.getInputRegisterRange(offset, count);
            InputRegister[] out = new InputRegister[src.length];
            for (int i = 0; i < src.length; i++) out[i] = new SimpleInputRegister(src[i].getValue());
            return out;
        }
    }

    @Override
    public DigitalOut[] getDigitalOutRange(int offset, int count) {
        check("CO", offset, count);
        synchronized (this) {
            return super.getDigitalOutRange(offset, count);
        }
    }

    @Override
    public DigitalIn[] getDigitalInRange(int offset, int count) {
        check("DI", offset, count);
        synchronized (this) {
            return super.getDigitalInRange(offset, count);
        }
    }

    private void check(String table, int offset, int count) {
        faults.sleepIfDelayed();
        if (faults.isError(table, offset, count)) throw new IllegalAddressException();
    }
}
