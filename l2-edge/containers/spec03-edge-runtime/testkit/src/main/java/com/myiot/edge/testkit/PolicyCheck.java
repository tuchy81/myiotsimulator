package com.myiot.edge.testkit;

import com.fasterxml.jackson.databind.JsonNode;
import com.myiot.contracts.BundleSpec;
import com.myiot.contracts.ContractVersion;
import com.myiot.contracts.Yaml;
import com.myiot.contracts.bundle.BundlePolicy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 공통 배포 번들 검사 (스펙 03 §10 "검사", S3-16). 계약의 R1–R11({@link BundlePolicy})에 더해
 * 스펙 03 §2 표(이미지·프로파일·네트워크·한도·oom_score_adj), 네트워크 규칙, 허용된 .env 키, bundle.yaml 형식을 본다.
 */
public final class PolicyCheck {
    /** 서비스별 기대값 (스펙 03 §2). */
    public record Expect(String image, String profile, Set<String> networks, double cpus, String mem, int oom) {}

    public static final Map<String, Expect> TABLE = new LinkedHashMap<>();

    static {
        TABLE.put("localbus", new Expect("iiot/mosquitto", "core", Set.of("edge-internal"), 0.5, "256m", -300));
        TABLE.put("uplink", new Expect("iiot/uplink-agent", "core", Set.of("edge-internal", "edge-uplink"), 1.0, "2g", -300));
        TABLE.put("health", new Expect("iiot/health-agent", "core", Set.of("edge-internal"), 0.5, "512m", 0));
        TABLE.put("cmd", new Expect("iiot/cmd-agent", "cmd", Set.of("edge-internal", "edge-ot"), 1.0, "1g", -500));
        TABLE.put("collector-opcua", new Expect("iiot/collector", "conn-opcua", Set.of("edge-internal", "edge-ot"), 1.0, "1g", 0));
        TABLE.put("collector-modbus", new Expect("iiot/collector", "conn-modbus", Set.of("edge-internal", "edge-ot"), 0.5, "512m", 0));
        TABLE.put("collector-lora", new Expect("iiot/collector", "conn-lora", Set.of("edge-internal", "edge-ot"), 0.5, "512m", 0));
    }

    private static final Pattern VAR = Pattern.compile("\\$\\{([A-Za-z_][A-Za-z0-9_]*)[^}]*}|\\$([A-Za-z_][A-Za-z0-9_]*)");
    public static final String ZERO_DIGEST = "0".repeat(64);

    private PolicyCheck() {}

