package com.myiot.site.console;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.myiot.contracts.BundleSpec;
import com.myiot.contracts.Yaml;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * B16-8 콘솔 (계약 2.0): 팩 카탈로그의 스키마 읽기(D-4), 명령 링크 탭(종류·저장소 검사, D-7 서명 키),
 * 스키마 위반 게시 거부(S4-26), "2.0으로 변환"(S4-27, 계약 시험 벡터 입력 사용).
 */
class B16ConsoleTest {
    static final String SITE = EnrollPackAndDriverTest.SITE;
    static final String EDGE = EnrollPackAndDriverTest.EDGE;
    /** 계약 공용 시험 벡터 (console/api 기준 상대 경로, 도커 빌드에서도 같은 배치). */
    static final Path VECTORS = Path.of("../../../../shared/spec00-contract/schemas/test-vectors/migrate");

    static final String LINK_SCHEMA = """
            { "type": "object", "required": ["base"],
              "properties": { "base": { "type": "string", "pattern": "^%DW[0-9]+$" },
                              "params": { "type": "object", "additionalProperties": false,
                                          "properties": { "ackTimeoutMs": { "type": "integer", "minimum": 100 } } } } }
            """;

    record Fixture(EnrollPackAndDriverTest.FakeMirror mirror, KeyPair driverKey, KeyPair cosignKey, DriverService.Snapshot snap) {}

    /** xgt 수집 드라이버 1.0.0(ring-25, 스키마 있음), nos 1.0.0(스키마 없음), xgt 명령 링크 1.0.0(ring-25), 종류가 어긋난 팩 3개. */
    static Fixture fixture() throws Exception {
        KeyPair driverKey = EnrollPackAndDriverTest.ec();
        KeyPair cosignKey = EnrollPackAndDriverTest.ec();
        var mirror = new EnrollPackAndDriverTest.FakeMirror();
        OciPublisher signer = new OciPublisher(mirror, "harbor.p03.local:5000");
        String drv = BundleSpec.driverRepo("xgt");
        signer.sign(drv, mirror.pushDriver("xgt", "1.0.0", EnrollPackAndDriverTest.driverYaml("xgt", "1.0.0"), "driver.yaml"), driverKey.getPrivate());
        mirror.putManifest(drv, "ring-25", OciPublisher.MANIFEST_TYPE, mirror.manifest(drv, "1.0.0"));
        // 스키마 없는 드라이버 (D-4)
        String nos = BundleSpec.driverRepo("nos");
        signer.sign(nos, mirror.push(nos, "1.0.0", BundleSpec.DRIVER_FILE, EnrollPackAndDriverTest.driverYaml("nos", "1.0.0"), null,
                BundleSpec.DRIVER_ARTIFACT_TYPE, BundleSpec.DRIVER_LAYER_MEDIA_TYPE), driverKey.getPrivate());
        mirror.putManifest(nos, "ring-25", OciPublisher.MANIFEST_TYPE, mirror.manifest(nos, "1.0.0"));
        // 명령 링크: 드라이버 서명 키로 서명 (D-7)
        String lnk = BundleSpec.cmdlinkRepo("xgt");
        signer.sign(lnk, mirror.pushCmdLink("xgt", "1.0.0", EnrollPackAndDriverTest.cmdlinkYaml("xgt", "1.0.0", 2), LINK_SCHEMA), driverKey.getPrivate());
        mirror.putManifest(lnk, "ring-25", OciPublisher.MANIFEST_TYPE, mirror.manifest(lnk, "1.0.0"));
        // 리뷰 1인 명령 링크 (review.reviewers ≥ 2)
        signer.sign(lnk, mirror.pushCmdLink("xgt", "1.1.0", EnrollPackAndDriverTest.cmdlinkYaml("xgt", "1.1.0", 1), LINK_SCHEMA), driverKey.getPrivate());
        // 종류 불일치 1: 명령 링크 저장소에 드라이버 팩 그대로 (artifactType·layer·파일 모두 드라이버)
        String bad1 = BundleSpec.cmdlinkRepo("wrong");
        signer.sign(bad1, mirror.push(bad1, "1.0.0", BundleSpec.DRIVER_FILE, EnrollPackAndDriverTest.driverYaml("wrong", "1.0.0"),
                EnrollPackAndDriverTest.SCHEMA, BundleSpec.DRIVER_ARTIFACT_TYPE, BundleSpec.DRIVER_LAYER_MEDIA_TYPE), driverKey.getPrivate());
        // 종류 불일치 2: 드라이버 저장소에 명령 링크 layer 미디어 타입
        String bad2 = BundleSpec.driverRepo("sneak");
        signer.sign(bad2, mirror.push(bad2, "1.0.0", BundleSpec.CMDLINK_FILE, EnrollPackAndDriverTest.cmdlinkYaml("sneak", "1.0.0", 2),
                LINK_SCHEMA, BundleSpec.CMDLINK_ARTIFACT_TYPE, BundleSpec.CMDLINK_LAYER_MEDIA_TYPE), driverKey.getPrivate());
        // 종류 불일치 3: 명령 링크 미디어 타입은 맞지만 cmdlink.yaml의 kind가 EdgeDriver
        String bad3 = BundleSpec.cmdlinkRepo("fake");
        signer.sign(bad3, mirror.push(bad3, "1.0.0", BundleSpec.CMDLINK_FILE,
                EnrollPackAndDriverTest.cmdlinkYaml("fake", "1.0.0", 2).replace("kind: EdgeCommandLink", "kind: EdgeDriver"),
                LINK_SCHEMA, BundleSpec.CMDLINK_ARTIFACT_TYPE, BundleSpec.CMDLINK_LAYER_MEDIA_TYPE), driverKey.getPrivate());
        // 번들 키로 서명한 명령 링크 → 서명 없음
        String cos = BundleSpec.cmdlinkRepo("cos");
        signer.sign(cos, mirror.pushCmdLink("cos", "1.0.0", EnrollPackAndDriverTest.cmdlinkYaml("cos", "1.0.0", 2), LINK_SCHEMA), cosignKey.getPrivate());
        DriverService.Snapshot snap = DriverService.scan(mirror, Map.of("driver-sign-2027", driverKey.getPublic()));
        return new Fixture(mirror, driverKey, cosignKey, snap);
    }

