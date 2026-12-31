package com.myiot.edge.tck;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** driver-tck 계약 2.0 검사 (B16-2·5, INTERFACES-v2.3 §7): driver.yaml v2, 스키마 필수·프로파일 v1, 예시 장치 통과. */
class DriverTckSchemaTest {
    static final String MANIFEST = """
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
    static final String SCHEMA = """
            { "type": "object", "required": ["deviceId", "connector", "endpoint", "tags"], "additionalProperties": false,
              "properties": { "deviceId": {"type": "string"}, "connector": {"const": "xgt"},
                "endpoint": {"type": "string", "pattern": "^tcp://"}, "scanIntervalMs": {"type": "integer"},
                "tags": {"type": "array", "minItems": 1, "items": {"type": "object", "required": ["tag", "type", "addr"],
                  "properties": {"addr": {"type": "string", "pattern": "^%MW[0-9]+$"}}}} } }
            """;
    static final String DEVICE = """
            deviceId: TCK-01
            connector: xgt
            endpoint: tcp://127.0.0.1:1
            tags:
              - { tag: tck/value, type: Float, addr: "%MW100" }
            """;

    static Path pack(Path tmp, String manifest, String schema) throws Exception {
        Path d = Files.createDirectories(tmp.resolve("pack"));
        Files.writeString(d.resolve("driver.yaml"), manifest);
        if (schema != null) {
            Files.createDirectories(d.resolve("schema"));
            Files.writeString(d.resolve("schema/connector.schema.json"), schema);
        }
        return d;
    }

    static Path device(Path tmp, String yaml) throws Exception {
        Path f = tmp.resolve("device.yaml");
        Files.writeString(f, yaml);
        return f;
    }

    static List<String> fails(DriverTck t, String id) {
        return t.lines().stream().filter(l -> l.level() == DriverTck.Level.FAIL && l.id().equals(id)).map(DriverTck.Line::text).toList();
    }

    @Test
    void validSchemaAndExamplePass(@TempDir Path tmp) throws Exception {
        DriverTck t = new DriverTck().run(pack(tmp, MANIFEST, SCHEMA), device(tmp, DEVICE), "3.0.0");
        assertTrue(fails(t, "T1").isEmpty(), t.lines().toString());
        assertTrue(fails(t, "TS").isEmpty(), t.lines().toString());
        assertEquals(2, t.lines().stream().filter(l -> l.id().equals("TS") && l.level() == DriverTck.Level.PASS).count());
        assertTrue(t.failed(), "lib/가 없으니 T2는 실패한다");
    }

    @Test
    void missingSchemaFails(@TempDir Path tmp) throws Exception {
        DriverTck t = new DriverTck().run(pack(tmp, MANIFEST, null), device(tmp, DEVICE), "3.0.0");
        assertTrue(fails(t, "TS").stream().anyMatch(s -> s.contains("missing")), t.lines().toString());
    }

    @Test
    void profileViolationFails(@TempDir Path tmp) throws Exception {
        String bad = SCHEMA.replace("\"additionalProperties\": false,", "\"$defs\": {}, \"additionalProperties\": false,");
        DriverTck t = new DriverTck().run(pack(tmp, MANIFEST, bad), device(tmp, DEVICE), "3.0.0");
        assertTrue(fails(t, "TS").stream().anyMatch(s -> s.contains("$defs")), t.lines().toString());
    }

    @Test
    void exampleDeviceMustPassSchemaAndContract(@TempDir Path tmp) throws Exception {
        DriverTck t = new DriverTck().run(pack(tmp, MANIFEST, SCHEMA), device(tmp, DEVICE.replace("%MW100", "D100")), "3.0.0");
        assertTrue(fails(t, "TS").stream().anyMatch(s -> s.contains("tags[tck/value].addr")), t.lines().toString());
        // 1.x 필드는 계약 구조 검사에서 걸린다
        DriverTck t2 = new DriverTck().run(pack(tmp, MANIFEST, SCHEMA),
                device(tmp, DEVICE.replace("addr: \"%MW100\"", "addr: \"%MW100\", nodeId: x")), "3.0.0");
        assertTrue(fails(t2, "TS").stream().anyMatch(s -> s.contains("nodeId is not allowed")), t2.lines().toString());
        DriverTck t3 = new DriverTck().run(pack(tmp, MANIFEST, SCHEMA), null, "3.0.0");
        assertTrue(fails(t3, "TS").stream().anyMatch(s -> s.contains("example device config missing")), t3.lines().toString());
    }

    @Test
    void v1ManifestFails(@TempDir Path tmp) throws Exception {
        String v1 = MANIFEST.replace("iiot/v2", "iiot/v1").replace("spiVersion: \"2\"", "spiVersion: \"1\"") + "capabilities: [read, write]\n";
        DriverTck t = new DriverTck().run(pack(tmp, v1, SCHEMA), device(tmp, DEVICE), "3.0.0");
        List<String> f = fails(t, "T1");
        assertTrue(f.stream().anyMatch(s -> s.contains("apiVersion")), f.toString());
        assertTrue(f.stream().anyMatch(s -> s.contains("spiVersion")), f.toString());
        assertTrue(f.stream().anyMatch(s -> s.contains("capabilities")), f.toString());
    }

    @Test
    void writeMethodsAreDetected() {
        class Legacy { public void write(Object o) {} public void heartbeat(long c) {} }
        assertEquals(2, DriverTck.writeMethods(Legacy.class).size());
        assertTrue(DriverTck.writeMethods(String.class).isEmpty());
    }
}
