package com.myiot.kafkatestkit;

import static org.junit.jupiter.api.Assertions.*;

import com.myiot.contracts.IdRules;
import com.myiot.contracts.Json;
import com.myiot.contracts.MsgType;
import com.myiot.contracts.payload.Health;
import com.myiot.contracts.payload.Lifecycle;
import com.myiot.contracts.sparkplug.SparkplugCodec;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.Header;
import org.eclipse.tahu.protobuf.SparkplugBProto.Payload;
import org.junit.jupiter.api.Test;

/** 생성기가 만드는 레코드가 스펙 00 §6 형식인지. */
class RawRecordsTest {
    @Test
    void headersFollowContract() {
        ProducerRecord<String, byte[]> r = RawRecords.record("iiot.raw.HHI-D01-P03", "GEN-EDGE-001/PLC-01", new byte[] {1}, "HHI-D01-P03",
                "GEN-EDGE-001", "PLC-01", MsgType.DDATA, 42, 1795400006102L, "bridge-HHI-D01-P03");
        Map<String, String> h = new HashMap<>();
        for (Header x : r.headers()) h.put(x.key(), new String(x.value(), StandardCharsets.UTF_8));
        assertEquals(Map.of("site", "HHI-D01-P03", "groupId", "HHI-D01-P03", "edgeNodeId", "GEN-EDGE-001", "deviceId", "PLC-01",
                "msgType", "DDATA", "seq", "42", "brokerRecvTs", "1795400006102", "bridgeId", "bridge-HHI-D01-P03", "contractVer", "2.0"), h);
        ProducerRecord<String, byte[]> node = RawRecords.record("iiot.device.health", "GEN-EDGE-001", new byte[] {1}, "HHI-D01-P03",
                "GEN-EDGE-001", null, MsgType.NDATA, 1, 1L, "bridge-HHI-D01-P03");
        assertNull(node.headers().lastHeader("deviceId"), "노드 메시지에는 deviceId 헤더가 없다");
    }

    @Test
    void birthHasNamesAndDataHasOnlyAliases() throws Exception {
        Payload birth = SparkplugCodec.decode(RawRecords.dbirth(5, 1, 1000));
        assertEquals(5, birth.getMetricsCount());
        for (Payload.Metric m : birth.getMetricsList()) {
            assertTrue(m.hasName() && m.hasAlias());
            assertTrue(IdRules.isMetricName(m.getName()), m.getName());
        }
        Payload data = SparkplugCodec.decode(RawRecords.ddata(5, 2, 2000, 3));
        assertEquals(5, data.getMetricsCount());
        for (Payload.Metric m : data.getMetricsList()) assertTrue(!m.hasName() && m.hasAlias() && m.getTimestamp() == 2000);
        assertEquals(7L, SparkplugCodec.bdSeq(SparkplugCodec.decode(RawRecords.nbirth(7, 1000))));
    }

    @Test
    void jsonValuesFollowContract() {
        Lifecycle l = Json.read(RawRecords.lifecycle(MsgType.NBIRTH, "HHI-D01-P03", "GEN-EDGE-001", null, 7L, 1795400000000L), Lifecycle.class);
        assertEquals(new Lifecycle("NBIRTH", "HHI-D01-P03", "GEN-EDGE-001", null, 7L, 1795400000000L), l);
        Health h = Json.read(RawRecords.health("GEN-EDGE-001", 1795400060000L, 0), Health.class);
        assertEquals("GEN-EDGE-001", h.edgeNodeId());
        assertEquals("LIVE", h.metrics().get("journal_state"));
        assertTrue(h.metrics().containsKey("cpu_pct") && h.metrics().containsKey("cert_days_left"));
    }

    @Test
    void commandValueTyping() {
        assertEquals(245.0, CommandPublisher.typed("245.0", "Float"));
        assertEquals(3, CommandPublisher.typed("3", "Int32"));
        assertEquals(true, CommandPublisher.typed("true", "Boolean"));
        assertThrows(IllegalArgumentException.class, () -> CommandPublisher.typed("1", "Nope"));
    }

    @Test
    void jidHeaderForB02() {
        ProducerRecord<String, byte[]> r = RawRecords.record("iiot.raw.HHI-D01-P03", "GEN-EDGE-001/PLC-01", new byte[] {1}, "HHI-D01-P03",
                "GEN-EDGE-001", "PLC-01", MsgType.DDATA, 1, 1L, "bridge-HHI-D01-P03");
        RawRecords.jid(r, 1001);
        assertEquals("1001", new String(r.headers().lastHeader("jid").value(), StandardCharsets.UTF_8));
        assertEquals("live", new String(r.headers().lastHeader("tier").value(), StandardCharsets.UTF_8));
    }
}
