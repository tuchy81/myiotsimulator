package com.myiot.edge.uplink;

import static org.junit.jupiter.api.Assertions.*;

import com.myiot.contracts.edgeconfig.EdgeConfig;
import com.myiot.contracts.payload.Quality;
import com.myiot.contracts.sparkplug.SparkplugCodec;
import com.myiot.edge.uplink.flow.RttStats;
import com.myiot.edge.uplink.flow.Sampler;
import com.myiot.edge.uplink.flow.StageController;
import com.myiot.edge.uplink.flow.TagGroups;
import java.util.List;
import org.eclipse.tahu.protobuf.SparkplugBProto.DataType;
import org.eclipse.tahu.protobuf.SparkplugBProto.Payload.Metric;
import org.junit.jupiter.api.Test;

/** B02 혼잡 단계, 샘플러, 태그 그룹, ack 왕복 p95. */
class FlowTest {
    static final long T = 1_795_400_000_000L;

    @Test
    void stagesGoUpImmediatelyAndDownOneStepAfter30s() {
        StageController s = new StageController(StageController.Thresholds.DEFAULT);
        assertEquals(0, s.update(T, 0, 0, false));
        assertEquals(1, s.update(T + 1000, 1000, 0, false), "미확인 1,000건 → S1");
        assertEquals(5, s.divisor());
        assertEquals(2, s.update(T + 2000, 0, 5000, false), "p95 5초 → S2 (즉시)");
        assertEquals(10, s.divisor());
        // 포화 10초 → S3
        long t = T + 3000;
        for (int i = 0; i < 10; i++) assertEquals(2, s.update(t + i * 1000L, 1500, 0, true));
        assertEquals(3, s.update(t + 10_000, 1500, 0, true));
        assertEquals(60, s.divisor());
        assertEquals("S3", s.mode());
        // 회복: 30초 유지 뒤 한 단계씩
        long r = t + 11_000;
        for (int i = 0; i < 30; i++) assertEquals(3, s.update(r + i * 1000L, 0, 0, false), "30초 동안은 그대로 (" + i + ")");
        assertEquals(2, s.update(r + 30_000, 0, 0, false));
        for (int i = 1; i < 30; i++) assertEquals(2, s.update(r + 30_000 + i * 1000L, 0, 0, false));
        assertEquals(1, s.update(r + 60_000, 0, 0, false));
        assertEquals(0, s.update(r + 90_000, 0, 0, false));
        // 하향 대기 중 다시 오르면 대기를 처음부터
        assertEquals(1, s.update(r + 91_000, 1200, 0, false));
        assertEquals(1, s.update(r + 100_000, 0, 0, false));
        assertEquals(2, s.update(r + 101_000, 1600, 0, false));
        assertEquals(2, s.update(r + 102_000, 0, 0, false));
        assertEquals(2, s.update(r + 131_000, 0, 0, false));
        assertEquals(1, s.update(r + 132_000, 0, 0, false));
    }

    @Test
    void saturationMustBeContinuousForS3() {
        StageController s = new StageController(StageController.Thresholds.DEFAULT);
        for (int i = 0; i < 9; i++) s.update(T + i * 1000L, 0, 0, true);
        s.update(T + 9_000, 0, 0, false); // 끊김
        assertEquals(0, s.update(T + 10_000, 0, 0, true));
        assertEquals(0, s.update(T + 19_000, 0, 0, true));
        assertEquals(3, s.update(T + 20_000, 0, 0, true));
    }

    static Metric f(String name, double v) {
        return SparkplugCodec.setValue(Metric.newBuilder().setName(name).setTimestamp(T), DataType.Float, v)
                .setProperties(SparkplugCodec.properties(Quality.GOOD, null)).build();
    }

    static Metric b(String name, boolean v, Quality q) {
        return SparkplugCodec.setValue(Metric.newBuilder().setName(name).setTimestamp(T), DataType.Boolean, v)
                .setProperties(SparkplugCodec.properties(q, null)).build();
    }

