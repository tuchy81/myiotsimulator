package com.myiot.contracts.bundle;

import com.fasterxml.jackson.databind.JsonNode;
import com.myiot.contracts.Yaml;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * 공통 배포 번들 compose.yaml 정책 검사 R1–R13 (R8·R9는 기대값만 두고 강제하지 않는다) (스펙 00 §8.1). CI(P3)와 C15(P2, Go 구현)가 같은 규칙을 쓴다.
 * 위반은 "R2 uplink: ports is forbidden" 형태의 문자열이다.
 */
public final class BundlePolicy {
    public static final String REGISTRY_VAR = "${IIOT_REGISTRY}";
    public static final String TPM_DEVICE = "/dev/tpmrm0";
    /** R10: devices를 쓸 수 있는 유일한 서비스. */
    public static final String TPM_SERVICE = "uplink";

    private BundlePolicy() {}

    /** R8: oom_score_adj 기대값 (서비스 이름 → 값). */
    public static final Map<String, Integer> OOM_SCORE_ADJ = Map.of("cmd", -500, "localbus", -300, "uplink", -300);

    /**
     * R12 (B05, 계약 1.1 도입·2.0 유지): 드라이버 서비스는 공통 번들 템플릿으로만 만든다. 드라이버 디렉터리와 커넥터 설정만 읽기 전용으로 붙이고,
     * 장치·권한·추가 네트워크를 갖지 않는다.
     */
    public static List<String> checkDriverService(String n, JsonNode s) {
        List<String> v = new ArrayList<>();
        String drv = n.startsWith("collector-") ? n.substring("collector-".length()) : "";
        for (JsonNode vol : s.path("volumes")) {
            String spec = vol.isTextual() ? vol.asText() : vol.path("source").asText("") + ":" + vol.path("target").asText("")
                    + (vol.path("read_only").asBoolean(false) ? ":ro" : "");
            String[] p = spec.split(":");
            boolean ro = p.length >= 3 && p[2].contains("ro");
            boolean okSrc = p[0].startsWith("/opt/iiot/drivers/" + drv + "/") || p[0].equals("/opt/iiot/current/render/connectors")
                    || p[0].equals("./render/connectors") || p[0].endsWith("/render/connectors")
                    || p[0].endsWith("/render/localbus/credentials/c01-" + drv);
            if (!okSrc || !ro) v.add("R12 " + n + ": only read-only driver dir and connectors mounts allowed (" + spec + ")");
        }
        if (s.has("devices")) v.add("R12 " + n + ": devices forbidden for driver service");
        if (s.has("cap_add")) v.add("R12 " + n + ": cap_add forbidden for driver service");
        if (s.has("security_opt")) v.add("R12 " + n + ": security_opt forbidden for driver service");
        if (!s.path("read_only").asBoolean(false)) v.add("R12 " + n + ": read_only: true required");
        JsonNode nets = s.path("networks");
        List<String> names = new ArrayList<>();
        if (nets.isArray()) for (JsonNode x : nets) names.add(x.asText());
        else if (nets.isObject()) nets.fieldNames().forEachRemaining(names::add);
        for (String net : names)
            if (!net.equals("edge-internal") && !net.equals("edge-ot-" + drv) && !net.equals("edge-ot"))
                v.add("R12 " + n + ": network " + net + " not allowed");
        String user = s.path("user").asText("");
        if (user.equals("root") || user.equals("0") || user.startsWith("0:")) v.add("R12 " + n + ": must not run as root");
        return v;
    }

    /** R13 (B16-4): 명령 링크 디렉터리는 cmd 서비스에만, 읽기 전용으로, /opt/iiot/cmdlinks/{name}/{digest}:/opt/iiot/cmdlinks/{name}:ro 형태로만 붙인다. */
    public static List<String> checkCmdLinkMounts(String n, JsonNode s) {
        List<String> v = new ArrayList<>();
        for (JsonNode vol : s.path("volumes")) {
            String spec = vol.isTextual() ? vol.asText() : vol.path("source").asText("") + ":" + vol.path("target").asText("")
                    + (vol.path("read_only").asBoolean(false) ? ":ro" : "");
            String[] p = spec.split(":");
            boolean touches = p[0].startsWith("/opt/iiot/cmdlinks") || (p.length > 1 && p[1].startsWith("/opt/iiot/cmdlinks"));
            if (!touches) continue;
            if (!CMD_SERVICE.equals(n)) { v.add("R13 " + n + ": command link directories may be mounted only into " + CMD_SERVICE); continue; }
            boolean shape = p.length >= 3 && p[0].matches("/opt/iiot/cmdlinks/[a-z][a-z0-9]{1,15}/[0-9a-f]{64}")
                    && p[1].matches("/opt/iiot/cmdlinks/[a-z][a-z0-9]{1,15}") && p[0].startsWith(p[1] + "/") && p[2].contains("ro");
            if (!shape) v.add("R13 " + n + ": command link mount must be /opt/iiot/cmdlinks/{name}/{digest}:/opt/iiot/cmdlinks/{name}:ro (" + spec + ")");
        }
        return v;
    }

