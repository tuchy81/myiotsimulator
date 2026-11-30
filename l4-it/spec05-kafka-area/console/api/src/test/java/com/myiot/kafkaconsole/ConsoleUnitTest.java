package com.myiot.kafkaconsole;

import static org.junit.jupiter.api.Assertions.*;

import com.myiot.contracts.KafkaHeaderNames;
import com.myiot.contracts.payload.Quality;
import com.myiot.contracts.sparkplug.SparkplugCodec;
import com.myiot.kafkaconsole.auth.RoleRules;
import com.myiot.kafkaconsole.common.ApiException;
import com.myiot.kafkaconsole.records.AliasResolver;
import com.myiot.kafkaconsole.records.RecordDecoder;
import com.myiot.kafkaconsole.records.RecordQuery;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.eclipse.tahu.protobuf.SparkplugBProto.DataType;
import org.eclipse.tahu.protobuf.SparkplugBProto.Payload;
import org.eclipse.tahu.protobuf.SparkplugBProto.Payload.Metric;
import org.junit.jupiter.api.Test;

class ConsoleUnitTest {
    static final long NOW = 1_795_400_000_000L;
    static final long HOUR = 3_600_000L;

    static RecordQuery q(Integer partition, Long offset, Long from, Long to, String key, Integer limit) {
        return RecordQuery.of("iiot.raw.HHI-D01-P03", partition, offset, from, to, key, limit, 500, HOUR, NOW);
    }

    static String code(Runnable r) {
        return assertThrows(ApiException.class, r::run).code();
    }

    // ---------- 레코드 뷰어 한도 (S5-09) ----------

    @Test
    void limitIsRejectedNotClamped() {
        assertEquals(500, q(null, null, null, null, null, 500).limit());
        assertEquals("LIMIT_EXCEEDED", code(() -> q(null, null, null, null, null, 501)));
        assertEquals("LIMIT_EXCEEDED", code(() -> q(null, null, null, null, null, 100_000)));
        assertEquals("LIMIT_INVALID", code(() -> q(null, null, null, null, null, 0)));
        assertEquals(RecordQuery.DEFAULT_LIMIT, q(null, null, null, null, null, null).limit());
    }

    @Test
    void timeRangeOverOneHourIsRejected() {
        RecordQuery ok = q(null, null, NOW - HOUR, NOW, null, 10);
        assertEquals(RecordQuery.Mode.TIME, ok.mode());
        assertEquals("RANGE_EXCEEDED", code(() -> q(null, null, NOW - HOUR - 1, NOW, null, 10)));
        assertEquals("RANGE_EXCEEDED", code(() -> q(null, null, NOW - 24 * HOUR, NOW, null, 10)));
        assertEquals("RANGE_INVALID", code(() -> q(null, null, NOW, NOW - 1, null, 10)));
    }

    @Test
    void openEndedRangeIsBoundedToOneHour() {
        RecordQuery fromOnly = q(null, null, NOW - 3 * HOUR, null, null, 10);
        assertEquals(NOW - 2 * HOUR, fromOnly.to(), "from 만 주면 to = from + 1시간");
        RecordQuery recent = q(null, null, NOW - 60_000, null, null, 10);
        assertEquals(NOW, recent.to(), "to 는 지금을 넘지 않는다");
        RecordQuery toOnly = q(null, null, null, NOW, null, 10);
        assertEquals(NOW - HOUR, toOnly.from());
    }

    @Test
    void offsetAndTailModes() {
        assertEquals(RecordQuery.Mode.TAIL, q(null, null, null, null, null, 10).mode());
        assertEquals(RecordQuery.Mode.OFFSET, q(3, 100L, null, null, null, 10).mode());
        assertEquals("PARTITION_REQUIRED", code(() -> q(null, 100L, null, null, null, 10)));
        assertEquals("QUERY_INVALID", code(() -> q(1, 100L, NOW - 10, null, null, 10)));
        assertEquals("TOPIC_REQUIRED", code(() -> RecordQuery.of(" ", null, null, null, null, null, 10, 500, HOUR, NOW)));
        RecordQuery k = q(null, null, null, null, " WELD-EDGE-012/PLC-03 ", 10);
        assertTrue(k.keyMatches("WELD-EDGE-012/PLC-03"));
        assertFalse(k.keyMatches("WELD-EDGE-013/PLC-03"));
        assertFalse(k.keyMatches(null));
        assertTrue(q(null, null, null, null, "", 10).keyMatches(null));
    }

