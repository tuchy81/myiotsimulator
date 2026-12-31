package com.myiot.contracts;

import static org.junit.jupiter.api.Assertions.*;

import com.myiot.contracts.jws.CommandJws;
import com.myiot.contracts.jws.JwsException;
import com.myiot.contracts.payload.*;
import com.myiot.contracts.sparkplug.SparkplugCodec;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.List;
import java.util.Map;
import org.eclipse.tahu.protobuf.SparkplugBProto.DataType;
import org.eclipse.tahu.protobuf.SparkplugBProto.Payload;
import org.junit.jupiter.api.Test;

class ContractsTest {

    @Test
    void sparkplugTopicsRoundTrip() {
        String t = Topics.Sparkplug.device("HHI-D01-P03", MsgType.DDATA, "WELD-EDGE-012", "PLC-03");
        assertEquals("spBv1.0/HHI-D01-P03/DDATA/WELD-EDGE-012/PLC-03", t);
        var p = Topics.Sparkplug.parse(t).orElseThrow();
        assertEquals(MsgType.DDATA, p.type());
        assertEquals("PLC-03", p.deviceId());

        var n = Topics.Sparkplug.parse("spBv1.0/HHI-D01-P03/NBIRTH/WELD-EDGE-012").orElseThrow();
        assertNull(n.deviceId());
        var s = Topics.Sparkplug.parse("spBv1.0/STATE/bridge-HHI-D01-P03").orElseThrow();
        assertEquals("bridge-HHI-D01-P03", s.hostId());

        assertTrue(Topics.Sparkplug.parse("spBv1.0/HHI-D01-P03/NBIRTH/WELD-EDGE-012/X").isEmpty());
        assertTrue(Topics.Sparkplug.parse("spBv1.0/hhi/DDATA/E/D").isEmpty());
        assertThrows(IllegalArgumentException.class, () -> Topics.Sparkplug.node("G", MsgType.DDATA, "E"));
        assertThrows(IllegalArgumentException.class, () -> Topics.Local.raw("plc/03"));
    }

    @Test
    void iiotTopics() {
        assertEquals("iiot/v1/HHI-D01-P03/WELD-EDGE-012/cmd/req", Topics.Iiot.cmdReq("HHI-D01-P03", "WELD-EDGE-012"));
        var p = Topics.Iiot.parse("iiot/v1/HHI-D01-P03/WELD-EDGE-012/cmd/ack").orElseThrow();
        assertEquals(MsgType.CMD_ACK, p.type());
        assertEquals("local/v1/raw/PLC-03", Topics.Local.raw("PLC-03"));
        assertEquals("PLC-03", Topics.Local.parse("local/v1/birth/PLC-03").orElseThrow().deviceId());
        assertEquals("iiot.raw.HHI-D01-P03", KafkaTopics.raw("HHI-D01-P03"));
        assertEquals("HHI-D01-P03", KafkaTopics.siteOf("iiot.cmd.request.HHI-D01-P03"));
    }

    @Test
    void sparkplugValues() throws Exception {
        var m = Payload.Metric.newBuilder().setName("a").setAlias(7).setIsHistorical(true)
                .setProperties(SparkplugCodec.properties(Quality.BAD, "A"));
        SparkplugCodec.setValue(m, DataType.Int32, -5);
        byte[] b = Payload.newBuilder().setSeq(3).addMetrics(m).build().toByteArray();
        Payload p = SparkplugCodec.decode(b);
        assertEquals(-5, SparkplugCodec.getValue(p.getMetrics(0)));
        assertEquals(Quality.BAD, SparkplugCodec.quality(p.getMetrics(0)));
        assertEquals("A", SparkplugCodec.engUnit(p.getMetrics(0)));
        assertTrue(SparkplugCodec.isRebirth(SparkplugCodec.decode(SparkplugCodec.rebirthCommand(1L))));
    }

    @Test
    void payloadJson() {
        byte[] raw = "[{\"tag\":\"weld/current\",\"ts\":1,\"value\":245.0,\"quality\":\"GOOD\"}]".getBytes();
        List<LocalTagValue> v = Json.readList(raw, LocalTagValue.class);
        assertEquals(245.0, ((Number) v.get(0).value()).doubleValue());
        LocalBirth b = Json.read("{\"deviceId\":\"PLC-03\",\"connector\":\"opcua\",\"tags\":[{\"tag\":\"weld/current\",\"type\":\"Float\",\"engUnit\":\"A\"}]}".getBytes(), LocalBirth.class);
        assertEquals(TagType.FLOAT, b.tags().get(0).type());
        String std = Json.writeString(new StdRecord("AST-000731", "WELD_CURRENT", 1, 1.0, Quality.GOOD, "A", false, "S", "E", "D", "m", "1.0"));
        assertTrue(std.contains("\"asset_id\":\"AST-000731\"") && std.contains("\"is_historical\":false"));
    }

