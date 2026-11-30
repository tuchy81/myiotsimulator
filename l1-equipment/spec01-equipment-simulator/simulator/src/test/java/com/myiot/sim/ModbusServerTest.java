package com.myiot.sim;

import static org.junit.jupiter.api.Assertions.*;

import com.ghgande.j2mod.modbus.ModbusException;
import com.ghgande.j2mod.modbus.facade.ModbusTCPMaster;
import com.ghgande.j2mod.modbus.procimg.Register;
import com.ghgande.j2mod.modbus.procimg.SimpleRegister;
import com.myiot.contracts.CommandArea;
import com.myiot.contracts.payload.TagType;
import com.myiot.sim.engine.SignalEngine;
import com.myiot.sim.engine.VirtualPlc;
import com.myiot.sim.modbus.ModbusTcpServer;
import com.myiot.sim.modbus.WordCodec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Modbus TCP 서버와 REAL 코덱 (스펙 00 §3.2; S1-09). 독립 구현인 j2mod 클라이언트로 읽고 쓴다. */
class ModbusServerTest {
    private SignalEngine engine;
    private VirtualPlc plc;
    private ModbusTcpServer server;
    private ModbusTCPMaster master;

    @BeforeEach
    void setUp() throws Exception {
        engine = TestSupport.engine(3);
        plc = engine.plc("PLC-03");
        engine.step(System.currentTimeMillis());
        server = new ModbusTcpServer(plc, 0);
        server.start();
        master = new ModbusTCPMaster("127.0.0.1", server.port());
        master.setTimeout(3000);
        master.connect();
    }

    @AfterEach
    void tearDown() {
        master.disconnect();
        server.stop();
    }

    @Test
    void realIsTwoWordsBigEndianHighWordFirst() {
        // 250.5f = 0x437A8000
        assertArrayEquals(new int[] {0x437A, 0x8000}, WordCodec.encode(TagType.FLOAT, 250.5));
        assertEquals(250.5, WordCodec.decode(TagType.FLOAT, new int[] {0x437A, 0x8000}, 0));
        assertArrayEquals(new int[] {0x0001, 0xE240}, WordCodec.encode(TagType.INT32, 123456));
        assertArrayEquals(new int[] {0xFFFF, 0xFFFE}, WordCodec.encode(TagType.INT32, -2));
        assertEquals(-2.0, WordCodec.decode(TagType.INT32, new int[] {0xFFFF, 0xFFFE}, 0));
        assertArrayEquals(new int[] {1}, WordCodec.encode(TagType.BOOL, 1));
        int[] d = WordCodec.encode(TagType.DOUBLE, 1250.5);
        assertEquals(4, d.length);
        assertEquals(1250.5, WordCodec.decode(TagType.DOUBLE, d, 0));
        assertEquals(0x4093, d[0]);                                     // 상위 워드 먼저
        assertEquals(123456789012L, (long) WordCodec.decode(TagType.INT64, WordCodec.encode(TagType.INT64, 123456789012L), 0));
        assertEquals(0, WordCodec.words(TagType.STRING));
    }

    @Test
    void readRealMatchesEngineValue() throws Exception {                 // S1-09
        for (int i = 0; i < 5; i++) {
            engine.step(System.currentTimeMillis());
            float expected = (Float) plc.read(TestSupport.CUR).value();
            Register[] r = master.readMultipleRegisters(100, 2);        // "DB10"."Weld"."Current" → HR 100, 2워드
            float got = Float.intBitsToFloat((r[0].getValue() << 16) | r[1].getValue());
            assertEquals(expected, got);
        }
        Register[] block = master.readMultipleRegisters(100, 12);       // 연속 주소 묶음 읽기
        assertEquals(240f, Float.intBitsToFloat((block[4].getValue() << 16) | block[5].getValue()));   // CurrentSp HR 104
        int state = (block[10].getValue() << 16) | block[11].getValue();                                 // State HR 110 (Int32)
        assertEquals(plc.read(TestSupport.STATE).value(), state);
        assertEquals(1, server.connections());
    }

    @Test
    void illegalAddressAndUnsupportedFunction() {
        ModbusException e = assertThrows(ModbusException.class, () -> master.readMultipleRegisters(60000, 2));
        assertTrue(e.getMessage().contains("Illegal Data Address") || e.getMessage().contains("2"), e.getMessage());
        assertThrows(ModbusException.class, () -> master.readCoils(0, 1));   // holding register만 지원
    }

    @Test
    void commandHandshakeOverModbus() throws Exception {                 // S1-05를 Modbus로
        int base = plc.commandModbusBase;
        plc.setManual(TestSupport.STATE, 1, System.currentTimeMillis());
        int bits = Float.floatToIntBits(255f);
        master.writeSingleRegister(base + CommandArea.HB_EDGE, new SimpleRegister(1));
        master.writeMultipleRegisters(base + CommandArea.CMD_SEQ, new Register[] {
                new SimpleRegister(4321), new SimpleRegister(1201), new SimpleRegister(bits >>> 16), new SimpleRegister(bits & 0xFFFF)});
        long t0 = System.currentTimeMillis();
        master.writeSingleRegister(base + CommandArea.CMD_REQ, new SimpleRegister(1));
        boolean ack = false, done = false;
        long doneMs = -1;
        while (System.currentTimeMillis() - t0 < 3000 && !done) {
            Register[] r = master.readMultipleRegisters(base, CommandArea.WORDS);
            assertEquals(0, r[CommandArea.CMD_NAK].getValue());
            if (r[CommandArea.CMD_ACK].getValue() == 1) ack = true;
            if (r[CommandArea.CMD_DONE].getValue() == 1) {
                assertTrue(ack);
                done = true;
                doneMs = System.currentTimeMillis() - t0;
                assertEquals(255f, Float.intBitsToFloat((r[CommandArea.CMD_RESULT].getValue() << 16) | r[CommandArea.CMD_RESULT + 1].getValue()));
            }
            Thread.sleep(10);
        }
        assertTrue(done, "DONE이 오지 않음");
        assertTrue(doneMs < 1000, "REQ→DONE " + doneMs + "ms");          // 1초 이내
        assertEquals(255f, plc.read(TestSupport.SP).value());
        master.writeSingleRegister(base + CommandArea.CMD_REQ, new SimpleRegister(0));
        Register[] r = master.readMultipleRegisters(base, CommandArea.WORDS);
        assertEquals(0, r[CommandArea.CMD_ACK].getValue());
        assertEquals(0, r[CommandArea.CMD_DONE].getValue());
    }

    @Test
    void writeToTagRegisterSetsValueAndStopDropsClients() throws Exception {
        int bits = Float.floatToIntBits(199.5f);
        master.writeMultipleRegisters(100, new Register[] {new SimpleRegister(bits >>> 16), new SimpleRegister(bits & 0xFFFF)});
        engine.step(System.currentTimeMillis());
        assertEquals(199.5f, plc.read(TestSupport.CUR).value());        // 값 직접 지정으로 처리
        server.stop();                                                   // disconnect 장애
        assertThrows(Exception.class, () -> master.readMultipleRegisters(100, 2));
        assertEquals(0, server.connections());
    }
}
