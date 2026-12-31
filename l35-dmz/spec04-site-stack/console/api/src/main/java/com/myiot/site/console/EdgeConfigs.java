package com.myiot.site.console;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.myiot.contracts.Yaml;
import com.myiot.contracts.edgeconfig.EdgeConfig;
import com.myiot.contracts.edgeconfig.EdgeConfigValidator;
import java.util.ArrayList;
import java.util.List;
import com.myiot.contracts.edgeconfig.EdgeConfigMigrator;

/** 엣지 설정 편집 도우미 (스펙 04 §8.3, B16-8): 검증(계약 2.0 + 팩 스키마), v1 → v2 변환, 시작 템플릿, CSV 올리기. */
public final class EdgeConfigs {
    /** CSV 머리글 (계약 2.0). params.{키}는 장치 params, tagParams.{키}는 태그 params로 들어간다. */
    public static final String CSV_HEADER = "deviceId,connector,endpoint,scanIntervalMs,tag,addr,type,engUnit";
    private static final java.util.Set<String> V1_CSV = java.util.Set.of("nodeId", "address", "words", "field");

    private EdgeConfigs() {}

    /**
     * 검증 결과. errors는 계약 검증기의 문구 그대로("devices[PLC-03].params.security: …"), issues는 화면용으로 장치·경로를 나눈 것 (S4-26).
     * needsMigration: iiot/v1 설정이라 게시할 수 없고 "2.0으로 변환"이 필요하다 (S4-27).
     */
    public record Validation(boolean valid, List<String> errors, boolean needsMigration, List<Issue> issues) {
        public Validation(boolean valid, List<String> errors) { this(valid, errors, false, EdgeConfigs.issues(errors)); }
    }

    /** scope: 장치 ID(devices[X]), 팩(drivers[X]/commandLinks[X]) 또는 "config". path: 그 안의 경로. */
    public record Issue(String scope, String path, String message) {}

    private static final java.util.regex.Pattern ISSUE = java.util.regex.Pattern.compile("^((?:devices|drivers|commandLinks)\\[([^\\]]*)\\])([^:]*):\\s*(.*)$", java.util.regex.Pattern.DOTALL);

    static List<Issue> issues(List<String> errors) {
        List<Issue> out = new ArrayList<>();
        for (String e : errors) {
            java.util.regex.Matcher m = ISSUE.matcher(e);
            if (m.matches()) {
                String path = m.group(3).startsWith(".") ? m.group(3).substring(1) : m.group(3);
                out.add(new Issue(m.group(1), path.isEmpty() ? "-" : path, m.group(4)));
            } else {
                int c = e.indexOf(": ");
                String head = c > 0 ? e.substring(0, c) : "";
                if (c > 0 && !head.contains(" ")) out.add(new Issue("config", head, e.substring(c + 2)));
                else out.add(new Issue("config", "-", e));
            }
        }
        return out;
    }

    public static boolean isV1(String yaml) {
        try {
            JsonNode n = Yaml.MAPPER.readTree(yaml == null ? "" : yaml);
            return n != null && EdgeConfig.API_VERSION_V1.equals(n.path("apiVersion").asText());
        } catch (Exception e) {
            return false;
        }
    }

    /** 팩 쪽 검사 없이 (계약 공통 검사 + 이 사이트·이 엣지의 것인지). */
    public static Validation validate(String yaml, String edgeNodeId, String site) {
        return validate(yaml, edgeNodeId, site, null);
    }

