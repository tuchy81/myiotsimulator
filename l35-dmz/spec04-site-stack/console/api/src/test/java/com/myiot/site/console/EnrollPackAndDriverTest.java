package com.myiot.site.console;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.myiot.contracts.BundleSpec;
import com.myiot.contracts.Json;
import com.myiot.contracts.Yaml;
import com.myiot.contracts.driver.DriverManifest;
import com.myiot.contracts.payload.EnrollPack;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.InOrder;

/** v2.2 사이트 쪽 (INTERFACES §5): 등록 꾸러미 조립, 재발급·폐기 반영, 드라이버 카탈로그(미러 읽기·서명 검증), S4-25 게시 검사. */
class EnrollPackAndDriverTest {
    static final String SITE = "HHI-D01-P03";
    static final String EDGE = "WELD-EDGE-012";

    // ---------------------------------------------------------------- 등록 꾸러미

    static X509Certificate selfSignedCa(KeyPair kp) throws Exception {
        X500Name n = new X500Name("CN=dev CA");
        var b = new JcaX509v3CertificateBuilder(n, BigInteger.TEN, new Date(System.currentTimeMillis() - 86_400_000L),
                new Date(System.currentTimeMillis() + 86_400_000L * 3650), n, kp.getPublic());
        b.addExtension(Extension.basicConstraints, true, new BasicConstraints(true));
        return new JcaX509CertificateConverter().getCertificate(b.build(new JcaContentSignerBuilder("SHA256withECDSA").build(kp.getPrivate())));
    }

    static String pem(X509Certificate c) throws Exception {
        return "-----BEGIN CERTIFICATE-----\n" + Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(c.getEncoded()) + "\n-----END CERTIFICATE-----\n";
    }

