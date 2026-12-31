package com.myiot.contracts;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.myiot.contracts.bundle.BundlePolicy;
import com.myiot.contracts.cmdlink.CommandLinkManifestValidator;
import com.myiot.contracts.connector.ConnectorSchema;
import com.myiot.contracts.driver.DriverManifestValidator;
import com.myiot.contracts.edgeconfig.EdgeConfig;
import com.myiot.contracts.edgeconfig.EdgeConfigMigrator;
import com.myiot.contracts.edgeconfig.EdgeConfigValidator;
import com.myiot.contracts.edgeconfig.PackCatalog;
import com.myiot.contracts.payload.*;
import com.myiot.contracts.std.StdRecord;
import com.myiot.edge.cmdlink.CommandField;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

/** 계약 2.0 (B16): 정규형 엣지 설정, 커넥터 스키마 프로파일, 변환기, 매니페스트, R13, 공용 시험 벡터. */
class ContractV20Test {

    static final String DRIVER_YAML = """
            apiVersion: iiot/v2
            kind: EdgeDriver
            name: xgt
            version: 2.0.0
            spiVersion: "2"
            minHostVer: 3.0.0
            maker: 벤더
            mode: poll
            egress:
              - { proto: tcp, port: 2004 }
            resources: { cpus: "0.5", memory: 512m }
            native: false
            review: { id: DRV-2027-0012, reviewers: 1 }
            """;

    static final String LINK_YAML = """
            apiVersion: iiot/v2
            kind: EdgeCommandLink
            name: xgt
            version: 2.0.0
            spiVersion: "1"
            minCmdVer: 3.0.0
            maker: 벤더
            egress: [ { proto: tcp, port: 2004 } ]
            native: false
            review: { id: LNK-2027-0003, reviewers: 2 }
            """;

    static final String CONFIG = """
            apiVersion: iiot/v2
            kind: EdgeConfig
            edgeNodeId: WELD-EDGE-012
            groupId: HHI-D01-P03
            ring: ring-25
            brokerUrl: mqtts://mqtt.p03.local:8883
            profiles: [core, cmd]
            drivers: [ { name: xgt, version: 2.0.0 } ]
            commandLinks: [ { name: xgt } ]
            devices:
              - deviceId: PLC-07
                connector: xgt
                endpoint: tcp://10.20.3.17:2004
                params: { cpu: XGK }
                tags:
                  - { tag: weld/current, type: Float, engUnit: A, addr: "%DW100" }
                command:
                  link: xgt
                  base: "%DW500"
                  whitelist: [ { commandCode: 1201, tag: weld/current, min: 0, max: 10 } ]
            """;

    static final String DRIVER_SCHEMA = """
            { "type": "object", "required": ["endpoint"],
              "properties": { "endpoint": { "type": "string", "pattern": "^tcp://" },
                              "params": { "type": "object", "additionalProperties": false, "properties": { "cpu": { "enum": ["XGK", "XGI"] } } },
                              "tags": { "type": "array", "items": { "type": "object", "required": ["addr"],
                                        "properties": { "addr": { "type": "string", "pattern": "^%[MDP]W[0-9]+$" } } } } } }
            """;
    static final String LINK_SCHEMA = """
            { "type": "object", "required": ["base"], "properties": { "base": { "type": "string", "pattern": "^%DW[0-9]+$" } } }
            """;

    static PackCatalog catalog() {
        return new PackCatalog(Map.of("xgt", new PackCatalog.Pack("xgt", "2.0.0", ConnectorSchema.parse(DRIVER_SCHEMA))),
                Map.of("xgt", new PackCatalog.Pack("xgt", "2.0.0", ConnectorSchema.parse(LINK_SCHEMA))));
    }

    @Test
    void version() {
        assertEquals("2.0", ContractVersion.CURRENT);
        assertFalse(ContractVersion.isSupported("1.1"));
        assertTrue(Topics.Local.parse("local/v1/cmd/write/PLC-07").map(t -> t.deviceId() == null).orElse(true));
    }

    @Test
    void validConfigWithCatalog() {
        assertEquals(List.of(), EdgeConfigValidator.check(CONFIG, "WELD-EDGE-012", catalog()));
        EdgeConfig c = EdgeConfigValidator.parse(CONFIG);
        assertEquals(Set.of("xgt"), c.driverNames());
        assertEquals("%DW100", c.devices().get(0).tags().get(0).addr());
        assertEquals("XGK", c.devices().get(0).params().get("cpu"));
    }

