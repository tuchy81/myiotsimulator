package com.myiot.edge.driver.modbus;

import static org.junit.jupiter.api.Assertions.*;

import com.myiot.edge.spi.DriverContext;
import com.myiot.edge.spi.DriverException;
import com.myiot.edge.spi.DriverLogger;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Modbus 드라이버 팩 (스펙 00 §3.2): 연속 주소 묶음, big-endian 워드 규칙(edge-common ModbusCodec과 같은 벡터), addr·params. */
class ModbusDriverTest {
    record Ctx(String deviceId, String endpoint, int scanIntervalMs, Map<String, Object> params, List<TagConfig> tags,
               Path workDir, DriverLogger log) implements DriverContext {}

    static DriverContext.TagConfig tag(String t, String type, int addr, Integer words) {
        return new DriverContext.TagConfig(t, type, null, String.valueOf(addr), words == null ? Map.of() : Map.of("words", words));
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
    void addrParamsAndConnectFailure() throws Exception {
        Ctx ctx = new Ctx("PLC-03", null, 1000, Map.of("host", "127.0.0.1", "port", 1, "unitId", 7),
                List.of(tag("weld/current", "Float", 100, 2), tag("weld/state", "Int32", 102, null)), null, null);
        List<ModbusDriver.Item> items = ModbusDriver.items(ctx);
        assertEquals(new ModbusDriver.Item("weld/current", "Float", 100, 2), items.get(0));
        assertEquals(2, items.get(1).words(), "words 없으면 타입 기본값");
        ModbusDriver d = new ModbusDriver(ctx);
        assertThrows(DriverException.class, d::connect, "닿지 않는 주소는 DriverException");
        assertEquals("127.0.0.1", d.host());
        assertEquals(1, d.port());
        assertEquals(7, d.unitId());
        assertFalse(d.health().connected());
        d.close();
        d.close();
        // endpoint가 params.host보다 먼저
        ModbusDriver e = new ModbusDriver(new Ctx("PLC-03", "tcp://10.0.0.2:1502", 1000, Map.of("host", "x"), List.of(tag("x", "Float", 1, null)), null, null));
        e.resolve();
        assertEquals("10.0.0.2", e.host());
        assertEquals(1502, e.port());
        assertEquals(1, e.unitId());
        Ctx noHost = new Ctx("PLC-03", null, 1000, Map.of(), List.of(tag("x", "Float", 1, null)), null, null);
        DriverException x = assertThrows(DriverException.class, () -> new ModbusDriver(noHost).connect());
        assertEquals("config", x.reason());
        Ctx badAddr = new Ctx("PLC-03", null, 1000, Map.of(), List.of(new DriverContext.TagConfig("x", "Float", null, "40x", Map.of())), null, null);
        assertThrows(IllegalArgumentException.class, () -> new ModbusDriver(badAddr));
    }
}
