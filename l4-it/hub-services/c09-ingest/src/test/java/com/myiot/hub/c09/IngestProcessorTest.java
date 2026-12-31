package com.myiot.hub.c09;

import static org.junit.jupiter.api.Assertions.*;

import com.myiot.contracts.KafkaHeaderNames;
import com.myiot.contracts.payload.Quality;
import com.myiot.contracts.sparkplug.SparkplugCodec;
import com.myiot.contracts.std.StdRecord;
import com.myiot.hub.common.HubHeaders;
import com.myiot.hub.common.RegistryChange;
import com.myiot.hub.common.StdCodec;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;
import java.util.function.Predicate;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.Headers;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.eclipse.tahu.protobuf.SparkplugBProto.DataType;
import org.eclipse.tahu.protobuf.SparkplugBProto.Payload;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** C09 규칙 단위 시험 (B09): alias 복원, ts 시점 바인딩, unmapped·DLQ 분기(레코드당 DLQ 1건), 등록 이벤트·늦은 BIRTH 재처리, is_historical 캐시 제외. */
class IngestProcessorTest {
    static final String SITE = "HHI-D01-P03", EDGE = "WELD-EDGE-012", DEV = "PLC-03", KEY = EDGE + "/" + DEV;
    static final String RAW = "iiot.raw." + SITE, BIRTH = "iiot.device.birth." + SITE, UNMAPPED = "iiot.unmapped." + SITE;
    static final long NOW = 1_798_000_000_000L;

    AliasTable aliases;
    BindingIndex index;
    LatestCache latest;
    IngestProcessor proc;

    static Binding binding(long id, String tag, String asset, String metric, long from, Long to) {
        return new Binding(id, SITE, EDGE, DEV, tag, asset, metric, "A", "Double", from, to);
    }

    @BeforeEach
    void setUp() {
        aliases = new AliasTable();
        index = new BindingIndex();
        latest = new LatestCache();
        proc = new IngestProcessor(aliases, index, latest, () -> NOW);
        index.replace(List.of(binding(1, "weld/current", "AST-000731", "WELD_CURRENT", 0, null)), NOW);
    }

    static Headers headers(String type) {
        RecordHeaders h = new RecordHeaders();
        HubHeaders.put(h, KafkaHeaderNames.SITE, SITE);
        HubHeaders.put(h, KafkaHeaderNames.EDGE_NODE_ID, EDGE);
        HubHeaders.put(h, KafkaHeaderNames.DEVICE_ID, DEV);
        HubHeaders.put(h, KafkaHeaderNames.MSG_TYPE, type);
        HubHeaders.put(h, KafkaHeaderNames.CONTRACT_VER, "2.0");
        HubHeaders.put(h, KafkaHeaderNames.JID, "1001-1002");
        return h;
    }

    static byte[] dbirth() {
        var m1 = Payload.Metric.newBuilder().setName("weld/current").setAlias(1).setTimestamp(1000)
                .setProperties(SparkplugCodec.properties(Quality.GOOD, "A"));
        var m2 = Payload.Metric.newBuilder().setName("weld/voltage").setAlias(2).setTimestamp(1000);
        return Payload.newBuilder().setSeq(0).setTimestamp(1000)
                .addMetrics(SparkplugCodec.setValue(m1, DataType.Float, 240f))
                .addMetrics(SparkplugCodec.setValue(m2, DataType.Float, 20f)).build().toByteArray();
    }

    /** DDATA: alias 만, datatype 없음 (BIRTH 의 datatype 을 써야 한다). */
    static byte[] ddata(long alias, long ts, float v, boolean historical) {
        var m = Payload.Metric.newBuilder().setAlias(alias).setTimestamp(ts).setIsHistorical(historical).setFloatValue(v);
        return Payload.newBuilder().setSeq(1).setTimestamp(ts).addMetrics(m).build().toByteArray();
    }

    static List<String> topics(IngestProcessor.Result r) {
        return r.out.stream().map(ProducerRecord::topic).toList();
    }

    static String h(ProducerRecord<String, byte[]> r, String name) {
        return HubHeaders.get(r.headers(), name);
    }

