package com.myiot.contracts;

import static org.junit.jupiter.api.Assertions.*;

import com.myiot.contracts.bundle.BundlePolicy;
import com.myiot.contracts.driver.DriverManifest;
import com.myiot.contracts.driver.DriverManifestValidator;
import com.myiot.contracts.edgeconfig.EdgeConfig;
import com.myiot.contracts.edgeconfig.EdgeConfigValidator;
import com.myiot.contracts.payload.*;
import com.myiot.contracts.std.StdRecord;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** 계약 1.1 추가분 (B02, B03, B05, B14). */
class ContractV11Test {

    static final String DRIVER_YAML = """
            apiVersion: iiot/v1
            kind: EdgeDriver
            name: xgt
            version: 1.0.0
            spiVersion: "1"
            minHostVer: 2.0.0
            maker: 벤더
            mode: poll
            capabilities: [read]
            egress:
              - { proto: tcp, port: 2004 }
            resources: { cpus: "0.5", memory: 512m }
            native: false
            review: { id: DRV-2027-0012, level: read }
            """;

    static final String CONFIG = """
            apiVersion: iiot/v1
            kind: EdgeConfig
            edgeNodeId: WELD-EDGE-012
            groupId: HHI-D01-P03
            ring: ring-25
            brokerUrl: mqtts://mqtt.p03.local:8883
            profiles: [core, cmd, conn-opcua]
            drivers:
              - name: xgt
                version: 1.0.0
                allowWrite: false
            devices:
              - deviceId: PLC-03
                connector: opcua
                endpoint: opc.tcp://10.0.0.1:4840
                tags:
                  - { tag: weld/current, nodeId: "ns=2;s=x", type: Float, engUnit: A }
              - deviceId: PLC-07
                connector: xgt
                endpoint: 10.20.3.17:2004
                tags:
                  - { tag: weld/current, addr: "%DW100", type: Float, engUnit: A }
            """;

    @Test
    void topicsV11() {
        assertEquals("iiot/v1/HHI-D01-P03/WELD-EDGE-012/data/ack", Topics.Iiot.dataAck("HHI-D01-P03", "WELD-EDGE-012"));
        assertEquals(MsgType.DATA_ACK, Topics.Iiot.parse("iiot/v1/HHI-D01-P03/WELD-EDGE-012/data/ack").orElseThrow().type());
        assertEquals("local/v1/cmd/result/PLC-07", Topics.Local.cmdResult("PLC-07"));
        assertEquals("cmd/result", Topics.Local.parse("local/v1/cmd/result/PLC-07").orElseThrow().kind());
        assertEquals("iiot.bridge.leader.HHI-D01-P03", KafkaTopics.bridgeLeader("HHI-D01-P03"));
        assertEquals("HHI-D01-P03", KafkaTopics.siteOf("iiot.bridge.leader.HHI-D01-P03"));
        assertTrue(ContractVersion.isSupported("1.0"));
        assertEquals("1.1", ContractVersion.CURRENT);
    }

    @Test
    void jidRanges() {
        List<long[]> r = JidRanges.parse("1001-1050,1063");
        assertEquals(2, r.size());
        assertEquals(51, JidRanges.count(r));
        assertEquals("1001-1050,1063", JidRanges.format(r));
        assertEquals("1-3,7", JidRanges.format(JidRanges.compress(List.of(3L, 1L, 2L, 7L))));
        assertEquals("1-10", JidRanges.format(JidRanges.merge(List.of(new long[] {5, 10}, new long[] {1, 4}))));
        DataAck a = new DataAck(1, "WELD-EDGE-012", List.of(new long[] {1001, 1850}), 1L, new DataAck.Backfill(true, 256));
        DataAck b = Json.read(Json.write(a), DataAck.class);
        assertEquals(1850, b.ranges().get(0)[1]);
    }