    static DriverCatalog.Driver pack(List<DriverCatalog.Driver> l, String name) {
        return l.stream().filter(d -> d.name().equals(name)).findFirst().orElseThrow();
    }

    // ---------------------------------------------------------------- 카탈로그 스키마 읽기 (D-4)

    @Test
    void catalogExtractsSchemaAndBuildsSchemaTable() throws Exception {
        Fixture f = fixture();
        DriverCatalog.Version xgt = pack(f.snap().drivers(), "xgt").version("1.0.0");
        assertTrue(xgt.usable(), xgt.errors().toString());
        assertNotNull(xgt.schema());
        assertNull(xgt.schemaError());
        assertTrue(xgt.schemaJson().contains("unitId"));
        DriverCatalog.Version nos = pack(f.snap().drivers(), "nos").version("1.0.0");
        assertTrue(nos.usable(), "스키마 문제는 서명·매니페스트와 따로 본다");
        assertNull(nos.schema());
        assertTrue(nos.schemaError().contains("schema/connector.schema.json"), nos.schemaError());

        List<Map<String, Object>> rows = SchemaTable.rows(xgt.schemaJson());
        Map<String, Map<String, Object>> byPath = new HashMap<>();
        for (Map<String, Object> r : rows) byPath.put((String) r.get("path"), r);
        assertEquals(true, byPath.get("endpoint").get("required"));
        assertEquals("^[^:/]+:[0-9]+$", byPath.get("endpoint").get("pattern"));
        assertEquals("host:port", byPath.get("endpoint").get("description"));
        assertEquals("≥ 1, ≤ 247", byPath.get("params.unitId").get("range"));
        assertEquals("fast, safe", byPath.get("params.mode").get("allowed"));
        assertEquals("추가 키 금지", byPath.get("params").get("range"));
        assertEquals(true, byPath.get("tags[].addr").get("required"));
        assertEquals("개수 ≥ 1", byPath.get("tags").get("range"));
        // 프로파일 밖 스키마는 행을 만들지만 검증용 스키마는 없다
        assertTrue(SchemaTable.rows(null).isEmpty());
    }

    // ---------------------------------------------------------------- 명령 링크 탭 (종류·저장소, D-7)