    // ---------- alias 복원 ----------

    @Test
    void aliasIsRestoredFromBirthTopic() {
        proc.onBirth(BIRTH, KEY, dbirth());                        // compact birth 토픽에서 먼저 표를 만든다
        IngestProcessor.Result r = proc.onRaw(RAW, 0, 10, KEY, ddata(1, 2000, 245f, false), headers("DDATA"));
        assertEquals(List.of("iiot.std." + SITE), topics(r));
        StdRecord s = StdCodec.decode(r.out.get(0).value(), h(r.out.get(0), HubHeaders.CONTENT_TYPE));
        assertEquals("weld/current", s.getSourceMetric());
        assertEquals("AST-000731", s.getAssetId());
        assertEquals("AST-000731", r.out.get(0).key(), "key = asset_id");
        assertEquals(245.0, s.getD(), 1e-6, "datatype 없는 DDATA 는 BIRTH 의 Float 로 풀고 Double 메트릭으로 맞춘다");
        assertEquals(2000, s.getTsMs());
        assertEquals("A", s.getUnit());
        assertEquals("GOOD", s.getQuality());
        assertEquals(HubHeaders.STD_PROTOBUF, h(r.out.get(0), HubHeaders.CONTENT_TYPE));
        // 빈 값(폐기 엣지 키 정리)은 표를 지운다 → BIRTH 를 못 본 것과 같다
        proc.onBirth(BIRTH, KEY, null);
        IngestProcessor.Result r2 = proc.onRaw(RAW, 0, 11, KEY, ddata(1, 3000, 1f, false), headers("DDATA"));
        assertEquals(List.of(UNMAPPED), topics(r2));
        assertEquals(IngestProcessor.NO_BIRTH, h(r2.out.get(0), HubHeaders.UNMAPPED_REASON));
    }

    @Test
    void dbirthOnRawAlsoFillsAliasesAndEmitsBirthValues() {
        IngestProcessor.Result r = proc.onRaw(RAW, 0, 1, KEY, dbirth(), headers("DBIRTH"));
        // weld/current 는 바인딩 있음 → std, weld/voltage 는 없음 → unmapped (DLQ 아님)
        assertEquals(List.of("iiot.std." + SITE, UNMAPPED), topics(r));
        assertTrue(aliases.hasDevice(SITE, KEY));
        assertEquals(1, r.unmappedMetrics);
        assertEquals("weld/voltage", h(r.out.get(1), HubHeaders.UNMAPPED_METRICS));
        assertEquals(IngestProcessor.NO_BINDING, h(r.out.get(1), HubHeaders.UNMAPPED_REASON));
        assertEquals("1001-1002", h(r.out.get(1), KafkaHeaderNames.JID), "원본 헤더 유지");
        assertEquals(RAW, h(r.out.get(1), KafkaHeaderNames.SOURCE_TOPIC));
        assertEquals("1", h(r.out.get(1), KafkaHeaderNames.SOURCE_OFFSET));
    }

    // ---------- ts 시점 바인딩 ----------

    @Test
    void bindingIsChosenAtRecordTimestamp() {
        // 자산 이동: ts < 5000 은 AST-000731, 5000 이후는 AST-000999. [5000, ...) 의 앞쪽 경계는 포함
        index.replace(List.of(binding(1, "weld/current", "AST-000731", "WELD_CURRENT", 0, 5000L),
                binding(2, "weld/current", "AST-000999", "WELD_CURRENT", 5000, 9000L)), NOW);
        proc.onBirth(BIRTH, KEY, dbirth());
        assertEquals("AST-000731", stdOf(proc.onRaw(RAW, 0, 1, KEY, ddata(1, 4999, 1f, false), headers("DDATA"))).getAssetId());
        assertEquals("AST-000999", stdOf(proc.onRaw(RAW, 0, 2, KEY, ddata(1, 5000, 1f, false), headers("DDATA"))).getAssetId());
        assertEquals("AST-000999", stdOf(proc.onRaw(RAW, 0, 3, KEY, ddata(1, 8999, 1f, false), headers("DDATA"))).getAssetId());
        // 유효기간 밖(9000 이후)은 미매핑
        IngestProcessor.Result out = proc.onRaw(RAW, 0, 4, KEY, ddata(1, 9000, 1f, false), headers("DDATA"));
        assertEquals(List.of(UNMAPPED), topics(out));
        // 재전송된 과거 값도 그 시점의 바인딩을 쓴다 (지금 바인딩이 아니라)
        assertEquals("AST-000731", stdOf(proc.onRaw(RAW, 0, 5, KEY, ddata(1, 100, 1f, true), headers("DDATA"))).getAssetId());
    }