    @Test
    void driverManifest() {
        DriverManifest m = DriverManifestValidator.parse(DRIVER_YAML);
        assertFalse(m.nativeLibs());
        assertEquals(List.of(), DriverManifestValidator.validate(m, "xgt", "2.0.0"));
        assertFalse(DriverManifestValidator.validate(m, "xgt", "1.9.0").isEmpty());
        assertFalse(DriverManifestValidator.validate(m, "s7", null).isEmpty());
        DriverManifest big = DriverManifestValidator.parse(DRIVER_YAML.replace("memory: 512m", "memory: 2g").replace("native: false", "native: true"));
        List<String> e = DriverManifestValidator.validate(big, "xgt", null);
        assertTrue(e.stream().anyMatch(x -> x.contains("memory")));
        assertTrue(e.stream().anyMatch(x -> x.contains("native")));
        DriverManifest w = DriverManifestValidator.parse(DRIVER_YAML.replace("[read]", "[read, write]"));
        assertTrue(DriverManifestValidator.validate(w, "xgt", null).stream().anyMatch(x -> x.contains("review.level")));
        assertEquals(1024L * 1024 * 1024, DriverManifestValidator.memoryBytes("1g"));
    }

    @Test
    void edgeConfigDrivers() {
        EdgeConfig c = EdgeConfigValidator.parse(CONFIG);
        assertEquals(List.of(), EdgeConfigValidator.validate(c, "WELD-EDGE-012"));
        assertEquals(java.util.Set.of("xgt", "opcua"), c.effectiveDrivers());
        assertEquals("%DW100", c.devices().get(1).tags().get(0).addr());
        // S4-25: drivers에 없는 connector
        EdgeConfig bad = EdgeConfigValidator.parse(CONFIG.replace("connector: xgt", "connector: s7"));
        assertTrue(EdgeConfigValidator.validate(bad, null).stream().anyMatch(x -> x.contains("not in drivers")));
        // 카탈로그 검사: 없는 드라이버, 읽기 전용 드라이버에 allowWrite
        Map<String, DriverManifest> cat = Map.of("xgt", DriverManifestValidator.parse(DRIVER_YAML));
        assertEquals(List.of(), EdgeConfigValidator.validate(c, null, cat));
        EdgeConfig w = EdgeConfigValidator.parse(CONFIG.replace("allowWrite: false", "allowWrite: true"));
        assertTrue(EdgeConfigValidator.validate(w, null, cat).stream().anyMatch(x -> x.contains("allowWrite requires")));
        assertTrue(EdgeConfigValidator.validate(c, null, Map.of()).stream().anyMatch(x -> x.contains("not in driver catalog")));
    }

    @Test
    void r12DriverService() {
        String d64 = "0".repeat(64);
        String compose = """
                services:
                  collector-xgt:
                    image: ${IIOT_REGISTRY}/iiot/collector-host@sha256:%s
                    environment: { COLLECTOR_DRIVER: xgt }
                    volumes:
                      - /opt/iiot/drivers/xgt/abc:/opt/iiot/driver:ro
                      - /opt/iiot/current/render/connectors:/opt/iiot/current/render/connectors:ro
                    networks: [edge-internal, edge-ot-xgt]
                    read_only: true
                    restart: unless-stopped
                    healthcheck: { test: ["CMD", "true"] }
                    deploy: { resources: { limits: { cpus: "0.5", memory: 512M } } }
                """.formatted(d64);
        assertEquals(List.of(), BundlePolicy.check(compose));
        String bad = compose.replace("/opt/iiot/driver:ro", "/opt/iiot/driver").replace("read_only: true", "privileged: false")
                .replace("[edge-internal, edge-ot-xgt]", "[edge-internal, edge-uplink]");
        List<String> v = BundlePolicy.check(bad);
        assertTrue(v.stream().filter(x -> x.startsWith("R12")).count() >= 3, v.toString());
    }

    @Test
    void stdRecordProtoAndPayloads() throws Exception {
        StdRecord r = StdRecord.newBuilder().setAssetId("AST-000731").setMetricId("WELD_CURRENT").setTsMs(1L).setD(245.0)
                .setQuality("GOOD").build();
        assertEquals(245.0, StdRecord.parseFrom(r.toByteArray()).getD());
        EnrollPack p = new EnrollPack(1, "WELD-EDGE-012", "HHI-D01-P03", "harbor.p03.local", "https://est.p03.local:8443",
                "ab", Map.of(), "t", 1L);
        assertEquals("WELD-EDGE-012", Json.read(Json.write(p), EnrollPack.class).edgeNodeId());
        CmdWrite w = new CmdWrite("c/1", "c", "PLC-07", 41237, 1201, 245.0, "Float", 2000, 1L);
        assertEquals(41237, Json.read(Json.write(w), CmdWrite.class).cmdSeq());
    }
}
