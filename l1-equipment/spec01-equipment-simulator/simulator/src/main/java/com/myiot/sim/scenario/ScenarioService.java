package com.myiot.sim.scenario;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.myiot.sim.SimRuntime;
import com.myiot.sim.command.CommandDriver;
import com.myiot.sim.config.SimConfig;
import com.myiot.sim.engine.TagSnapshot;
import com.myiot.sim.engine.VirtualPlc;
import com.myiot.sim.fault.Fault;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * 시나리오 실행기 (스펙 01 §6). 시나리오 디렉터리의 YAML을 읽어 시간표대로 모델 변경·장애 주입·시험 명령을 실행하고
 * expect 단계로 상태를 확인한다. speed를 주면 at과 장애 지속 시간을 그 배수만큼 줄인다.
 */
@Service
public class ScenarioService {
    private static final Logger log = LoggerFactory.getLogger(ScenarioService.class);
    private static final ObjectMapper JSON = new ObjectMapper().registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS).enable(SerializationFeature.INDENT_OUTPUT)
            .configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    private static final int KEEP_RUNS = 50;

    private final SimRuntime rt;
    private final Path dir;
    private final Path runsDir;
    private final Map<String, ScenarioRun> runs = new ConcurrentHashMap<>();
    private final Map<String, Thread> threads = new ConcurrentHashMap<>();
    private final AtomicLong ids = new AtomicLong();

    public ScenarioService(SimRuntime rt, @Value("${sim.scenarios-dir}") String dir, @Value("${sim.runs-dir}") String runsDir) {
        this.rt = rt;
        this.dir = Path.of(dir);
        this.runsDir = Path.of(runsDir);
    }

    /** 시나리오 목록 (파일을 매번 다시 읽는다). */
    public List<Map<String, Object>> list() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> s : loadAll()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", s.get("name"));
            m.put("title", s.get("title"));
            m.put("description", s.get("description"));
            List<?> steps = s.get("steps") instanceof List<?> l ? l : List.of();
            m.put("stepCount", steps.size());
            long max = 0;
            for (Object o : steps) if (o instanceof Map<?, ?> st) max = Math.max(max, duration(st.get("at")));
            m.put("durationSec", max / 1000.0);
            m.put("steps", steps);
            out.add(m);
        }
        return out;
    }

    private List<Map<String, Object>> loadAll() {
        List<Map<String, Object>> out = new ArrayList<>();
        if (!Files.isDirectory(dir)) return out;
        try (Stream<Path> files = Files.list(dir)) {
            for (Path p : files.filter(f -> f.toString().endsWith(".yaml") || f.toString().endsWith(".yml")).sorted().toList()) {
                try {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> m = SimConfig.YAML.readValue(Files.readString(p), LinkedHashMap.class);
                    if (m == null) continue;
                    m.putIfAbsent("name", p.getFileName().toString().replaceAll("\\.ya?ml$", ""));
                    out.add(m);
                } catch (Exception e) {
                    log.warn("시나리오 파일 오류 {}: {}", p, e.getMessage());
                }
            }
        } catch (IOException e) {
            log.warn("시나리오 디렉터리를 읽을 수 없다: {}", dir);
        }
        return out;
    }

    public ScenarioRun start(String name, double speed) {
        Map<String, Object> sc = loadAll().stream().filter(s -> name.equals(s.get("name"))).findFirst()
                .orElseThrow(() -> new java.util.NoSuchElementException("시나리오가 없다: " + name));
        if (!(speed > 0)) throw new IllegalArgumentException("speed는 0보다 커야 한다");
        ScenarioRun run = new ScenarioRun();
        run.id = "run-" + ids.incrementAndGet();
        run.name = name;
        run.title = sc.get("title") == null ? null : sc.get("title").toString();
        run.speed = speed;
        run.status = "RUNNING";
        run.startedAt = Instant.now();
        List<?> steps = sc.get("steps") instanceof List<?> l ? l : List.of();
        int i = 0;
        for (Object o : steps) {
            if (!(o instanceof Map<?, ?> st)) throw new IllegalArgumentException("steps[" + i + "] 형식 오류");
            ScenarioRun.Step s = new ScenarioRun.Step();
            s.index = i++;
            s.at = String.valueOf(st.get("at") == null ? "0s" : st.get("at"));
            s.plannedMs = (long) (duration(st.get("at")) / speed);
            if (st.get("do") != null) { s.type = "do"; s.spec = st.get("do"); }
            else if (st.get("expect") != null) { s.type = "expect"; s.spec = st.get("expect"); }
            else throw new IllegalArgumentException("steps[" + s.index + "]에 do 또는 expect가 필요하다");
            run.steps.add(s);
        }
        run.steps.sort(Comparator.comparingLong(s -> s.plannedMs));     // 안정 정렬
        runs.put(run.id, run);
        if (runs.size() > KEEP_RUNS) {
            runs.values().stream().filter(r -> !"RUNNING".equals(r.status)).min(Comparator.comparing(r -> r.startedAt))
                    .ifPresent(r -> runs.remove(r.id));
        }
        Thread t = Thread.ofVirtual().name("scenario-" + run.id).start(() -> execute(run));
        threads.put(run.id, t);
        return run;
    }

    public ScenarioRun get(String id) { return runs.get(id); }

    public List<ScenarioRun> runs() {
        return runs.values().stream().sorted(Comparator.comparing((ScenarioRun r) -> r.startedAt).reversed()).toList();
    }

    public boolean cancel(String id) {
        Thread t = threads.get(id);
        if (t == null) return false;
        t.interrupt();
        return true;
    }

    private void execute(ScenarioRun run) {
        Ctx ctx = new Ctx(run);
        long t0 = System.currentTimeMillis();
        boolean allOk = true;
        try {
            for (ScenarioRun.Step s : run.steps) {
                long wait = t0 + s.plannedMs - System.currentTimeMillis();
                if (wait > 0) Thread.sleep(wait);
                s.status = "RUNNING";
                s.startedAt = Instant.now();
                try {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> spec = (Map<String, Object>) s.spec;
                    if (s.type.equals("do")) doStep(ctx, spec, s);
                    else expectStep(ctx, spec, s);
                    s.ok = true;
                    s.status = "OK";
                } catch (InterruptedException e) {
                    throw e;
                } catch (Exception e) {
                    s.ok = false;
                    s.status = "FAIL";
                    s.message = e.getMessage() == null ? e.toString() : e.getMessage();
                    allOk = false;
                }
                s.finishedAt = Instant.now();
            }
            run.status = allOk ? "PASSED" : "FAILED";
        } catch (InterruptedException e) {
            for (ScenarioRun.Step s : run.steps) if (s.status.equals("PENDING") || s.status.equals("RUNNING")) s.status = "SKIPPED";
            run.status = "CANCELLED";
        } finally {
            for (String id : ctx.faultIds) rt.faults().stop(id);         // 시나리오가 건 장애는 끝날 때 푼다
            for (String[] m : ctx.manual) {
                VirtualPlc p = rt.engine().plc(m[0]);
                if (p != null && p.hasTag(m[1])) p.releaseManual(m[1]);  // 값 직접 지정도 푼다
            }
            run.endedAt = Instant.now();
            threads.remove(run.id);
            export(run);
            log.info("시나리오 {} ({}) 끝: {}", run.name, run.id, run.status);
        }
    }

    private static final class Ctx {
        final ScenarioRun run;
        final List<String> faultIds = new ArrayList<>();
        final List<String[]> manual = new ArrayList<>();
        Map<String, Object> lastCommand;

        Ctx(ScenarioRun run) { this.run = run; }
    }

    @SuppressWarnings("unchecked")
    private void doStep(Ctx ctx, Map<String, Object> spec, ScenarioRun.Step s) throws Exception {
        if (spec.get("model") instanceof Map<?, ?> raw) {
            Map<String, Object> m = new LinkedHashMap<>((Map<String, Object>) raw);
            VirtualPlc p = plc(m.remove("plc"));
            String tag = str(m.remove("tag"), "model.tag");
            p.setModel(tag, m);
            s.message = "모델 변경: " + tag + " → " + m.get("kind");
        } else if (spec.get("value") instanceof Map<?, ?> m) {
            VirtualPlc p = plc(m.get("plc"));
            String tag = str(m.get("tag"), "value.tag");
            p.setManual(tag, m.get("value"), System.currentTimeMillis());
            ctx.manual.add(new String[] {p.deviceId, tag});
            s.message = "값 지정: " + tag + " = " + m.get("value");
        } else if (spec.get("release") instanceof Map<?, ?> m) {
            VirtualPlc p = plc(m.get("plc"));
            p.releaseManual(str(m.get("tag"), "release.tag"));
            s.message = "값 지정 해제: " + m.get("tag");
        } else if (spec.get("fault") instanceof Map<?, ?> m) {
            Fault f = JSON.convertValue(m, Fault.class);
            if (f.durationSec != null) f.durationSec = Math.max(0.2, f.durationSec / ctx.run.speed);
            Fault started = rt.faults().start(f, "scenario:" + ctx.run.name);
            ctx.faultIds.add(started.id);
            s.message = "장애 주입: " + f.kind + " (" + started.id + ")";
            s.detail = started;
        } else if (spec.containsKey("clearFaults")) {
            Object plc = spec.get("clearFaults") instanceof Map<?, ?> m ? m.get("plc") : null;
            int n = rt.faults().stopAll(plc == null ? null : plc.toString());
            s.message = "장애 해제 " + n + "건";
        } else if (spec.get("command") instanceof Map<?, ?> m) {
            VirtualPlc p = plc(m.get("plc"));
            int code = ((Number) Objects.requireNonNull(m.get("code"), "command.code")).intValue();
            float value = m.get("value") == null ? 0f : ((Number) m.get("value")).floatValue();
            Integer seq = null;
            Object sq = m.get("seq");
            if ("repeat".equals(sq)) {            // 직전 명령과 같은 CMD_SEQ (S1-07)
                if (ctx.lastCommand == null) throw new IllegalStateException("seq: repeat 앞에 명령이 없다");
                seq = (Integer) ctx.lastCommand.get("seq");
            } else if (sq instanceof Number n) seq = n.intValue();
            boolean hb = !Boolean.FALSE.equals(m.get("heartbeat"));
            ctx.lastCommand = CommandDriver.send(p, code, value, seq, hb);
            s.detail = ctx.lastCommand;
            s.message = "명령 " + code + " = " + value + " → " + ctx.lastCommand.get("outcome");
        } else {
            throw new IllegalArgumentException("모르는 do: " + spec.keySet());
        }
    }

    /** within(기본 3초) 안에 조건이 맞으면 통과. */
    private void expectStep(Ctx ctx, Map<String, Object> spec, ScenarioRun.Step s) throws Exception {
        long within = spec.get("within") == null ? 3000 : duration(spec.get("within"));
        long end = System.currentTimeMillis() + within;
        Map<String, Object> state = new LinkedHashMap<>();
        String why;
        while (true) {
            why = check(ctx, spec, state);
            if (why == null) break;
            if (System.currentTimeMillis() >= end) throw new IllegalStateException(why);
            Thread.sleep(100);
        }
        s.detail = state.get("detail");
        s.message = "확인됨";
    }

    /** 맞으면 null, 아니면 이유. */
    private String check(Ctx ctx, Map<String, Object> spec, Map<String, Object> state) {
        if (spec.get("command") instanceof Map<?, ?> want) {
            Map<String, Object> got = ctx.lastCommand;
            if (got == null) return "앞선 명령이 없다";
            state.put("detail", got);
            for (Map.Entry<?, ?> e : want.entrySet()) {
                String k = e.getKey().toString();
                Object v = e.getValue();
                switch (k) {
                    case "outcome" -> { if (!v.toString().equals(got.get("outcome"))) return "outcome " + got.get("outcome") + " ≠ " + v; }
                    case "reason" -> { if (!numEq(got.get("reason"), v, 0)) return "reason " + got.get("reason") + " ≠ " + v; }
                    case "result" -> { if (!numEq(got.get("result"), v, 1e-3)) return "result " + got.get("result") + " ≠ " + v; }
                    case "resultNot" -> { if (got.get("result") == null || numEq(got.get("result"), v, 1e-3)) return "result 가 " + v + " 와 같다"; }
                    case "executed" -> { if (!v.equals(got.get("executed"))) return "executed " + got.get("executed") + " ≠ " + v; }
                    case "withinMs" -> {
                        Object d = got.get("doneMs");
                        if (d == null || ((Number) d).doubleValue() > ((Number) v).doubleValue()) return "REQ→DONE " + d + "ms > " + v + "ms";
                    }
                    default -> { return "모르는 command 조건: " + k; }
                }
            }
            return null;
        }
        if (spec.get("engine") instanceof Map<?, ?> want) {
            double p95 = rt.engine().jitterP95();
            state.put("detail", Map.of("jitterP95Ms", p95, "tags", rt.engine().totalTags(), "plcs", rt.engine().plcs().size()));
            if (want.get("jitterP95MaxMs") instanceof Number n && p95 > n.doubleValue()) return "틱 지터 p95 " + p95 + "ms > " + n;
            if (want.get("minTags") instanceof Number n && rt.engine().totalTags() < n.intValue()) return "태그 수 " + rt.engine().totalTags() + " < " + n;
            if (want.get("minPlcs") instanceof Number n && rt.engine().plcs().size() < n.intValue()) return "PLC 수 부족";
            return null;
        }
        VirtualPlc p = plc(spec.get("plc"));
        if (spec.get("connected") instanceof Boolean want) {
            boolean got = rt.listening(p.deviceId);
            state.put("detail", Map.of("connected", got));
            if (got != want) return p.deviceId + " connected=" + got + " (기대 " + want + ")";
        }
        if (spec.get("minClients") instanceof Number n) {
            SimRuntime.Servers sv = rt.servers(p.deviceId);
            int c = sv.opcua().sessions() + sv.modbus().connections();
            if (c < n.intValue()) return "접속 클라이언트 " + c + " < " + n;
        }
        if (spec.get("tag") != null) {
            String tag = spec.get("tag").toString();
            TagSnapshot snap = p.read(tag);
            if (snap == null) return "태그가 없다: " + tag;
            state.put("detail", Map.of("value", String.valueOf(snap.value()), "quality", snap.quality().name()));
            if (spec.get("quality") != null && !spec.get("quality").toString().equalsIgnoreCase(snap.quality().name()))
                return tag + " quality " + snap.quality() + " ≠ " + spec.get("quality");
            double v = snap.value() instanceof Number n ? n.doubleValue() : snap.value() instanceof Boolean b ? (b ? 1 : 0) : Double.NaN;
            if (spec.get("equals") != null) {
                Object eq = spec.get("equals");
                boolean same = eq instanceof Number || eq instanceof Boolean ? numEq(v, eq, 1e-3) : eq.toString().equals(String.valueOf(snap.value()));
                if (!same) return tag + " = " + snap.value() + " ≠ " + eq;
            }
            if (spec.get("min") instanceof Number n && !(v >= n.doubleValue())) return tag + " = " + v + " < " + n;
            if (spec.get("max") instanceof Number n && !(v <= n.doubleValue())) return tag + " = " + v + " > " + n;
            if (spec.get("changing") instanceof Boolean want) {
                Object first = state.putIfAbsent("first", snap.value());
                long since = (Long) state.computeIfAbsent("firstAt", k -> System.currentTimeMillis());
                boolean changed = first != null && !first.equals(snap.value());
                if (want && !changed) return tag + " 값이 바뀌지 않는다";
                if (!want && changed) return tag + " 값이 바뀌었다";
                if (!want && System.currentTimeMillis() - since < 1500) return tag + " 관찰 중";   // 1.5초 동안 그대로여야 한다
            }
        }
        return null;
    }

    private static boolean numEq(Object a, Object b, double tol) {
        if (a == null || b == null) return false;
        double x = a instanceof Number n ? n.doubleValue() : a instanceof Boolean bo ? (bo ? 1 : 0) : Double.NaN;
        double y = b instanceof Number n ? n.doubleValue() : b instanceof Boolean bo ? (bo ? 1 : 0) : Double.NaN;
        return Math.abs(x - y) <= tol;
    }

    private VirtualPlc plc(Object id) {
        if (id == null) throw new IllegalArgumentException("plc 가 필요하다");
        VirtualPlc p = rt.engine().plc(id.toString());
        if (p == null) throw new IllegalArgumentException("가상 PLC가 없다: " + id);
        return p;
    }

    private static String str(Object o, String what) {
        if (o == null) throw new IllegalArgumentException(what + " 가 필요하다");
        return o.toString();
    }

    /** "60s", "10m", "1h", "500ms", 숫자(초) → ms */
    static long duration(Object o) {
        if (o == null) return 0;
        if (o instanceof Number n) return (long) (n.doubleValue() * 1000);
        String s = o.toString().trim().toLowerCase();
        try {
            if (s.endsWith("ms")) return (long) Double.parseDouble(s.substring(0, s.length() - 2));
            if (s.endsWith("s")) return (long) (Double.parseDouble(s.substring(0, s.length() - 1)) * 1000);
            if (s.endsWith("m")) return (long) (Double.parseDouble(s.substring(0, s.length() - 1)) * 60_000);
            if (s.endsWith("h")) return (long) (Double.parseDouble(s.substring(0, s.length() - 1)) * 3_600_000);
            return (long) (Double.parseDouble(s) * 1000);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("시간 형식 오류: " + o);
        }
    }

    public String toJson(ScenarioRun run) {
        try {
            return JSON.writeValueAsString(run);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** 결과 JSON을 파일로도 남긴다. */
    private void export(ScenarioRun run) {
        try {
            Files.createDirectories(runsDir);
            Files.writeString(runsDir.resolve(run.id + "-" + run.name + ".json"), toJson(run));
        } catch (Exception e) {
            log.warn("실행 결과를 파일로 쓰지 못했다: {}", e.toString());
        }
    }
}
