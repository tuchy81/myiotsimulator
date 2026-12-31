package com.myiot.site.bridge;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.myiot.contracts.Json;
import com.myiot.contracts.MsgType;
import com.myiot.contracts.Topics;
import com.myiot.contracts.sparkplug.SparkplugCodec;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.Header;
import org.eclipse.tahu.protobuf.SparkplugBProto.DataType;
import org.eclipse.tahu.protobuf.SparkplugBProto.Payload;
import org.eclipse.tahu.protobuf.SparkplugBProto.Payload.Metric;
import org.junit.jupiter.api.Test;

/** 라우팅·헤더 검사 (스펙 00 §6.1–6.3). */
class RoutingTest {
    static final String SITE = "HHI-D01-P03";
    static final String E = "WELD-EDGE-012";
    final Routing routing = new Routing(SITE, "bridge-" + SITE);

    static Topics.SparkplugTopic topic(MsgType t, String device) {
        String s = device == null ? Topics.Sparkplug.node(SITE, t, E) : Topics.Sparkplug.device(SITE, t, E, device);
        return Topics.Sparkplug.parse(s).orElseThrow();
    }

    static String header(ProducerRecord<String, byte[]> r, String name) {
        Header h = r.headers().lastHeader(name);
        return h == null ? null : new String(h.value(), StandardCharsets.UTF_8);
    }

    static List<String> topics(List<ProducerRecord<String, byte[]>> recs) {
        return recs.stream().map(ProducerRecord::topic).toList();
    }

    @Test
    void dbirthGoesToRawBirthAndLifecycle() throws Exception {
        Payload p = Payload.newBuilder().setTimestamp(1000).setSeq(1).build();
        var recs = routing.sparkplug(topic(MsgType.DBIRTH, "PLC-03"), p.toByteArray(), p, 2000, null);
        assertEquals(List.of("iiot.raw.HHI-D01-P03", "iiot.device.birth.HHI-D01-P03", "iiot.device.lifecycle"), topics(recs));
        for (var r : recs) assertEquals("WELD-EDGE-012/PLC-03", r.key());
        assertArrayEquals(p.toByteArray(), recs.get(0).value());
        assertArrayEquals(p.toByteArray(), recs.get(1).value());
        JsonNode lc = Json.MAPPER.readTree(recs.get(2).value());
        assertEquals("DBIRTH", lc.get("type").asText());
        assertEquals("PLC-03", lc.get("deviceId").asText());
        assertTrue(lc.get("bdSeq").isNull());
        assertEquals(1000, lc.get("ts").asLong());
        var r = recs.get(0);
        assertEquals(SITE, header(r, "site"));
        assertEquals(SITE, header(r, "groupId"));
        assertEquals(E, header(r, "edgeNodeId"));
        assertEquals("PLC-03", header(r, "deviceId"));
        assertEquals("DBIRTH", header(r, "msgType"));
        assertEquals("1", header(r, "seq"));
        assertEquals("2000", header(r, "brokerRecvTs"));
        assertEquals("bridge-HHI-D01-P03", header(r, "bridgeId"));
        assertEquals(com.myiot.contracts.ContractVersion.CURRENT, header(r, "contractVer")); // 계약 1.1부터 "1.1"
    }

    @Test
    void ddataGoesToRawOnly() {
        Payload p = Payload.newBuilder().setTimestamp(1).setSeq(42).build();
        var recs = routing.sparkplug(topic(MsgType.DDATA, "PLC-03"), p.toByteArray(), p, 5, null);
        assertEquals(List.of("iiot.raw.HHI-D01-P03"), topics(recs));
        assertEquals("42", header(recs.get(0), "seq"));
    }

    @Test
    void nbirthGoesToBirthAndLifecycleWithBdSeqAndNoDeviceHeader() throws Exception {
        Payload p = Payload.newBuilder().setTimestamp(7).setSeq(0).addMetrics(SparkplugCodec.bdSeqMetric(7, 7)).build();
        var recs = routing.sparkplug(topic(MsgType.NBIRTH, null), p.toByteArray(), p, 9, null);
        assertEquals(List.of("iiot.device.birth.HHI-D01-P03", "iiot.device.lifecycle"), topics(recs));
        assertEquals(E, recs.get(0).key());
        assertNull(header(recs.get(0), "deviceId"));
        JsonNode lc = Json.MAPPER.readTree(recs.get(1).value());
        assertEquals(7, lc.get("bdSeq").asLong());
        assertTrue(lc.get("deviceId").isNull());
        assertEquals(SITE, lc.get("site").asText());
    }

