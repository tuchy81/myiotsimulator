package com.myiot.sim.api;

import com.myiot.contracts.CommandArea;
import com.myiot.sim.SimRuntime;
import com.myiot.sim.protocol.ProtocolHost;
import com.myiot.sim.command.CmdField;
import com.myiot.sim.command.CommandDriver;
import com.myiot.sim.command.CommandLogEntry;
import com.myiot.sim.config.SimConfig;
import com.myiot.sim.engine.VirtualPlc;
import com.myiot.sim.fault.Fault;
import com.myiot.sim.mqtt.MqttModules;
import com.myiot.sim.scenario.ScenarioRun;
import com.myiot.sim.scenario.ScenarioService;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 제어 API (스펙 01 §8). 개발·시험 환경 전용이라 인증이 없다. */
@RestController
@RequestMapping("/api")
public class ApiController {
    private final SimRuntime rt;
    private final ScenarioService scenarios;
    private final MqttModules modules;

    public ApiController(SimRuntime rt, ScenarioService scenarios, MqttModules modules) {
        this.rt = rt;
        this.scenarios = scenarios;
        this.modules = modules;
    }

    // ---- 가상 PLC ----

    @GetMapping("/plcs")
    public List<Map<String, Object>> plcs() {
        List<Map<String, Object>> out = new ArrayList<>();
        List<Fault> faults = rt.faults().list();
        for (VirtualPlc p : rt.engine().plcs()) {
            ProtocolHost s = rt.servers(p.deviceId);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("deviceId", p.deviceId);
            m.put("template", p.template);
            m.put("status", p.isDisconnected() ? "DISCONNECTED" : s.listening() ? "RUNNING" : "STARTING");
            m.put("tagCount", p.tagCount());
            int oc = s.clients("opcua"), mc = s.clients("modbus");
            m.put("clients", s.clients());
            // opcua·modbus 키는 화면 호환을 위해 늘 낸다. 설정 protocol에 없으면 enabled=false (B16-9)
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("enabled", p.protocols().contains("opcua"));
            o.put("endpoint", s.endpoint("opcua"));
            o.put("port", p.opcuaPort);
            o.put("namespaceIndex", p.namespaceIndex);
            o.put("namespaceUri", "urn:myiot:sim:plc:" + p.deviceId);
            o.put("security", "None");
            o.put("clients", oc);
            m.put("opcua", o);
            Map<String, Object> mb = new LinkedHashMap<>();
            mb.put("enabled", p.protocols().contains("modbus"));
            mb.put("port", p.modbusPort);
            mb.put("registers", p.registerCount());
            mb.put("clients", mc);
            m.put("modbus", mb);
            List<Map<String, Object>> ps = new ArrayList<>();
            for (String proto : s.protocols()) {
                Map<String, Object> e = new LinkedHashMap<>();
                e.put("name", proto);
                e.put("endpoint", s.endpoint(proto));
                e.put("port", s.context(proto).port());
                e.put("running", s.server(proto) != null && s.server(proto).isRunning());
                e.put("clients", s.clients(proto));
                ps.add(e);
            }
            m.put("protocols", ps);
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("base", p.commandBase);
            c.put("modbusBase", p.commandModbusBase);
            m.put("command", c);
            m.put("activeFaults", faults.stream().filter(f -> f.matches(p.deviceId)).map(f -> f.kind).toList());
            out.add(m);
        }
        return out;
    }

    @GetMapping("/plcs/{deviceId}/tags")
    public List<Map<String, Object>> tags(@PathVariable String deviceId) {
        VirtualPlc p = plc(deviceId);
        List<Map<String, Object>> out = new ArrayList<>();
        for (String n : p.tagNames()) out.add(p.describe(n));
        return out;
    }