    static StdRecord stdOf(IngestProcessor.Result r) {
        assertEquals(1, r.std.size(), r.out.toString());
        return r.std.get(0);
    }

    // ---------- DLQ 는 계약 위반만 ----------

    @Test
    void contractViolationsGoToDlqWithHeaders() {
        IngestProcessor.Result bad = proc.onRaw(RAW, 2, 77, KEY, new byte[] {(byte) 0xff, 1, 2}, headers("DDATA"));
        assertEquals(List.of("iiot.dlq." + SITE), topics(bad));
        ProducerRecord<String, byte[]> d = bad.out.get(0);
        assertEquals(IngestProcessor.E_DECODE, h(d, KafkaHeaderNames.DLQ_REASON));
        assertEquals(String.valueOf(NOW), h(d, KafkaHeaderNames.DLQ_TS));
        assertEquals(RAW, h(d, KafkaHeaderNames.SOURCE_TOPIC));
        assertEquals("2", h(d, KafkaHeaderNames.SOURCE_PARTITION));
        assertEquals("77", h(d, KafkaHeaderNames.SOURCE_OFFSET));
        assertNotNull(h(d, KafkaHeaderNames.DLQ_DETAIL));
        assertArrayEquals(new byte[] {(byte) 0xff, 1, 2}, d.value(), "원본 바이트 그대로");
        assertEquals(KEY, d.key(), "원본 키");

        Headers noDevice = headers("DDATA");
        noDevice.remove(KafkaHeaderNames.DEVICE_ID);
        assertEquals(IngestProcessor.E_HEADER, h(proc.onRaw(RAW, 0, 1, KEY, dbirth(), noDevice).out.get(0), KafkaHeaderNames.DLQ_REASON));
        assertEquals(IngestProcessor.E_HEADER, h(proc.onRaw(RAW, 0, 1, "OTHER/PLC-03", dbirth(), headers("DDATA")).out.get(0), KafkaHeaderNames.DLQ_REASON));
        assertEquals(IngestProcessor.E_MSG_TYPE, h(proc.onRaw(RAW, 0, 1, KEY, dbirth(), headers("NDATA")).out.get(0), KafkaHeaderNames.DLQ_REASON));
        Headers v9 = headers("DDATA");
        v9.remove(KafkaHeaderNames.CONTRACT_VER);
        HubHeaders.put(v9, KafkaHeaderNames.CONTRACT_VER, "9.0");
        assertEquals(IngestProcessor.E_CONTRACT_VER, h(proc.onRaw(RAW, 0, 1, KEY, dbirth(), v9).out.get(0), KafkaHeaderNames.DLQ_REASON));

        // 메트릭 단위 위반: 원본은 DLQ 에 한 번(sourceMetric 헤더), 나머지 메트릭은 정상 처리
        var badName = Payload.Metric.newBuilder().setName("Weld Current!").setTimestamp(1000);
        var good = Payload.Metric.newBuilder().setName("weld/current").setTimestamp(1000);
        byte[] mixed = Payload.newBuilder().setTimestamp(1000).addMetrics(SparkplugCodec.setValue(badName, DataType.Float, 1f))
                .addMetrics(SparkplugCodec.setValue(good, DataType.Float, 2f)).build().toByteArray();
        IngestProcessor.Result mr = proc.onRaw(RAW, 0, 9, KEY, mixed, headers("DDATA"));
        assertEquals(List.of("iiot.std." + SITE, "iiot.dlq." + SITE), topics(mr));
        assertEquals(IngestProcessor.E_METRIC_NAME, h(mr.out.get(1), KafkaHeaderNames.DLQ_REASON));
        assertEquals("Weld Current!", h(mr.out.get(1), KafkaHeaderNames.SOURCE_METRIC));
        assertEquals("1", h(mr.out.get(1), HubHeaders.DLQ_METRIC_COUNT));

        // 표준 메트릭 형식과 안 맞는 값 → E_TYPE
        var str = Payload.Metric.newBuilder().setName("weld/current").setTimestamp(1000);
        byte[] s = Payload.newBuilder().addMetrics(SparkplugCodec.setValue(str, DataType.String, "abc")).build().toByteArray();
        assertEquals(IngestProcessor.E_TYPE, h(proc.onRaw(RAW, 0, 1, KEY, s, headers("DDATA")).out.get(0), KafkaHeaderNames.DLQ_REASON));
        // 시각 없음 → E_NO_TIMESTAMP
        var nots = Payload.Metric.newBuilder().setName("weld/current");
        byte[] n = Payload.newBuilder().addMetrics(SparkplugCodec.setValue(nots, DataType.Float, 1f)).build().toByteArray();
        assertEquals(IngestProcessor.E_NO_TIMESTAMP, h(proc.onRaw(RAW, 0, 1, KEY, n, headers("DDATA")).out.get(0), KafkaHeaderNames.DLQ_REASON));
    }

