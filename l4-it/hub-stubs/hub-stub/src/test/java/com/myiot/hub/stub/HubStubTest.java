package com.myiot.hub.stub;

import static org.junit.jupiter.api.Assertions.*;

import com.myiot.contracts.Json;
import com.myiot.contracts.KafkaHeaderNames;
import com.myiot.contracts.payload.Quality;
import com.myiot.contracts.payload.StdRecord;
import com.myiot.contracts.sparkplug.SparkplugCodec;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.eclipse.tahu.protobuf.SparkplugBProto.DataType;
import org.eclipse.tahu.protobuf.SparkplugBProto.Payload;
import org.junit.jupiter.api.Test;

class HubStubTest {
    static final String YAML = """
            bindings:
              - { site: HHI-D01-P03, edgeNodeId: WELD-EDGE-012, deviceId: PLC-03, tag: weld/current,
                  assetId: AST-000731, metricId: WELD_CURRENT, unit: A, unsPath: hhi/p03/robot-07/current, aasIdShort: WeldingCurrent }
            """;

    static Header[] headers(String type) {
        return new Header[] {h(KafkaHeaderNames.MSG_TYPE, type), h(KafkaHeaderNames.EDGE_NODE_ID, "WELD-EDGE-012"), h(KafkaHeaderNames.DEVICE_ID, "PLC-03")};
    }

    static Header h(String k, String v) { return new RecordHeader(k, v.getBytes(StandardCharsets.UTF_8)); }

    @Test
    void rawToStdThenUnsAndAas() {
        Bindings b = new Bindings(YAML);
        IngestStub ingest = new IngestStub(null, b);
        var birth = Payload.newBuilder().setSeq(0);
        var m1 = Payload.Metric.newBuilder().setName("weld/current").setAlias(1).setTimestamp(1000).setProperties(SparkplugCodec.properties(Quality.GOOD, "A"));
        var m2 = Payload.Metric.newBuilder().setName("weld/other").setAlias(2).setTimestamp(1000);
        birth.addMetrics(SparkplugCodec.setValue(m1, DataType.Float, 240f)).addMetrics(SparkplugCodec.setValue(m2, DataType.Float, 1f));
        String key = "WELD-EDGE-012/PLC-03";
        var out = ingest.handle("iiot.raw.HHI-D01-P03", key, birth.build().toByteArray(), headers("DBIRTH"));
        assertEquals(List.of("iiot.std.HHI-D01-P03", "iiot.unmapped.HHI-D01-P03"), out.stream().map(r -> r.topic()).toList());
        assertEquals("weld/other", IngestStub.header(out.get(1).headers().toArray(), "unmappedMetrics"), "허브 C09 와 같은 헤더 (K8 이 읽는다)");

        var d = Payload.Metric.newBuilder().setAlias(1).setTimestamp(2000).setIsHistorical(true);
        var data = Payload.newBuilder().setSeq(1).addMetrics(SparkplugCodec.setValue(d, DataType.Float, 245f)).build();
        out = ingest.handle("iiot.raw.HHI-D01-P03", key, data.toByteArray(), headers("DDATA"));
        assertEquals(1, out.size());
        StdRecord rec = Json.read(out.get(0).value(), StdRecord.class);
        assertEquals("AST-000731", out.get(0).key());
        assertEquals("WELD_CURRENT", rec.metricId());
        assertEquals(2000, rec.tsMs());
        assertTrue(rec.historical());
        assertEquals(245.0, ((Number) rec.value()).doubleValue());

        ConsumeStub consume = new ConsumeStub(null, b);
        // B-14: 첫 값이 is_historical 이면 현재값(최신값 표·UNS·AAS)에 넣지 않는다
        consume.apply(rec);
        assertTrue(consume.latest.isEmpty(), "과거 값은 첫 값이어도 현재값이 아니다");
        assertTrue(consume.uns.isEmpty());
        assertTrue(consume.aas.isEmpty());
        assertEquals(1, consume.consumed.get());
        // 실시간 값이 오면 현재값이 된다. 그 뒤의 과거 값은 덮지 않는다
        consume.apply(new StdRecord("AST-000731", "WELD_CURRENT", 2100, 245.0, Quality.GOOD, "A", false, "S", "E", "D", "m", "2.0"));
        consume.apply(new StdRecord("AST-000731", "WELD_CURRENT", 2500, 1.0, Quality.GOOD, "A", true, "S", "E", "D", "m", "2.0"));
        consume.apply(new StdRecord("AST-000731", "WELD_CURRENT", 1500, 1.0, Quality.GOOD, "A", false, "S", "E", "D", "m", "2.0"));
        assertEquals(245.0, ((Number) consume.uns.get("hhi/p03/robot-07/current").get("value")).doubleValue());
        assertEquals(2100, consume.latest.get("AST-000731/WELD_CURRENT").tsMs());
        assertEquals("245.0", consume.aas.get("urn:hhi:aas:AST-000731").get("WeldingCurrent").get("value"));

        // DBIRTH 의 값 없는 메트릭은 정의일 뿐이다: std 로 내지 않는다
        var nullBirth = Payload.newBuilder().setSeq(0).addMetrics(Payload.Metric.newBuilder().setName("weld/current").setAlias(1)
                .setTimestamp(3000).setDatatype(DataType.Float.getNumber()).setIsNull(true)).build();
        assertTrue(ingest.handle("iiot.raw.HHI-D01-P03", key, nullBirth.toByteArray(), headers("DBIRTH")).isEmpty());

        out = ingest.handle("iiot.raw.HHI-D01-P03", key, new byte[] {(byte) 0xff, 1, 2}, headers("DDATA"));
        assertEquals("iiot.dlq.HHI-D01-P03", out.get(0).topic());
    }