    @Test
    void cmdlinkCatalogChecksKindRepoAndDriverSignKey() throws Exception {
        Fixture f = fixture();
        assertEquals(List.of("cos", "fake", "wrong", "xgt"), f.snap().cmdlinks().stream().map(DriverCatalog.Driver::name).toList());
        assertEquals(List.of("nos", "sneak", "xgt"), f.snap().drivers().stream().map(DriverCatalog.Driver::name).toList());

        DriverCatalog.Driver xgt = pack(f.snap().cmdlinks(), "xgt");
        DriverCatalog.Version v100 = xgt.version("1.0.0");
        assertTrue(v100.usable(), v100.errors().toString());
        assertEquals("driver-sign-2027", v100.signedBy());
        assertEquals(DriverCatalog.Kind.CMDLINK, v100.kind());
        assertEquals("LNK-2027-0003", v100.linkManifest().review().id());
        assertNotNull(v100.schema());
        DriverCatalog.Version v110 = xgt.version("1.1.0");
        assertTrue(v110.errors().stream().anyMatch(e -> e.contains("review.reviewers must be >= 2")), v110.errors().toString());
        assertEquals("1.0.0", xgt.latestUsable().version());

        DriverCatalog.Version wrong = pack(f.snap().cmdlinks(), "wrong").version("1.0.0");
        assertFalse(wrong.usable());
        assertTrue(wrong.errors().stream().anyMatch(e -> e.startsWith("종류 불일치") && e.contains("artifactType")), wrong.errors().toString());
        assertTrue(wrong.errors().stream().anyMatch(e -> e.startsWith("종류 불일치") && e.contains("layer")), wrong.errors().toString());

        DriverCatalog.Version sneak = pack(f.snap().drivers(), "sneak").version("1.0.0");
        assertFalse(sneak.usable());
        assertTrue(sneak.errors().stream().anyMatch(e -> e.startsWith("종류 불일치") && e.contains(BundleSpec.CMDLINK_LAYER_MEDIA_TYPE)), sneak.errors().toString());

        DriverCatalog.Version fake = pack(f.snap().cmdlinks(), "fake").version("1.0.0");
        assertFalse(fake.usable());
        assertTrue(fake.errors().stream().anyMatch(e -> e.startsWith("종류 불일치") && e.contains("kind가 EdgeDriver")), fake.errors().toString());

        DriverCatalog.Version cos = pack(f.snap().cmdlinks(), "cos").version("1.0.0");
        assertFalse(cos.signed(), "번들 키로 서명한 명령 링크는 서명 없음");
        assertTrue(cos.errors().isEmpty());
    }

    // ---------------------------------------------------------------- S4-26 스키마 위반 게시 거부

    static String v2Config(String deviceExtra, String endpoint, String addr) {
        return """
                apiVersion: iiot/v2
                kind: EdgeConfig
                edgeNodeId: WELD-EDGE-012
                groupId: HHI-D01-P03
                ring: ring-25
                brokerUrl: mqtts://mqtt.p03.local:8883
                profiles: [core, cmd]
                drivers: [ { name: xgt } ]
                commandLinks: [ { name: xgt } ]
                devices:
                  - deviceId: PLC-07
                    connector: xgt
                    endpoint: %s
                %s
                    tags:
                      - { tag: weld/current_sp, type: Float, engUnit: A, addr: "%s" }
                    command:
                      link: xgt
                      base: "%%DW500"
                      params: { ackTimeoutMs: 2000 }
                      whitelist: [ { commandCode: 1201, tag: weld/current_sp, min: 0, max: 10 } ]
                """.formatted(endpoint, deviceExtra, addr);
    }

    @Test
    void s426SchemaViolationsAreReportedPerDeviceAndPath() throws Exception {
        Fixture f = fixture();
        String good = v2Config("    params: { unitId: 3 }", "10.20.3.17:2004", "%DW100");
        EdgeConfigs.Validation ok = EdgeConfigs.validate(good, EDGE, SITE, DriverService.resolve(f.snap(), good, null));
        assertTrue(ok.valid(), ok.errors().toString());

        String bad = v2Config("    params: { unitId: 999, speed: 1 }", "opc.tcp://x", "DW100").replace("ackTimeoutMs: 2000", "ackTimeoutMs: 5");
        EdgeConfigs.Validation v = EdgeConfigs.validate(bad, EDGE, SITE, DriverService.resolve(f.snap(), bad, null));
        assertFalse(v.valid());
        List<String> paths = v.issues().stream().filter(i -> i.scope().equals("devices[PLC-07]")).map(EdgeConfigs.Issue::path).toList();
        assertTrue(paths.containsAll(List.of("endpoint", "params.unitId", "params.speed", "tags[weld/current_sp].addr", "command.params.ackTimeoutMs")), v.issues().toString());

        // 스키마 없는 팩을 쓰면 게시 거부 (D-4)
        String noSchema = good.replace("drivers: [ { name: xgt } ]", "drivers: [ { name: xgt }, { name: nos } ]");
        EdgeConfigs.Validation ns = EdgeConfigs.validate(noSchema, EDGE, SITE, DriverService.resolve(f.snap(), noSchema, null));
        assertTrue(ns.errors().contains("drivers[nos]: pack has no schema/connector.schema.json"), ns.errors().toString());
        // 종류가 어긋난 명령 링크는 쓸 수 없다
        String wrongLink = good.replace("commandLinks: [ { name: xgt } ]", "commandLinks: [ { name: wrong, version: 1.0.0 } ]").replace("link: xgt", "link: wrong");
        EdgeConfigs.Validation wl = EdgeConfigs.validate(wrongLink, EDGE, SITE, DriverService.resolve(f.snap(), wrongLink, null));
        assertTrue(wl.errors().stream().anyMatch(e -> e.startsWith("commandLinks[wrong]: 버전 1.0.0을 쓸 수 없습니다") && e.contains("종류 불일치")), wl.errors().toString());
    }