    /** B-12: 위반 메트릭이 여럿이어도 raw 레코드 1건에 DLQ 1건. 헤더에 위반 메트릭 목록과 사유. 헤더 contractVer 없음은 통과. */
    @Test
    void oneDlqRecordPerRawRecordListsEveryViolatingMetric() {
        var badName = Payload.Metric.newBuilder().setName("Weld Current!").setTimestamp(1000);
        var badType = Payload.Metric.newBuilder().setName("weld/current").setTimestamp(1000);
        var noTs = Payload.Metric.newBuilder().setName("weld/voltage");
        var good = Payload.Metric.newBuilder().setName("weld/current").setTimestamp(2000);
        byte[] raw = Payload.newBuilder()
                .addMetrics(SparkplugCodec.setValue(badName, DataType.Float, 1f))
                .addMetrics(SparkplugCodec.setValue(badType, DataType.String, "abc"))
                .addMetrics(SparkplugCodec.setValue(noTs, DataType.Float, 3f))
                .addMetrics(SparkplugCodec.setValue(good, DataType.Float, 2f)).build().toByteArray();
        Headers noVer = headers("DDATA");
        noVer.remove(KafkaHeaderNames.CONTRACT_VER);                 // 헤더가 없으면 계약 버전 검사를 건너뛴다
        IngestProcessor.Result r = proc.onRaw(RAW, 1, 42, KEY, raw, noVer);
        assertEquals(List.of("iiot.std." + SITE, "iiot.dlq." + SITE), topics(r), "위반 3개여도 DLQ 는 1건");
        assertEquals(List.of(IngestProcessor.E_METRIC_NAME), r.dlqReasons, "건수는 레코드 단위");
        assertEquals(3, r.dlqMetrics);
        ProducerRecord<String, byte[]> d = r.out.get(1);
        assertArrayEquals(raw, d.value(), "원본 바이트는 한 번만");
        assertEquals(IngestProcessor.E_METRIC_NAME, h(d, KafkaHeaderNames.DLQ_REASON), "첫 위반의 사유");
        assertEquals("Weld Current!,weld/current,weld/voltage", h(d, KafkaHeaderNames.SOURCE_METRIC));
        assertEquals("3", h(d, HubHeaders.DLQ_METRIC_COUNT));
        String detail = h(d, KafkaHeaderNames.DLQ_DETAIL);
        assertTrue(detail.contains("weld/current: E_TYPE") && detail.contains("weld/voltage: E_NO_TIMESTAMP")
                && detail.contains("Weld Current!: E_METRIC_NAME"), detail);
        assertEquals("42", h(d, KafkaHeaderNames.SOURCE_OFFSET));
        assertEquals(1, r.std.size(), "위반이 아닌 메트릭은 그대로 std");
    }