    /**
     * 팩 카탈로그를 넣은 검사 (B16-2·B16-8, S4-25·S4-26): {@code EdgeConfigValidator.check(yaml, edge, catalog)}.
     * resolved = 설정의 drivers·commandLinks를 미러 버전(고정 버전 또는 ring 태그)으로 푼 결과. null이면 팩 쪽 검사를 건너뛴다(미러 불통 시 검증·저장용).
     * 팩을 풀지 못한 사유(버전 없음, ring 태그 없음, 서명 없음, 스키마 프로파일 위반)는 검증기 오류 뒤에 덧붙인다.
     */
    public static Validation validate(String yaml, String edgeNodeId, String site, DriverService.Resolved resolved) {
        List<String> errors = new ArrayList<>();
        if (yaml == null || yaml.isBlank()) return new Validation(false, List.of("empty config"));
        boolean v1 = isV1(yaml);
        try {
            errors.addAll(EdgeConfigValidator.check(yaml, edgeNodeId, resolved == null ? null : resolved.catalog()));
            if (!v1) {
                JsonNode n = Yaml.MAPPER.readTree(yaml);
                String g = n == null ? null : n.path("groupId").asText(null);
                if (g != null && !site.equals(g)) errors.add("groupId " + g + " does not match site " + site);
            }
            if (!v1 && resolved != null) for (String p : resolved.problems()) if (!errors.contains(p)) errors.add(p);
        } catch (Exception e) {
            errors.add(String.valueOf(e.getMessage()));
        }
        return new Validation(errors.isEmpty(), errors, v1, issues(errors));
    }

    /** v1 → v2 변환 (계약 {@link EdgeConfigMigrator}, D-1a). 이미 v2면 changed=false. */
    public static EdgeConfigMigrator.Result migrate(String yaml) {
        if (yaml == null || yaml.isBlank()) return new EdgeConfigMigrator.Result(yaml, List.of("empty config"), false);
        return EdgeConfigMigrator.v1ToV2(yaml);
    }

    /** 새 엣지의 시작 설정 (계약 2.0). 수집 드라이버 opcua 하나, 명령 없음. addr·params 표기는 팩 스키마가 정한다. */
    public static String template(String edgeNodeId, String site, String ring, String brokerUrl) {
        return """
                apiVersion: iiot/v2
                kind: EdgeConfig
                edgeNodeId: %s
                groupId: %s
                ring: %s
                brokerUrl: %s
                profiles: [core]
                journal: { retainHours: 72, replayFactor: 5, rewindSeconds: 10, commitMs: 1000 }
                drivers:
                  - name: opcua
                devices:
                  - deviceId: PLC-01
                    connector: opcua
                    endpoint: opc.tcp://10.20.3.13:4840
                    scanIntervalMs: 1000
                    params: { security: none }
                    tags:
                      - { tag: weld/current, type: Float, engUnit: A, addr: 'ns=3;s="DB10"."Weld"."Current"' }
                """.formatted(edgeNodeId, site, ring, brokerUrl);
    }

