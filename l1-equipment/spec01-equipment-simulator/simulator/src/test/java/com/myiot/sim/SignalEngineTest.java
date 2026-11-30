package com.myiot.sim;

import static org.junit.jupiter.api.Assertions.*;

import com.myiot.sim.config.SimConfig;
import com.myiot.sim.engine.Model;
import com.myiot.sim.engine.SignalEngine;
import com.myiot.sim.engine.VirtualPlc;
import com.myiot.sim.expr.Expr;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 신호 엔진: 결정성(S1-04), 모델 8종, 설정·템플릿. */
class SignalEngineTest {
    private static final Expr.Env NO_ENV = new Expr.Env() {
        @Override public double var(String name) { return Double.NaN; }

        @Override public double tag(String name) { return Double.NaN; }
    };

    /** 모든 태그의 값 열을 틱마다 모은다. 벽시계는 일부러 다르게 준다. */
    private static List<String> series(long seed, int ticks, long clockBase) {
        SignalEngine e = TestSupport.engine(seed);
        List<String> out = new ArrayList<>();
        for (int i = 0; i < ticks; i++) {
            e.step(clockBase + i * 137L);
            for (VirtualPlc p : e.plcs()) for (String n : p.tagNames()) out.add(String.valueOf(p.read(n).value()));
        }
        return out;
    }

    @Test
    void sameSeedGivesSameSeries() {                 // S1-04
        List<String> a = series(20261130L, 600, 1_000_000L);
        List<String> b = series(20261130L, 600, 9_999_999L);
        assertEquals(a, b);
        assertEquals(600 * (12 + 8 + 50), a.size());
    }

    @Test
    void differentSeedGivesDifferentSeries() {
        assertNotEquals(series(1L, 100, 0), series(2L, 100, 0));
    }

    @Test
    void builtinTemplatesHaveSpecTagCounts() {
        SignalEngine e = TestSupport.engine(1);
        assertEquals(12, e.plc("PLC-03").tagCount());      // 용접 로봇 12개
        assertEquals(8, e.plc("PUMP-01").tagCount());      // 펌프 8개
        assertEquals(50, e.plc("GEN-01").tagCount());      // 범용: 지정한 수
        assertEquals(4842, e.plc("PLC-03").opcuaPort);
        assertEquals(4840, e.plc("PUMP-01").opcuaPort);    // 기본값: 4840·502부터 빈 번호
        assertEquals(502, e.plc("PUMP-01").modbusPort);
        assertEquals(4841, e.plc("GEN-01").opcuaPort);
        assertEquals(503, e.plc("GEN-01").modbusPort);
        assertEquals(3, e.plc("PLC-03").namespaceIndex);
    }

    @Test
    void valuesStayInModelRangeAndFormulaFollows() {
        SignalEngine e = TestSupport.engine(7);
        VirtualPlc p = e.plc("PLC-03");
        for (int i = 0; i < 400; i++) {
            e.step(i * 100L);
            float cur = (Float) p.read(TestSupport.CUR).value();
            float volt = (Float) p.read(TestSupport.VOLT).value();
            assertTrue(cur > 170 && cur < 270, "current " + cur);
            assertTrue(volt >= 18 && volt <= 30, "voltage " + volt);
            assertEquals(cur * volt / 1000.0, (Float) p.read(TestSupport.POWER).value(), 0.01);   // formula
            int state = (Integer) p.read(TestSupport.STATE).value();
            assertEquals(i < 50 ? 0 : 1, state);            // step: 0을 5초, 그다음 1을 120초
            assertEquals(state == 1, p.read("\"DB10\".\"Run\".\"ArcOn\"").value());
        }
        assertEquals(240f, p.read(TestSupport.SP).value());
        assertEquals("GOOD", p.read(TestSupport.CUR).quality().name());
    }

    @Test
    void modelKinds() {
        Random r = new Random(1);
        assertEquals(5.0, Model.of(Map.of("kind", "constant", "value", 5), null).next(3, r, NO_ENV));
        Model ramp = Model.of(Map.of("kind", "ramp", "from", 0, "to", 100, "durationSec", 10, "repeat", false), null);
        assertEquals(50.0, ramp.next(5, r, NO_ENV), 1e-9);
        assertEquals(100.0, ramp.next(50, r, NO_ENV), 1e-9);
        Model rampRepeat = Model.of(Map.of("kind", "ramp", "from", 0, "to", 100, "durationSec", 10), null);
        assertEquals(20.0, rampRepeat.next(12, r, NO_ENV), 1e-9);
        Model step = Model.of(Map.of("kind", "step", "values", List.of(0, 1, 2), "dwellSec", List.of(5, 120, 10)), null);
        assertEquals(0.0, step.next(4.9, r, NO_ENV));
        assertEquals(1.0, step.next(5.0, r, NO_ENV));
        assertEquals(2.0, step.next(126, r, NO_ENV));
        assertEquals(0.0, step.next(135.5, r, NO_ENV));
        Model counter = Model.of(Map.of("kind", "counter", "start", 10, "incPerSec", 2, "rollover", 20), null);
        assertEquals(14.0, counter.next(2, r, NO_ENV), 1e-9);
        assertEquals(0.0, counter.next(5, r, NO_ENV), 1e-9);
        Model sine = Model.of(Map.of("kind", "sine", "min", 0, "max", 10, "periodSec", 4), null);
        assertEquals(10.0, sine.next(1, r, NO_ENV), 1e-9);
        Model walk = Model.of(Map.of("kind", "randomWalk", "start", 5, "step", 1, "min", 4, "max", 6), null);
        for (int i = 0; i < 1000; i++) {
            double v = walk.next(i * 0.1, r, NO_ENV);
            assertTrue(v >= 4 && v <= 6);
        }
        assertThrows(IllegalArgumentException.class, () -> Model.of(Map.of("kind", "nope"), null));
    }