    /** C14 시계열 첫 값이 null 이던 원인: DBIRTH 의 값 없는 메트릭은 정의일 뿐이라 값으로 내지 않는다. */
    @Test
    void nullValuedBirthMetricsAreDefinitionsOnly() {
        var m1 = Payload.Metric.newBuilder().setName("weld/current").setAlias(1).setTimestamp(1000).setDatatype(DataType.Float.getNumber()).setIsNull(true);
        var m2 = Payload.Metric.newBuilder().setName("weld/voltage").setAlias(2).setTimestamp(1000).setDatatype(DataType.Float.getNumber());
        byte[] birth = Payload.newBuilder().setSeq(0).setTimestamp(1000).addMetrics(m1).addMetrics(m2).build().toByteArray();
        IngestProcessor.Result r = proc.onRaw(RAW, 0, 1, KEY, birth, headers("DBIRTH"));
        assertTrue(r.out.isEmpty(), "std·unmapped·dlq 어디에도 내지 않는다: " + topics(r));
        assertTrue(aliases.hasDevice(SITE, KEY), "alias 표는 만든다");
        assertNull(latest.get("AST-000731", "WELD_CURRENT"));
        // 이어지는 DDATA 는 BIRTH 의 형식으로 정상 처리
        assertEquals(245.0, stdOf(proc.onRaw(RAW, 0, 2, KEY, ddata(1, 2000, 245f, false), headers("DDATA"))).getD(), 1e-6);
        // DDATA 의 null 은 "값이 null" 이라는 보고이므로 그대로 std 로 간다
        var dn = Payload.Metric.newBuilder().setAlias(1).setTimestamp(3000).setIsNull(true);
        StdRecord n = stdOf(proc.onRaw(RAW, 0, 3, KEY, Payload.newBuilder().addMetrics(dn).build().toByteArray(), headers("DDATA")));
        assertEquals(StdRecord.ValueCase.VALUE_NOT_SET, n.getValueCase());
    }

    @Test
    void missingBindingOrBirthIsUnmappedNotDlq() {
        IngestProcessor.Result r = proc.onRaw(RAW, 0, 1, KEY, ddata(7, 2000, 1f, false), headers("DDATA"));
        assertEquals(List.of(UNMAPPED), topics(r));
        assertTrue(r.dlqReasons.isEmpty());
        assertEquals(KEY, r.out.get(0).key());
        assertEquals("alias:7", h(r.out.get(0), HubHeaders.UNMAPPED_METRICS));
    }

    // ---------- is_historical 은 현재값 캐시를 갱신하지 않는다 ----------

    @Test
    void historicalValuesDoNotUpdateCurrentValueCache() {
        proc.onBirth(BIRTH, KEY, dbirth());
        proc.onRaw(RAW, 0, 1, KEY, ddata(1, 2000, 245f, false), headers("DDATA"));
        assertEquals(245.0, latest.get("AST-000731", "WELD_CURRENT").getD(), 1e-6);
        // 백필(과거·더 최근 ts 이더라도 is_historical) → std 에는 나가지만 캐시는 그대로
        IngestProcessor.Result hist = proc.onRaw(RAW, 0, 2, KEY, ddata(1, 2500, 999f, true), headers("DDATA"));
        assertEquals(1, hist.std.size());
        assertTrue(hist.std.get(0).getIsHistorical());
        assertEquals(245.0, latest.get("AST-000731", "WELD_CURRENT").getD(), 1e-6);
        // 더 오래된 실시간 값도 덮지 않는다
        proc.onRaw(RAW, 0, 3, KEY, ddata(1, 1500, 1f, false), headers("DDATA"));
        assertEquals(2000, latest.get("AST-000731", "WELD_CURRENT").getTsMs());
        proc.onRaw(RAW, 0, 4, KEY, ddata(1, 3000, 250f, false), headers("DDATA"));
        assertEquals(250.0, latest.get("AST-000731", "WELD_CURRENT").getD(), 1e-6);
    }

    // ---------- 바인딩 등록 → 미매핑 자동 재처리 ----------