    @Test
    void jwsSignVerify() throws Exception {
        KeyPair kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        KeyPair other = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        long now = 1_795_400_005_000L;
        var claims = new CommandClaims("1.0", "c1", new CommandClaims.Target("S1", "E1", "D1", 1201, "weld/current_sp"),
                240.0, "Float", "A", null, "L2", new CommandClaims.Requester("user", "op"), now, now + 10, "n");
        String jws = CommandJws.sign(claims, kp.getPrivate(), "k1");

        assertEquals("c1", CommandJws.verify(jws, Map.of("k1", kp.getPublic()), "S1", "E1", now).commandId());
        assertEquals("E_SIG", reason(() -> CommandJws.verify(jws, Map.of("k1", other.getPublic()), "S1", "E1", now)));
        assertEquals("E_SIG", reason(() -> CommandJws.verify(jws, Map.of("k2", kp.getPublic()), "S1", "E1", now)));
        assertEquals("E_TARGET", reason(() -> CommandJws.verify(jws, Map.of("k1", kp.getPublic()), "S1", "E2", now)));
        assertEquals("E_EXPIRED", reason(() -> CommandJws.verify(jws, Map.of("k1", kp.getPublic()), "S1", "E1", now + 10)));
        String tampered = jws.substring(0, jws.indexOf('.') + 1) + "e30" + jws.substring(jws.lastIndexOf('.'));
        assertEquals("E_SIG", reason(() -> CommandJws.verify(tampered, Map.of("k1", kp.getPublic()), "S1", "E1", now)));
    }

    @Test
    void v1Additions() {
        assertEquals("iiot.device.birth.HHI-D01-P03", KafkaTopics.birth("HHI-D01-P03"));
        assertEquals("HHI-D01-P03", KafkaTopics.siteOf("iiot.device.shadow.desired.HHI-D01-P03"));
        assertEquals("\"Float\"", Json.writeString(TagType.FLOAT));
        assertEquals(TagType.BOOL, TagType.of("bool"));
        assertEquals(Quality.UNCERTAIN, Quality.fromOpcUaStatus(0x40000000L));
        assertEquals(Quality.BAD, Quality.fromOpcUaStatus(0x80000000L));
        assertEquals("\"DB20\".\"Cmd\".\"CMD_REQ\"", CommandArea.node("\"DB20\".\"Cmd\"", "CMD_REQ"));
        assertEquals(6, ConnectionPackage.bridgeTopics("HHI-D01-P03").write().size());
    }

    @Test
    void edgeConfigAndBundlePolicy() {
        String yaml = """
                apiVersion: iiot/v2
                kind: EdgeConfig
                edgeNodeId: WELD-EDGE-012
                groupId: HHI-D01-P03
                ring: ring-25
                brokerUrl: mqtts://mqtt.p03.local:8883
                profiles: [core, cmd]
                journal: { retainHours: 72, replayFactor: 5, rewindSeconds: 10, commitMs: 1000 }
                drivers: [ { name: opcua } ]
                commandLinks: [ { name: opcua } ]
                devices:
                  - deviceId: PLC-03
                    connector: opcua
                    endpoint: opc.tcp://10.20.3.13:4840
                    scanIntervalMs: 1000
                    tags:
                      - { tag: weld/current,    addr: 'ns=3;s="DB10"."Weld"."Current"',   type: Float, engUnit: A }
                      - { tag: weld/current_sp, addr: 'ns=3;s="DB10"."Weld"."CurrentSp"', type: Float, engUnit: A }
                    command:
                      link: opcua
                      base: 'ns=3;s="DB20"."Cmd"'
                      whitelist: [ { commandCode: 1201, tag: weld/current_sp, min: 80.0, max: 320.0 } ]
                """;
        var cfg = com.myiot.contracts.edgeconfig.EdgeConfigValidator.parse(yaml);
        assertEquals(List.of(), com.myiot.contracts.edgeconfig.EdgeConfigValidator.validate(cfg, "WELD-EDGE-012"));
        assertFalse(com.myiot.contracts.edgeconfig.EdgeConfigValidator.validate(cfg, "WELD-EDGE-013").isEmpty());

        String d = "a".repeat(64);
        String good = """
                services:
                  uplink:
                    image: ${IIOT_REGISTRY}/iiot/uplink-agent@sha256:%s
                    restart: unless-stopped
                    cpus: 1.0
                    mem_limit: 2g
                    healthcheck: { test: ["CMD", "true"] }
                """.formatted(d);
        assertEquals(List.of(), com.myiot.contracts.bundle.BundlePolicy.check(good));
        String bad = good.replace("restart: unless-stopped", "restart: always\n    ports: [\"8080:8080\"]\n    privileged: true");
        var v = com.myiot.contracts.bundle.BundlePolicy.check(bad);
        assertTrue(v.stream().anyMatch(x -> x.startsWith("R2")) && v.stream().anyMatch(x -> x.startsWith("R3")) && v.stream().anyMatch(x -> x.startsWith("R6")), v.toString());
    }

    interface Call { void run() throws Exception; }

    private static String reason(Call c) {
        try {
            c.run();
            return null;
        } catch (JwsException e) {
            return e.reasonCode();
        } catch (Exception e) {
            return e.toString();
        }
    }
}
