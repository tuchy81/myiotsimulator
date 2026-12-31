package com.myiot.site.console;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.myiot.contracts.Yaml;
import com.myiot.contracts.edgeconfig.EdgeConfig;
import com.myiot.contracts.edgeconfig.EdgeConfigValidator;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import com.myiot.contracts.driver.DriverManifest;

/** 엣지 설정 편집 도우미 (스펙 04 §8.3): 검증, 시작 템플릿, CSV 올리기. */
public final class EdgeConfigs {
    public static final String CSV_HEADER = "deviceId,connector,endpoint,scanIntervalMs,tag,nodeId,address,words,type,engUnit";

    private EdgeConfigs() {}

    public record Validation(boolean valid, List<String> errors) {}

    /** 스키마, device_id 형식, 태그 중복, 화이트리스트 범위 + 이 사이트·이 엣지의 것인지. */
    public static Validation validate(String yaml, String edgeNodeId, String site) {
        return validate(yaml, edgeNodeId, site, null, null);
    }

    /**
     * 드라이버 카탈로그를 넣은 검사 (B05 (4), S4-25). catalog = 미러에서 서명·검사를 통과한 팩의 driver.yaml(이름 → 선언),
     * versions = 이름 → 쓸 수 있는 버전. 둘 다 null이면 팩 쪽 검사를 건너뛴다(미러 불통 시 검증·저장용).
     * drivers[].version 고정값이 미러에 없으면 오류로 더한다 (C15가 받지 못한다).
     */
    public static Validation validate(String yaml, String edgeNodeId, String site, Map<String, DriverManifest> catalog, Map<String, List<String>> versions) {
        List<String> errors = new ArrayList<>();
        if (yaml == null || yaml.isBlank()) return new Validation(false, List.of("empty config"));
        try {
            EdgeConfig c = EdgeConfigValidator.parse(yaml);
            errors.addAll(EdgeConfigValidator.validate(c, edgeNodeId, catalog));
            if (c != null && c.groupId() != null && !site.equals(c.groupId())) errors.add("groupId " + c.groupId() + " does not match site " + site);
            if (c != null && versions != null && c.drivers() != null) for (EdgeConfig.Driver d : c.drivers()) {
                if (d == null || d.version() == null || d.name() == null) continue;
                List<String> vs = versions.get(d.name());
                if (vs != null && !vs.contains(d.version())) errors.add("drivers[" + d.name() + "]: version " + d.version() + " is not in driver catalog (" + vs + ")");
            }
        } catch (RuntimeException e) {
            errors.add(String.valueOf(e.getMessage()));
        }
        return new Validation(errors.isEmpty(), errors);
    }

    public static String template(String edgeNodeId, String site, String ring, String brokerUrl) {
        return """
                apiVersion: iiot/v1
                kind: EdgeConfig
                edgeNodeId: %s
                groupId: %s
                ring: %s
                brokerUrl: %s
                profiles: [core, conn-opcua]
                journal: { retainHours: 72, replayFactor: 5, rewindSeconds: 10, commitMs: 1000 }
                devices:
                  - deviceId: PLC-01
                    connector: opcua
                    endpoint: opc.tcp://10.20.3.13:4840
                    scanIntervalMs: 1000
                    tags:
                      - { tag: weld/current, nodeId: 'ns=3;s="DB10"."Weld"."Current"', type: Float, engUnit: A }
                """.formatted(edgeNodeId, site, ring, brokerUrl);
    }

    /**
     * CSV의 행(태그 1개 = 1행)을 yaml의 devices에 합친다. 같은 deviceId의 같은 tag는 바꾸고, 없으면 더한다.
     * 머리글: deviceId,connector,endpoint,scanIntervalMs,tag,nodeId,address,words,type,engUnit (빈 칸은 무시).
     */
    public static String importCsv(String yaml, String csv) {
        try {
            ObjectNode root = (ObjectNode) Yaml.MAPPER.readTree(yaml);
            ArrayNode devices = root.withArray("devices");
            String[] lines = csv.strip().split("\\r?\\n");
            if (lines.length == 0) throw new IllegalArgumentException("empty CSV");
            String[] head = split(lines[0]);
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
                if ("modbus".equals(dev.path("connector").asText()) && dev.has("endpoint") && !dev.has("host")) {
                    // modbus는 host[:port]로 적는다
                    String[] hp = dev.get("endpoint").asText().split(":");
                    dev.put("host", hp[0]);
                    if (hp.length > 1) dev.put("port", Integer.parseInt(hp[1]));
                    dev.remove("endpoint");
                }
                ArrayNode tags = dev.withArray("tags");
                ObjectNode t = null;
                for (JsonNode x : tags) if (tag.equals(x.path("tag").asText())) t = (ObjectNode) x;
                if (t == null) {
                    t = tags.addObject();
                    t.put("tag", tag);
                }
                if (row.has("nodeId")) t.put("nodeId", row.get("nodeId").asText());
                if (row.has("address")) t.put("address", Integer.parseInt(row.get("address").asText()));
                if (row.has("words")) t.put("words", Integer.parseInt(row.get("words").asText()));
                if (row.has("type")) t.put("type", row.get("type").asText());
                if (row.has("engUnit")) t.put("engUnit", row.get("engUnit").asText());
            }
            return Yaml.MAPPER.writeValueAsString(root);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("CSV import failed: " + e.getMessage());
        }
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