    @Test
    void unmappedIsReprocessedAfterBindingRegistration() {
        proc.onBirth(BIRTH, KEY, dbirth());
        IngestProcessor.Result first = proc.onRaw(RAW, 0, 1, KEY, ddata(2, 2000, 21f, false), headers("DDATA"));   // weld/voltage, 바인딩 없음
        assertEquals(List.of(UNMAPPED), topics(first));
        ProducerRecord<String, byte[]> u = first.out.get(0);

        // 아직 바인딩이 없으면 재처리해도 아무것도 안 나간다
        assertTrue(proc.reprocess(UNMAPPED, u.key(), u.value(), u.headers(), k -> true).out.isEmpty());

        // C13 에 바인딩 등록 → 인덱스 갱신 → 재처리
        index.replace(List.of(binding(1, "weld/current", "AST-000731", "WELD_CURRENT", 0, null),
                new Binding(2, SITE, EDGE, DEV, "weld/voltage", "AST-000731", "WELD_VOLTAGE", "V", "Double", 0, null)), NOW);
        String src = BindingIndex.key(SITE, EDGE, DEV, "weld/voltage");
        assertTrue(proc.reprocess(UNMAPPED, u.key(), u.value(), u.headers(), k -> k.equals("other")).out.isEmpty(), "다른 원천의 등록은 건드리지 않는다");
        IngestProcessor.Result re = proc.reprocess(UNMAPPED, u.key(), u.value(), u.headers(), src::equals);
        assertEquals(List.of("iiot.std." + SITE), topics(re));
        assertEquals("true", h(re.out.get(0), HubHeaders.REPROCESSED));
        StdRecord s = re.std.get(0);
        assertEquals("WELD_VOLTAGE", s.getMetricId());
        assertEquals(2000, s.getTsMs(), "원래 메트릭 시각");
        assertEquals(21.0, s.getD(), 1e-6);
        assertEquals("V", s.getUnit());
    }

    @Test
    void registryChangeEventTriggersReprocessForThatSource() throws Exception {
        List<Binding> c13 = new ArrayList<>(List.of(binding(1, "weld/current", "AST-000731", "WELD_CURRENT", 0, null)));
        BindingLoader loader = new BindingLoader("http://unused", null, null) {
            @Override public List<Binding> load() { return List.copyOf(c13); }
        };
        List<Predicate<String>> triggered = new ArrayList<>();
        IngestService svc = new IngestService(null, proc, index, loader, new SimpleMeterRegistry(), "t") {
            @Override public Future<?> triggerReprocess(Predicate<String> filter, String why) {
                triggered.add(filter);
                return CompletableFuture.completedFuture(null);
            }
        };
        // asset_node 변경: 바인딩은 다시 읽지만 재처리는 없다
        svc.onRegistryChanges(List.of(new RegistryChange(1, RegistryChange.ASSET_NODE, RegistryChange.UPSERT, "AST-000731", NOW, "op", Map.of())));
        assertTrue(triggered.isEmpty());
        // metric_binding 등록 → 바인딩 다시 읽기 + 그 원천만 재처리
        c13.add(new Binding(2, SITE, EDGE, DEV, "weld/voltage", "AST-000731", "WELD_VOLTAGE", "V", "Double", 0, null));
        svc.onRegistryChanges(List.of(new RegistryChange(2, RegistryChange.METRIC_BINDING, RegistryChange.UPSERT, "2", NOW, "op",
                Map.of("site", SITE, "edgeNodeId", EDGE, "deviceId", DEV, "sourceMetric", "weld/voltage"))));
        assertEquals(2, index.size());
        assertEquals(1, triggered.size());
        assertTrue(triggered.get(0).test(BindingIndex.key(SITE, EDGE, DEV, "weld/voltage")));
        assertFalse(triggered.get(0).test(BindingIndex.key(SITE, EDGE, DEV, "weld/current")));
    }

    // ---------- B-09: BIRTH 가 늦게 온 미매핑(NO_BIRTH) 재처리 ----------

