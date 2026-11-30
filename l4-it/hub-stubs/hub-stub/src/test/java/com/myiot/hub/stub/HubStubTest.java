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
        consume.apply(rec);
        consume.apply(new StdRecord("AST-000731", "WELD_CURRENT", 1500, 1.0, Quality.GOOD, "A", true, "S", "E", "D", "m", "1.0"));
        assertEquals(245.0, ((Number) consume.uns.get("hhi/p03/robot-07/current").get("value")).doubleValue());
        assertEquals("245.0", consume.aas.get("urn:hhi:aas:AST-000731").get("WeldingCurrent").get("value"));

        out = ingest.handle("iiot.raw.HHI-D01-P03", key, new byte[] {(byte) 0xff, 1, 2}, headers("DDATA"));
        assertEquals("iiot.dlq.HHI-D01-P03", out.get(0).topic());
    }
}