    @Test
    void csvReplay(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("m.csv"), "ts,temp,press\n0,10.5,1\n1,11.5,2\n2,12.5,3\n");
        Random r = new Random(1);
        Model byName = Model.of(Map.of("kind", "csvReplay", "file", "m.csv", "column", "temp"), dir);
        assertEquals(10.5, byName.next(0, r, NO_ENV));
        assertEquals(11.5, byName.next(1.0, r, NO_ENV));
        assertEquals(12.5, byName.next(2.9, r, NO_ENV));
        assertEquals(10.5, byName.next(3.0, r, NO_ENV));                // 끝나면 처음부터
        Model fast = Model.of(Map.of("kind", "csvReplay", "file", "m.csv", "column", 2, "speed", 2), dir);
        assertEquals(3.0, fast.next(1.0, r, NO_ENV));                   // 2배속
    }

    @Test
    void expressions() {
        Expr.Env env = new Expr.Env() {
            @Override public double var(String n) { return n.equals("cmd.value") ? 500 : Double.NaN; }

            @Override public double tag(String n) { return n.equals(TestSupport.STATE) ? 1 : Double.NaN; }
        };
        assertFalse(Expr.parse("tag(\"\\\"DB10\\\".\\\"Run\\\".\\\"State\\\"\") != 1").test(env));   // 스펙 01 §4.3 표기
        assertFalse(Expr.parse("tag('\"DB10\".\"Run\".\"State\"') != 1").test(env));
        assertTrue(Expr.parse("cmd.value < 80 || cmd.value > 320").test(env));
        assertEquals(7.0, Expr.parse("1 + 2 * 3").eval(env));
        assertEquals(9.0, Expr.parse("(1 + 2) * 3").eval(env));
        assertEquals(1.0, Expr.parse("!(2 >= 3) && max(1, 2) == 2").eval(env));
        assertEquals(-2.5, Expr.parse("-5 / 2").eval(env));
        assertThrows(IllegalArgumentException.class, () -> Expr.parse("1 +"));
        assertThrows(IllegalArgumentException.class, () -> Expr.parse("foo(1)"));
    }

    @Test
    void manualValueAndModelChange() {
        SignalEngine e = TestSupport.engine(1);
        VirtualPlc p = e.plc("PLC-03");
        e.step(0);
        p.setManual(TestSupport.CUR, 111.5, 50);
        e.step(100);
        e.step(200);
        assertEquals(111.5f, p.read(TestSupport.CUR).value());          // 모델 일시 정지
        p.releaseManual(TestSupport.CUR);
        e.step(300);
        assertNotEquals(111.5f, p.read(TestSupport.CUR).value());
        p.setModel(TestSupport.CUR, Map.of("kind", "constant", "value", 77));
        e.step(400);
        assertEquals(77f, p.read(TestSupport.CUR).value());
        assertThrows(IllegalArgumentException.class, () -> p.setModel(TestSupport.CUR, Map.of("kind", "sine")));
    }

    @Test
    void loadConfigOf20x250StepsFast() {                                  // S1-03의 규모만 확인 (1시간 유지는 하지 않는다)
        StringBuilder y = new StringBuilder("apiVersion: sim/v1\nseed: 1\nplcs:\n");
        for (int i = 1; i <= 20; i++) y.append("  - { deviceId: GEN-").append(String.format("%02d", i)).append(", template: generic, tagCount: 250 }\n");
        SignalEngine e = new SignalEngine(SimConfig.parse(y.toString()), null);
        assertEquals(5000, e.totalTags());
        long t0 = System.nanoTime();
        for (int i = 0; i < 100; i++) e.step(i * 100L);
        double perTickMs = (System.nanoTime() - t0) / 1e6 / 100;
        assertTrue(perTickMs < 50, "틱 한 번에 " + perTickMs + "ms");
    }

    @Test
    void shippedConfigAndScenariosParse() throws Exception {
        Path root = Path.of("..");                                        // 파트 루트
        SimConfig main = SimConfig.load(root.resolve("config/sim.yaml"));
        SignalEngine e = new SignalEngine(main, root.resolve("csv"));
        VirtualPlc p = e.plc("PLC-03");
        assertNotNull(p);
        assertEquals(4842, p.opcuaPort);
        assertEquals(504, p.modbusPort);
        assertEquals("\"DB20\".\"Cmd\"", p.commandBase);
        assertEquals(2000, p.commandModbusBase);
        for (String n : List.of(TestSupport.CUR, TestSupport.VOLT, TestSupport.SP, TestSupport.STATE)) assertTrue(p.hasTag(n), n);
        assertEquals(5000, new SignalEngine(SimConfig.load(root.resolve("config/sim-load-20x250.yaml")), null).totalTags());
        try (var files = Files.list(root.resolve("config/scenarios"))) {
            List<Path> list = files.filter(f -> f.toString().endsWith(".yaml")).toList();
            assertEquals(7, list.size());                                 // 기본 제공 시나리오 7종
            for (Path f : list) {
                Map<?, ?> m = SimConfig.YAML.readValue(Files.readString(f), Map.class);
                assertNotNull(m.get("name"), f.toString());
                assertTrue(m.get("steps") instanceof List<?> l && !l.isEmpty(), f.toString());
            }
        }
    }
}