    @Test
    void lateBirthReprocessesOnlyThatDevicesNoBirthRecords() {
        // BIRTH 를 못 본 채 DDATA 가 먼저 왔다 → NO_BIRTH 미매핑, 장치를 기억한다
        IngestProcessor.Result first = proc.onRaw(RAW, 0, 1, KEY, ddata(1, 2000, 245f, false), headers("DDATA"));
        ProducerRecord<String, byte[]> u = first.out.get(0);
        assertEquals(IngestProcessor.NO_BIRTH, h(u, HubHeaders.UNMAPPED_REASON));
        assertEquals(1, proc.noBirth().size());
        assertNull(first.noBirthSince);

        // 다른 장치의 BIRTH 는 건드리지 않는다
        assertNull(proc.onBirth(BIRTH, 0, 10, EDGE + "/PLC-99", dbirth()));
        // 그 장치의 DBIRTH (birth 토픽) → 재처리 시작점(NO_BIRTH 를 처음 낸 시각)을 돌려주고 기억을 지운다
        assertEquals(Long.valueOf(NOW), proc.onBirth(BIRTH, 0, 11, KEY, dbirth()));
        assertEquals(0, proc.noBirth().size());
        assertNull(proc.onBirth(BIRTH, 0, 12, KEY, dbirth()), "같은 BIRTH 가 또 와도 다시 돌지 않는다 (NO_BIRTH 가 새로 나오기 전에는)");

        String dev = NoBirthTracker.key(SITE, KEY);
        // 다른 장치 키·NO_BINDING 레코드는 대상이 아니다
        assertTrue(proc.reprocessNoBirth(UNMAPPED, u.key(), u.value(), u.headers(), java.util.Set.of(NoBirthTracker.key(SITE, "X/Y"))).out.isEmpty());
        IngestProcessor.Result nb = proc.onRaw(RAW, 0, 2, KEY, ddata(2, 2000, 21f, false), headers("DDATA"));   // weld/voltage: 바인딩 없음
        assertEquals(IngestProcessor.NO_BINDING, h(nb.out.get(0), HubHeaders.UNMAPPED_REASON));
        assertTrue(proc.reprocessNoBirth(UNMAPPED, KEY, nb.out.get(0).value(), nb.out.get(0).headers(), java.util.Set.of(dev)).out.isEmpty());

        // 대상 레코드: 지금의 alias 표로 이름을 풀어 std 로 (원래 시각, reprocessed 표시). 다시 돌려도 같은 std → 하류 upsert 가 흡수
        IngestProcessor.Result re = proc.reprocessNoBirth(UNMAPPED, u.key(), u.value(), u.headers(), java.util.Set.of(dev));
        assertEquals(List.of("iiot.std." + SITE), topics(re));
        assertEquals("true", h(re.out.get(0), HubHeaders.REPROCESSED));
        assertEquals("weld/current", re.std.get(0).getSourceMetric());
        assertEquals(2000, re.std.get(0).getTsMs());
        assertEquals(245.0, re.std.get(0).getD(), 1e-6, "DDATA 에 형식이 없어도 BIRTH 의 Float 로 푼다");
        IngestProcessor.Result again = proc.reprocessNoBirth(UNMAPPED, u.key(), u.value(), u.headers(), java.util.Set.of(dev));
        assertEquals(re.std, again.std, "멱등: 같은 자산·메트릭·시각·값");
    }

