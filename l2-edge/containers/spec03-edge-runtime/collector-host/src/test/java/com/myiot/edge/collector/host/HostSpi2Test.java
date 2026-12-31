package com.myiot.edge.collector.host;

import static org.junit.jupiter.api.Assertions.*;

import com.myiot.contracts.Yaml;
import com.myiot.contracts.edgeconfig.EdgeConfig;
import com.myiot.edge.common.driver.DeviceContext;
import com.myiot.edge.spi.DriverContext;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** 수집 호스트 3.0.0 (B16-5, INTERFACES-v2.3 §5): SPI "2"만, v2 장치를 그대로 DriverContext로. */
class HostSpi2Test {
    static final String V2 = """
            apiVersion: iiot/v2
            kind: EdgeDriver
            name: xgt
            version: 2.0.0
            spiVersion: "2"
            minHostVer: 3.0.0
            maker: test
            mode: poll
            native: false
            review: { id: T-1, reviewers: 1 }
            """;

    @Test
    void acceptsSpi2Manifest() {
        assertEquals("2.0.0", HostRuntime.checkManifest(V2, "xgt").version());
        HostRuntime.checkSpi("2");
    }

    @Test
    void rejectsSpi1PackAndOldManifest() {
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> HostRuntime.checkSpi("1"));
        assertTrue(e.getMessage().contains("spiVersion 1"), e.getMessage());
        String v1 = """
                apiVersion: iiot/v1
                kind: EdgeDriver
                name: xgt
                version: 1.0.0
                spiVersion: "1"
                minHostVer: 2.0.0
                maker: test
                mode: poll
                review: { id: T-1, reviewers: 1 }
                """;
        IllegalStateException m = assertThrows(IllegalStateException.class, () -> HostRuntime.checkManifest(v1, "xgt"));
        assertTrue(m.getMessage().contains("apiVersion") && m.getMessage().contains("spiVersion"), m.getMessage());
        // 호스트보다 높은 minHostVer
        assertThrows(IllegalStateException.class, () -> HostRuntime.checkManifest(V2.replace("minHostVer: 3.0.0", "minHostVer: 3.1.0"), "xgt"));
        // 이름 불일치
        assertThrows(IllegalStateException.class, () -> HostRuntime.checkManifest(V2, "other"));
    }

    @Test
    void deviceContextCopiesV2DeviceAsIs() {
        EdgeConfig.Device d = Yaml.read("""
                deviceId: PLC-03
                connector: xgt
                endpoint: tcp://10.0.0.2:2004
                scanIntervalMs: 500
                params: { slot: 3, mode: fast }
                tags:
                  - { tag: weld/current, type: Float, engUnit: A, addr: "%MW100", params: { words: 2 } }
                command: { link: xgt, base: "%MW200", whitelist: [] }
                """, EdgeConfig.Device.class);
        DeviceContext c = DeviceContext.of(d, 700, null);
        assertEquals("PLC-03", c.deviceId());
        assertEquals("tcp://10.0.0.2:2004", c.endpoint());
        assertEquals(700, c.scanIntervalMs());
        assertEquals(Map.of("slot", 3, "mode", "fast"), c.params());
        DriverContext.TagConfig t = c.tags().get(0);
        assertEquals(new DriverContext.TagConfig("weld/current", "Float", "A", "%MW100", Map.of("words", 2)), t);
        assertThrows(UnsupportedOperationException.class, () -> c.params().put("x", 1), "params는 읽기 전용");
        assertFalse(c.params().containsKey("command"), "명령 영역은 수집 드라이버에 넘기지 않는다");
    }
}
