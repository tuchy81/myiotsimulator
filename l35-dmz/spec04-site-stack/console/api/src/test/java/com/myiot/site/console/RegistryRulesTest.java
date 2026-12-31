package com.myiot.site.console;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.myiot.contracts.Json;
import com.myiot.contracts.payload.ConnectionPackage;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.spec.ECGenParameterSpec;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** 간이 레지스트리 규칙: 토큰 수명 주기, 엣지 설정 검증·CSV, 게시 형식(CONVENTIONS §8), ACL 생성, 접속 패키지 검증. */
class RegistryRulesTest {
    static final String SITE = "HHI-D01-P03";
    static final String EDGE = "WELD-EDGE-012";

    static class FakeRegistry implements OciPublisher.Transport {
        final Map<String, byte[]> blobs = new HashMap<>();
        final Map<String, byte[]> manifests = new LinkedHashMap<>();
        final Map<String, String> types = new HashMap<>();
        public void putBlob(String repo, String digest, byte[] content) {
            assertEquals(digest, OciPublisher.digest(content));
            blobs.put(repo + "@" + digest, content);
        }
        public void putManifest(String repo, String reference, String mediaType, byte[] manifest) {
            manifests.put(repo + ":" + reference, manifest);
            types.put(repo + ":" + reference, mediaType);
        }
    }

    @Test
    void tokenIsRandomHashedAndStatusFollowsLifecycle() {
        String a = Tokens.newToken();
        String b = Tokens.newToken();
        assertNotEquals(a, b);
        assertTrue(a.length() >= 43);
        assertEquals(64, Tokens.hash(a).length());
        assertNotEquals(a, Tokens.hash(a));
        assertEquals(Tokens.hash(a), Tokens.hash(a));
        long now = 1_000_000;
        assertEquals("ACTIVE", Tokens.status(null, null, now + 1, now));
        assertEquals("EXPIRED", Tokens.status(null, null, now, now));       // 24시간 경과
        assertEquals("USED", Tokens.status(now - 5, null, now + 1, now));   // 1회용
        assertEquals("REVOKED", Tokens.status(null, now - 1, now + 1, now));
        assertEquals("REVOKED", Tokens.status(now - 5, now - 1, now + 1, now));
    }

    @Test
    void edgeIdFormat() {
        assertTrue(EdgeService.EDGE_ID.matcher("WELD-EDGE-012").matches());
        assertTrue(EdgeService.EDGE_ID.matcher("PAINT-2-EDGE-001").matches());
        assertFalse(EdgeService.EDGE_ID.matcher("WELD-EDGE-12").matches());
        assertFalse(EdgeService.EDGE_ID.matcher("weld-EDGE-012").matches());
        assertFalse(EdgeService.EDGE_ID.matcher("EXT-LORA-01").matches());
    }

    @Test
    void templateIsValidAndValidationCatchesWrongEdgeSiteAndDuplicates() {
        String yaml = EdgeConfigs.template(EDGE, SITE, "ring-25", "mqtts://mqtt.p03.local:8883");
        assertEquals(List.of(), EdgeConfigs.validate(yaml, EDGE, SITE).errors());
        assertFalse(EdgeConfigs.validate(yaml, "WELD-EDGE-013", SITE).valid());
        assertFalse(EdgeConfigs.validate(yaml, EDGE, "HHI-D01-P99").valid());
        assertFalse(EdgeConfigs.validate("not: [yaml", EDGE, SITE).valid());
        String dup = yaml + "      - { tag: weld/current, addr: 'ns=3;s=x', type: Float, engUnit: A }\n";
        assertTrue(EdgeConfigs.validate(dup, EDGE, SITE).errors().stream().anyMatch(e -> e.contains("duplicate tag")));
        String badDevice = yaml.replace("PLC-01", "plc_01");
        assertFalse(EdgeConfigs.validate(badDevice, EDGE, SITE).valid());
        // 계약 2.0: 1.x 필드는 필드별 사유로 거부 (S0-22)
        EdgeConfigs.Validation old = EdgeConfigs.validate(yaml.replace("addr:", "nodeId:"), EDGE, SITE);
        assertTrue(old.errors().stream().anyMatch(e -> e.contains("field nodeId is not allowed in iiot/v2; use addr")), old.errors().toString());
        assertEquals("devices[PLC-01]", old.issues().get(0).scope());
        assertEquals("tags[weld/current].nodeId", old.issues().get(0).path());
    }

