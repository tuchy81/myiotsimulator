package com.myiot.contracts.bundle;

import com.fasterxml.jackson.databind.JsonNode;
import com.myiot.contracts.Yaml;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * 공통 배포 번들 compose.yaml 정책 검사 R1–R11 (스펙 00 §8.1). CI(P3)와 C15(P2, Go 구현)가 같은 규칙을 쓴다.
 * 위반은 "R2 uplink: ports is forbidden" 형태의 문자열이다.
 */
public final class BundlePolicy {
    public static final String REGISTRY_VAR = "${IIOT_REGISTRY}";
    public static final String TPM_DEVICE = "/dev/tpmrm0";
    /** R10: devices를 쓸 수 있는 유일한 서비스. */
    public static final String TPM_SERVICE = "uplink";

    private BundlePolicy() {}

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
            JsonNode envVals = env.isObject() ? env : null;
            if (envVals != null) for (JsonNode val : envVals)
                if (val.asText("").contains("-----BEGIN")) v.add("R11 " + n + ": PEM content in environment");
        }
        return v;
    }
}
