package com.myiot.contracts.edgeconfig;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.myiot.contracts.BundleSpec;
import com.myiot.contracts.IdRules;
import com.myiot.contracts.Yaml;
import com.myiot.contracts.payload.TagType;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 엣지 설정 검증 (계약 2.0, B16-1·2·3). 프로토콜을 모른다: 프로토콜별 검사는 팩의 connector.schema.json이 한다.
 * C15(Go internal/edgeconfig)가 같은 규칙을 구현한다.
 * <ol>
 *   <li>{@link #structure(String)}: apiVersion, 알 수 없는 필드·1.x 필드 (전부 모아서 알려 준다)</li>
 *   <li>{@link #validate(EdgeConfig, String, PackCatalog)}: 공통 검사 + catalog가 있으면 팩 스키마 검사</li>
 * </ol>
 */
public final class EdgeConfigValidator {
    private static final Set<String> TOP = Set.of("apiVersion", "kind", "edgeNodeId", "groupId", "ring", "brokerUrl", "profiles",
            "journal", "uplink", "drivers", "commandLinks", "devices");
    private static final Set<String> JOURNAL = Set.of("retainHours", "replayFactor", "rewindSeconds", "commitMs");
    private static final Set<String> UPLINK = Set.of("subscribeCmd", "tagGroups");
    private static final Set<String> TAG_GROUP = Set.of("name", "tier", "alwaysLive", "tags");
    private static final Set<String> PACK = Set.of("name", "version");
    private static final Set<String> DEVICE = Set.of("deviceId", "connector", "endpoint", "scanIntervalMs", "params", "tags", "command");
    private static final Set<String> TAG = Set.of("tag", "type", "engUnit", "addr", "params");
    private static final Set<String> COMMAND = Set.of("link", "base", "params", "whitelist");
    private static final Set<String> WHITELIST = Set.of("commandCode", "tag", "min", "max");
    /** 1.x 필드 → 2.0에서 쓸 곳 (오류 문구용). */
    private static final Map<String, String> V1_FIELDS = Map.ofEntries(
            Map.entry("nodeId", "addr"), Map.entry("address", "addr"), Map.entry("field", "addr"), Map.entry("words", "params.words"),
            Map.entry("security", "params.security"), Map.entry("host", "params.host"), Map.entry("port", "params.port"),
            Map.entry("unitId", "params.unitId"), Map.entry("brokerUrl", "params.brokerUrl"), Map.entry("topicFilter", "params.topicFilter"),
            Map.entry("devEui", "params.devEui"), Map.entry("expectedIntervalSec", "params.expectedIntervalSec"),
            Map.entry("allowWrite", "commandLinks + command.link"), Map.entry("options", "command.params"));
    private static final Set<String> TIERS = Set.of("realtime", "deferred");
    /** 스키마 검사용: null 필드를 빼고 JSON으로 바꾼다. */
    private static final ObjectMapper NON_NULL = new ObjectMapper().setSerializationInclusion(JsonInclude.Include.NON_NULL);

    private EdgeConfigValidator() {}

    /** YAML → 레코드. 구조 오류는 {@link #structure(String)}로 먼저 본다. */
    public static EdgeConfig parse(String yaml) { return Yaml.read(yaml, EdgeConfig.class); }

    /** 구조 검사: YAML 문법, apiVersion, 알 수 없는 필드, 1.x 필드. 비어 있으면 통과. */
    public static List<String> structure(String yaml) {
        List<String> e = new ArrayList<>();
        JsonNode root;
        try {
            root = Yaml.MAPPER.readTree(yaml);
        } catch (Exception x) {
            return List.of("not valid YAML: " + x.getMessage());
        }
        if (root == null || !root.isObject()) return List.of("edge-config must be a YAML mapping");
        String api = root.path("apiVersion").asText(null);
        if (EdgeConfig.API_VERSION_V1.equals(api))
            return List.of("apiVersion iiot/v1 is not accepted by contract 2.0; convert it with the migrator (iiot-site edge config migrate)");
        fields(root, TOP, "", e);
        fields(root.path("journal"), JOURNAL, "journal", e);
        JsonNode up = root.path("uplink");
        fields(up, UPLINK, "uplink", e);
        for (JsonNode g : up.path("tagGroups")) fields(g, TAG_GROUP, "uplink.tagGroups[" + g.path("name").asText("?") + "]", e);
        for (JsonNode d : root.path("drivers")) fields(d, PACK, "drivers[" + d.path("name").asText("?") + "]", e);
        for (JsonNode d : root.path("commandLinks")) fields(d, PACK, "commandLinks[" + d.path("name").asText("?") + "]", e);
        for (JsonNode d : root.path("devices")) {
            String where = "devices[" + d.path("deviceId").asText("?") + "]";
            fields(d, DEVICE, where, e);
            for (JsonNode t : d.path("tags")) fields(t, TAG, where + ".tags[" + t.path("tag").asText("?") + "]", e);
            JsonNode c = d.path("command");
            fields(c, COMMAND, where + ".command", e);
            for (JsonNode w : c.path("whitelist")) fields(w, WHITELIST, where + ".command.whitelist[]", e);
        }
        if (root.path("profiles").isArray()) for (JsonNode p : root.path("profiles"))
            if (p.asText().startsWith("conn-")) e.add("profiles: " + p.asText() + " is not accepted by contract 2.0; use drivers: [{name: " + p.asText().substring(5) + "}]");
        return e;
    }

    private static void fields(JsonNode n, Set<String> allowed, String where, List<String> e) {
        if (n == null || !n.isObject()) return;
        for (Iterator<String> it = n.fieldNames(); it.hasNext(); ) {
            String k = it.next();
            if (allowed.contains(k)) continue;
            String at = where.isEmpty() ? k : where + "." + k;
            String v1 = V1_FIELDS.get(k);
            e.add(v1 != null ? at + ": field " + k + " is not allowed in iiot/v2; use " + v1 : at + ": unknown field (driver-specific values go in params)");
        }
    }

    /** 구조 검사 + 레코드 검사를 한 번에 (YAML 원문이 있을 때). */
    public static List<String> check(String yaml, String expectedEdgeNodeId, PackCatalog catalog) {
        List<String> e = new ArrayList<>(structure(yaml));
        if (!e.isEmpty()) return e;
        EdgeConfig c;
        try {
            c = parse(yaml);
        } catch (IllegalArgumentException x) {
            return List.of(x.getMessage());
        }
        return validate(c, expectedEdgeNodeId, catalog);
    }

    public static List<String> validate(EdgeConfig c, String expectedEdgeNodeId) {
        return validate(c, expectedEdgeNodeId, null);
    }

    /**
     * 공통 검사. catalog가 null이 아니면 drivers·commandLinks가 카탈로그에 있는지, 팩에 스키마가 있는지(D-4),
     * 장치가 드라이버 스키마를, 명령이 링크 스키마를 통과하는지도 본다.
     */
    public static List<String> validate(EdgeConfig c, String expectedEdgeNodeId, PackCatalog catalog) {
        List<String> e = new ArrayList<>();
        if (c == null) return List.of("empty config");
        if (!EdgeConfig.API_VERSION.equals(c.apiVersion())) e.add("apiVersion must be " + EdgeConfig.API_VERSION);
        if (!EdgeConfig.KIND.equals(c.kind())) e.add("kind must be " + EdgeConfig.KIND);
        if (!IdRules.isNodeId(c.edgeNodeId())) e.add("edgeNodeId invalid: " + c.edgeNodeId());
        else if (expectedEdgeNodeId != null && !expectedEdgeNodeId.equals(c.edgeNodeId()))
            e.add("edgeNodeId " + c.edgeNodeId() + " does not match " + expectedEdgeNodeId);
        if (!IdRules.isNodeId(c.groupId())) e.add("groupId invalid: " + c.groupId());
        if (c.ring() == null || !BundleSpec.RINGS.contains(c.ring())) e.add("ring must be one of " + BundleSpec.RINGS);
        if (c.brokerUrl() == null || !c.brokerUrl().matches("^mqtts://[^:/]+(:\\d+)?$")) e.add("brokerUrl must be mqtts://host[:port]");
        if (c.profiles() == null || !c.profiles().contains("core")) e.add("profiles must include core");
        else for (String p : c.profiles())
            if (!BundleSpec.PROFILES.contains(p) && !p.startsWith("vendor-")) e.add("unknown profile " + p);
        if (c.journal() != null) {
            EdgeConfig.Journal j = c.journal().withDefaults();
            if (j.retainHours() < 1 || j.replayFactor() < 1 || j.rewindSeconds() < 0 || j.commitMs() < 100)
                e.add("journal values out of range");
        }
        if (c.uplink() != null && c.uplink().tagGroups() != null) for (EdgeConfig.TagGroup g : c.uplink().tagGroups()) {
            if (g.name() == null || g.name().isBlank()) e.add("uplink.tagGroups: name required");
            if (g.tier() != null && !TIERS.contains(g.tier())) e.add("uplink.tagGroups[" + g.name() + "]: tier must be realtime|deferred");
        }
        packs("drivers", c.drivers(), catalog == null ? null : catalog.drivers(), e);
        packs("commandLinks", c.commandLinks(), catalog == null ? null : catalog.commandLinks(), e);
        Set<String> drivers = c.driverNames();
        Set<String> links = c.commandLinkNames();
        boolean anyCommand = false;
        Set<String> devices = new HashSet<>();
        if (c.devices() != null) for (EdgeConfig.Device d : c.devices()) {
            String where = "devices[" + d.deviceId() + "]";
            if (!IdRules.isNodeId(d.deviceId())) { e.add(where + ": deviceId invalid"); continue; }
            if (!devices.add(d.deviceId())) e.add(where + ": duplicate deviceId");
            if (d.connector() == null || !(BundleSpec.VENDOR_CONNECTOR.equals(d.connector()) || drivers.contains(d.connector())))
                e.add(where + ": connector " + d.connector() + " is not in drivers");
            if (d.scanIntervalMs() != null && d.scanIntervalMs() < 100) e.add(where + ": scanIntervalMs must be >= 100");
            Set<String> tags = new HashSet<>();
            if (d.tags() == null || d.tags().isEmpty()) e.add(where + ": tags required");
            else for (EdgeConfig.Tag t : d.tags()) {
                if (!IdRules.isMetricName(t.tag())) { e.add(where + ": tag name invalid: " + t.tag()); continue; }
                if (!tags.add(t.tag())) e.add(where + ": duplicate tag " + t.tag());
                try { TagType.of(t.type()); } catch (RuntimeException x) { e.add(where + ".tags[" + t.tag() + "]: unknown type " + t.type()); }
            }
            if (d.command() != null) {
                anyCommand = true;
                EdgeConfig.Command cmd = d.command();
                if (c.profiles() != null && !c.profiles().contains("cmd")) e.add(where + ": command requires profile cmd");
                if (cmd.link() == null || !links.contains(cmd.link())) e.add(where + ".command: link " + cmd.link() + " is not in commandLinks");
                if (cmd.base() == null || cmd.base().isBlank()) e.add(where + ".command: base required");
                if (cmd.whitelist() != null) for (EdgeConfig.Whitelist w : cmd.whitelist()) {
                    if (w.commandCode() == null || w.commandCode() < 1 || w.commandCode() > 65535) e.add(where + ": whitelist commandCode invalid");
                    if (w.tag() == null || !tags.contains(w.tag())) e.add(where + ": whitelist tag not in tags: " + w.tag());
                    if (w.min() == null || w.max() == null || w.min() > w.max()) e.add(where + ": whitelist min/max invalid for " + w.tag());
                }
            }
            if (catalog != null) schemaChecks(d, where, catalog, e);
        }
        if (!links.isEmpty() && c.profiles() != null && !c.profiles().contains("cmd")) e.add("commandLinks requires profile cmd");
        if (!links.isEmpty() && !anyCommand) e.add("commandLinks declared but no device has a command");
        return e;
    }

    private static void packs(String what, List<EdgeConfig.PackRef> refs, Map<String, PackCatalog.Pack> catalog, List<String> e) {
        Set<String> seen = new HashSet<>();
        if (refs != null) for (EdgeConfig.PackRef r : refs) {
            if (r == null || !BundleSpec.isDriverName(r.name())) { e.add(what + ": name invalid: " + (r == null ? null : r.name())); continue; }
            if (!seen.add(r.name())) e.add(what + ": duplicate " + r.name());
            if (r.version() != null && !r.version().matches("^\\d+\\.\\d+\\.\\d+([-+][0-9A-Za-z.-]+)?$")) e.add(what + "[" + r.name() + "]: version must be semver");
            if (catalog != null) {
                PackCatalog.Pack p = catalog.get(r.name());
                if (p == null) e.add(what + "[" + r.name() + "]: not in catalog");
                else if (p.schema() == null) e.add(what + "[" + r.name() + "]: pack has no schema/connector.schema.json");
            }
        }
    }

    /** 장치는 드라이버 스키마로, 명령은 링크 스키마로 ({endpoint, base, params, deviceParams}). */
    private static void schemaChecks(EdgeConfig.Device d, String where, PackCatalog catalog, List<String> e) {
        PackCatalog.Pack drv = d.connector() == null ? null : catalog.drivers().get(d.connector());
        if (drv != null && drv.schema() != null) {
            ObjectNode dev = NON_NULL.valueToTree(d);
            dev.remove("command");
            e.addAll(drv.schema().validate((JsonNode) dev, where));
        }
        if (d.command() != null && d.command().link() != null) {
            PackCatalog.Pack lnk = catalog.commandLinks().get(d.command().link());
            if (lnk != null && lnk.schema() != null) {
                ObjectNode cmd = NON_NULL.createObjectNode();
                if (d.endpoint() != null) cmd.put("endpoint", d.endpoint());
                if (d.command().base() != null) cmd.put("base", d.command().base());
                if (d.command().params() != null) cmd.set("params", NON_NULL.valueToTree(d.command().params()));
                if (d.params() != null) cmd.set("deviceParams", NON_NULL.valueToTree(d.params()));
                e.addAll(lnk.schema().validate((JsonNode) cmd, where + ".command"));
            }
        }
    }
}