    @Test
    void csvRowsMergeIntoDevices() throws Exception {
        String yaml = EdgeConfigs.template(EDGE, SITE, "ring-25", "mqtts://mqtt.p03.local:8883");
        String csv = EdgeConfigs.CSV_HEADER + "\n"
                + "PLC-01,opcua,,,weld/voltage,\"ns=3;s=\"\"DB10\"\".\"\"Weld\"\".\"\"Voltage\"\"\",Float,V\n"
                + "PLC-01,opcua,,,weld/current,ns=3;s=changed,Float,A\n"
                + "PLC-02,opcua,opc.tcp://10.20.3.14:4840,500,press/force,ns=3;s=F,Double,kN\n";
        String merged = EdgeConfigs.importCsv(yaml, csv);
        assertEquals(List.of(), EdgeConfigs.validate(merged, EDGE, SITE).errors());
        JsonNode devices = com.myiot.contracts.Yaml.MAPPER.readTree(merged).get("devices");
        assertEquals(2, devices.size());
        assertEquals(2, devices.get(0).get("tags").size());
        assertEquals("ns=3;s=changed", devices.get(0).get("tags").get(0).get("addr").asText());
        assertEquals("ns=3;s=\"DB10\".\"Weld\".\"Voltage\"", devices.get(0).get("tags").get(1).get("addr").asText());
        assertEquals(500, devices.get(1).get("scanIntervalMs").asInt());
        assertThrows(IllegalArgumentException.class, () -> EdgeConfigs.importCsv(yaml, EdgeConfigs.CSV_HEADER + "\n,opcua,,,x,,Float,\n"));
        // 1.x 열은 받지 않는다, params.{키}·tagParams.{키}는 params로, 새 connector는 drivers에 더한다
        assertThrows(IllegalArgumentException.class, () -> EdgeConfigs.importCsv(yaml, "deviceId,tag,nodeId\nPLC-01,a/b,x\n"));
        String mb = EdgeConfigs.importCsv(yaml, "deviceId,connector,endpoint,tag,addr,type,params.unitId,tagParams.words\nPLC-09,modbus,10.0.0.9:502,press/count,40001,Int32,3,2\n");
        JsonNode root = com.myiot.contracts.Yaml.MAPPER.readTree(mb);
        assertEquals("modbus", root.get("drivers").get(1).get("name").asText());
        JsonNode d9 = root.get("devices").get(1);
        assertEquals(3, d9.get("params").get("unitId").asInt());
        assertEquals(2, d9.get("tags").get(0).get("params").get("words").asInt());
        assertEquals(List.of(), EdgeConfigs.validate(mb, EDGE, SITE).errors());
    }

    @Test
    void publishProducesArtifactAndCosignCompatibleSignature() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair kp = g.generateKeyPair();
        FakeRegistry reg = new FakeRegistry();
        byte[] yaml = EdgeConfigs.template(EDGE, SITE, "ring-25", "mqtts://mqtt.p03.local:8883").getBytes(StandardCharsets.UTF_8);
        OciPublisher.Result r = new OciPublisher(reg, "harbor.p03.local:5000").publishConfig(EDGE, yaml, kp.getPrivate());

        // 저장소 이름은 소문자 (OCI 규칙), 태그 current
        assertEquals("iiot/edge-config/weld-edge-012", r.repo());
        assertEquals("harbor.p03.local:5000/iiot/edge-config/weld-edge-012:current", r.reference());
        byte[] manifest = reg.manifests.get(r.repo() + ":current");
        assertEquals(r.digest(), OciPublisher.digest(manifest));
        assertEquals("application/vnd.oci.image.manifest.v1+json", reg.types.get(r.repo() + ":current"));
        JsonNode m = Json.MAPPER.readTree(manifest);
        assertEquals(2, m.get("schemaVersion").asInt());
        assertEquals("application/vnd.oci.image.manifest.v1+json", m.get("mediaType").asText());
        assertEquals("application/vnd.iiot.edge.config.v1", m.get("artifactType").asText());
        assertEquals("application/vnd.oci.empty.v1+json", m.get("config").get("mediaType").asText());
        assertEquals("sha256:44136fa355b3678a1146ad16f7e8649e94fb4fc21fe77e8310c060f61caaff8a", m.get("config").get("digest").asText());
        assertEquals(2, m.get("config").get("size").asInt());
        assertEquals(1, m.get("layers").size());
        JsonNode layer = m.get("layers").get(0);
        assertEquals("application/vnd.iiot.edge.config.layer.v1+yaml", layer.get("mediaType").asText());
        assertEquals("edge-config.yaml", layer.get("annotations").get("org.opencontainers.image.title").asText());
        assertEquals(yaml.length, layer.get("size").asInt());
        assertArrayEquals(yaml, reg.blobs.get(r.repo() + "@" + layer.get("digest").asText()));