    /** v2.2: 허브 C09 의 Protobuf StdRecord(헤더 contentType)와 1차 JSON 을 둘 다 읽는다 (INTERFACES-v2.2 §6). */
    @Test
    void consumeReadsProtobufByHeaderAndLegacyJson() {
        Bindings b = new Bindings(YAML);
        ConsumeStub consume = new ConsumeStub(null, b, false);
        byte[] pb = com.myiot.contracts.std.StdRecord.newBuilder().setAssetId("AST-000731").setMetricId("WELD_CURRENT").setTsMs(3000)
                .setD(250.5).setQuality("GOOD").setUnit("A").build().toByteArray();
        StdRecord r = consume.decode(pb, "application/x-protobuf;type=hd.iiot.std.v1.StdRecord");
        assertEquals(250.5, ((Number) r.value()).doubleValue());
        assertEquals(Quality.GOOD, r.quality());
        consume.apply(r);
        assertEquals(250.5, ((Number) consume.uns.get("hhi/p03/robot-07/current").get("value")).doubleValue());
        byte[] js = Json.write(new StdRecord("AST-000731", "WELD_CURRENT", 4000, 251.0, Quality.GOOD, "A", false, "S", "E", "D", "m", "1.0"));
        assertEquals(4000, consume.decode(js, null).tsMs());
        assertEquals(1, consume.protobuf.get());
        assertEquals(1, consume.json.get());
        assertThrows(IllegalArgumentException.class, () -> consume.decode(new byte[] {1, 2, 3}, "application/x-protobuf"));
        // 과거(is_historical) 값은 현재값을 갱신하지 않는다
        consume.apply(new StdRecord("AST-000731", "WELD_CURRENT", 5000, 1.0, Quality.GOOD, "A", true, "S", "E", "D", "m", "1.1"));
        assertEquals(250.5, ((Number) consume.uns.get("hhi/p03/robot-07/current").get("value")).doubleValue());
        assertFalse(consume.keepsLatest(), "hub-services 모드는 C14 자리를 내보이지 않는다");
        assertFalse(new IngestStub(null, b, false).enabled(), "hub-services 모드는 stub C09 를 돌리지 않는다");
    }

    @Test
    void bindingsFromC13Export() {
        byte[] json = ("[{\"id\":1,\"site\":\"HHI-D01-P03\",\"edgeNodeId\":\"WELD-EDGE-012\",\"deviceId\":\"PLC-03\",\"sourceMetric\":\"weld/current\","
                + "\"assetId\":\"AST-000731\",\"metricId\":\"WELD_CURRENT\",\"unit\":\"A\",\"validFrom\":0,\"validTo\":null,"
                + "\"unsPath\":\"a/b/c/d/e/current\",\"aasIdShort\":\"WeldingCurrent\"},"
                + "{\"site\":\"HHI-D01-P03\",\"edgeNodeId\":\"WELD-EDGE-012\",\"deviceId\":\"PLC-03\",\"sourceMetric\":\"weld/old\","
                + "\"assetId\":\"AST-000731\",\"metricId\":\"OLD\",\"validTo\":10}]").getBytes(StandardCharsets.UTF_8);
        List<Bindings.Binding> l = Bindings.fromC13(json, 100);
        assertEquals(1, l.size(), "닫힌 바인딩은 뺀다");
        assertEquals("a/b/c/d/e/current", l.get(0).unsPath());
        Bindings b = new Bindings(YAML);
        b.replace(l, "c13");
        assertEquals("c13", b.source());
        assertEquals("WeldingCurrent", b.byAsset("AST-000731", "WELD_CURRENT").aasIdShort());
    }
}
