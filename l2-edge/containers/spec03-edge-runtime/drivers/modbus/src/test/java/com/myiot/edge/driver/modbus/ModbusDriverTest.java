package com.myiot.edge.driver.modbus;

import static org.junit.jupiter.api.Assertions.*;

import com.myiot.edge.spi.DriverContext;
import com.myiot.edge.spi.DriverException;
import com.myiot.edge.spi.DriverLogger;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Modbus 드라이버 팩 (스펙 00 §3.2): 연속 주소 묶음, big-endian 워드 규칙(edge-common ModbusCodec과 같은 벡터), 명령 베이스. */
class ModbusDriverTest {
    record Ctx(String deviceId, String endpoint, String host, Integer port, Integer unitId, int scanIntervalMs, List<TagConfig> tags,
               Map<String, Object> params, String commandBase, Path workDir, DriverLogger log) implements DriverContext {}

    static DriverContext.TagConfig tag(String t, String type, int addr, Integer words) {
        return new DriverContext.TagConfig(t, type, null, null, addr, words, null, null, Map.of());
    }

    @Test
    void groupsContiguousAddresses() {
        List<ModbusDriver.Item> items = List.of(new ModbusDriver.Item("a", "Float", 100, 2), new ModbusDriver.Item("b", "Float", 102, 2),
                new ModbusDriver.Item("c", "Float", 104, 2), new ModbusDriver.Item("d", "Int32", 110, 1));
        List<List<ModbusDriver.Item>> g = ModbusDriver.group(items);
        assertEquals(2, g.size());
        assertEquals(3, g.get(0).size());
        assertEquals("d", g.get(1).get(0).tag());
    }

    @Test
    void wordCodecVectors() {
        int[] w = WordCodec.encodeFloat(245.0f);
        assertEquals(0x4375, w[0]); // 상위 워드 먼저
        assertEquals(245.0f, WordCodec.decode("Float", w));
        assertEquals(-2, WordCodec.decode("Int32", new int[] {0xFFFE}));
        assertEquals(65536, WordCodec.decode("Int32", new int[] {1, 0}));
        assertEquals(true, WordCodec.decode("Boolean", new int[] {1}));
        assertEquals(4294967295L, WordCodec.decode("UInt32", new int[] {0xFFFF, 0xFFFF}));
        assertEquals(2, WordCodec.defaultWords("Float"));
        assertEquals(4, WordCodec.defaultWords("Double"));
        assertThrows(IllegalArgumentException.class, () -> WordCodec.defaultWords("Complex"));
    }

    @Test
    void commandBaseAndConnectFailure() {
        Ctx ctx = new Ctx("PLC-03", null, "127.0.0.1", 1, 1, 1000, List.of(tag("weld/current", "Float", 100, 2)),
                Map.of("commandOptions", Map.of("modbusBase", 3000)), "2000", null, null);
        ModbusDriver d = new ModbusDriver(ctx);
        assertEquals(3000, d.commandBase(), "command.options.modbusBase가 command.base보다 먼저");
        assertThrows(DriverException.class, d::connect, "닿지 않는 주소는 DriverException");
        assertFalse(d.health().connected());
        d.close();
        d.close();
        Ctx noHost = new Ctx("PLC-03", null, null, null, null, 1000, List.of(tag("x", "Float", 1, null)), Map.of(), "2000", null, null);
        DriverException e = assertThrows(DriverException.class, () -> new ModbusDriver(noHost).connect());
        assertEquals("config", e.reason());
    }
}
