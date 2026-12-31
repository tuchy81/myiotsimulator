package com.myiot.kafkaconsole;

import static org.junit.jupiter.api.Assertions.*;

import com.myiot.contracts.KafkaHeaderNames;
import com.myiot.contracts.payload.Quality;
import com.myiot.contracts.sparkplug.SparkplugCodec;
import com.myiot.kafkaconsole.auth.RoleRules;
import com.myiot.kafkaconsole.catalog.CatalogService;
import com.myiot.kafkaconsole.monitor.AdminUseLog;
import com.myiot.kafkaconsole.monitor.CertRules;
import com.myiot.kafkaconsole.monitor.UsageRules;
import com.myiot.kafkaconsole.ops.ConfirmTokens;
import com.myiot.kafkaconsole.ops.OffsetResetRules;
import com.myiot.kafkaconsole.ops.PurgeRules;
import com.myiot.kafkaconsole.ops.RetireRules;
import com.myiot.kafkaconsole.ops.TraceRules;
import com.myiot.kafkaconsole.site.SiteRules;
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
        // v2.2: 헤더 contentType 이 Protobuf 이면 Protobuf StdRecord 로 푼다 (INTERFACES-v2.2 §6)
        byte[] pb = com.myiot.contracts.std.StdRecord.newBuilder().setAssetId("AST-000731").setMetricId("WELD_CURRENT").setTsMs(5)
                .setD(245.5).setQuality("GOOD").build().toByteArray();
        Map<String, Object> std = RecordDecoder.decode("iiot.std.HHI-D01-P03",
                Map.of(RecordDecoder.STD_CONTENT_TYPE_HEADER, "application/x-protobuf;type=hd.iiot.std.v1.StdRecord"), pb, null);
        assertEquals("std-protobuf", std.get("format"));
        assertEquals(245.5, ((Map<?, ?>) std.get("value")).get("value"));
        assertEquals("AST-000731", ((Map<?, ?>) std.get("value")).get("asset_id"));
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

    // ---------- 콘솔이 쓰는 경로는 하나뿐이다 (스펙 05 §5, §6.6) ----------

    @Test
    void onlyProducePathIsBirthTombstoneAsMaint() throws Exception {
        Path src = Path.of("src/main/java");
        assertTrue(Files.isDirectory(src), "테스트는 모듈 디렉터리에서 실행된다");
        int writers = 0;
        try (Stream<Path> files = Files.walk(src)) {
            for (Path f : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                String code = Files.readString(f).replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("//.*", "");
                boolean produces = code.contains("KafkaProducer") || code.contains("clients.producer") || code.contains("ProducerRecord");
                if (!f.getFileName().toString().equals("BirthTombstoneWriter.java")) {
                    assertFalse(produces, "콘솔은 BirthTombstoneWriter 밖에서는 어떤 토픽에도 쓰지 않는다: " + f);
                    continue;
                }
                writers++;
                assertTrue(produces);
                // 토픽은 계약 라이브러리의 birth 토픽뿐이고, 값은 빈 값뿐이고, 계정은 kafka-console-maint 뿐이다
                assertTrue(code.contains("KafkaTopics.birth(site)"));
                assertEquals(1, code.split("new ProducerRecord", -1).length - 1, "기록하는 곳은 한 군데");
                assertTrue(code.contains("new ProducerRecord<>(topic, k.partition(), k.key(), (byte[]) null)"), "빈 값만 쓴다");
                assertTrue(code.contains("clients.maintProps("));
                assertFalse(code.contains("cmdRequest") || code.contains("cmd.request") || code.contains("adminCert") || code.contains("viewerCert"));
            }
        }
        assertEquals(1, writers);
    }

    // ---------- v1.1 역할 (스펙 05 §6.2, §6.5, §6.6) ----------

    @Test
    void newEndpointsRequireTheRightRole() {
        record E(String method, String path, String role) {}
        List<E> list = List.of(
                new E("GET", "/api/cluster/diff", "admin"), new E("POST", "/api/cluster/diff/revert", "admin"),
                new E("GET", "/api/cluster/info", "admin"), new E("GET", "/api/topics/usage", "viewer"),
                new E("DELETE", "/api/topics/manual.test", "admin"), new E("DELETE", "/api/sites/HHI-D01-P03", "admin"),
                new E("POST", "/api/groups/c09-x/offsets/preview", "admin"), new E("POST", "/api/groups/c09-x/offsets/reset", "admin"),
                new E("POST", "/api/dlq/purge", "admin"), new E("POST", "/api/unmapped/purge", "admin"),
                new E("POST", "/api/edges/HHI-D01-P03/WELD-EDGE-012/retire", "admin"), new E("GET", "/api/trace", "operator"));
        assertEquals(12, list.size());      // 표의 11줄 (purge 는 한 줄에 두 경로)
        for (E e : list) {
            assertEquals(e.role(), RoleRules.requiredRole(e.method(), e.path()), e.method() + " " + e.path());
            for (String r : RoleRules.RANK) {
                assertEquals(RoleRules.RANK.indexOf(r) >= RoleRules.RANK.indexOf(e.role()), RoleRules.allowed(r, e.method(), e.path()), r + " " + e.path());
            }
        }
        // 운영 조작은 operator 도 못 한다. 기존 화면의 역할은 그대로
        assertFalse(RoleRules.allowed("operator", "POST", "/api/dlq/purge"));
        assertTrue(RoleRules.allowed("operator", "GET", "/api/dlq/summary"));
        assertTrue(RoleRules.allowed("operator", "POST", "/api/sites/HHI-D01-P03/stop"));
        assertTrue(RoleRules.allowed("viewer", "GET", "/api/groups/c09-x/lag"));
    }

    // ---------- 오프셋 재설정 (§6.6, S5-16·17) ----------

    @Test
    void offsetResetGuards() {
        assertEquals("BRIDGE_GROUP", OffsetResetRules.problemCode("bridge-HHI-D01-P03", 0));
        assertEquals("BRIDGE_GROUP", OffsetResetRules.problemCode("bridge-HHI-D01-P03", 2), "멤버가 있든 없든 bridge-* 는 대상이 아니다");
        assertEquals("GROUP_ACTIVE", OffsetResetRules.problemCode("c09-ingest-raw", 1));
        assertEquals("GROUP_ACTIVE", OffsetResetRules.problemCode("c09-ingest-raw", 3));
        assertNull(OffsetResetRules.problemCode("c09-ingest-raw", 0));
        assertNull(OffsetResetRules.problemCode("my-bridge-group", 0), "접두어만 본다");
        assertEquals("GROUP_REQUIRED", OffsetResetRules.problemCode(" ", 0));
        assertTrue(OffsetResetRules.problemMessage("GROUP_ACTIVE", "g", 3).contains("3명"));
    }

    @Test
    void offsetResetPreviewArithmetic() {
        // 뒤로: 커밋 900 → 400 이면 500건을 다시 읽는다
        OffsetResetRules.Plan back = OffsetResetRules.plan(900, 100, 1000, 400);
        assertEquals(400, back.target());
        assertEquals(500, back.reread());
        assertEquals(0, back.skipped());
        // 앞으로: 커밋 400 → 900 이면 500건을 건너뛴다 (유실)
        OffsetResetRules.Plan fwd = OffsetResetRules.plan(400, 100, 1000, 900);
        assertEquals(0, fwd.reread());
        assertEquals(500, fwd.skipped());
        // 요청한 위치가 보존 삭제된 구간이면 남아 있는 처음으로, 끝을 넘으면 끝으로 맞춘다
        assertEquals(100, OffsetResetRules.plan(900, 100, 1000, 0).target());
        assertEquals(800, OffsetResetRules.plan(900, 100, 1000, 0).reread());
        assertEquals(1000, OffsetResetRules.plan(900, 100, 1000, 5000).target());
        assertEquals(100, OffsetResetRules.plan(900, 100, 1000, 5000).skipped());
        // 제자리
        OffsetResetRules.Plan same = OffsetResetRules.plan(900, 100, 1000, 900);
        assertEquals(0, same.reread() + same.skipped());
        // 커밋 위치가 이미 지워진 구간(50 < begin 100)이면 실제로 읽을 수 있는 100 부터 센다
        assertEquals(0, OffsetResetRules.plan(50, 100, 1000, 100).reread());
        assertEquals(300, OffsetResetRules.plan(50, 100, 1000, 400).skipped());
    }

    // ---------- 레코드 삭제 범위 (§6.6, S5-18) ----------

    @Test
    void purgeOnlyDlqAndUnmappedBeforeATime() {
        String site = "HHI-D01-P03";
        assertNull(PurgeRules.problem("dlq", site, null, NOW - 1, NOW));
        assertNull(PurgeRules.problem("unmapped", site, null, NOW, NOW));
        assertNull(PurgeRules.problem("dlq", site, "iiot.dlq." + site, NOW - 1, NOW));
        assertEquals("iiot.dlq." + site, PurgeRules.topicFor("dlq", site, null));
        assertEquals("iiot.unmapped." + site, PurgeRules.topicFor("unmapped", site, null));
        // 그 밖의 토픽은 삭제할 수 없다
        for (String t : List.of("iiot.raw." + site, "iiot.std." + site, "iiot.device.birth." + site, "iiot.cmd.request." + site,
                "iiot.device.lifecycle", "iiot.cmd.audit", "__consumer_offsets", "iiot.dlq.", "iiot.dlqx." + site, "manual.test")) {
            assertNotNull(PurgeRules.problem("dlq", site, t, NOW - 1, NOW), t);
            assertFalse(PurgeRules.purgeable(t), t);
        }
        assertTrue(PurgeRules.purgeable("iiot.dlq." + site) && PurgeRules.purgeable("iiot.unmapped." + site));
        // 종류·사이트가 맞지 않는 토픽, 미래 시각, 빠진 값
        assertNotNull(PurgeRules.problem("dlq", site, "iiot.unmapped." + site, NOW - 1, NOW));
        assertNotNull(PurgeRules.problem("dlq", site, "iiot.dlq.HHI-D01-P04", NOW - 1, NOW));
        assertNotNull(PurgeRules.problem("dlq", site, null, NOW + 1, NOW), "지정 시각 이전만");
        assertNotNull(PurgeRules.problem("dlq", site, null, null, NOW));
        assertNotNull(PurgeRules.problem("dlq", null, null, NOW - 1, NOW));
    }

    // ---------- 폐기 엣지 키 정리 (§6.6, S5-19) ----------

    @Test
    void retireEdgeOnlyAfterSevenIdleDays() {
        long week = 7 * 86_400_000L;
        assertNull(RetireRules.problem(NOW - week, true, NOW, week));
        assertNull(RetireRules.problem(NOW - week - 1, true, NOW, week));
        assertNull(RetireRules.problem(null, true, NOW, week), "보존 기간(7일)이 지나 사건이 남아 있지 않은 엣지");
        assertNotNull(RetireRules.problem(NOW - week + 1, true, NOW, week));
        assertNotNull(RetireRules.problem(NOW - 60_000, true, NOW, week));
        assertNotNull(RetireRules.problem(null, false, NOW, week), "다 읽지 못했으면 사건이 없다고 말할 수 없다");
        // 그 엣지의 key 만: 엣지, 엣지/장치
        assertTrue(RetireRules.keyOfEdge("WELD-EDGE-012", "WELD-EDGE-012"));
        assertTrue(RetireRules.keyOfEdge("WELD-EDGE-012/PLC-03", "WELD-EDGE-012"));
        assertFalse(RetireRules.keyOfEdge("WELD-EDGE-0123/PLC-03", "WELD-EDGE-012"), "이름 앞부분만 같은 다른 엣지");
        assertFalse(RetireRules.keyOfEdge("WELD-EDGE-0123", "WELD-EDGE-012"));
        assertFalse(RetireRules.keyOfEdge(null, "WELD-EDGE-012"));
        assertFalse(RetireRules.keyOfEdge("X", ""));
    }

    // ---------- 키 흐름 추적 (§6.7, S5-20) ----------

    @Test
    void tracePartitionFromKeyHash() {
        String key = "WELD-EDGE-012/PLC-03";
        int expected = org.apache.kafka.common.utils.Utils.toPositive(
                org.apache.kafka.common.utils.Utils.murmur2(key.getBytes(java.nio.charset.StandardCharsets.UTF_8))) % 12;
        assertEquals(expected, TraceRules.partitionFor(key, 12));
        assertEquals(0, TraceRules.partitionFor(key, 1));
        for (String k : List.of("A", "GEN-EDGE-001/PLC-01", "GEN-EDGE-002", "한글키")) {
            int p = TraceRules.partitionFor(k, 12);
            assertTrue(p >= 0 && p < 12, k);
            assertEquals(p, TraceRules.partitionFor(k, 12), "같은 key 는 같은 파티션");
        }
        assertThrows(IllegalArgumentException.class, () -> TraceRules.partitionFor(" ", 12));
        assertThrows(IllegalArgumentException.class, () -> TraceRules.partitionFor("A", 0));
        assertEquals("WELD-EDGE-012", TraceRules.edgeOf(key));
        assertEquals("PLC-03", TraceRules.deviceOf(key));
        assertNull(TraceRules.deviceOf("WELD-EDGE-012"));
    }

    static List<TraceRules.SeqPoint> seqs(int... s) {
        List<TraceRules.SeqPoint> l = new java.util.ArrayList<>();
        for (int i = 0; i < s.length; i++) l.add(new TraceRules.SeqPoint(1000L * i, s[i]));
        return l;
    }

    @Test
    void traceSeqGaps() {
        assertTrue(TraceRules.seqGaps(seqs(1, 2, 3, 4), null, null).isEmpty());
        // 5 → 8: 두 건이 비었다
        assertEquals(List.of(new TraceRules.Gap(2, 2)), TraceRules.seqGaps(seqs(4, 5, 8, 9), null, null));
        // 255 다음은 0
        assertTrue(TraceRules.seqGaps(seqs(254, 255, 0, 1), null, null).isEmpty());
        assertEquals(List.of(new TraceRules.Gap(1, 1)), TraceRules.seqGaps(seqs(255, 1), null, null));
        // 같은 엣지의 헬스 메시지가 그 사이에 seq 6 을 썼다면 건너뛴 것이 아니다
        List<TraceRules.SeqPoint> health = List.of(new TraceRules.SeqPoint(1500, 6));
        assertTrue(TraceRules.seqGaps(seqs(4, 5, 7, 8), health, null).isEmpty());
        // 시간이 맞지 않거나 seq 가 범위 밖이면 채워 주지 않는다
        assertEquals(1, TraceRules.seqGaps(seqs(4, 5, 7, 8), List.of(new TraceRules.SeqPoint(9000, 6)), null).size());
        assertEquals(1, TraceRules.seqGaps(seqs(4, 5, 7, 8), List.of(new TraceRules.SeqPoint(1500, 9)), null).size());
        // 일부만 설명되면 남은 만큼 표시
        assertEquals(List.of(new TraceRules.Gap(2, 1)), TraceRules.seqGaps(seqs(4, 5, 8), health, null));
        // BIRTH 는 seq 를 다시 시작한다
        assertTrue(TraceRules.seqGaps(seqs(40, 41, 1, 2), null, java.util.Set.of(2)).isEmpty());
        assertEquals(1, TraceRules.seqGaps(seqs(40, 41, 1, 2), null, null).size());
        assertEquals(TraceRules.parseSeq("300"), Integer.valueOf(44));
        assertNull(TraceRules.parseSeq("x"));
        // 추적 결과의 레코드 줄에는 메트릭 이름·값이 들어갈 자리가 없다
        for (String banned : List.of("value", "metrics", "name", "alias", "headers", "birth")) assertFalse(TraceRules.RECORD_FIELDS.contains(banned), banned);
    }

    // ---------- 경보 기준 (§6.4) ----------

    @Test
    void certExpiryFromThirtyDaysBefore() {
        long day = CertRules.DAY_MS;
        assertEquals("OK", CertRules.state(NOW + 31 * day, NOW, 30));
        assertEquals("WARN", CertRules.state(NOW + 30 * day, NOW, 30), "30일 전부터");
        assertEquals("WARN", CertRules.state(NOW + 2 * day, NOW, 30));
        assertEquals("WARN", CertRules.state(NOW + 1, NOW, 30));
        assertEquals("EXPIRED", CertRules.state(NOW, NOW, 30));
        assertEquals("EXPIRED", CertRules.state(NOW - day, NOW, 30));
        assertEquals(30, CertRules.daysLeft(NOW + 30 * day, NOW));
        assertEquals(1, CertRules.daysLeft(NOW + 2 * day - 1, NOW));
        assertEquals(-1, CertRules.daysLeft(NOW - 1, NOW));
    }

    @Test
    void topicSizeSurgeOverTwiceTheSevenDayAverage() {
        assertFalse(UsageRules.surge(2_000_000, 1_000_000.0, 24, 24, 1_000_000), "정확히 2배는 초과가 아니다");
        assertTrue(UsageRules.surge(2_000_001, 1_000_000.0, 24, 24, 1_000_000));
        assertFalse(UsageRules.surge(5_000_000, 1_000_000.0, 23, 24, 1_000_000), "표본이 모자라면 판단하지 않는다");
        assertFalse(UsageRules.surge(900_000, 100_000.0, 24, 24, 1_000_000), "작은 토픽은 보지 않는다");
        assertFalse(UsageRules.surge(5_000_000, null, 24, 24, 1_000_000));
        assertTrue(UsageRules.surge(5_000_000, 0.0, 24, 24, 1_000_000), "비어 있던 토픽이 갑자기 찬 경우");
        assertEquals(2.5, UsageRules.ratio(2_500_000, 1_000_000.0));
        assertNull(UsageRules.ratio(1, 0.0));
    }

    @Test
    void adminUseIsDetectedOutsideAuditedConsoleSessions() {
        String line = "2026-12-01T03:04:05.678+0000 Principal = User:iiot-kafka-admin is Allowed operation = CREATE from host = 172.20.0.5 "
                + "on resource = Topic:LITERAL:manual.test for request = CreateTopics with resourceRefCount = 1 based on rule SuperUser";
        AdminUseLog.Line l = AdminUseLog.parse(line);
        assertNotNull(l);
        assertEquals("iiot-kafka-admin", l.principal());
        assertEquals("172.20.0.5", l.host());
        assertEquals("CreateTopics", l.request());
        assertEquals("CREATE", l.operation());
        assertEquals("Topic:LITERAL:manual.test", l.resource());
        assertTrue(l.allowed());
        assertEquals(java.time.OffsetDateTime.parse("2026-12-01T03:04:05.678Z").toInstant().toEpochMilli(), l.ts());
        assertNull(AdminUseLog.parse("[2026-12-01 03:04:05,678] INFO something else"));
        assertNull(AdminUseLog.parse(null));
        long t = l.ts();
        List<String> console = List.of("172.20.0.9");
        List<AdminUseLog.Session> open = List.of(new AdminUseLog.Session(t - 1000, t + 1000));
        // 콘솔의 주소가 아니면 콘솔이 관리자 인증서를 연 구간이어도 콘솔 밖 사용이다
        assertFalse(AdminUseLog.ownAudited(l, console, open, t + 5000, 3000));
        // 콘솔의 주소 + 연 구간 안 → 콘솔 자신의 감사된 동작
        assertTrue(AdminUseLog.ownAudited(l, List.of("172.20.0.5"), open, t + 5000, 3000));
        assertTrue(AdminUseLog.ownAudited(l, List.of("172.20.0.5"), List.of(new AdminUseLog.Session(t - 1000, null)), t + 5000, 3000), "아직 열려 있는 구간");
        // 콘솔의 주소지만 연 구간 밖 → 콘솔 밖 사용 (기록 없이 쓴 것)
        assertFalse(AdminUseLog.ownAudited(l, List.of("172.20.0.5"), List.of(new AdminUseLog.Session(t - 60_000, t - 10_000)), t + 5000, 3000));
        assertFalse(AdminUseLog.ownAudited(l, List.of("172.20.0.5"), List.of(), t + 5000, 3000));
    }

    // ---------- 사이트 폐기 (§6.3), 카탈로그 밖 토픽 삭제 (§6.6) ----------

    @Test
    void decommissionGuards() {
        long quiet = 300_000, month = 30 * 86_400_000L;
        assertNotNull(SiteRules.decommissionProblem(false, 0, null, quiet), "중지하지 않은 사이트");
        assertNotNull(SiteRules.decommissionProblem(true, 3, 600_000L, quiet), "유입이 있다");
        assertNotNull(SiteRules.decommissionProblem(true, 0, 10_000L, quiet), "마지막 레코드가 너무 최근");
        assertNull(SiteRules.decommissionProblem(true, 0, 300_000L, quiet));
        assertNull(SiteRules.decommissionProblem(true, 0, null, quiet), "레코드가 없는 사이트");
        // 가장 긴 보존 기간(30일)이 지나기 전이면 승인이 필요하다
        assertTrue(SiteRules.beforeRetentionEnd(NOW - month + 1, month, NOW));
        assertFalse(SiteRules.beforeRetentionEnd(NOW - month, month, NOW));
        assertTrue(SiteRules.beforeRetentionEnd(null, month, NOW));
        assertNotNull(SiteRules.approvalProblem(true, "admin", null));
        assertNotNull(SiteRules.approvalProblem(true, "admin", " "));
        assertNotNull(SiteRules.approvalProblem(true, "admin", "Admin"), "자기 승인은 안 된다");
        assertNull(SiteRules.approvalProblem(true, "admin", "kim.manager"));
        assertNull(SiteRules.approvalProblem(false, "admin", null), "보존 기간이 지났으면 승인 없이");
    }

    @Test
    void extraTopicDeleteNeedsApproval() {
        assertNull(CatalogService.extraTopicDeleteProblem("manual.test", false, true, "admin", "kim.manager"));
        assertNotNull(CatalogService.extraTopicDeleteProblem("iiot.cmd.result", true, true, "admin", "kim.manager"), "카탈로그 토픽");
        assertNotNull(CatalogService.extraTopicDeleteProblem("__consumer_offsets", false, true, "admin", "kim.manager"));
        assertNotNull(CatalogService.extraTopicDeleteProblem("manual.test", false, false, "admin", "kim.manager"));
        assertNotNull(CatalogService.extraTopicDeleteProblem("manual.test", false, true, "admin", null), "승인자 없음");
        assertNotNull(CatalogService.extraTopicDeleteProblem("manual.test", false, true, "admin", "admin"), "자기 승인");
    }

    @Test
    void confirmTokenIsBoundToUserOperationAndTime() {
        ConfirmTokens t = new ConfirmTokens();
        String op = "OFFSET_RESET|g|1";
        String tok = t.issue("admin", op, NOW);
        assertNotNull(t.consume(tok, "admin", "OFFSET_RESET|g|2", NOW + 1), "다른 조건에는 못 쓴다");
        assertNotNull(t.consume(tok, "admin", op, NOW + 2), "한 번 내면(틀렸어도) 없어진다");
        assertNotNull(t.consume(t.issue("admin", op, NOW), "other", op, NOW + 1), "다른 사용자");
        assertNotNull(t.consume(t.issue("admin", op, NOW), "admin", op, NOW + 5 * 60_000L + 1), "5분 뒤 만료");
        assertNull(t.consume(t.issue("admin", op, NOW), "admin", op, NOW + 1000));
        assertNotNull(t.consume(null, "admin", op, NOW));
        assertEquals("REASON_REQUIRED", code(() -> ConfirmTokens.requireReason(" ")));
        ConfirmTokens.requireReason("재처리");
    }

    // ---------- 점검 보고서 2026-12-31: B-13, X30 ③·⑤ ----------

    /** B-13: K8 미매핑은 C09 가 쓰는 unmappedMetrics 헤더(쉼표 목록)로 묶는다. 예전처럼 sourceMetric 만 보면 모두 "(메트릭 미상)" 이 된다. */
    @Test
    void unmappedSummaryGroupsByTheHeaderC09Writes() {
        assertEquals("unmappedMetrics", com.myiot.kafkaconsole.records.DlqService.UNMAPPED_METRICS);
        assertEquals(List.of("weld/voltage", "weld/wire_speed", "alias:7"),
                com.myiot.kafkaconsole.records.DlqService.groupKeys("unmapped",
                        Map.of("unmappedMetrics", "weld/voltage,weld/wire_speed, alias:7,weld/voltage", "unmappedReason", "NO_BINDING")));
        assertEquals(List.of("weld/old"), com.myiot.kafkaconsole.records.DlqService.groupKeys("unmapped", Map.of(KafkaHeaderNames.SOURCE_METRIC, "weld/old")),
                "헤더가 없는 옛 레코드는 sourceMetric");
        assertEquals(List.of(com.myiot.kafkaconsole.records.DlqService.NO_METRIC), com.myiot.kafkaconsole.records.DlqService.groupKeys("unmapped", Map.of()));
        // DLQ 는 사유 하나 (C09 는 raw 레코드 1건에 DLQ 1건, 위반 메트릭 목록은 sourceMetric 헤더)
        assertEquals(List.of("E_TYPE"), com.myiot.kafkaconsole.records.DlqService.groupKeys("dlq",
                Map.of(KafkaHeaderNames.DLQ_REASON, "E_TYPE", KafkaHeaderNames.SOURCE_METRIC, "a,b")));
        assertEquals(List.of(com.myiot.kafkaconsole.records.DlqService.NO_REASON), com.myiot.kafkaconsole.records.DlqService.groupKeys("dlq", Map.of()));
    }

    /** 경보 문구의 시각은 화면과 같은 KST 로 쓰고 시간대를 적는다 (컨테이너 시간대 UTC 와 무관). */
    @Test
    void alertTextTimesAreKstAndLabelled() {
        java.util.TimeZone before = java.util.TimeZone.getDefault();
        try {
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("UTC"));
            long t = java.time.Instant.parse("2026-12-31T07:26:27Z").toEpochMilli();
            assertEquals("2026-12-31 16:26:27 KST", com.myiot.kafkaconsole.monitor.AlertService.fmtTime(t));
            assertEquals("2027-01-01 00:00:00 KST", com.myiot.kafkaconsole.monitor.AlertService.fmtTime(java.time.Instant.parse("2026-12-31T15:00:00Z").toEpochMilli()));
        } finally {
            java.util.TimeZone.setDefault(before);
        }
    }

    /** K9: schemas 디렉터리에서는 스키마 정의만 보여 준다. 시험 벡터와 설명 문서는 스키마가 아니다. */
    @Test
    void schemaListSkipsTestVectorsAndDocs() {
        Path dir = Path.of("/schemas");
        assertTrue(com.myiot.kafkaconsole.schema.SchemaController.isSchemaFile(dir, dir.resolve("edge-config.schema.json")));
        assertTrue(com.myiot.kafkaconsole.schema.SchemaController.isSchemaFile(dir, dir.resolve("proto/std_record.proto")));
        assertFalse(com.myiot.kafkaconsole.schema.SchemaController.isSchemaFile(dir, dir.resolve("test-vectors/edge-config/valid-01.json")));
        assertFalse(com.myiot.kafkaconsole.schema.SchemaController.isSchemaFile(dir, dir.resolve("test-vectors/x.schema.json")));
        assertFalse(com.myiot.kafkaconsole.schema.SchemaController.isSchemaFile(dir, dir.resolve("connector-schema-profile-v1.md")));
        // 허브 C09 가 iiot.std 에 쓰는 Protobuf StdRecord 의 디스크립터가 계약 라이브러리에 있다 (K9 가 보여 준다)
        assertTrue(com.myiot.contracts.std.StdRecord.getDescriptor().getFile().toProto().toString().contains("StdRecord"));
    }
}
