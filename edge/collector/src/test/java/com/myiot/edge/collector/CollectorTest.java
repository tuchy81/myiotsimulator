package com.myiot.edge.collector;

import static org.junit.jupiter.api.Assertions.*;

import com.myiot.contracts.payload.LocalTagValue;
import com.myiot.contracts.payload.Quality;
import com.myiot.edge.collector.driver.ModbusAddress;
import com.myiot.edge.collector.driver.RegisterCodec;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

class CollectorTest {

    @Test
    void addressAndCodec() {
        assertEquals(new ModbusAddress("HR", 6, 4), ModbusAddress.parse("HR40007", "int64"));
        assertEquals(0, ModbusAddress.parse("CO1", "bool").offset());
        int bits = Float.floatToIntBits(245.5f);
        int[] abcd = {bits >>> 16, bits & 0xffff};
        assertEquals(245.5f, RegisterCodec.decode("float32", abcd, "ABCD").floatValue());
        assertEquals(245.5f, RegisterCodec.decode("float32", new int[] {abcd[1], abcd[0]}, "CDAB").floatValue());
        assertEquals(123456789012L, RegisterCodec.decode("int64",
                new int[] {0, 0x1c, 0xbe99, 0x1a14}, "ABCD").longValue());
        assertEquals(-2, RegisterCodec.decode("int16", new int[] {0xfffe}, null).intValue());
    }

    @Test
    void changeDetection() {
        var a = new LocalTagValue("t", 1, 10.0, Quality.GOOD);
        assertTrue(DeviceWorker.isChange(null, a, null));
        assertFalse(DeviceWorker.isChange(a, new LocalTagValue("t", 2, 10.0, Quality.GOOD), null));
        assertTrue(DeviceWorker.isChange(a, new LocalTagValue("t", 2, 10.0, Quality.BAD), null));
        assertFalse(DeviceWorker.isChange(a, new LocalTagValue("t", 2, 10.4, Quality.GOOD), 0.5));
        assertTrue(DeviceWorker.isChange(a, new LocalTagValue("t", 2, 10.6, Quality.GOOD), 0.5));
    }

    @Test
    void shippedConfigIsValid() throws Exception {
        Path p = Path.of("config/collector.yml");
        if (!Files.exists(p)) p = Path.of("edge/collector/config/collector.yml");
        CollectorConfig c = CollectorConfig.load(p);
        assertEquals(2, c.devices().size());
    }
}