    @Test
    void structureRejectsV1AndUnknownFields() {
        assertTrue(EdgeConfigValidator.structure(CONFIG.replace("iiot/v2", "iiot/v1")).get(0).contains("migrator"));
        List<String> e = EdgeConfigValidator.structure(CONFIG
                .replace("addr: \"%DW100\"", "addr: \"%DW100\", nodeId: x")
                .replace("params: { cpu: XGK }", "params: { cpu: XGK }\n    host: 10.0.0.1\n    colour: red")
                .replace("profiles: [core, cmd]", "profiles: [core, cmd, conn-opcua]"));
        assertTrue(e.stream().anyMatch(x -> x.contains("nodeId is not allowed in iiot/v2; use addr")), e.toString());
        assertTrue(e.stream().anyMatch(x -> x.contains("host is not allowed in iiot/v2; use params.host")), e.toString());
        assertTrue(e.stream().anyMatch(x -> x.contains("colour: unknown field")), e.toString());
        assertTrue(e.stream().anyMatch(x -> x.contains("conn-opcua is not accepted")), e.toString());
    }

    @Test
    void commonChecksAndSchemaChecks() {
        // S4-25 / B16-3: drivers에 없는 connector, commandLinks에 없는 link
        assertTrue(EdgeConfigValidator.check(CONFIG.replace("connector: xgt", "connector: s7"), null, null).stream()
                .anyMatch(x -> x.contains("connector s7 is not in drivers")));
        assertTrue(EdgeConfigValidator.check(CONFIG.replace("link: xgt", "link: s7"), null, null).stream()
                .anyMatch(x -> x.contains("link s7 is not in commandLinks")));
        // 스키마: 드라이버(장치·태그·params), 링크(base)
        List<String> e = EdgeConfigValidator.check(CONFIG.replace("tcp://10.20", "udp://10.20").replace("cpu: XGK", "cpu: XGB")
                .replace("\"%DW100\"", "\"40001\"").replace("\"%DW500\"", "\"D500\""), null, catalog());
        assertTrue(e.contains("devices[PLC-07].endpoint: does not match ^tcp://"), e.toString());
        assertTrue(e.stream().anyMatch(x -> x.startsWith("devices[PLC-07].params.cpu: must be one of")), e.toString());
        assertTrue(e.stream().anyMatch(x -> x.startsWith("devices[PLC-07].tags[weld/current].addr")), e.toString());
        assertTrue(e.stream().anyMatch(x -> x.startsWith("devices[PLC-07].command.base")), e.toString());
        // D-4: 스키마 없는 팩, 카탈로그에 없는 팩
        PackCatalog noSchema = new PackCatalog(Map.of("xgt", new PackCatalog.Pack("xgt", "2.0.0", null)), catalog().commandLinks());
        assertTrue(EdgeConfigValidator.check(CONFIG, null, noSchema).stream().anyMatch(x -> x.contains("has no schema")));
        assertTrue(EdgeConfigValidator.check(CONFIG, null, PackCatalog.empty()).stream().anyMatch(x -> x.contains("not in catalog")));
    }

    @Test
    void manifests() {
        var d = DriverManifestValidator.parse(DRIVER_YAML);
        assertEquals(List.of(), DriverManifestValidator.validate(d, "xgt", "3.0.0"));
        assertFalse(DriverManifestValidator.validate(DriverManifestValidator.parse(DRIVER_YAML.replace("spiVersion: \"2\"", "spiVersion: \"1\"")), "xgt", null).isEmpty());
        var l = CommandLinkManifestValidator.parse(LINK_YAML);
        assertEquals(List.of(), CommandLinkManifestValidator.validate(l, "xgt", "3.0.0"));
        assertTrue(CommandLinkManifestValidator.validate(CommandLinkManifestValidator.parse(LINK_YAML.replace("reviewers: 2", "reviewers: 1")), "xgt", null)
                .stream().anyMatch(x -> x.contains("reviewers")));
        assertFalse(CommandLinkManifestValidator.validate(CommandLinkManifestValidator.parse(LINK_YAML.replace("EdgeCommandLink", "EdgeDriver")), null, null).isEmpty());
    }

    @Test
    void commandFieldMatchesCommandArea() {
        assertEquals(CommandArea.HB_EDGE, CommandField.HB_EDGE.offset());
        assertEquals(CommandArea.HB_PLC, CommandField.HB_PLC.offset());
        assertEquals(CommandArea.CMD_SEQ, CommandField.CMD_SEQ.offset());
        assertEquals(CommandArea.CMD_CODE, CommandField.CMD_CODE.offset());
        assertEquals(CommandArea.CMD_VALUE, CommandField.CMD_VALUE.offset());
        assertEquals(CommandArea.CMD_REQ, CommandField.CMD_REQ.offset());
        assertEquals(CommandArea.CMD_ACK, CommandField.CMD_ACK.offset());
        assertEquals(CommandArea.CMD_NAK, CommandField.CMD_NAK.offset());
        assertEquals(CommandArea.CMD_REASON, CommandField.CMD_REASON.offset());
        assertEquals(CommandArea.CMD_DONE, CommandField.CMD_DONE.offset());
        assertEquals(CommandArea.CMD_RESULT, CommandField.CMD_RESULT.offset());
        assertEquals(CommandArea.WORDS, CommandField.WORDS);
    }