    /**
     * CSV의 행(태그 1개 = 1행)을 yaml의 devices에 합친다. 같은 deviceId의 같은 tag는 바꾸고, 없으면 더한다 (계약 2.0).
     * 머리글: deviceId,connector,endpoint,scanIntervalMs,tag,addr,type,engUnit (+ 선택 params.{키}, tagParams.{키}). 빈 칸은 무시.
     * connector가 drivers에 없으면 drivers에 더한다. 1.x 열(nodeId·address·words·field)은 받지 않는다.
     */
    public static String importCsv(String yaml, String csv) {
        try {
            ObjectNode root = (ObjectNode) Yaml.MAPPER.readTree(yaml);
            if (EdgeConfig.API_VERSION_V1.equals(root.path("apiVersion").asText()))
                throw new IllegalArgumentException("iiot/v1 설정에는 CSV를 합칠 수 없습니다. 먼저 2.0으로 변환하세요");
            ArrayNode devices = root.withArray("devices");
            String[] lines = csv.strip().split("\\r?\\n");
            if (lines.length == 0) throw new IllegalArgumentException("empty CSV");
            String[] head = split(lines[0]);
            for (String h : head) if (V1_CSV.contains(h.trim()))
                throw new IllegalArgumentException("CSV column " + h.trim() + " is not used in iiot/v2; use addr (and tagParams.words)");
            for (int li = 1; li < lines.length; li++) {
                if (lines[li].isBlank()) continue;
                String[] cols = split(lines[li]);
                ObjectNode row = Yaml.MAPPER.createObjectNode();
                for (int i = 0; i < head.length && i < cols.length; i++) if (!cols[i].isBlank()) row.put(head[i].trim(), cols[i].trim());
                String deviceId = row.path("deviceId").asText(null);
                String tag = row.path("tag").asText(null);
                if (deviceId == null || tag == null) throw new IllegalArgumentException("CSV line " + (li + 1) + ": deviceId and tag are required");
                ObjectNode dev = null;
                for (JsonNode d : devices) if (deviceId.equals(d.path("deviceId").asText())) dev = (ObjectNode) d;
                if (dev == null) {
                    dev = devices.addObject();
                    dev.put("deviceId", deviceId);
                }
                for (String k : List.of("connector", "endpoint")) if (row.has(k)) dev.put(k, row.get(k).asText());
                if (row.has("scanIntervalMs")) dev.put("scanIntervalMs", Integer.parseInt(row.get("scanIntervalMs").asText()));
                String connector = dev.path("connector").asText(null);
                if (connector != null && !"vendor".equals(connector)) {
                    ArrayNode drivers = root.withArray("drivers");
                    boolean has = false;
                    for (JsonNode d : drivers) if (connector.equals(d.path("name").asText())) has = true;
                    if (!has) drivers.addObject().put("name", connector);
                }
                ArrayNode tags = dev.withArray("tags");
                ObjectNode t = null;
                for (JsonNode x : tags) if (tag.equals(x.path("tag").asText())) t = (ObjectNode) x;
                if (t == null) {
                    t = tags.addObject();
                    t.put("tag", tag);
                }
                for (String k : List.of("type", "engUnit", "addr")) if (row.has(k)) t.put(k, row.get(k).asText());
                for (java.util.Iterator<String> it = row.fieldNames(); it.hasNext(); ) {
                    String k = it.next();
                    if (k.startsWith("params.")) obj(dev, "params").set(k.substring(7), scalar(row.get(k).asText()));
                    else if (k.startsWith("tagParams.")) obj(t, "params").set(k.substring(10), scalar(row.get(k).asText()));
                }
            }
            return Yaml.MAPPER.writeValueAsString(root);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("CSV import failed: " + e.getMessage());
        }
    }

    private static ObjectNode obj(ObjectNode parent, String key) {
        JsonNode n = parent.get(key);
        if (n instanceof ObjectNode o) return o;
        return parent.putObject(key);
    }

    /** CSV 칸 → 정수·실수·불리언이면 그 타입, 아니면 문자열 (스키마가 type을 검사하므로). */
    static JsonNode scalar(String v) {
        if (v.matches("^-?\\d{1,18}$")) return Yaml.MAPPER.getNodeFactory().numberNode(Long.parseLong(v));
        if (v.matches("^-?\\d+\\.\\d+$")) return Yaml.MAPPER.getNodeFactory().numberNode(Double.parseDouble(v));
        if (v.equals("true") || v.equals("false")) return Yaml.MAPPER.getNodeFactory().booleanNode(Boolean.parseBoolean(v));
        return Yaml.MAPPER.getNodeFactory().textNode(v);
    }

    /** 큰따옴표로 감싼 칸(안의 "" = ")을 지원하는 최소 CSV 분리. */
    static String[] split(String line) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean q = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (q) {
                if (c == '"' && i + 1 < line.length() && line.charAt(i + 1) == '"') { cur.append('"'); i++; }
                else if (c == '"') q = false;
                else cur.append(c);
            } else if (c == '"') q = true;
            else if (c == ',') { out.add(cur.toString()); cur.setLength(0); }
            else cur.append(c);
        }
        out.add(cur.toString());
        return out.toArray(String[]::new);
    }
}
