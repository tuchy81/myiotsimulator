package com.myiot.hub.common;

import static org.junit.jupiter.api.Assertions.*;

import com.myiot.contracts.Json;
import com.myiot.contracts.payload.Quality;
import com.myiot.contracts.std.StdRecord;
import org.junit.jupiter.api.Test;

class HubCommonTest {

    @Test
    void stdCodecReadsProtobufByHeaderAndLegacyJson() {
        StdRecord pb = StdRecord.newBuilder().setAssetId("AST-000731").setMetricId("WELD_CURRENT").setTsMs(1000).setD(245.5)
                .setQuality("GOOD").setUnit("A").build();
        assertEquals(pb, StdCodec.decode(StdCodec.encode(pb), HubHeaders.STD_PROTOBUF));
        byte[] json = Json.write(new com.myiot.contracts.payload.StdRecord("AST-000731", "WELD_CURRENT", 1000, 245.5, Quality.GOOD, "A",
                true, "HHI-D01-P03", "WELD-EDGE-012", "PLC-03", "weld/current", "1.0"));
        StdRecord fromJson = StdCodec.decode(json, null);
        assertEquals(245.5, fromJson.getD());
        assertTrue(fromJson.getIsHistorical());
        assertEquals("weld/current", fromJson.getSourceMetric());
        // 정수·참거짓·글자
        assertEquals(StdRecord.ValueCase.I, StdCodec.setValue(StdRecord.newBuilder(), 3).build().getValueCase());
        assertEquals(StdRecord.ValueCase.B, StdCodec.setValue(StdRecord.newBuilder(), true).build().getValueCase());
        assertEquals(StdRecord.ValueCase.S, StdCodec.setValue(StdRecord.newBuilder(), "x").build().getValueCase());
        assertEquals(StdRecord.ValueCase.D, StdCodec.setValue(StdRecord.newBuilder(), 1.5f).build().getValueCase());
        assertThrows(IllegalArgumentException.class, () -> StdCodec.decode(new byte[] {(byte) 0xff, 0x01}, null));
        assertThrows(IllegalArgumentException.class, () -> StdCodec.decode(null, HubHeaders.STD_PROTOBUF));
    }

    @Test
    void devAuthRoles() {
        assertTrue(DevAuthFilter.allowed("GET", "viewer"));
        assertFalse(DevAuthFilter.allowed("POST", "viewer"));
        assertTrue(DevAuthFilter.allowed("PUT", "operator"));
        assertTrue(DevAuthFilter.allowed("DELETE", "admin"));
        assertFalse(DevAuthFilter.allowed("GET", null));
    }

    @Test
    void registryChangeKey() {
        RegistryChange c = new RegistryChange(1, RegistryChange.METRIC_BINDING, RegistryChange.UPSERT, "12", 5, "op", java.util.Map.of("site", "S"));
        assertEquals("metric_binding:12", c.key());
        assertEquals("S", c.str("site"));
        assertEquals(c, Json.read(Json.write(c), RegistryChange.class));
    }
}