    static KeyPair ec() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp256r1"));
        return g.generateKeyPair();
    }

    @Test
    void enrollCodeFormatAndSiteAddress() {
        String code = Tokens.newCode();
        assertTrue(code.matches("^[ABCDEFGHJKMNPQRSTUVWXYZ23456789]{8}$"), code);
        assertNotEquals(code, Tokens.newCode());
        String shown = Tokens.formatCode(code);
        assertEquals(9, shown.length());
        assertEquals('-', shown.charAt(4));
        // 사람이 친 모양(소문자, 줄표, 공백)도 같은 값으로 모인다 (C20 EnrollCodes.normalize 와 같은 규칙)
        assertEquals(code, Tokens.normalizeCode(" " + shown.toLowerCase() + " "));
        assertEquals(code, Tokens.normalizeCode(code.substring(0, 4) + " " + code.substring(4)));

        // 사이트 DNS 가 없는 곳(hosts 가 있다): 엣지에서 넣을 주소는 RA 의 IP. 있으면 RA 이름. 8443 이 아니면 포트를 붙인다
        var withHosts = new EnrollPacks.Endpoints("harbor.p03.local:5000", "https://est.p03.local:8443", Map.of("est.p03.local", "10.30.1.10"));
        assertEquals("10.30.1.10", EnrollPacks.siteAddress(withHosts));
        assertEquals("est.p03.local", EnrollPacks.siteAddress(new EnrollPacks.Endpoints("h:5000", "https://est.p03.local:8443", null)));
        assertEquals("est.p03.local:9443", EnrollPacks.siteAddress(new EnrollPacks.Endpoints("h:5000", "https://est.p03.local:9443", null)));

        // 코드와 같이 저장하는 꾸러미에는 토큰이 없다 (C20 이 교환할 때 만든다)
        Map<String, Object> base = EnrollPacks.base(EDGE, SITE, withHosts, "ab".repeat(32));
        assertFalse(base.containsKey("token"));
        assertFalse(base.containsKey("expiresAt"));
        assertEquals("https://est.p03.local:8443", base.get("ra"));
        assertEquals(Map.of("est.p03.local", "10.30.1.10"), base.get("hosts"));
    }

    @Test
    void packCarriesSiteEndpointsCaDigestAndOptionalHosts(@TempDir Path dir) throws Exception {
        X509Certificate ca = selfSignedCa(ec());
        Path caFile = dir.resolve("ca.crt");
        Files.writeString(caFile, pem(ca));
        String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(ca.getEncoded()));
        assertEquals(sha, EnrollPacks.caSha256(caFile));

        Path site = dir.resolve("site.yaml");
        Files.writeString(site, """
                apiVersion: iiot/v1
                kind: SiteConfig
                site: HHI-D01-P03
                edgeEndpoints:
                  registry: harbor.p03.local:5000
                  ra: https://est.p03.local:8443
                  hosts:
                    mqtt.p03.local: 10.30.1.10
                    est.p03.local: 10.30.1.11
                """);
        EnrollPacks.Endpoints ep = EnrollPacks.endpoints(site, "fallback:5000", "https://fallback:8443");
        Map<String, Object> pack = EnrollPacks.build(EDGE, SITE, ep, sha, "tok", 1798600000000L);
        assertEquals(List.of("v", "edgeNodeId", "groupId", "registry", "ra", "raCaSha256", "hosts", "token", "expiresAt"), new ArrayList<>(pack.keySet()));
        EnrollPack p = Json.MAPPER.readValue(Json.write(pack), EnrollPack.class);
        assertEquals(1, p.v());
        assertEquals("harbor.p03.local:5000", p.registry());
        assertEquals("https://est.p03.local:8443", p.ra());
        assertEquals("10.30.1.11", p.hosts().get("est.p03.local"));
        assertEquals(sha, p.raCaSha256());

        // edgeEndpoints가 없으면 콘솔 설정값, hosts 키는 넣지 않는다 (스키마: hosts는 객체이거나 없어야 한다)
        Files.writeString(site, "apiVersion: iiot/v1\nkind: SiteConfig\nsite: HHI-D01-P03\n");
        EnrollPacks.Endpoints def = EnrollPacks.endpoints(site, "harbor.p03.local:5000", "https://est.p03.local:8443/");
        Map<String, Object> p2 = EnrollPacks.build(EDGE, SITE, def, sha, "tok", 1L);
        assertFalse(p2.containsKey("hosts"));
        assertEquals("https://est.p03.local:8443", p2.get("ra"));
        assertThrows(IllegalStateException.class, () -> EnrollPacks.build(EDGE, SITE, new EnrollPacks.Endpoints("r", "http://plain", null), sha, "t", 1));
        assertThrows(IllegalStateException.class, () -> EnrollPacks.caSha256(dir.resolve("missing.crt")));
    }

    @Test
    void enrollStateShowsPendingExpiringUsed() {
        long now = 1_000_000_000L;
        assertEquals("PENDING", EdgeService.enrollState(null, null, now + 10 * 3_600_000L, now));
        assertEquals("EXPIRING", EdgeService.enrollState(null, null, now + 3_600_000L, now));
        assertEquals("USED", EdgeService.enrollState(now - 1, null, now + 3_600_000L, now));
        assertEquals("EXPIRED", EdgeService.enrollState(null, null, now - 1, now));
        assertEquals("REVOKED", EdgeService.enrollState(null, now - 1, now + 10, now));
    }

    // ---------------------------------------------------------------- 재발급·폐기 반영

    static ConsoleProperties props(Path caFile, Path siteFile) {
        return new ConsoleProperties(SITE, siteFile.toString(), null, 24, "x", "CHECK-EDGE-999", null, null,
                new ConsoleProperties.Est("https://est.p03.local:8443", null, "dev", null, caFile.toString()), null,
                new ConsoleProperties.Mqtt(null, "mqtts://mqtt.p03.local:8883", null, null, null),
                new ConsoleProperties.Registry("http://registry:5000", "harbor.p03.local:5000", null), null, null, null, List.of());
    }

    @Test
    void reissueRevokesValidCertsBansBrokerThenIssuesNewCode(@TempDir Path dir) throws Exception {
        Path caFile = dir.resolve("ca.crt");
        Files.writeString(caFile, pem(selfSignedCa(ec())));
        Db db = mock(Db.class);
        EmqxClient emqx = mock(EmqxClient.class);
        Map<String, Object> edgeRow = new HashMap<>(Map.of("edgeNodeId", EDGE, "groupId", SITE, "ring", "ring-25", "status", "ENROLLED"));
        when(db.row(startsWith("select * from edge"), any())).thenReturn(edgeRow);
        when(db.row(startsWith("select id from enroll_code"), any())).thenReturn(new HashMap<>(Map.of("id", 7L)));
        when(db.rows(startsWith("select serial from cert"), any())).thenReturn(List.of(new HashMap<>(Map.of("serial", "AA")), new HashMap<>(Map.of("serial", "BB"))));
        when(db.row(startsWith("select edge_node_id, not_after from cert"), any())).thenReturn(new HashMap<>(Map.of("edgeNodeId", EDGE, "notAfter", 5L)));
        when(db.update(startsWith("update cert set revoked_at"), any(), any(), any())).thenReturn(1);
        Revocation rev = new Revocation(db, emqx);
        EdgeService svc = new EdgeService(props(caFile, dir.resolve("none.yaml")), db, mock(BridgeClient.class), rev, mock(DriverService.class));

        EdgeService.Reissue r = svc.reissue(EDGE, "operator");
        assertEquals(List.of("AA", "BB"), r.revoked());
        assertEquals(EDGE, r.code().get("edgeNodeId"));
        assertTrue(((String) r.code().get("code")).matches("^[A-Z2-9]{4}-[A-Z2-9]{4}$"));
        assertEquals("est.p03.local", r.code().get("site"));
        assertEquals("sudo iiot-agent reenroll --site est.p03.local", r.code().get("reenrollCommand"));
        assertFalse(r.code().containsKey("token")); // 토큰은 엣지가 코드를 낼 때 C20 이 만든다

        InOrder o = inOrder(db, emqx);
        o.verify(db).update(startsWith("update cert set revoked_at"), any(), any(), eq("AA"));
        o.verify(db).update(startsWith("update cert set revoked_at"), any(), any(), eq("BB"));
        o.verify(emqx).post(eq("/banned"), argThat((Map<String, Object> m) -> "clientid".equals(m.get("as")) && ("edge-" + EDGE).equals(m.get("who"))));
        o.verify(emqx).post(eq("/banned"), argThat((Map<String, Object> m) -> "username".equals(m.get("as")) && EDGE.equals(m.get("who"))));
        o.verify(emqx).delete("/clients/{id}", "edge-" + EDGE);
        o.verify(db).update(startsWith("insert into enroll_code"), any(), any(), any(), any(), any(), any()); // 새 코드는 폐기 뒤
    }

    @Test
    void revokeEdgeAlsoInvalidatesUnusedEnrollTokens() {
        Db db = mock(Db.class);
        EmqxClient emqx = mock(EmqxClient.class);
        when(db.rows(startsWith("select serial from cert"), any())).thenReturn(List.of());
        when(db.update(startsWith("update enroll_token set revoked_at"), any(), any())).thenReturn(1);
        Map<String, Object> r = new Revocation(db, emqx).revokeEdge(EDGE, "test", "admin");
        assertEquals(1, r.get("tokensRevoked"));
        verify(db).update(startsWith("update enroll_token set revoked_at = ? where edge_node_id = ? and used_at is null"), any(), eq(EDGE));
    }

    @Test
    void deleteRevokesCertsBeforeRemovingRegistration(@TempDir Path dir) {
        Db db = mock(Db.class);
        EmqxClient emqx = mock(EmqxClient.class);
        when(db.row(startsWith("select * from edge"), any())).thenReturn(new HashMap<>(Map.of("edgeNodeId", EDGE)));
        when(db.rows(startsWith("select serial from cert"), any())).thenReturn(List.of(new HashMap<>(Map.of("serial", "CC"))));
        when(db.row(startsWith("select edge_node_id, not_after from cert"), any())).thenReturn(new HashMap<>(Map.of("edgeNodeId", EDGE, "notAfter", 5L)));
        when(db.update(startsWith("update cert set revoked_at"), any(), any(), any())).thenReturn(1);
        EdgeService svc = new EdgeService(props(dir.resolve("ca"), dir.resolve("s")), db, mock(BridgeClient.class), new Revocation(db, emqx), mock(DriverService.class));
        Map<String, Object> r = svc.delete(EDGE, "admin");
        assertEquals(List.of("CC"), r.get("revoked"));
        InOrder o = inOrder(db);
        o.verify(db).update(startsWith("update cert set revoked_at"), any(), any(), eq("CC"));
        o.verify(db).update(startsWith("insert into edge_ban"), any(), any(), any(), any());
        o.verify(db).update("delete from edge where edge_node_id = ?", EDGE);
    }

    @Test
    void unbanRemovesBothEntriesAndTheMarker() {
        Db db = mock(Db.class);
        EmqxClient emqx = mock(EmqxClient.class);
        assertTrue(new Revocation(db, emqx).unban(EDGE));
        verify(emqx).delete("/banned/{as}/{who}", "clientid", "edge-" + EDGE);
        verify(emqx).delete("/banned/{as}/{who}", "username", EDGE);
        verify(db).update("delete from edge_ban where edge_node_id = ?", EDGE);
    }

    /** 점검 A-03: 접속 금지는 토큰 등록(enroll)으로 발급된 인증서가 있을 때만 풀린다. 갱신(reenroll) 발급은 조건이 아니다. */
    @Test
    void sweepLiftsBanOnlyForTokenEnrollIssuedCertificates() {
        assertTrue(Revocation.SWEEP_SQL.contains("ev.action = 'enroll'"));
        assertTrue(Revocation.SWEEP_SQL.contains("c.issued_via = 'enroll'"));
        assertFalse(Revocation.SWEEP_SQL.contains("reenroll"));
        Db db = mock(Db.class);
        EmqxClient emqx = mock(EmqxClient.class);
        Revocation rev = new Revocation(db, emqx);
        // 조건에 맞는 행이 없으면(갱신 발급만 있었던 경우 포함) 아무것도 풀지 않는다
        when(db.rows(Revocation.SWEEP_SQL)).thenReturn(List.of());
        rev.sweep();
        verifyNoInteractions(emqx);
        verify(db, never()).update(startsWith("delete from edge_ban"), any());
        // 토큰 등록 발급이 확인된 엣지만 푼다
        when(db.rows(Revocation.SWEEP_SQL)).thenReturn(List.of(new HashMap<>(Map.of("edgeNodeId", EDGE))));
        rev.sweep();
        verify(emqx).delete("/banned/{as}/{who}", "username", EDGE);
        verify(db).update("delete from edge_ban where edge_node_id = ?", EDGE);
    }

    // ---------------------------------------------------------------- 드라이버 카탈로그 (가짜 미러)

    /** OciPublisher.Transport(쓰기) + DriverCatalog.Reader(읽기)를 겸하는 메모리 레지스트리. */
    static class FakeMirror implements OciPublisher.Transport, DriverCatalog.Reader {
        final Map<String, byte[]> blobs = new HashMap<>();
        final Map<String, byte[]> manifests = new LinkedHashMap<>();

        public void putBlob(String repo, String digest, byte[] content) { blobs.put(repo + "@" + digest, content); }
        public void putManifest(String repo, String ref, String type, byte[] m) {
            manifests.put(repo + ":" + ref, m);
            manifests.put(repo + ":" + OciPublisher.digest(m), m);
        }
        public List<String> catalog() {
            return manifests.keySet().stream().map(k -> k.substring(0, k.indexOf(':'))).distinct().sorted().toList();
        }
        public List<String> tags(String repo) {
            return manifests.keySet().stream().filter(k -> k.startsWith(repo + ":") && !k.substring(repo.length() + 1).startsWith("sha256:"))
                    .map(k -> k.substring(repo.length() + 1)).toList();
        }
        public byte[] manifest(String repo, String ref) { return manifests.get(repo + ":" + ref); }
        public byte[] blob(String repo, String digest) { return blobs.get(repo + "@" + digest); }

        /** bundlectl push-driver와 같은 모양으로 올린다. 다이제스트를 돌려준다. */
        String pushDriver(String name, String version, String driverYaml, String fileName) throws Exception {
            return push(BundleSpec.driverRepo(name), version, fileName, driverYaml, SCHEMA, BundleSpec.DRIVER_ARTIFACT_TYPE, BundleSpec.DRIVER_LAYER_MEDIA_TYPE);
        }

        /** bundlectl push-cmdlink와 같은 모양 (INTERFACES-v2.3 §3). */
        String pushCmdLink(String name, String version, String cmdlinkYaml, String schema) throws Exception {
            return push(BundleSpec.cmdlinkRepo(name), version, BundleSpec.CMDLINK_FILE, cmdlinkYaml, schema, BundleSpec.CMDLINK_ARTIFACT_TYPE, BundleSpec.CMDLINK_LAYER_MEDIA_TYPE);
        }

        /** 저장소·파일·미디어 타입을 마음대로 섞어 올린다 (종류 불일치 시험용). schema가 null이면 schema/connector.schema.json을 넣지 않는다. */
        String push(String repo, String version, String fileName, String manifestYaml, String schema, String artifactType, String layerType) throws Exception {
            Map<String, byte[]> files = new LinkedHashMap<>();
            files.put(fileName, manifestYaml.getBytes(StandardCharsets.UTF_8));
            files.put("lib/pack.jar", new byte[]{1, 2, 3});
            if (schema != null) files.put(BundleSpec.CONNECTOR_SCHEMA_FILE, schema.getBytes(StandardCharsets.UTF_8));
            byte[] tgz = DriverCatalog.tarGz(files);
            byte[] empty = "{}".getBytes(StandardCharsets.UTF_8);
            putBlob(repo, OciPublisher.digest(empty), empty);
            putBlob(repo, OciPublisher.digest(tgz), tgz);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("schemaVersion", 2);
            m.put("mediaType", OciPublisher.MANIFEST_TYPE);
            m.put("artifactType", artifactType);
            m.put("config", Map.of("mediaType", OciPublisher.EMPTY_TYPE, "digest", OciPublisher.digest(empty), "size", empty.length));
            m.put("layers", List.of(Map.of("mediaType", layerType, "digest", OciPublisher.digest(tgz), "size", tgz.length)));
            byte[] mb = Json.write(m);
            putManifest(repo, version, OciPublisher.MANIFEST_TYPE, mb);
            return OciPublisher.digest(mb);
        }
    }

    /** 시험용 수집 드라이버 스키마 (프로파일 v1): endpoint host:port, params.unitId 1–247, 태그 addr 필수. */
    static final String SCHEMA = """
            { "type": "object", "required": ["endpoint", "tags"],
              "properties": {
                "endpoint": { "type": "string", "pattern": "^[^:/]+:[0-9]+$", "description": "host:port" },
                "params": { "type": "object", "additionalProperties": false,
                            "properties": { "unitId": { "type": "integer", "minimum": 1, "maximum": 247 },
                                            "mode": { "enum": ["fast", "safe"] } } },
                "tags": { "type": "array", "minItems": 1,
                          "items": { "type": "object", "required": ["addr"],
                                     "properties": { "addr": { "type": "string", "pattern": "^%[A-Z]+[0-9]+$" } } } } } }
            """;

    static String driverYaml(String name, String version) {
        return """
                apiVersion: iiot/v2
                kind: EdgeDriver
                name: %s
                version: %s
                spiVersion: "2"
                minHostVer: 3.0.0
                maker: 시험 벤더
                mode: poll
                egress:
                  - { proto: tcp, port: 2004 }
                resources: { cpus: "0.5", memory: 512m }
                native: false
                review: { id: DRV-2027-0012, reviewers: 1 }
                """.formatted(name, version);
    }

    static String cmdlinkYaml(String name, String version, int reviewers) {
        return """
                apiVersion: iiot/v2
                kind: EdgeCommandLink
                name: %s
                version: %s
                spiVersion: "1"
                minCmdVer: 3.0.0
                maker: 시험 벤더
                egress:
                  - { proto: tcp, port: 2004 }
                native: false
                review: { id: LNK-2027-0003, reviewers: %d }
                """.formatted(name, version, reviewers);
    }

    @Test
    void catalogReadsMirrorVerifiesDriverKeyAndRejectsBundleKey() throws Exception {
        KeyPair driverKey = ec();
        KeyPair cosignKey = ec();
        FakeMirror mirror = new FakeMirror();
        OciPublisher signer = new OciPublisher(mirror, "harbor.p03.local:5000");
        // xgt 1.0.0: 드라이버 키로 서명, ring-25가 가리킴 / 1.1.0: 번들 키로 서명 (S3-20과 같은 규칙: 서명 없음)
        String d100 = mirror.pushDriver("xgt", "1.0.0", driverYaml("xgt", "1.0.0"), "./driver.yaml");
        signer.sign(BundleSpec.driverRepo("xgt"), d100, driverKey.getPrivate());
        mirror.putManifest(BundleSpec.driverRepo("xgt"), "ring-25", OciPublisher.MANIFEST_TYPE, mirror.manifest(BundleSpec.driverRepo("xgt"), "1.0.0"));
        String d110 = mirror.pushDriver("xgt", "1.1.0", driverYaml("xgt", "1.1.0"), "driver.yaml");
        signer.sign(BundleSpec.driverRepo("xgt"), d110, cosignKey.getPrivate());
        // cimon 1.0.0: 서명 없음 / s7 1.0.0: 서명은 맞지만 native: true
        mirror.pushDriver("cimon", "1.0.0", driverYaml("cimon", "1.0.0"), "driver.yaml");
        String s7 = mirror.pushDriver("s7", "1.0.0", driverYaml("s7", "1.0.0").replace("native: false", "native: true"), "driver.yaml");
        signer.sign(BundleSpec.driverRepo("s7"), s7, driverKey.getPrivate());
        // 드라이버가 아닌 저장소는 무시
        new OciPublisher(mirror, "harbor.p03.local:5000").publishConfig(EDGE, "x: 1".getBytes(), cosignKey.getPrivate());

        List<DriverCatalog.Driver> list = new DriverCatalog(mirror, Map.of("driver-sign-2027", driverKey.getPublic())).scan();
        assertEquals(List.of("cimon", "s7", "xgt"), list.stream().map(DriverCatalog.Driver::name).toList());
        DriverCatalog.Driver xgt = list.get(2);
        assertEquals(List.of("1.1.0", "1.0.0"), xgt.versions().stream().map(DriverCatalog.Version::version).toList());
        DriverCatalog.Version v110 = xgt.versions().get(0), v100 = xgt.versions().get(1);
        assertTrue(v100.signed());
        assertEquals("driver-sign-2027", v100.signedBy());
        assertEquals(List.of("ring-25"), v100.rings());
        assertFalse(v110.signed(), "번들 키로 서명한 팩은 서명 없음");
        assertTrue(v110.errors().isEmpty());
        assertEquals("1.0.0", xgt.latestUsable().version());
        assertEquals(Map.of("ring-25", "1.0.0"), xgt.rings());
        assertEquals("시험 벤더", v100.manifest().maker());

        assertFalse(list.get(0).versions().get(0).signed());
        assertNull(list.get(0).latestUsable());
        DriverCatalog.Version s7v = list.get(1).versions().get(0);
        assertTrue(s7v.signed());
        assertTrue(s7v.errors().stream().anyMatch(e -> e.contains("native")), s7v.errors().toString());
        assertFalse(s7v.usable());

        Map<String, DriverManifest> cat = DriverCatalog.manifests(list);
        assertEquals(List.of("xgt"), new ArrayList<>(cat.keySet()));
    }

    @Test
    void tarReaderFindsDriverYamlWithOrWithoutDotSlash() throws Exception {
        byte[] t1 = DriverCatalog.tarGz(Map.of("./driver.yaml", "a".getBytes()));
        byte[] t2 = DriverCatalog.tarGz(Map.of("lib/x.jar", new byte[700], "driver.yaml", "b".getBytes()));
        assertEquals("a", new String(DriverCatalog.tarEntry(t1, "driver.yaml")));
        assertEquals("b", new String(DriverCatalog.tarEntry(t2, "driver.yaml")));
        assertNull(DriverCatalog.tarEntry(DriverCatalog.tarGz(Map.of("sub/driver.yaml", "c".getBytes())), "driver.yaml"));
    }

    // ---------------------------------------------------------------- S4-25 (계약 2.0)

    static String config(String drivers, String device) {
        return """
                apiVersion: iiot/v2
                kind: EdgeConfig
                edgeNodeId: WELD-EDGE-012
                groupId: HHI-D01-P03
                ring: ring-25
                brokerUrl: mqtts://mqtt.p03.local:8883
                profiles: [core]
                %s
                devices:
                  - deviceId: PLC-07
                    connector: %s
                    endpoint: 10.20.3.17:2004
                    scanIntervalMs: 1000
                    tags:
                      - { tag: weld/current, addr: "%%DW100", type: Float, engUnit: A }
                """.formatted(drivers, device);
    }

    @Test
    void s425PublishCheckUsesPackCatalog() throws Exception {
        KeyPair driverKey = ec();
        FakeMirror mirror = new FakeMirror();
        OciPublisher signer = new OciPublisher(mirror, "harbor.p03.local:5000");
        String d = mirror.pushDriver("xgt", "1.0.0", driverYaml("xgt", "1.0.0"), "driver.yaml");
        signer.sign(BundleSpec.driverRepo("xgt"), d, driverKey.getPrivate());
        mirror.putManifest(BundleSpec.driverRepo("xgt"), "ring-25", OciPublisher.MANIFEST_TYPE, mirror.manifest(BundleSpec.driverRepo("xgt"), "1.0.0"));
        DriverService.Snapshot snap = DriverService.scan(mirror, Map.of("driver-sign-2027", driverKey.getPublic()));
        // 통과: 카탈로그에 있는 드라이버 (ring-25 태그로 풀림)
        String okYaml = config("drivers: [{ name: xgt }]", "xgt");
        EdgeConfigs.Validation ok = EdgeConfigs.validate(okYaml, EDGE, SITE, DriverService.resolve(snap, okYaml, null));
        assertTrue(ok.valid(), ok.errors().toString());
        // S4-25: drivers에 없는 connector
        String noDriver = config("drivers: [{ name: xgt }]", "cimon");
        EdgeConfigs.Validation v1 = EdgeConfigs.validate(noDriver, EDGE, SITE, DriverService.resolve(snap, noDriver, null));
        assertTrue(v1.errors().stream().anyMatch(e -> e.contains("not in drivers")), v1.errors().toString());
        // 미러에 없는 드라이버
        String notInMirror = config("drivers: [{ name: cimon }]", "cimon");
        EdgeConfigs.Validation v2 = EdgeConfigs.validate(notInMirror, EDGE, SITE, DriverService.resolve(snap, notInMirror, null));
        assertTrue(v2.errors().stream().anyMatch(e -> e.contains("drivers[cimon]: not in catalog")), v2.errors().toString());
        assertTrue(v2.errors().stream().anyMatch(e -> e.contains("미러에 팩이 없습니다")), v2.errors().toString());
        // 계약 2.0: allowWrite는 필드 자체가 없다 (S0-22)
        String write = config("drivers: [{ name: xgt, allowWrite: true }]", "xgt");
        EdgeConfigs.Validation v3 = EdgeConfigs.validate(write, EDGE, SITE, DriverService.resolve(snap, write, null));
        assertTrue(v3.errors().stream().anyMatch(e -> e.contains("field allowWrite is not allowed in iiot/v2")), v3.errors().toString());
        // 미러에 없는 버전 고정
        String pinned = config("drivers: [{ name: xgt, version: 2.0.0 }]", "xgt");
        EdgeConfigs.Validation v4 = EdgeConfigs.validate(pinned, EDGE, SITE, DriverService.resolve(snap, pinned, null));
        assertTrue(v4.errors().stream().anyMatch(e -> e.contains("버전 2.0.0이 미러에 없습니다")), v4.errors().toString());
        // ring 태그가 없는 ring의 엣지
        String ring5 = okYaml.replace("ring-25", "ring-5");
        EdgeConfigs.Validation v5 = EdgeConfigs.validate(ring5, EDGE, SITE, DriverService.resolve(snap, ring5, null));
        assertTrue(v5.errors().stream().anyMatch(e -> e.contains("ring-5 태그가 없습니다")), v5.errors().toString());
        // 카탈로그 없이(미러 불통) 검증하면 팩 쪽 검사는 건너뛴다. connector 규칙은 그대로
        assertTrue(EdgeConfigs.validate(notInMirror, EDGE, SITE).valid());
        assertFalse(EdgeConfigs.validate(noDriver, EDGE, SITE).valid());
    }
}