    /** C04 서비스 이름. */
    public static final String CMD_SERVICE = "cmd";

    public static List<String> check(String composeYaml) {
        List<String> v = new ArrayList<>();
        JsonNode root;
        try {
            root = Yaml.MAPPER.readTree(composeYaml);
        } catch (Exception e) {
            return List.of("R0 compose.yaml is not valid YAML: " + e.getMessage());
        }
        JsonNode services = root.path("services");
        if (!services.isObject() || services.isEmpty()) return List.of("R0 no services");
        for (Iterator<Map.Entry<String, JsonNode>> it = services.fields(); it.hasNext(); ) {
            Map.Entry<String, JsonNode> en = it.next();
            String n = en.getKey();
            JsonNode s = en.getValue();
            String image = s.path("image").asText("");
            if (!image.startsWith(REGISTRY_VAR + "/") || !image.matches(".*@sha256:[0-9a-f]{64}$"))
                v.add("R1 " + n + ": image must be " + REGISTRY_VAR + "/…@sha256:<digest> (" + image + ")");
            if (s.has("build")) v.add("R1 " + n + ": build is forbidden");
            if (s.has("ports")) v.add("R2 " + n + ": ports is forbidden");
            if (s.path("privileged").asBoolean(false)) v.add("R3 " + n + ": privileged is forbidden");
            if ("host".equals(s.path("network_mode").asText())) v.add("R3 " + n + ": network_mode host is forbidden");
            if ("host".equals(s.path("pid").asText())) v.add("R3 " + n + ": pid host is forbidden");
            for (JsonNode vol : s.path("volumes")) {
                String src = vol.isTextual() ? vol.asText().split(":")[0] : vol.path("source").asText("");
                if (src.contains("docker.sock")) v.add("R4 " + n + ": docker socket mount is forbidden");
            }
            if (!s.has("healthcheck") || s.path("healthcheck").path("disable").asBoolean(false))
                v.add("R5 " + n + ": healthcheck required");
            if (!"unless-stopped".equals(s.path("restart").asText())) v.add("R6 " + n + ": restart must be unless-stopped");
            boolean cpu = s.has("cpus") || s.path("deploy").path("resources").path("limits").has("cpus");
            boolean mem = s.has("mem_limit") || s.path("deploy").path("resources").path("limits").has("memory");
            if (!cpu || !mem) v.add("R7 " + n + ": cpu and memory limits required");
            if (s.has("devices")) {
                for (JsonNode d : s.path("devices")) {
                    String dev = d.asText("").split(":")[0];
                    if (!n.equals(TPM_SERVICE) || !dev.equals(TPM_DEVICE))
                        v.add("R10 " + n + ": devices allowed only for " + TPM_SERVICE + " " + TPM_DEVICE);
                }
            }
            JsonNode env = s.path("environment");
            List<String> keys = new ArrayList<>();
            if (env.isObject()) env.fieldNames().forEachRemaining(keys::add);
            else for (JsonNode e : env) keys.add(e.asText("").split("=")[0]);
            for (String k : keys) {
                String u = k.toUpperCase();
                if (u.contains("PRIVATE_KEY") || u.contains("KEY_PEM") || u.contains("CERT_PEM") || u.contains("PASSWORD") && u.contains("KEYSTORE"))
                    v.add("R11 " + n + ": key/cert must be a file mount, not env " + k);
            }
            if (n.startsWith("collector-") || s.path("environment").has("COLLECTOR_DRIVER")) v.addAll(checkDriverService(n, s));
            v.addAll(checkCmdLinkMounts(n, s));
            JsonNode envVals = env.isObject() ? env : null;
            if (envVals != null) for (JsonNode val : envVals)
                if (val.asText("").contains("-----BEGIN")) v.add("R11 " + n + ": PEM content in environment");
        }
        return v;
    }
}