    static Map<String, Object> edgeRow(String yaml) {
        Map<String, Object> m = new HashMap<>(Map.of("edgeNodeId", EDGE, "groupId", SITE, "ring", "ring-25", "status", "ENROLLED"));
        if (yaml != null) m.put("configYaml", yaml);
        return m;
    }

    @Test
    void s426PublishRefusesSchemaViolationBeforeTouchingRegistry(@TempDir Path dir) throws Exception {
        Fixture f = fixture();
        String bad = v2Config("    params: { unitId: 999 }", "10.20.3.17:2004", "%DW100");
        Db db = mock(Db.class);
        when(db.row(startsWith("select * from edge"), any())).thenReturn(edgeRow(bad));
        DriverService drivers = mock(DriverService.class);
        when(drivers.resolveStrict(anyString(), any())).thenAnswer(a -> DriverService.resolve(f.snap(), a.getArgument(0), a.getArgument(1)));
        EdgeService svc = new EdgeService(EnrollPackAndDriverTest.props(dir.resolve("ca"), dir.resolve("s")), db, mock(BridgeClient.class),
                mock(Revocation.class), drivers);
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> svc.publish(EDGE, "operator"));
        assertTrue(e.getMessage().contains("devices[PLC-07].params.unitId"), e.getMessage());
        verify(db).update(startsWith("update edge set config_valid = false"), anyString(), eq(EDGE));
        verify(db, never()).update(startsWith("insert into config_publish"), any(), any(), any(), any(), any(), any());