    // ---------- alias → 이름 (S5-08) ----------

    static Payload birth() {
        Payload.Builder b = Payload.newBuilder().setTimestamp(1000).setSeq(0);
        b.addMetrics(SparkplugCodec.setValue(Metric.newBuilder().setName("weld/current").setAlias(1).setTimestamp(1000), DataType.Float, 240.0f)
                .setProperties(SparkplugCodec.properties(Quality.GOOD, "A")));
        b.addMetrics(SparkplugCodec.setValue(Metric.newBuilder().setName("weld/voltage").setAlias(2).setTimestamp(1000), DataType.Float, 24.0f));
        b.addMetrics(SparkplugCodec.setValue(Metric.newBuilder().setName("no_alias").setTimestamp(1000), DataType.Int32, 1));
        return b.build();
    }

    static Payload data() {
        Payload.Builder b = Payload.newBuilder().setTimestamp(5000).setSeq(7);
        b.addMetrics(SparkplugCodec.setValue(Metric.newBuilder().setAlias(1).setTimestamp(5000), DataType.Float, 245.5f));
        b.addMetrics(SparkplugCodec.setValue(Metric.newBuilder().setAlias(2).setTimestamp(4900), DataType.Float, 24.1f));
        b.addMetrics(SparkplugCodec.setValue(Metric.newBuilder().setAlias(99).setTimestamp(5000), DataType.Int32, 3));
        return b.build();
    }

