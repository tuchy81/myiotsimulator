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
        LocalBirth b = Json.read("{\"deviceId\":\"PLC-03\",\"protocol\":\"modbus-tcp\",\"ts\":1,\"tags\":[{\"name\":\"a\",\"type\":\"float\",\"unit\":\"A\"}]}".getBytes(), LocalBirth.class);
        assertEquals(TagType.FLOAT, b.tags().get(0).type());
        String std = Json.writeString(new StdRecord("AST-000731", "WELD_CURRENT", 1, 1.0, Quality.GOOD, "A", false, "S", "E", "D", "m", "1.0"));
        assertTrue(std.contains("\"asset_id\":\"AST-000731\"") && std.contains("\"is_historical\":false"));
    }

    @Test
    void jwsSignVerify() throws Exception {
        KeyPair kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        KeyPair other = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        long now = 1_795_400_020L;
        var claims = new CommandClaims("c1", "S1", "E1", "D1", "t", "WRITE", 240.0, null, null, now, now + 10, "op");
        String jws = CommandJws.sign(claims, kp.getPrivate(), "k1");

        assertEquals("c1", CommandJws.verify(jws, Map.of("k1", kp.getPublic()), "S1", "E1", now).commandId());
        assertEquals("E_SIG", reason(() -> CommandJws.verify(jws, Map.of("k1", other.getPublic()), "S1", "E1", now)));
        assertEquals("E_SIG", reason(() -> CommandJws.verify(jws, Map.of("k2", kp.getPublic()), "S1", "E1", now)));
        assertEquals("E_TARGET", reason(() -> CommandJws.verify(jws, Map.of("k1", kp.getPublic()), "S1", "E2", now)));
        assertEquals("E_EXPIRED", reason(() -> CommandJws.verify(jws, Map.of("k1", kp.getPublic()), "S1", "E1", now + 10)));
        String tampered = jws.substring(0, jws.indexOf('.') + 1) + "e30" + jws.substring(jws.lastIndexOf('.'));
        assertEquals("E_SIG", reason(() -> CommandJws.verify(tampered, Map.of("k1", kp.getPublic()), "S1", "E1", now)));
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