    @GetMapping("/plcs/{deviceId}/tags/{name}")
    public Map<String, Object> tag(@PathVariable String deviceId, @PathVariable String name) {
        Map<String, Object> m = plc(deviceId).describe(name);
        if (m == null) throw new NoSuchElementException("태그가 없다: " + name);
        return m;
    }

    /** 60초 추세 (1초 간격). */
    @GetMapping("/plcs/{deviceId}/tags/{name}/trend")
    public Map<String, Object> trend(@PathVariable String deviceId, @PathVariable String name) {
        List<double[]> pts = plc(deviceId).trend(name);
        if (pts == null) throw new NoSuchElementException("태그가 없다: " + name);
        List<Map<String, Object>> points = new ArrayList<>(pts.size());
        for (double[] pt : pts) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("t", (long) pt[0]);
            m.put("v", Double.isFinite(pt[1]) ? pt[1] : null);
            points.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", name);
        out.put("intervalMs", 1000);
        out.put("points", points);
        return out;
    }

    @PutMapping("/plcs/{deviceId}/tags/{name}/model")
    public Map<String, Object> setModel(@PathVariable String deviceId, @PathVariable String name, @RequestBody Map<String, Object> model) {
        VirtualPlc p = plc(deviceId);
        p.setModel(name, model);
        return p.describe(name);
    }

    /** 값을 직접 지정한다 (모델 일시 정지). 본문은 {"value": 123}. */
    @PutMapping("/plcs/{deviceId}/tags/{name}/value")
    public Map<String, Object> setValue(@PathVariable String deviceId, @PathVariable String name, @RequestBody Map<String, Object> body) {
        VirtualPlc p = plc(deviceId);
        if (!body.containsKey("value")) throw new IllegalArgumentException("value 가 필요하다");
        p.setManual(name, body.get("value"), System.currentTimeMillis());
        return p.describe(name);
    }

    /** 값 직접 지정을 풀고 모델을 다시 돌린다. */
    @DeleteMapping("/plcs/{deviceId}/tags/{name}/value")
    public Map<String, Object> releaseValue(@PathVariable String deviceId, @PathVariable String name) {
        VirtualPlc p = plc(deviceId);
        p.releaseManual(name);
        return p.describe(name);
    }

    // ---- 명령 영역 ----

    /** 명령 영역의 현재 값 (스펙 00 §3.3 항목별). */
    @GetMapping("/plcs/{deviceId}/command")
    public Map<String, Object> commandArea(@PathVariable String deviceId) {
        VirtualPlc p = plc(deviceId);
        long now = System.currentTimeMillis();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("base", p.commandBase);
        out.put("modbusBase", p.commandModbusBase);
        List<Map<String, Object>> fields = new ArrayList<>();
        for (CmdField f : CmdField.values()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", f.name());
            m.put("nodeId", "ns=" + p.namespaceIndex + ";s=" + CommandArea.node(p.commandBase, f.name()));
            m.put("modbus", p.commandModbusBase + f.offset);
            m.put("words", f.words());
            m.put("type", f.kind.name());
            m.put("access", f.edgeWritable ? "W" : "R");
            m.put("value", p.readCmd(f, now));
            fields.add(m);
        }
        out.put("fields", fields);
        return out;
    }

    /** 시험 명령: 시뮬레이터가 엣지 역할로 핸드셰이크를 한 번 수행한다. 본문 {"code":1201,"value":250,"seq":null,"heartbeat":true}. */
    @PostMapping("/plcs/{deviceId}/command/test")
    public Map<String, Object> testCommand(@PathVariable String deviceId, @RequestBody Map<String, Object> body) throws InterruptedException {
        VirtualPlc p = plc(deviceId);
        if (!(body.get("code") instanceof Number code)) throw new IllegalArgumentException("code 가 필요하다");
        float value = body.get("value") instanceof Number n ? n.floatValue() : 0f;
        Integer seq = body.get("seq") instanceof Number n ? n.intValue() : null;
        boolean hb = !Boolean.FALSE.equals(body.get("heartbeat"));
        return CommandDriver.send(p, code.intValue(), value, seq, hb);
    }