    @Test
    void dbirthOnRawAlsoReportsPendingNoBirthAndTrackerIsBounded() {
        proc.onRaw(RAW, 0, 1, KEY, ddata(1, 2000, 245f, false), headers("DDATA"));
        IngestProcessor.Result b = proc.onRaw(RAW, 0, 2, KEY, dbirth(), headers("DBIRTH"));
        assertEquals(Long.valueOf(NOW), b.noBirthSince, "raw 의 DBIRTH 도 재처리를 건다");
        assertNull(proc.onRaw(RAW, 0, 3, KEY, dbirth(), headers("DBIRTH")).noBirthSince);

        // 한도: 장치 수와 시간 창
        NoBirthTracker t = new NoBirthTracker(1000, 2);
        t.seen(SITE, "E/A", 0);
        t.seen(SITE, "E/A", 500);
        t.seen(SITE, "E/B", 100);
        t.seen(SITE, "E/C", 200);
        assertEquals(2, t.size(), "장치 한도를 넘으면 더 기억하지 않는다");
        assertNull(t.take(SITE, "E/C", 300));
        assertEquals(Long.valueOf(0), t.take(SITE, "E/A", 900), "처음 낸 시각");
        assertNull(t.take(SITE, "E/A", 900), "한 번만");
        assertNull(t.take(SITE, "E/B", 5000), "시간 창을 넘긴 것은 자동 재처리하지 않는다");
        t.seen(SITE, "E/D", 5000);
        t.seen(SITE, "E/E", 9000);
        t.seen(SITE, "E/F", 9000);
        assertNotNull(t.take(SITE, "E/F", 9001), "한도에 닿으면 창을 넘긴 것부터 비운다");
    }

    @Test
    void serviceSchedulesNoBirthReprocessOnLateBirthFromEitherTopic() {
        List<String> scheduled = new ArrayList<>();
        IngestService svc = new IngestService(null, proc, index, null, new SimpleMeterRegistry(), "t") {
            @Override protected void scheduleNoBirthReprocess(String device, long since) {
                scheduled.add(device + "@" + since);
            }
        };
        svc.onBirthRecord(BIRTH, 0, 1, KEY, dbirth());
        assertTrue(scheduled.isEmpty(), "NO_BIRTH 가 없던 장치의 BIRTH (기동 때 birth 토픽을 처음부터 읽을 때 포함) 는 재처리를 걸지 않는다");
        proc.onBirth(BIRTH, KEY, null);
        proc.onRaw(RAW, 0, 1, KEY, ddata(1, 2000, 245f, false), headers("DDATA"));
        svc.onBirthRecord(BIRTH, 0, 2, KEY, dbirth());
        assertEquals(List.of(SITE + "|" + KEY + "@" + NOW), scheduled);
    }

    /** B-07: 파티션 수가 바뀌어 같은 키가 두 파티션에 남아도 옛 BIRTH 가 새 BIRTH 를 덮지 않는다. */
    @Test
    void staleBirthFromAnotherPartitionDoesNotOverrideNewerOne() {
        byte[] renamed = Payload.newBuilder().setSeq(0).setTimestamp(1000).addMetrics(SparkplugCodec.setValue(
                Payload.Metric.newBuilder().setName("weld/voltage").setAlias(1).setTimestamp(1000), DataType.Float, 1f)).build().toByteArray();
        proc.onBirth(BIRTH, 4, 2000, KEY, dbirth());       // 새 파티션의 최신 BIRTH (alias 1 = weld/current)
        proc.onBirth(BIRTH, 1, 1000, KEY, renamed);        // 옛 파티션에 남은 이전 BIRTH 를 나중에 읽음 → 버린다
        assertEquals("weld/current", aliases.lookup(SITE, KEY, 1).name());
        proc.onBirth(BIRTH, 4, 1500, KEY, renamed);        // 같은 파티션은 오프셋 순서가 기준
        assertEquals("weld/voltage", aliases.lookup(SITE, KEY, 1).name());
        proc.onBirth(BIRTH, 1, 3000, KEY, dbirth());       // 다른 파티션이라도 더 새것이면 반영
        assertEquals("weld/current", aliases.lookup(SITE, KEY, 1).name());
    }

    @Test
    void coerceRules() {
        assertEquals(1.0, IngestProcessor.coerce(1, "Double"));
        assertEquals(3L, IngestProcessor.coerce(3, "Int64"));
        assertThrows(IllegalArgumentException.class, () -> IngestProcessor.coerce(1.5f, "Int64"));
        assertThrows(IllegalArgumentException.class, () -> IngestProcessor.coerce("x", "Boolean"));
        assertEquals("1.5", IngestProcessor.coerce(1.5, "String"));
        assertNull(IngestProcessor.coerce(null, "Double"));
        assertEquals(StandardCharsets.UTF_8.name(), "UTF-8");
    }
}