    @Test
    void aliasResolvedFromBirth() {
        Map<Long, String> aliases = AliasResolver.aliasMap(birth());
        assertEquals(Map.of(1L, "weld/current", 2L, "weld/voltage"), aliases);
        List<Map<String, Object>> m = AliasResolver.metrics(data(), aliases, 5120L);
        assertEquals("weld/current", m.get(0).get("name"));
        assertEquals(true, m.get(0).get("nameFromBirth"));
        assertEquals(245.5f, m.get(0).get("value"));
        assertEquals(120L, m.get(0).get("delayMs"), "수집 지연 = brokerRecvTs − 메트릭 timestamp");
        assertEquals("weld/voltage", m.get(1).get("name"));
        assertEquals(220L, m.get(1).get("delayMs"));
        assertNull(m.get(2).get("name"), "BIRTH 에 없는 alias 는 이름 없이 둔다");
        assertEquals(99L, m.get(2).get("alias"));
        assertEquals(220L, AliasResolver.collectDelayMs(data(), 5120L));
        assertNull(AliasResolver.collectDelayMs(data(), null));
        // BIRTH 없이는 alias 만 보인다
        assertNull(AliasResolver.metrics(data(), null, null).get(0).get("name"));
        // BIRTH 자체는 이름을 그대로 가진다
        Map<String, Object> first = AliasResolver.metrics(birth(), aliases, null).get(0);
        assertEquals("weld/current", first.get("name"));
        assertEquals(false, first.get("nameFromBirth"));
        assertEquals("A", first.get("engUnit"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void decoderShowsNamesAndDelay() {
        AliasResolver.AliasTable t = new AliasResolver.AliasTable(AliasResolver.aliasMap(birth()), 2, 17, 1000);
        Map<String, String> headers = Map.of(KafkaHeaderNames.MSG_TYPE, "DDATA", KafkaHeaderNames.BROKER_RECV_TS, "5120", KafkaHeaderNames.SEQ, "7");
        Map<String, Object> d = RecordDecoder.decode("iiot.raw.HHI-D01-P03", headers, data().toByteArray(), t);
        assertEquals("sparkplug", d.get("format"));
        assertEquals(220L, d.get("collectDelayMs"));
        assertEquals(17L, ((Map<String, Object>) d.get("birth")).get("offset"));
        List<Map<String, Object>> metrics = (List<Map<String, Object>>) ((Map<String, Object>) d.get("value")).get("metrics");
        assertEquals("weld/current", metrics.get(0).get("name"));
        // 다른 형식
        assertEquals("json", RecordDecoder.decode("iiot.device.health", Map.of(), "{\"edgeNodeId\":\"E\",\"ts\":1}".getBytes(), null).get("format"));
        assertEquals("std", RecordDecoder.decode("iiot.std.HHI-D01-P03", Map.of(), "{\"asset_id\":\"AST-000001\",\"ts_ms\":1}".getBytes(), null).get("format"));
        assertEquals("jws", RecordDecoder.decode("iiot.cmd.request.HHI-D01-P03", Map.of(), "e30.e30.c2ln".getBytes(), null).get("format"));
        assertEquals("tombstone", RecordDecoder.decode("iiot.device.state", Map.of(), null, null).get("format"));
        assertEquals("base64", RecordDecoder.decode("iiot.cmd.result", Map.of(), new byte[] {0, 1, 2, (byte) 0xff}, null).get("format"));
    }

    // ---------- 역할 (S5-11) ----------

    @Test
    void viewerCannotMutate() {
        List<String> mutating = List.of("/api/catalog/apply", "/api/catalog/partitions", "/api/catalog/reload", "/api/acls/apply",
                "/api/sites", "/api/sites/HHI-D01-P03/stop", "/api/sites/HHI-D01-P03/resume", "/api/install/apply",
                "/api/alerts/1/ack", "/api/alerts/evaluate", "/api/schemas/sync", "/api/anything/new");
        for (String p : mutating) {
            for (String method : List.of("POST", "PUT", "DELETE", "PATCH")) {
                assertFalse(RoleRules.allowed("viewer", method, p), method + " " + p);
            }
        }
        for (String p : List.of("/api/overview", "/api/groups", "/api/groups/g1/lag", "/api/schemas", "/api/alerts", "/api/audit", "/api/topics")) {
            assertTrue(RoleRules.allowed("viewer", "GET", p), p);
        }
        // 표의 최소 역할
        assertFalse(RoleRules.allowed("viewer", "GET", "/api/records"));
        assertFalse(RoleRules.allowed("viewer", "GET", "/api/sites"));
        assertFalse(RoleRules.allowed("viewer", "GET", "/api/sites/HHI-D01-P03/package"));
        assertFalse(RoleRules.allowed("viewer", "GET", "/api/dlq/summary"));
        assertTrue(RoleRules.allowed("operator", "GET", "/api/records"));
        assertTrue(RoleRules.allowed("operator", "POST", "/api/sites"));
        assertTrue(RoleRules.allowed("operator", "POST", "/api/alerts/1/ack"));
        assertFalse(RoleRules.allowed("operator", "POST", "/api/catalog/apply"));
        assertFalse(RoleRules.allowed("operator", "GET", "/api/catalog/diff"));
        assertFalse(RoleRules.allowed("operator", "POST", "/api/acls/apply"));
        assertFalse(RoleRules.allowed("operator", "GET", "/api/install/check"));
        assertTrue(RoleRules.allowed("admin", "POST", "/api/catalog/apply"));
        assertTrue(RoleRules.allowed("admin", "POST", "/api/install/apply"));
        assertEquals("admin", RoleRules.top(List.of("ROLE_viewer", "ROLE_operator", "ROLE_admin")));
        assertEquals("viewer", RoleRules.top(List.of()));
    }

    // ---------- 콘솔에는 프로듀서가 없다 (스펙 05 §5) ----------

    @Test
    void consoleHasNoProducerCodePath() throws Exception {
        Path src = Path.of("src/main/java");
        assertTrue(Files.isDirectory(src), "테스트는 모듈 디렉터리에서 실행된다");
        try (Stream<Path> files = Files.walk(src)) {
            for (Path f : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                String code = Files.readString(f).replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("//.*", "");
                assertFalse(code.contains("KafkaProducer") || code.contains("clients.producer") || code.contains("ProducerRecord"),
                        "콘솔은 어떤 토픽에도 쓰지 않는다: " + f);
            }
        }
    }
}