    /** compose.yaml 위반 목록. requireRealDigests면 자리 표시 다이제스트(0…0)도 위반이다 (CI 조립 뒤 검사). */
    public static List<String> checkCompose(String yaml, boolean requireRealDigests) {
        List<String> v = new ArrayList<>(BundlePolicy.check(yaml));
        JsonNode root;
        try {
            root = Yaml.MAPPER.readTree(yaml);
        } catch (Exception e) {
            return v;
        }
        if (!"iiot-edge".equals(root.path("name").asText())) v.add("S3 compose project name must be iiot-edge");
        JsonNode services = root.path("services");
        for (Map.Entry<String, Expect> en : TABLE.entrySet()) {
            String n = en.getKey();
            Expect x = en.getValue();
            JsonNode s = services.path(n);
            if (s.isMissingNode()) {
                v.add("S3 " + n + ": service missing");
                continue;
            }
            String image = s.path("image").asText("");
            if (!image.startsWith(BundlePolicy.REGISTRY_VAR + "/" + x.image() + "@sha256:")) v.add("S3 " + n + ": image must be " + x.image());
            if (requireRealDigests && image.endsWith(ZERO_DIGEST)) v.add("S3 " + n + ": digest placeholder not replaced");
            List<String> profiles = texts(s.path("profiles"));
            if (!profiles.equals(List.of(x.profile()))) v.add("S3 " + n + ": profiles must be [" + x.profile() + "] " + profiles);
            Set<String> nets = new TreeSet<>(s.path("networks").isObject() ? fieldNames(s.path("networks")) : texts(s.path("networks")));
            if (!nets.equals(new TreeSet<>(x.networks()))) v.add("S3 " + n + ": networks must be " + new TreeSet<>(x.networks()) + " " + nets);
            if (Math.abs(s.path("cpus").asDouble(-1) - x.cpus()) > 1e-9) v.add("S3 " + n + ": cpus must be " + x.cpus());
            if (!x.mem().equalsIgnoreCase(s.path("mem_limit").asText())) v.add("S3 " + n + ": mem_limit must be " + x.mem());
            if (s.path("oom_score_adj").asInt(0) != x.oom()) v.add("S3 " + n + ": oom_score_adj must be " + x.oom());
        }
        for (String n : fieldNames(services)) {
            if (!TABLE.containsKey(n) && !n.startsWith("vendor-")) v.add("S3 " + n + ": unknown service");
        }
        JsonNode nets = root.path("networks");
        if (!nets.path("edge-internal").path("internal").asBoolean(false)) v.add("S3 network edge-internal must be internal: true");
        // 허용된 .env 키만 변수로 쓴다 (스펙 00 §9)
        Matcher m = VAR.matcher(yaml.replace("$$", ""));
        Set<String> bad = new TreeSet<>();
        while (m.find()) {
            String name = m.group(1) != null ? m.group(1) : m.group(2);
            if (!BundleSpec.ENV_KEYS.contains(name)) bad.add(name);
        }
        bad.forEach(b -> v.add("S3 variable ${" + b + "} is not an allowed .env key " + BundleSpec.ENV_KEYS));
        return v;
    }

    public static List<String> checkBundleYaml(String yaml) {
        List<String> v = new ArrayList<>();
        JsonNode b;
        try {
            b = Yaml.MAPPER.readTree(yaml);
        } catch (Exception e) {
            return List.of("B0 bundle.yaml is not valid YAML: " + e.getMessage());
        }
        if (!"iiot/v1".equals(b.path("apiVersion").asText())) v.add("B1 apiVersion must be iiot/v1");
        if (!"EdgeBundle".equals(b.path("kind").asText())) v.add("B1 kind must be EdgeBundle");
        if (!b.path("version").asText("").matches("\\d+\\.\\d+\\.\\d+")) v.add("B2 version must be x.y.z");
        if (!ContractVersion.CURRENT.equals(b.path("contractVer").asText())) v.add("B3 contractVer must be " + ContractVersion.CURRENT);
        if (!b.path("minAgentVer").asText("").matches("\\d+\\.\\d+\\.\\d+")) v.add("B4 minAgentVer must be x.y.z");
        if (!new TreeSet<>(texts(b.path("services"))).equals(new TreeSet<>(TABLE.keySet()))) v.add("B5 services must be " + TABLE.keySet());
        return v;
    }

    private static List<String> texts(JsonNode arr) {
        List<String> out = new ArrayList<>();
        for (JsonNode n : arr) out.add(n.asText());
        return out;
    }

    private static List<String> fieldNames(JsonNode obj) {
        List<String> out = new ArrayList<>();
        obj.fieldNames().forEachRemaining(out::add);
        return out;
    }

    static int main(String[] a) throws Exception {
        String compose = TestkitApplication.arg(a, "compose", null);
        String bundle = TestkitApplication.arg(a, "bundle", null);
        if (compose == null) {
            System.err.println("usage: policy-check --compose compose.yaml [--bundle bundle.yaml] [--final]");
            return 2;
        }
        List<String> v = new ArrayList<>(checkCompose(Files.readString(Path.of(compose)), TestkitApplication.flag(a, "final")));
        if (bundle != null) v.addAll(checkBundleYaml(Files.readString(Path.of(bundle))));
        v.forEach(System.out::println);
        System.out.println(v.isEmpty() ? "policy check passed: 0 violations" : "policy check FAILED: " + v.size() + " violations");
        return v.isEmpty() ? 0 : 1;
    }
}