    @GetMapping("/commands")
    public List<CommandLogEntry> commands(@RequestParam(required = false) String plc, @RequestParam(defaultValue = "200") int limit) {
        List<CommandLogEntry> all = new ArrayList<>();
        for (VirtualPlc p : rt.engine().plcs()) if (plc == null || plc.isBlank() || plc.equals(p.deviceId)) all.addAll(p.commandLog());
        all.sort(Comparator.comparingLong((CommandLogEntry e) -> e.id).reversed());
        return all.size() > limit ? all.subList(0, limit) : all;
    }

    // ---- 장애 주입 ----

    @GetMapping("/faults")
    public List<Fault> faults() { return rt.faults().list(); }

    @PostMapping("/faults")
    public ResponseEntity<Fault> startFault(@RequestBody Fault f) {
        return ResponseEntity.status(HttpStatus.CREATED).body(rt.faults().start(f, "api"));
    }

    @DeleteMapping("/faults/{id}")
    public ResponseEntity<Void> stopFault(@PathVariable String id) {
        if (!rt.faults().stop(id)) throw new NoSuchElementException("장애가 없다: " + id);
        return ResponseEntity.noContent().build();
    }

    // ---- 시나리오 ----

    @GetMapping("/scenarios")
    public List<Map<String, Object>> scenarios() { return scenarios.list(); }

    /** speed: at과 장애 지속 시간을 이 배수만큼 줄인다 (예: 10분 끊김을 speed=60으로 10초에). */
    @PostMapping("/scenarios/{name}/run")
    public ResponseEntity<ScenarioRun> run(@PathVariable String name, @RequestParam(defaultValue = "1") double speed) {
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(scenarios.start(name, speed));
    }

    @GetMapping("/scenarios/runs")
    public List<ScenarioRun> runs() { return scenarios.runs(); }

    @GetMapping("/scenarios/runs/{id}")
    public ScenarioRun run(@PathVariable String id) {
        ScenarioRun r = scenarios.get(id);
        if (r == null) throw new NoSuchElementException("실행이 없다: " + id);
        return r;
    }

    @DeleteMapping("/scenarios/runs/{id}")
    public ResponseEntity<Void> cancel(@PathVariable String id) {
        if (!scenarios.cancel(id)) throw new NoSuchElementException("실행 중이 아니다: " + id);
        return ResponseEntity.noContent().build();
    }

    // ---- 그 밖 ----

    @GetMapping("/info")
    public Map<String, Object> info() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("apiVersion", SimConfig.API_VERSION);
        m.put("seed", rt.engine().seed());
        m.put("tick", rt.engine().tick());
        m.put("plcs", rt.engine().plcs().size());
        m.put("tags", rt.engine().totalTags());
        m.put("tickJitterP95Ms", rt.engine().jitterP95());
        m.put("tickJitterMaxMs", rt.engine().jitterMax());
        m.put("modules", modules.status());
        m.put("protocolServers", rt.protocols().names());
        return m;
    }

    @GetMapping("/templates")
    public Map<String, SimConfig.TemplateDef> templates() { return rt.config().allTemplates(); }

    private VirtualPlc plc(String id) {
        VirtualPlc p = rt.engine().plc(id);
        if (p == null) throw new NoSuchElementException("가상 PLC가 없다: " + id);
        return p;
    }

    @ExceptionHandler({IllegalArgumentException.class, IllegalStateException.class})
    public ResponseEntity<Map<String, Object>> badRequest(RuntimeException e) {
        return ResponseEntity.badRequest().body(Map.of("error", String.valueOf(e.getMessage())));
    }

    @ExceptionHandler(NoSuchElementException.class)
    public ResponseEntity<Map<String, Object>> notFound(NoSuchElementException e) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", String.valueOf(e.getMessage())));
    }
}