        // 미러를 못 읽으면 게시하지 않는다
        when(drivers.resolveStrict(anyString(), any())).thenThrow(new IllegalStateException("팩 카탈로그(미러)를 읽을 수 없어 게시할 수 없습니다: down"));
        when(db.row(startsWith("select * from edge"), any())).thenReturn(edgeRow(v2Config("    params: { unitId: 3 }", "10.20.3.17:2004", "%DW100")));
        assertThrows(IllegalStateException.class, () -> svc.publish(EDGE, "operator"));
    }

    // ---------------------------------------------------------------- S4-27 2.0으로 변환

    @Test
    void s427V1RowLoadsWithMigratePromptAndPublishIsRefused(@TempDir Path dir) throws Exception {
        String v1 = Files.readString(VECTORS.resolve("001-opcua-cmd.in.yaml"));
        Db db = mock(Db.class);
        Map<String, Object> row = edgeRow(v1);
        row.put("configValid", true); // 계약 1.x 때 통과로 저장된 행
        row.put("configErrors", "[]");
        when(db.row(startsWith("select * from edge"), any())).thenReturn(row);
        EdgeService svc = new EdgeService(EnrollPackAndDriverTest.props(dir.resolve("ca"), dir.resolve("s")), db, mock(BridgeClient.class),
                mock(Revocation.class), mock(DriverService.class));
        Map<String, Object> c = svc.config(EDGE);
        assertEquals(v1, c.get("yaml"));
        assertEquals(true, c.get("needsMigration"));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> svc.publish(EDGE, "operator"));
        assertTrue(e.getMessage().contains("2.0으로 변환"), e.getMessage());
        // 검증도 iiot/v1을 거부하고 변환을 안내한다 (S0-22)
        EdgeConfigs.Validation v = EdgeConfigs.validate(v1, EDGE, SITE);
        assertFalse(v.valid());
        assertTrue(v.needsMigration());
        assertTrue(v.errors().get(0).contains("migrate"), v.errors().toString());
    }

    @Test
    void s427MigratePreviewAndApplyUseContractVectors(@TempDir Path dir) throws Exception {
        Fixture f = fixture();
        String v1 = Files.readString(VECTORS.resolve("001-opcua-cmd.in.yaml"));
        String expected = Files.readString(VECTORS.resolve("001-opcua-cmd.out.yaml"));
        Db db = mock(Db.class);
        when(db.row(startsWith("select * from edge"), any())).thenReturn(edgeRow(v1));
        when(db.row(startsWith("select ring from edge"), any())).thenReturn(new HashMap<>(Map.of("ring", "ring-25")));
        DriverService drivers = mock(DriverService.class);
        when(drivers.resolve(anyString(), any())).thenAnswer(a -> DriverService.resolve(f.snap(), a.getArgument(0), a.getArgument(1)));
        EdgeService svc = new EdgeService(EnrollPackAndDriverTest.props(dir.resolve("ca"), dir.resolve("s")), db, mock(BridgeClient.class),
                mock(Revocation.class), drivers);

        // 미리보기: 계약 벡터와 같은 결과, 저장하지 않음
        Map<String, Object> p = svc.migrateConfig(EDGE, null, false, "operator");
        assertEquals(true, p.get("changed"));
        assertEquals(List.of(), p.get("problems"));
        assertEquals(Yaml.MAPPER.readTree(expected), Yaml.MAPPER.readTree((String) p.get("yaml")));
        assertEquals(false, p.get("applied"));
        EdgeConfigs.Validation pv = (EdgeConfigs.Validation) p.get("validation");
        assertFalse(pv.needsMigration());
        // 이 미러에는 opcua 팩이 없다: 변환 결과는 구조상 맞지만 팩 쪽에서 막힌다
        assertTrue(pv.errors().stream().anyMatch(e -> e.startsWith("drivers[opcua]")), pv.errors().toString());
        verify(db, never()).update(startsWith("update edge set config_yaml"), any(), any(), any(), any(), any(), any());

        // 저장: 변환 결과를 v2로 저장 (게시는 따로)
        Map<String, Object> a = svc.migrateConfig(EDGE, null, true, "operator");
        assertEquals(true, a.get("applied"));
        verify(db).update(startsWith("update edge set config_yaml"), argThat(y -> String.valueOf(y).contains("iiot/v2")),
                anyBoolean(), anyString(), anyLong(), eq("operator"), eq(EDGE));
        // 저장된 결과는 구조 검사(S0-22)를 통과한다
        assertEquals(List.of(), com.myiot.contracts.edgeconfig.EdgeConfigValidator.structure((String) a.get("yaml")));
    }

    @Test
    void s427MigrateWithProblemsPreviewsButRefusesApply(@TempDir Path dir) throws Exception {
        String v1 = Files.readString(VECTORS.resolve("002-modbus-lora-drivers.in.yaml"));
        int expectedProblems = Integer.parseInt(Files.readString(VECTORS.resolve("002-modbus-lora-drivers.problems")).trim());
        Db db = mock(Db.class);
        when(db.row(startsWith("select * from edge"), any())).thenReturn(edgeRow(v1));
        DriverService drivers = mock(DriverService.class);
        when(drivers.resolve(anyString(), any())).thenReturn(new DriverService.Resolved(null, List.of()));
        EdgeService svc = new EdgeService(EnrollPackAndDriverTest.props(dir.resolve("ca"), dir.resolve("s")), db, mock(BridgeClient.class),
                mock(Revocation.class), drivers);
        Map<String, Object> p = svc.migrateConfig(EDGE, null, false, "operator");
        @SuppressWarnings("unchecked") List<String> problems = (List<String>) p.get("problems");
        assertEquals(expectedProblems, problems.size(), problems.toString());
        JsonNode out = Yaml.MAPPER.readTree((String) p.get("yaml"));
        assertEquals(Yaml.MAPPER.readTree(Files.readString(VECTORS.resolve("002-modbus-lora-drivers.out.yaml"))), out);
        assertThrows(IllegalArgumentException.class, () -> svc.migrateConfig(EDGE, null, true, "operator"));
        verify(db, never()).update(startsWith("update edge set config_yaml"), any(), any(), any(), any(), any(), any());

        // 이미 v2면 바꿀 것이 없다
        when(db.row(startsWith("select * from edge"), any())).thenReturn(edgeRow(v2Config("", "10.20.3.17:2004", "%DW100")));
        Map<String, Object> same = svc.migrateConfig(EDGE, null, true, "operator");
        assertEquals(false, same.get("changed"));
        assertEquals(false, same.get("applied"));
    }
}