        // 서명: 태그 sha256-<hex>.sig, simple signing payload, annotation의 base64 DER ECDSA 서명
        assertEquals("sha256-" + r.digest().substring(7) + ".sig", r.signatureTag());
        byte[] sigManifest = reg.manifests.get(r.repo() + ":" + r.signatureTag());
        JsonNode s = Json.MAPPER.readTree(sigManifest);
        assertEquals("application/vnd.oci.image.config.v1+json", s.get("config").get("mediaType").asText());
        JsonNode sl = s.get("layers").get(0);
        assertEquals("application/vnd.dev.cosign.simplesigning.v1+json", sl.get("mediaType").asText());
        byte[] payload = reg.blobs.get(r.repo() + "@" + sl.get("digest").asText());
        assertEquals("{\"critical\":{\"identity\":{\"docker-reference\":\"harbor.p03.local:5000/iiot/edge-config/weld-edge-012\"},\"image\":{\"docker-manifest-digest\":\""
                + r.digest() + "\"},\"type\":\"cosign container image signature\"},\"optional\":null}", new String(payload, StandardCharsets.UTF_8));
        assertTrue(sl.get("annotations").has("dev.cosignproject.cosign/signature"));
        assertTrue(OciPublisher.verify(sigManifest, d -> reg.blobs.get(r.repo() + "@" + d), r.digest(), kp.getPublic()));
        // 다른 키, 다른 다이제스트로는 검증되지 않는다
        assertFalse(OciPublisher.verify(sigManifest, d -> reg.blobs.get(r.repo() + "@" + d), r.digest(), g.generateKeyPair().getPublic()));
        assertFalse(OciPublisher.verify(sigManifest, d -> reg.blobs.get(r.repo() + "@" + d), "sha256:" + "0".repeat(64), kp.getPublic()));
    }

    @Test
    void aclIsRenderedFromSiteValuesWithVirtualEdgeRules() {
        String tmpl = "{deny, all, all, [\"spBv1.0/+/DCMD/#\"]}.\n{allow, {username, \"bridge-{{site}}\"}, publish, [\"spBv1.0/STATE/bridge-{{site}}\"]}.\n"
                + SiteConfig.EXT_MARKER + "\nrate {{broker.edgeMessagesRate|2000/s}} q {{broker.bridgeQueueLen}}\n{deny, all}.\n";
        Map<String, String> v = Map.of("site", SITE, "broker.bridgeQueueLen", "200000");
        String acl = SiteConfig.renderAcl(tmpl, v, List.of("EXT-LORA01-01"));
        assertTrue(acl.contains("bridge-HHI-D01-P03"));
        assertTrue(acl.contains("\"spBv1.0/HHI-D01-P03/+/EXT-LORA01-01/#\""));
        assertTrue(acl.contains("\"spBv1.0/HHI-D01-P03/NCMD/EXT-LORA01-01\""));
        assertTrue(acl.contains("rate 2000/s q 200000"));
        assertFalse(acl.contains("{{"));
        assertFalse(SiteConfig.renderAcl(tmpl, v, List.of()).contains("EXT-"));
        assertThrows(IllegalStateException.class, () -> SiteConfig.render("{{missing.key}}", v));
    }

    @Test
    void connectionPackageValidation() {
        var ok = new ConnectionPackage(SITE, "kafka-d01.hhi.local:9093", "bridge-" + SITE, "mtls", ConnectionPackage.bridgeTopics(SITE),
                "-----BEGIN CERTIFICATE-----\nx\n-----END CERTIFICATE-----", com.myiot.contracts.ContractVersion.CURRENT);
        assertEquals(List.of(), WizardService.validatePackage(ok, SITE));
        var other = new ConnectionPackage("HHI-D01-P99", "k:9093", "bridge-HHI-D01-P99", "mtls", ConnectionPackage.bridgeTopics("HHI-D01-P99"), "x", "1.0");
        assertFalse(WizardService.validatePackage(other, SITE).isEmpty());
        assertEquals("FAIL", Check.overall(List.of(Check.pass("a", ""), Check.warn("b", ""), Check.fail("c", ""))));
        assertEquals("WARN", Check.overall(List.of(Check.pass("a", ""), Check.warn("b", ""))));
    }
}
