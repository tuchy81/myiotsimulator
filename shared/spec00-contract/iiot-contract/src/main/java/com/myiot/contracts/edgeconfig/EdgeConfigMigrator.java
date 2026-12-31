package com.myiot.contracts.edgeconfig;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.myiot.contracts.Yaml;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * iiot/v1 엣지 설정 → iiot/v2 변환 (B16-1, D-1a 일괄 전환). 프로토콜을 모르는 기계적 규칙만 쓴다.
 * C15 쪽 Go 구현(bundlectl migrate-config)과 같은 결과를 내야 한다: schemas/test-vectors/migrate/.
 * 사람이 판단해야 하는 경우는 problems에 남기고 그 부분은 그대로 둔다.
 */
public final class EdgeConfigMigrator {
    /** 장치 수준 1.x 필드 → params로 옮긴다 (이름 그대로). */
    static final List<String> DEVICE_TO_PARAMS = List.of("security", "host", "port", "unitId", "brokerUrl", "topicFilter", "devEui", "expectedIntervalSec");
    /** 태그 주소로 쓰이던 1.x 필드 (이 순서로 하나만 있어야 한다). */
    static final List<String> TAG_ADDR = List.of("nodeId", "address", "field");
    /** 명령 링크가 있는 connector (변환 때 command.link 기본값). C04 내장 링크였던 것. */
    static final Set<String> LINKABLE = Set.of("opcua", "modbus");

    private EdgeConfigMigrator() {}

    public record Result(String yaml, List<String> problems, boolean changed) {
        public boolean ok() { return problems.isEmpty(); }
    }