    @Test
    void r13CmdLinkMounts() {
        String d64 = "b".repeat(64);
        String ok = """
                services:
                  cmd:
                    image: ${IIOT_REGISTRY}/iiot/cmd-agent@sha256:%s
                    restart: unless-stopped
                    cpus: 1.0
                    mem_limit: 1g
                    healthcheck: { test: ["CMD", "true"] }
                    volumes:
                      - /opt/iiot/cmdlinks/opcua/%s:/opt/iiot/cmdlinks/opcua:ro
                """.formatted(d64, d64);
        assertEquals(List.of(), BundlePolicy.check(ok));
        List<String> v = BundlePolicy.check(ok.replace(":/opt/iiot/cmdlinks/opcua:ro", ":/opt/iiot/cmdlinks/opcua").replace("  cmd:", "  uplink:"));
        assertTrue(v.stream().anyMatch(x -> x.startsWith("R13 uplink")), v.toString());
        assertTrue(BundlePolicy.check(ok.replace(":/opt/iiot/cmdlinks/opcua:ro", ":/opt/iiot/cmdlinks/opcua")).stream().anyMatch(x -> x.startsWith("R13 cmd")));
    }

    @Test
    void migratedConfigPassesV2Checks() throws Exception {
        String in = Files.readString(vectors().resolve("migrate/001-opcua-cmd.in.yaml"));
        EdgeConfigMigrator.Result r = EdgeConfigMigrator.v1ToV2(in);
        assertTrue(r.ok(), r.problems().toString());
        assertEquals(List.of(), EdgeConfigValidator.check(r.yaml(), "WELD-EDGE-012", null));
        assertFalse(EdgeConfigMigrator.v1ToV2(r.yaml()).changed(), "v2 입력은 그대로");
    }

    @Test
    void payloadsStillRoundTrip() throws Exception {
        StdRecord r = StdRecord.newBuilder().setAssetId("AST-000731").setMetricId("WELD_CURRENT").setTsMs(1L).setD(245.0).build();
        assertEquals(245.0, StdRecord.parseFrom(r.toByteArray()).getD());
        assertEquals("1001-1050,1063", JidRanges.format(JidRanges.parse("1001-1050,1063")));
    }

    // ---- 공용 시험 벡터 (S0-20, S0-21) ----

    static Path vectors() {
        String p = System.getProperty("iiot.testVectors");
        return p != null ? Path.of(p) : Path.of("../schemas/test-vectors");
    }

    @TestFactory
    Stream<DynamicTest> connectorSchemaVectors() throws Exception {
        try (Stream<Path> files = Files.list(vectors().resolve("connector-schema"))) {
            return files.filter(f -> f.toString().endsWith(".json")).sorted().toList().stream().flatMap(f -> {
                JsonNode v = read(f);
                String schema = v.get("schema").toString();
                if (!v.path("profileValid").asBoolean(true))
                    return Stream.of(DynamicTest.dynamicTest(f.getFileName() + " profile violation",
                            () -> assertFalse(ConnectorSchema.profileErrors(schema).isEmpty())));
                ConnectorSchema s = ConnectorSchema.parse(schema);
                return java.util.stream.StreamSupport.stream(v.get("cases").spliterator(), false).map(c ->
                        DynamicTest.dynamicTest(f.getFileName() + " " + c.get("name").asText(), () -> {
                            Set<String> want = new HashSet<>();
                            c.get("errorPaths").forEach(x -> want.add(x.asText()));
                            Set<String> got = new HashSet<>();
                            for (String err : s.validate(c.get("value"), "$")) got.add(err.substring(0, err.indexOf(": ")));
                            assertEquals(want, got);
                        }));
            });
        }
    }

    @TestFactory
    Stream<DynamicTest> migrateVectors() throws Exception {
        try (Stream<Path> files = Files.list(vectors().resolve("migrate"))) {
            return files.filter(f -> f.toString().endsWith(".in.yaml")).sorted().toList().stream().map(in ->
                    DynamicTest.dynamicTest(in.getFileName().toString(), () -> {
                        String base = in.toString().substring(0, in.toString().length() - ".in.yaml".length());
                        EdgeConfigMigrator.Result r = EdgeConfigMigrator.v1ToV2(Files.readString(in));
                        JsonNode want = Yaml.MAPPER.readTree(Files.readString(Path.of(base + ".out.yaml")));
                        assertEquals(want, Yaml.MAPPER.readTree(r.yaml()));
                        assertEquals(Integer.parseInt(Files.readString(Path.of(base + ".problems")).trim()), r.problems().size(), r.problems().toString());
                    }));
        }
    }

    private static JsonNode read(Path f) {
        try {
            return Json.MAPPER.readTree(Files.readString(f));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