    @Test
    void samplerSendsOneInNPerDeviceAndGroup() {
        Sampler s = new Sampler(TagGroups.NONE);
        int whole = 0;
        for (int i = 0; i < 50; i++) {
            Sampler.Pick p = s.pick("PLC-03", List.of(f("weld/current", i)), 5);
            if (p.all()) whole++;
            else assertTrue(p.none());
        }
        assertEquals(10, whole, "1/5");
        // 장치마다 따로 센다
        assertTrue(s.pick("PLC-04", List.of(f("weld/current", 0)), 1).all(), "S0이면 전부");
    }

    @Test
    void samplerExceptionsAreAlwaysImmediate() {
        TagGroups groups = TagGroups.from(new EdgeConfig.Uplink(true, List.of(
                new EdgeConfig.TagGroup("alarm", "realtime", true, List.of("alarm/*")),
                new EdgeConfig.TagGroup("slow", "deferred", false, List.of("env/*")))));
        Sampler s = new Sampler(groups);
        // 첫 행은 기준값만 잡는다
        s.pick("PLC-03", List.of(f("weld/current", 1), b("run/on", false, Quality.GOOD)), 60);
        // Boolean 값 변화 → 그 메트릭만 즉시 (jid 없이 보낼 부분)
        Sampler.Pick p = s.pick("PLC-03", List.of(f("weld/current", 2), b("run/on", true, Quality.GOOD)), 60);
        assertFalse(p.all());
        assertEquals(List.of("run/on"), p.metrics().stream().map(Metric::getName).toList());
        // 값이 그대로면 보내지 않는다
        assertTrue(s.pick("PLC-03", List.of(f("weld/current", 3), b("run/on", true, Quality.GOOD)), 60).none());
        // quality 변화 → 즉시
        Sampler.Pick q = s.pick("PLC-03", List.of(f("weld/current", 4), b("run/on", true, Quality.BAD)), 60);
        assertEquals(List.of("run/on"), q.metrics().stream().map(Metric::getName).toList());
        // alwaysLive 그룹 → 늘 즉시
        Sampler.Pick a = s.pick("PLC-03", List.of(f("weld/current", 5), f("alarm/temp", 1)), 60);
        assertEquals(List.of("alarm/temp"), a.metrics().stream().map(Metric::getName).toList());
        assertEquals(List.of("alarm/temp"), a.exceptions().stream().map(Metric::getName).toList());
        // deferred 그룹은 N>1이면 1/N 차례가 와도 실시간으로 보내지 않는다
        int envLive = 0;
        for (int i = 0; i < 120; i++) if (!s.pick("PLC-03", List.of(f("env/hum", i)), 10).none()) envLive++;
        assertEquals(0, envLive);
        // DBIRTH 직후 첫 행은 전체
        s.birthed("PLC-03");
        assertTrue(s.pick("PLC-03", List.of(f("weld/current", 6), f("env/hum", 1)), 60).all());
        assertTrue(s.pick("PLC-03", List.of(f("env/hum", 2)), 60).none());
    }

    @Test
    void tagGroupMatchingFirstWinsAndDefaultIsRealtime() {
        TagGroups g = TagGroups.from(new EdgeConfig.Uplink(null, List.of(
                new EdgeConfig.TagGroup("a", "deferred", null, List.of("weld/voltage", "env/*")),
                new EdgeConfig.TagGroup("b", "realtime", null, List.of("weld/*")))));
        assertEquals("a", g.of("weld/voltage").name());
        assertTrue(g.of("weld/voltage").deferred());
        assertEquals("b", g.of("weld/current").name());
        assertEquals("a", g.of("env/x").name());
        assertEquals("default", g.of("run/state").name());
        assertFalse(g.of("run/state").deferred());
    }

    @Test
    void rttP95() {
        RttStats r = new RttStats(100, 60_000);
        assertEquals(0, r.p95(T));
        for (int i = 1; i <= 100; i++) r.add(T, i * 10L);
        assertEquals(950, r.p95(T));
        assertEquals(0, r.p95(T + 60_001), "60초가 지난 표본은 보지 않는다");
        for (int i = 0; i < 100; i++) r.add(T + 1000, 20);
        assertEquals(20, r.p95(T + 1000), "오래된 표본은 밀려난다");
    }
}