    @Test
    void ndeathHasNoSeqHeader() {
        Payload p = Payload.newBuilder().setTimestamp(7).addMetrics(SparkplugCodec.bdSeqMetric(3, 7)).build();
        var recs = routing.sparkplug(topic(MsgType.NDEATH, null), p.toByteArray(), p, 9, null);
        assertEquals(List.of("iiot.device.lifecycle"), topics(recs));
        assertNull(header(recs.get(0), "seq"));
    }

    @Test
    void ndataBecomesHealthJsonWithAliasLookup() throws Exception {
        Metric.Builder byName = Metric.newBuilder().setName("_sys/cpu_pct");
        SparkplugCodec.setValue(byName, DataType.Double, 12.5);
        Metric.Builder byAlias = Metric.newBuilder().setAlias(5);
        SparkplugCodec.setValue(byAlias, DataType.String, "LIVE");
        Metric.Builder other = Metric.newBuilder().setName("Node Control/Rebirth");
        SparkplugCodec.setValue(other, DataType.Boolean, false);
        Payload p = Payload.newBuilder().setTimestamp(60000).setSeq(3).addMetrics(byName).addMetrics(byAlias).addMetrics(other).build();
        var recs = routing.sparkplug(topic(MsgType.NDATA, null), p.toByteArray(), p, 1, Map.of(5L, "_sys/journal_state"));
        assertEquals(List.of("iiot.device.health"), topics(recs));
        assertEquals(E, recs.get(0).key());
        JsonNode h = Json.MAPPER.readTree(recs.get(0).value());
        assertEquals(E, h.get("edgeNodeId").asText());
        assertEquals(60000, h.get("ts").asLong());
        assertEquals(12.5, h.get("metrics").get("cpu_pct").asDouble());
        assertEquals("LIVE", h.get("metrics").get("journal_state").asText());
        assertEquals(2, h.get("metrics").size());
    }

    @Test
    void undecodablePayloadIsStillRelayedRaw() {
        byte[] junk = {1, 2, 3};
        var recs = routing.sparkplug(topic(MsgType.DDATA, "PLC-03"), junk, null, 5, null);
        assertEquals(1, recs.size());
        assertArrayEquals(junk, recs.get(0).value());
        assertNull(header(recs.get(0), "seq"));
    }

    @Test
    void cmdAckKeyedByCommandIdAndShadowByEdge() {
        byte[] ack = "{\"commandId\":\"c-1\",\"stage\":\"VERIFIED\"}".getBytes(StandardCharsets.UTF_8);
        var a = routing.iiot(Topics.Iiot.parse(Topics.Iiot.cmdAck(SITE, E)).orElseThrow(), ack, 1);
        assertEquals("iiot.cmd.result", a.get(0).topic());
        assertEquals("c-1", a.get(0).key());
        assertArrayEquals(ack, a.get(0).value());
        assertEquals("CMD_ACK", header(a.get(0), "msgType"));
        byte[] sh = "{}".getBytes(StandardCharsets.UTF_8);
        var s = routing.iiot(Topics.Iiot.parse(Topics.Iiot.shadowReported(SITE, E)).orElseThrow(), sh, 1);
        assertEquals("iiot.device.shadow.reported", s.get(0).topic());
        assertEquals(E, s.get(0).key());
    }

    @Test
    void downlinkTargetFromJwsAndForeignSiteIsDropped() {
        String payload = "{\"target\":{\"site\":\"HHI-D01-P99\",\"edgeNodeId\":\"WELD-EDGE-012\"}}";
        String jws = "e30." + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(payload.getBytes(StandardCharsets.UTF_8)) + ".sig";
        var rec = new ConsumerRecord<String, byte[]>("iiot.cmd.request.HHI-D01-P03", 0, 0, null, jws.getBytes(StandardCharsets.UTF_8));
        DownlinkTarget t = DownlinkTarget.resolve(rec, true);
        assertEquals("WELD-EDGE-012", t.edgeNodeId());
        assertEquals(DownlinkTarget.Verdict.FOREIGN_SITE, t.verdict(SITE));
        assertEquals(DownlinkTarget.Verdict.FORWARD, t.verdict("HHI-D01-P99"));
        var byKey = new ConsumerRecord<String, byte[]>("iiot.device.shadow.desired.HHI-D01-P03", 0, 0, "WELD-EDGE-012", "{}".getBytes());
        assertEquals(DownlinkTarget.Verdict.FORWARD, DownlinkTarget.resolve(byKey, false).verdict(SITE));
        var bad = new ConsumerRecord<String, byte[]>("iiot.cmd.request.HHI-D01-P03", 0, 0, null, "garbage".getBytes());
        assertEquals(DownlinkTarget.Verdict.INVALID, DownlinkTarget.resolve(bad, true).verdict(SITE));
    }
}
