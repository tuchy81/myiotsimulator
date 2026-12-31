package com.myiot.hub.c14;

import static org.junit.jupiter.api.Assertions.*;

import com.myiot.contracts.Json;
import com.myiot.contracts.payload.Quality;
import com.myiot.contracts.std.StdRecord;
import com.myiot.hub.common.HubHeaders;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.apache.kafka.common.record.TimestampType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** C14 upsert 멱등 (B09 "같은 구간 재적재 시 중복 행 0"). 같은 JDBC 코드를 H2(MERGE 방언)로 돌린다. */
class SinkTest {
    JdbcTemplate jdbc;
    JdbcTimeSeriesSink sink;

    @BeforeEach
    void setUp() throws Exception {
        DriverManagerDataSource ds = new DriverManagerDataSource("jdbc:h2:mem:c14-" + System.nanoTime() + ";DB_CLOSE_DELAY=-1", "sa", "");
        jdbc = new JdbcTemplate(ds);
        String ddl = new String(SinkTest.class.getResourceAsStream("/db/migration/V1__std_value.sql").readAllBytes(), StandardCharsets.UTF_8);
        for (String stmt : ddl.replaceAll("(?m)--.*$", "").split(";")) if (!stmt.isBlank()) jdbc.execute(stmt);
        sink = new JdbcTimeSeriesSink(jdbc, JdbcTimeSeriesSink.Dialect.H2, () -> 1L);
    }

    static StdRecord rec(String metric, long ts, double v, boolean hist) {
        return StdRecord.newBuilder().setAssetId("AST-000731").setMetricId(metric).setTsMs(ts).setD(v).setQuality("GOOD").setUnit("A")
                .setIsHistorical(hist).setSite("HHI-D01-P03").setEdgeNodeId("WELD-EDGE-012").setDeviceId("PLC-03").setSourceMetric("weld/current")
                .build();
    }

    @Test
    void reloadingTheSameRangeCreatesNoDuplicateRows() {
        List<StdRow> range = new ArrayList<>();
        for (int i = 0; i < 100; i++) range.add(StdRow.of(rec("WELD_CURRENT", 1000L + i * 100, 200 + i, false)));
        assertEquals(100, sink.upsert(range));
        assertEquals(100, sink.count());
        // 같은 구간을 다시 (재전송·오프셋 되감기·재처리) → 행 수 그대로
        assertEquals(100, sink.upsert(range));
        assertEquals(100, sink.count());
        // 일부 겹침 + 새 구간 → 새 키만 늘어난다. 겹친 키는 마지막 값으로 바뀐다 (백필이 같은 시각 값을 다시 보낸 경우)
        List<StdRow> overlap = new ArrayList<>();
        for (int i = 50; i < 150; i++) overlap.add(StdRow.of(rec("WELD_CURRENT", 1000L + i * 100, 999, true)));
        sink.upsert(overlap);
        assertEquals(150, sink.count());
        List<StdRow> q = sink.query("AST-000731", "WELD_CURRENT", 1000 + 50 * 100, 1000 + 51 * 100, 10);
        assertEquals(1, q.size());
        assertEquals(999.0, q.get(0).valueD());
        assertTrue(q.get(0).historical());
        // 배치 안의 같은 키는 하나로
        assertEquals(1, sink.upsert(List.of(StdRow.of(rec("WELD_VOLTAGE", 1, 1, false)), StdRow.of(rec("WELD_VOLTAGE", 1, 2, false)))));
        assertEquals(2.0, sink.query("AST-000731", "WELD_VOLTAGE", 0, 10, 10).get(0).valueD());
        // 다른 메트릭·같은 시각은 다른 키
        assertEquals(151, sink.count());
    }

    @Test
    void valueKindsRoundTrip() {
        sink.upsert(List.of(
                StdRow.of(StdRecord.newBuilder().setAssetId("AST-000001").setMetricId("A").setTsMs(1).setI(42).build()),
                StdRow.of(StdRecord.newBuilder().setAssetId("AST-000001").setMetricId("B").setTsMs(1).setB(true).build()),
                StdRow.of(StdRecord.newBuilder().setAssetId("AST-000001").setMetricId("C").setTsMs(1).setS("RUN").build()),
                StdRow.of(StdRecord.newBuilder().setAssetId("AST-000001").setMetricId("D").setTsMs(1).build())));
        assertEquals(42L, sink.query("AST-000001", "A", 0, 2, 1).get(0).value());
        assertEquals(true, sink.query("AST-000001", "B", 0, 2, 1).get(0).value());
        assertEquals("RUN", sink.query("AST-000001", "C", 0, 2, 1).get(0).value());
        assertNull(sink.query("AST-000001", "D", 0, 2, 1).get(0).value());
        assertEquals("GOOD", sink.query("AST-000001", "D", 0, 2, 1).get(0).quality(), "품질이 비면 GOOD");
    }

    @Test
    void consumerReadsProtobufAndLegacyJsonAndSkipsGarbage() {
        SinkService svc = new SinkService(null, sink, new SimpleMeterRegistry());
        RecordHeaders pbH = new RecordHeaders();
        HubHeaders.put(pbH, HubHeaders.CONTENT_TYPE, HubHeaders.STD_PROTOBUF);
        byte[] json = Json.write(new com.myiot.contracts.payload.StdRecord("AST-000731", "WELD_VOLTAGE", 5, 20.5, Quality.GOOD, "V", false,
                "HHI-D01-P03", "WELD-EDGE-012", "PLC-03", "weld/voltage", "1.0"));
        List<ConsumerRecord<String, byte[]>> batch = List.of(
                cr(rec("WELD_CURRENT", 5, 245, false).toByteArray(), pbH),
                cr(json, new RecordHeaders()),
                cr(new byte[] {(byte) 0xff, 0x00}, new RecordHeaders()));
        List<StdRow> rows = svc.rows(batch);
        assertEquals(2, rows.size());
        assertEquals(1, svc.decodeErrors.get());
        assertEquals(20.5, rows.get(1).valueD());
        sink.upsert(rows);
        sink.upsert(svc.rows(batch));   // 같은 배치를 다시 받아도 (커밋 전 재기동)
        assertEquals(2, sink.count());
    }

    static ConsumerRecord<String, byte[]> cr(byte[] v, RecordHeaders h) {
        return new ConsumerRecord<>("iiot.std.HHI-D01-P03", 0, 0, 0L, TimestampType.CREATE_TIME, 0, v.length, "AST-000731", v, h,
                java.util.Optional.empty());
    }

    @Test
    void postgresUpsertStatementUsesTheIdempotencyKey() {
        assertTrue(JdbcTimeSeriesSink.UPSERT_PG.contains("on conflict (asset_id, metric_id, ts_ms) do update"));
    }
}
