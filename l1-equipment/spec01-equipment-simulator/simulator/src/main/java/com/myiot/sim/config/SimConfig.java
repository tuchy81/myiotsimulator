package com.myiot.sim.config;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 시뮬레이터 설정 파일 (스펙 01 §4.1). {@code apiVersion: sim/v1}. */
public record SimConfig(String apiVersion, Long seed, List<PlcDef> plcs, Map<String, TemplateDef> templates,
                        MqttDevicesDef mqttDevices, LnsDef lns) {

    public static final String API_VERSION = "sim/v1";
    public static final String GENERIC = "generic";
    public static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory())
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    /**
     * {@code protocol}: 이 PLC를 낼 프로토콜 서버 이름 하나 또는 목록 (B16-9). 없으면 {@code [opcua, modbus]}.
     * {@code params}: 프로토콜 이름별 값 ({@code params.demo.port} 등). opcua·modbus 포트는 기존 {@code opcua}·{@code modbus}를 쓴다.
     */
    public record PlcDef(String deviceId, String template, Integer tagCount, OpcUaDef opcua, ModbusDef modbus,
                         CommandDef command, Object protocol, Map<String, Map<String, Object>> params) {
        /** protocol 값을 목록으로 푼다. 문자열이면 쉼표로 나눈다. */
        public List<String> protocols() {
            List<String> out = new ArrayList<>();
            if (protocol == null) return DEFAULT_PROTOCOLS;
            if (protocol instanceof List<?> l) {
                for (Object o : l) if (o != null) out.add(o.toString().trim());
            } else {
                for (String s : protocol.toString().split(",")) out.add(s.trim());
            }
            out.removeIf(String::isEmpty);
            if (out.isEmpty()) throw new IllegalArgumentException(deviceId + ": protocol 이 비어 있다");
            return List.copyOf(out);
        }
    }

    /** {@code protocol:}을 적지 않은 PLC의 기본 프로토콜 서버 (지금까지의 동작). */
    public static final List<String> DEFAULT_PROTOCOLS = List.of("opcua", "modbus");

    public record OpcUaDef(Integer port, Integer namespaceIndex) {}

    public record ModbusDef(Integer port) {}

    public record CommandDef(String base, Integer modbusBase, List<InterlockDef> interlocks, TimingDef timing) {}

    public record TemplateDef(List<TagDef> tags, List<InterlockDef> interlocks, TimingDef timing) {}

    public record TagDef(String name, String type, String unit, Integer modbus, Map<String, Object> model,
                         Integer writableByCommand) {}

    /** when이 참이면 nak 사유로 거부한다. code가 있으면 그 명령 번호에만 적용한다 (스펙 01 §4.3). */
    public record InterlockDef(String when, int nak, Integer code) {}

    public record TimingDef(Long ackDelayMs, Long doneDelayMs) {}

    /** 일반 MQTT 장치 (스펙 01 §7). */
    public record MqttDevicesDef(Boolean enabled, String brokerUrl, String username, String password,
                                 List<MqttDeviceDef> devices) {}

    public record MqttDeviceDef(String deviceId, String topic, Double intervalSec, Integer qos,
                                Map<String, Map<String, Object>> fields) {}

    /** LoRa LNS 흉내 (스펙 01 §7). ChirpStack 형식 uplink. */
    public record LnsDef(Boolean enabled, String brokerUrl, String username, String password, String applicationId,
                         String applicationName, Integer sensors, Double intervalMin, String devEuiPrefix,
                         Boolean devEuiUpperCase, Map<String, Map<String, Object>> fields) {}

    /** 템플릿과 기본값을 풀어낸 가상 PLC 1대. */
    public record ResolvedPlc(String deviceId, String template, int opcuaPort, int namespaceIndex, int modbusPort,
                              String commandBase, int commandModbusBase, List<TagDef> tags,
                              List<InterlockDef> interlocks, long ackDelayMs, long doneDelayMs,
                              List<String> protocols, Map<String, Map<String, Object>> params) {}

    public static SimConfig load(Path file) {
        try {
            return parse(Files.readString(file));
        } catch (java.io.IOException e) {
            throw new IllegalStateException("설정 파일을 읽을 수 없다: " + file, e);
        }
    }

    public static SimConfig parse(String yaml) {
        try {
            SimConfig c = YAML.readValue(yaml, SimConfig.class);
            if (c == null) throw new IllegalArgumentException("빈 설정");
            if (c.apiVersion() != null && !API_VERSION.equals(c.apiVersion()))
                throw new IllegalArgumentException("지원하지 않는 apiVersion: " + c.apiVersion());
            return c;
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalArgumentException("설정 YAML 오류: " + e.getMessage(), e);
        }
    }

    public long seedOrDefault() { return seed == null ? 20261130L : seed; }

    /** 기본 템플릿 (weld-robot 12개, pump 8개). 설정 파일의 templates가 같은 이름이면 그것이 우선한다. */
    public static Map<String, TemplateDef> builtinTemplates() {
        try (InputStream in = SimConfig.class.getResourceAsStream("/builtin-templates.yaml")) {
            return YAML.readValue(in, new TypeReference<LinkedHashMap<String, TemplateDef>>() {});
        } catch (Exception e) {
            throw new IllegalStateException("builtin-templates.yaml 오류", e);
        }
    }

    public Map<String, TemplateDef> allTemplates() {
        Map<String, TemplateDef> all = new LinkedHashMap<>(builtinTemplates());
        if (templates != null) all.putAll(templates);
        return all;
    }

    /** 포트 기본값: OPC UA 4840부터, Modbus 502부터 빈 번호를 순서대로 (스펙 01 §3). */
    public List<ResolvedPlc> resolve() {
        Map<String, TemplateDef> all = allTemplates();
        List<ResolvedPlc> out = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        Set<Integer> ports = new HashSet<>();
        List<PlcDef> defs = plcs == null ? List.of() : plcs;
        // 적어 둔 포트를 먼저 잡고, 안 적은 PLC는 4840·502부터 빈 번호를 차례로 받는다
        Set<Integer> explicit = new HashSet<>();
        for (PlcDef p : defs) {
            if (p.opcua() != null && p.opcua().port() != null) explicit.add(p.opcua().port());
            if (p.modbus() != null && p.modbus().port() != null) explicit.add(p.modbus().port());
        }
        int nextOpc = 4840, nextMod = 502;
        for (int i = 0; i < defs.size(); i++) {
            PlcDef p = defs.get(i);
            if (p.deviceId() == null || p.deviceId().isBlank()) throw new IllegalArgumentException("plcs[" + i + "].deviceId 없음");
            if (!ids.add(p.deviceId())) throw new IllegalArgumentException("deviceId 중복: " + p.deviceId());
            String tname = p.template() == null ? GENERIC : p.template();
            TemplateDef t = all.get(tname);
            List<TagDef> tags;
            if (t != null && t.tags() != null) tags = t.tags();
            else if (GENERIC.equals(tname)) tags = genericTags(p.tagCount() == null ? 100 : p.tagCount());
            else throw new IllegalArgumentException(p.deviceId() + ": 템플릿이 없다: " + tname);
            int opc, mod;
            if (p.opcua() != null && p.opcua().port() != null) opc = p.opcua().port();
            else {
                while (explicit.contains(nextOpc) || ports.contains(nextOpc)) nextOpc++;
                opc = nextOpc++;
            }
            if (p.modbus() != null && p.modbus().port() != null) mod = p.modbus().port();
            else {
                while (explicit.contains(nextMod) || ports.contains(nextMod)) nextMod++;
                mod = nextMod++;
            }
            int ns = p.opcua() != null && p.opcua().namespaceIndex() != null ? p.opcua().namespaceIndex() : 3;
            if (ns < 2) throw new IllegalArgumentException(p.deviceId() + ": namespaceIndex는 2 이상이어야 한다");
            if (!ports.add(opc) || !ports.add(mod)) throw new IllegalArgumentException(p.deviceId() + ": 포트 중복 " + opc + "/" + mod);
            CommandDef c = p.command();
            String base = c != null && c.base() != null ? c.base() : "\"DB20\".\"Cmd\"";
            int mbase = c != null && c.modbusBase() != null ? c.modbusBase() : 2000;
            List<InterlockDef> il = c != null && c.interlocks() != null ? c.interlocks()
                    : t != null && t.interlocks() != null ? t.interlocks() : List.of();
            TimingDef tm = c != null && c.timing() != null ? c.timing() : t != null ? t.timing() : null;
            long ack = tm != null && tm.ackDelayMs() != null ? tm.ackDelayMs() : 150;
            long done = tm != null && tm.doneDelayMs() != null ? tm.doneDelayMs() : 600;
            out.add(new ResolvedPlc(p.deviceId(), tname, opc, ns, mod, base, mbase, tags, il, ack, Math.max(ack, done),
                    p.protocols(), p.params() == null ? Map.of() : p.params()));
        }
        return out;
    }

    /**
     * 범용 템플릿: 태그 수만 지정한다 (스펙 01 §4.2). 이름은 {@code "GEN"."Tag0001"}부터, Modbus 주소는 태그마다 2워드씩 0부터.
     * 1번은 명령 1201로 쓸 수 있는 설정값이다.
     */
    public static List<TagDef> genericTags(int count) {
        if (count < 1 || count > 1000) throw new IllegalArgumentException("generic tagCount는 1–1000");
        List<TagDef> tags = new ArrayList<>(count);
        for (int i = 1; i <= count; i++) {
            String name = String.format("\"GEN\".\"Tag%04d\"", i);
            int addr = (i - 1) * 2;
            Map<String, Object> m = new LinkedHashMap<>();
            String type = "Float";
            Integer cmd = null;
            if (i == 1) {
                m.put("kind", "constant"); m.put("value", 50); cmd = 1201;
            } else if (i % 10 == 0) {
                type = "Int32"; m.put("kind", "counter"); m.put("start", i); m.put("incPerSec", 1 + i % 3); m.put("rollover", 1000000);
            } else if (i % 10 == 5) {
                type = "Boolean"; m.put("kind", "step"); m.put("values", List.of(0, 1)); m.put("dwellSec", List.of(1 + i % 4, 1 + i % 3));
            } else if (i % 3 == 0) {
                m.put("kind", "randomWalk"); m.put("start", 50); m.put("step", 0.5); m.put("min", 0); m.put("max", 100);
            } else if (i % 3 == 1) {
                m.put("kind", "sine"); m.put("min", 10 + i % 20); m.put("max", 60 + i % 30); m.put("periodSec", 10 + i % 50); m.put("noise", 0.2);
            } else {
                m.put("kind", "ramp"); m.put("from", 0); m.put("to", 100 + i % 50); m.put("durationSec", 20 + i % 40); m.put("repeat", true);
            }
            tags.add(new TagDef(name, type, null, addr, m, cmd));
        }
        return tags;
    }
}