    public static Result v1ToV2(String yaml) {
        JsonNode parsed;
        try {
            parsed = Yaml.MAPPER.readTree(yaml);
        } catch (Exception e) {
            return new Result(yaml, List.of("not valid YAML: " + e.getMessage()), false);
        }
        if (parsed == null || !parsed.isObject()) return new Result(yaml, List.of("edge-config must be a YAML mapping"), false);
        ObjectNode root = (ObjectNode) parsed;
        String api = root.path("apiVersion").asText("");
        if (EdgeConfig.API_VERSION.equals(api)) return new Result(yaml, List.of(), false);
        if (!EdgeConfig.API_VERSION_V1.equals(api)) return new Result(yaml, List.of("apiVersion must be iiot/v1 to migrate (got " + api + ")"), false);
        List<String> problems = new ArrayList<>();
        ObjectNode out = Yaml.MAPPER.createObjectNode();
        // 키 순서를 v2 문서 순서로 맞춘다
        out.put("apiVersion", EdgeConfig.API_VERSION);
        for (String k : List.of("kind", "edgeNodeId", "groupId", "ring", "brokerUrl")) if (root.has(k)) out.set(k, root.get(k));

        // profiles: conn-{name} → drivers
        Set<String> drivers = new LinkedHashSet<>();
        Map<String, String> driverVersions = new java.util.HashMap<>();
        ArrayNode profiles = Yaml.MAPPER.createArrayNode();
        for (JsonNode p : root.path("profiles")) {
            String s = p.asText();
            if (s.startsWith("conn-")) drivers.add(s.substring(5));
            else profiles.add(s);
        }
        for (JsonNode d : root.path("drivers")) {
            String n = d.path("name").asText(null);
            if (n == null) continue;
            drivers.add(n);
            if (d.hasNonNull("version")) driverVersions.put(n, d.get("version").asText());
        }
        out.set("profiles", profiles);
        if (root.has("journal")) out.set("journal", root.get("journal"));
        if (root.has("uplink")) out.set("uplink", root.get("uplink"));
        ArrayNode drvOut = Yaml.MAPPER.createArrayNode();
        for (String n : drivers) {
            ObjectNode r = drvOut.addObject().put("name", n);
            if (driverVersions.containsKey(n)) r.put("version", driverVersions.get(n));
        }
        out.set("drivers", drvOut);

        Set<String> links = new LinkedHashSet<>();
        ArrayNode devOut = Yaml.MAPPER.createArrayNode();
        for (JsonNode dn : root.path("devices")) {
            if (!dn.isObject()) continue;
            ObjectNode d = (ObjectNode) dn;
            String id = d.path("deviceId").asText("?");
            String where = "devices[" + id + "]";
            ObjectNode nd = devOut.addObject();
            for (String k : List.of("deviceId", "connector", "endpoint", "scanIntervalMs")) if (d.has(k)) nd.set(k, d.get(k));
            ObjectNode params = d.has("params") && d.get("params").isObject() ? ((ObjectNode) d.get("params")).deepCopy() : Yaml.MAPPER.createObjectNode();
            for (String k : DEVICE_TO_PARAMS) if (d.hasNonNull(k)) move(params, k, d.get(k), where, problems);
            if (!params.isEmpty()) nd.set("params", params);
            ArrayNode tagsOut = nd.putArray("tags");
            for (JsonNode tn : d.path("tags")) {
                if (!tn.isObject()) continue;
                ObjectNode t = (ObjectNode) tn;
                String tw = where + ".tags[" + t.path("tag").asText("?") + "]";
                ObjectNode nt = tagsOut.addObject();
                for (String k : List.of("tag", "type", "engUnit")) if (t.has(k)) nt.set(k, t.get(k));
                List<String> addrs = new ArrayList<>();
                if (t.hasNonNull("addr")) addrs.add(t.get("addr").asText());
                for (String k : TAG_ADDR) if (t.hasNonNull(k)) addrs.add(t.get(k).asText());
                if (new LinkedHashSet<>(addrs).size() > 1) problems.add(tw + ": more than one address field (" + addrs + "); fix by hand");
                if (!addrs.isEmpty()) nt.put("addr", addrs.get(0));
                ObjectNode tp = t.has("params") && t.get("params").isObject() ? ((ObjectNode) t.get("params")).deepCopy() : Yaml.MAPPER.createObjectNode();
                if (t.hasNonNull("words")) move(tp, "words", t.get("words"), tw, problems);
                if (!tp.isEmpty()) nt.set("params", tp);
                for (Iterator<String> it = t.fieldNames(); it.hasNext(); ) {
                    String k = it.next();
                    if (!Set.of("tag", "type", "engUnit", "addr", "params", "words", "nodeId", "address", "field").contains(k))
                        problems.add(tw + ": unknown field " + k + " dropped");
                }
            }
            if (d.has("command") && d.get("command").isObject()) {
                ObjectNode c = (ObjectNode) d.get("command");
                ObjectNode nc = nd.putObject("command");
                String connector = d.path("connector").asText("");
                String link = c.path("link").asText(null);
                if (link == null) {
                    if (LINKABLE.contains(connector)) link = connector;
                    else problems.add(where + ".command: no command link for connector " + connector + "; set command.link by hand");
                }
                if (link != null) { nc.put("link", link); links.add(link); }
                if (c.has("base")) nc.set("base", c.get("base"));
                ObjectNode cp = Yaml.MAPPER.createObjectNode();
                if (c.has("options") && c.get("options").isObject()) cp.setAll((ObjectNode) c.get("options"));
                if (c.has("params") && c.get("params").isObject()) cp.setAll((ObjectNode) c.get("params"));
                cp.remove("writeVia");
                if (!cp.isEmpty()) nc.set("params", cp);
                if (c.has("whitelist")) nc.set("whitelist", c.get("whitelist"));
            }
            for (Iterator<String> it = d.fieldNames(); it.hasNext(); ) {
                String k = it.next();
                if (!Set.of("deviceId", "connector", "endpoint", "scanIntervalMs", "params", "tags", "command").contains(k) && !DEVICE_TO_PARAMS.contains(k))
                    problems.add(where + ": unknown field " + k + " dropped");
            }
        }
        if (!links.isEmpty()) {
            ArrayNode l = Yaml.MAPPER.createArrayNode();
            for (String n : links) l.addObject().put("name", n);
            out.set("commandLinks", l);
        }
        out.set("devices", devOut);
        return new Result(Yaml.write(out), problems, true);
    }

    private static void move(ObjectNode params, String key, JsonNode v, String where, List<String> problems) {
        if (params.has(key) && !params.get(key).equals(v)) problems.add(where + ": " + key + " and params." + key + " disagree; kept params." + key);
        else params.set(key, v);
    }
}
