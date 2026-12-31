package com.myiot.edge.testkit;

import com.fasterxml.jackson.databind.JsonNode;
import com.myiot.contracts.BundleSpec;
import com.myiot.contracts.ContractVersion;
import com.myiot.contracts.Yaml;
import com.myiot.contracts.bundle.BundlePolicy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 공통 배포 번들 검사 (스펙 03 §10 "검사", S3-16). 계약의 R1–R13({@link BundlePolicy})에 더해
 * 스펙 03 §2 표(이미지·프로파일·네트워크·한도·oom_score_adj), 네트워크 규칙, 허용된 .env 키, bundle.yaml 형식(3.0.0, INTERFACES-v2.3 §2),
 * 수집 드라이버 서비스 템플릿(config/driver-service.tmpl.yaml을 예시 값으로 채워 R1–R12와 템플릿 규칙),
 * 명령 링크 덧씌움 템플릿(config/cmd-links.tmpl.yaml을 링크 0개·2개로 채워 R13과 덧씌움 규칙)을 본다.
 * 번들 2.0.0부터 compose.yaml에는 정적 서비스 4개만 있고 collector-*는 C15가 템플릿으로 만든다 (S3-31).
 * 번들 3.0.0부터 명령 링크 마운트는 compose.yaml에 두지 않고 덧씌움으로만 붙인다 (B16-4).
 * 번들 3.1.0부터 로컬 버스 계정 파일은 번들에 없다 (점검 A-02, S3-41): 서비스는 C15가 렌더링한 자기 계정 파일만 붙이고(S4),
 * 번들 디렉터리에 credentials가 있으면 위반이다(D1, {@link #checkBundleDir}). minAgentVer는 2.1.0 이상이어야 한다(B4).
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
    }

    /** bundle.yaml driverTemplate 값 (INTERFACES §1.2). */
    public static final String DRIVER_TEMPLATE = "config/driver-service.tmpl.yaml";
    /** bundle.yaml cmdLinkTemplate 값 (INTERFACES-v2.3 §2). */
    public static final String CMDLINK_TEMPLATE = "config/cmd-links.tmpl.yaml";
    /** 수집 드라이버 템플릿 변수 (INTERFACES §1.2 표, v2.3: AllowWrite 없음). */
    public static final List<String> TEMPLATE_VARS = List.of("Name", "Version", "Digest", "HostImage", "Cpus", "Memory");

    /** 로컬 버스 계정을 C15가 렌더링하는 곳 (점검 A-02 §5.1). */
    public static final String LOCALBUS_RENDER = "/opt/iiot/current/render/localbus";
    /** 서비스 → 로컬 버스 계정 (스펙 00 §4). */
    public static final Map<String, String> LOCALBUS_ACCOUNT = Map.of("uplink", "c03", "cmd", "c04", "health", "c05");
    /** 로컬 버스 계정을 렌더링하는 첫 배포 에이전트 버전. */
    public static final String MIN_AGENT_VER = "2.1.0";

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
        // S4 (점검 A-02): 로컬 버스 계정은 C15가 렌더링한 파일만 쓴다. 번들 안의 경로(./config/…)나 고정 계정 디렉터리를 붙이지 않는다
        for (String n : fieldNames(services)) {
            List<String> vols = texts(services.path(n).path("volumes"));
            String account = LOCALBUS_ACCOUNT.get(n);
            if (account != null) {
                String want = LOCALBUS_RENDER + "/credentials/" + account + ":/etc/iiot-localbus/" + account + ":ro";
                if (!vols.contains(want)) v.add("S4 " + n + ": local bus account mount must be " + want);
            }
            if ("localbus".equals(n) && !vols.contains(LOCALBUS_RENDER + ":/etc/iiot-localbus-render:ro"))
                v.add("S4 localbus: must mount " + LOCALBUS_RENDER + ":/etc/iiot-localbus-render:ro");
            for (String vol : vols) {
                String[] p = vol.split(":");
                String src = p[0];
                String dst = p.length > 1 ? p[1] : "";
                boolean rendered = src.equals(LOCALBUS_RENDER) || src.startsWith(LOCALBUS_RENDER + "/");
                boolean touches = src.contains("credentials") || src.contains("localbus") || dst.startsWith("/etc/iiot-localbus");
                if (touches && !rendered && !src.equals("localbus-data"))
                    v.add("S4 " + n + ": local bus accounts must come from " + LOCALBUS_RENDER + " (C15), not " + src);
                if (rendered && account != null && !vol.equals(LOCALBUS_RENDER + "/credentials/" + account + ":/etc/iiot-localbus/" + account + ":ro"))
                    v.add("S4 " + n + ": may mount only its own account " + account + " (" + vol + ")");
            }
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
        return checkBundleYaml(yaml, false);
    }

    /** requireRealDigests면 collectorHost 다이제스트 자리 표시(0…0)도 위반이다. */
    public static List<String> checkBundleYaml(String yaml, boolean requireRealDigests) {
        List<String> v = new ArrayList<>();
        JsonNode b;
        try {
            b = Yaml.MAPPER.readTree(yaml);
        } catch (Exception e) {
            return List.of("B0 bundle.yaml is not valid YAML: " + e.getMessage());
        }
        if (!"iiot/v2".equals(b.path("apiVersion").asText())) v.add("B1 apiVersion must be iiot/v2");
        if (!"EdgeBundle".equals(b.path("kind").asText())) v.add("B1 kind must be EdgeBundle");
        if (!b.path("version").asText("").matches("\\d+\\.\\d+\\.\\d+")) v.add("B2 version must be x.y.z");
        if (!ContractVersion.CURRENT.equals(b.path("contractVer").asText())) v.add("B3 contractVer must be " + ContractVersion.CURRENT);
        if (!b.path("minAgentVer").asText("").matches("\\d+\\.\\d+\\.\\d+")) v.add("B4 minAgentVer must be x.y.z");
        else if (compareVersions(b.path("minAgentVer").asText(), MIN_AGENT_VER) < 0)
            v.add("B4 minAgentVer must be >= " + MIN_AGENT_VER + " (the agent renders the local bus accounts, bundle 3.1.0)");
        if (!new TreeSet<>(texts(b.path("services"))).equals(new TreeSet<>(TABLE.keySet()))) v.add("B5 services must be " + TABLE.keySet());
        String host = b.path("collectorHost").path("image").asText("");
        if (!host.matches(Pattern.quote(BundlePolicy.REGISTRY_VAR + "/" + BundleSpec.COLLECTOR_HOST_REPO) + "@sha256:[0-9a-f]{64}"))
            v.add("B6 collectorHost.image must be " + BundlePolicy.REGISTRY_VAR + "/" + BundleSpec.COLLECTOR_HOST_REPO + "@sha256:<digest> (" + host + ")");
        if (requireRealDigests && host.endsWith(ZERO_DIGEST)) v.add("B6 collectorHost digest placeholder not replaced");
        if (!b.path("collectorHost").path("version").asText("").matches("\\d+\\.\\d+\\.\\d+")) v.add("B6 collectorHost.version must be x.y.z");
        if (!DRIVER_TEMPLATE.equals(b.path("driverTemplate").asText())) v.add("B7 driverTemplate must be " + DRIVER_TEMPLATE);
        if (!b.path("cmd").path("version").asText("").matches("\\d+\\.\\d+\\.\\d+")) v.add("B8 cmd.version must be x.y.z");
        if (!CMDLINK_TEMPLATE.equals(b.path("cmdLinkTemplate").asText())) v.add("B9 cmdLinkTemplate must be " + CMDLINK_TEMPLATE);
        return v;
    }

    static int compareVersions(String a, String b) {
        String[] x = a.split("\\."), y = b.split("\\.");
        for (int i = 0; i < 3; i++) {
            int c = Integer.compare(Integer.parseInt(x[i]), Integer.parseInt(y[i]));
            if (c != 0) return c;
        }
        return 0;
    }

    /**
     * 조립한 번들 디렉터리 검사 (점검 A-02, S3-41). 로컬 버스 계정 파일(credentials, config/localbus)이나 개발용 재정의가 들어 있으면 위반이다.
     * 계정 비밀번호는 C15가 엣지마다 만든다. 번들에 넣으면 모든 엣지가 같은 값을 쓰게 된다.
     */
    public static List<String> checkBundleDir(Path dir) throws java.io.IOException {
        List<String> v = new ArrayList<>();
        if (!Files.isDirectory(dir)) return List.of("D0 " + dir + " is not a directory");
        try (java.util.stream.Stream<Path> s = Files.walk(dir)) {
            for (Path p : s.sorted().toList()) {
                String rel = dir.relativize(p).toString().replace('\\', '/');
                if (rel.isEmpty()) continue;
                String name = p.getFileName().toString();
                if (name.equals("credentials") || rel.equals("config/localbus") || rel.startsWith("config/localbus/") || rel.contains("/credentials/"))
                    v.add("D1 " + rel + ": local bus account files must not be in the bundle (C15 renders them per edge)");
                if (name.equals("compose.dev.yaml")) v.add("D2 " + rel + ": compose.dev.yaml must not be in the bundle");
            }
        }
        return v;
    }

    /** 템플릿을 예시 값으로 채운다 (Go text/template의 {{.Var}} 치환만 쓴다. 그 밖의 액션이 있으면 남겨 위반으로 잡는다). */
    public static String renderTemplate(String tmpl, Map<String, String> vars) {
        String out = tmpl;
        for (Map.Entry<String, String> e : vars.entrySet()) out = out.replace("{{." + e.getKey() + "}}", e.getValue());
        return out;
    }

    /** 드라이버 서비스 템플릿 검사: 채운 결과가 R1–R12를 통과하고 INTERFACES §1.2의 환경·마운트·네트워크·사용자를 갖는가. */
    public static List<String> checkDriverTemplate(String tmpl) {
        List<String> v = new ArrayList<>();
        Matcher vm = Pattern.compile("\\{\\{\\s*\\.?([A-Za-z]*)[^}]*}}").matcher(tmpl.replaceAll("(?m)^\\s*#.*$", ""));
        while (vm.find()) if (!TEMPLATE_VARS.contains(vm.group(1))) v.add("T0 template action not allowed: " + vm.group());
        String digest = "ab".repeat(32);
        Map<String, String> vars = new LinkedHashMap<>();
        vars.put("Name", "xgt");
        vars.put("Version", "1.0.0");
        vars.put("Digest", digest);
        vars.put("HostImage", BundlePolicy.REGISTRY_VAR + "/" + BundleSpec.COLLECTOR_HOST_REPO + "@sha256:" + "cd".repeat(32));
        vars.put("Cpus", "0.5");
        vars.put("Memory", "512m");
        String doc = renderTemplate(tmpl, vars);
        JsonNode root;
        try {
            root = Yaml.MAPPER.readTree(doc);
        } catch (Exception e) {
            return List.of("T0 rendered template is not valid YAML: " + e.getMessage());
        }
        JsonNode services = root.path("services");
        if (services.size() != 1 || !services.has("collector-xgt")) v.add("T1 template must define exactly one service collector-{{.Name}}");
        if (root.path("networks").size() != 1 || !root.path("networks").has("edge-ot-xgt")) v.add("T1 template must define exactly one network edge-ot-{{.Name}}");
        v.addAll(BundlePolicy.check(doc).stream().map(x -> "T2 " + x).toList());
        JsonNode s = services.path("collector-xgt");
        JsonNode env = s.path("environment");
        Map<String, String> wantEnv = Map.of("COLLECTOR_DRIVER", "xgt", "COLLECTOR_DRIVER_DIR", "/opt/iiot/driver",
                "COLLECTOR_CONFIG_DIR", "/opt/iiot/current/render/connectors", "LOCAL_BUS_USER", "c01-xgt");
        wantEnv.forEach((k, val) -> {
            if (!val.equals(env.path(k).asText(null))) v.add("T3 environment " + k + " must be " + val);
        });
        List<String> vols = texts(s.path("volumes"));
        List<String> wantVols = List.of("/opt/iiot/drivers/xgt/" + digest + ":/opt/iiot/driver:ro",
                "/opt/iiot/current/render/connectors:/opt/iiot/current/render/connectors:ro",
                "/opt/iiot/current/render/localbus/credentials/c01-xgt:/etc/iiot-localbus/c01:ro");
        if (!vols.equals(wantVols)) v.add("T4 volumes must be exactly " + wantVols + " " + vols);
        if (!new TreeSet<>(texts(s.path("networks"))).equals(new TreeSet<>(List.of("edge-internal", "edge-ot-xgt"))))
            v.add("T5 networks must be [edge-internal, edge-ot-{{.Name}}]");
        if (!"1001:1001".equals(s.path("user").asText())) v.add("T6 user must be 1001:1001");
        if (!texts(s.path("tmpfs")).equals(List.of("/tmp"))) v.add("T6 tmpfs must be [/tmp]");
        if (s.path("oom_score_adj").asInt(1) != 0) v.add("T6 oom_score_adj must be 0");
        if (!"service_healthy".equals(s.path("depends_on").path("localbus").path("condition").asText())) v.add("T6 depends_on localbus service_healthy");
        if (!"0.5".equals(s.path("cpus").asText()) || !"512m".equals(s.path("mem_limit").asText())) v.add("T7 cpus/mem_limit must come from {{.Cpus}}/{{.Memory}}");
        for (String k : List.of("ports", "privileged", "cap_add", "devices", "security_opt", "network_mode", "pid", "ipc", "profiles"))
            if (s.has(k)) v.add("T8 " + k + " not allowed in driver service");
        for (Iterator<String> it = env.fieldNames(); it.hasNext(); ) {
            String k = it.next();
            if (!wantEnv.containsKey(k)) v.add("T3 environment " + k + " not allowed (read-only collector, B16-4)");
        }
        return v;
    }

    /**
     * 명령 링크 덧씌움 템플릿 검사 (INTERFACES-v2.3 §2, R13). 링크 0개면 services: {}, 2개면 cmd 서비스 하나에
     * CMD_LINKS와 링크마다 읽기 전용 마운트 하나만 있고, R13을 통과해야 한다.
     */
    public static List<String> checkCmdLinkTemplate(String tmpl) {
        List<String> v = new ArrayList<>();
        String empty, two;
        String d1 = "ab".repeat(32), d2 = "cd".repeat(32);
        try {
            empty = MiniTemplate.render(tmpl, Map.of("Links", List.of()));
            two = MiniTemplate.render(tmpl, Map.of("Links", List.of(Map.of("Name", "opcua", "Version", "2.0.0", "Digest", d1),
                    Map.of("Name", "demo", "Version", "2.0.0", "Digest", d2))));
        } catch (IllegalArgumentException e) {
            return List.of("L0 " + e.getMessage());
        }
        try {
            JsonNode e = Yaml.MAPPER.readTree(empty);
            if (e == null || !e.path("services").isObject() || !e.path("services").isEmpty() || e.size() != 1)
                v.add("L1 no links must render exactly 'services: {}' (" + empty.trim() + ")");
            JsonNode t = Yaml.MAPPER.readTree(two);
            JsonNode services = t.path("services");
            if (services.size() != 1 || !services.has(BundlePolicy.CMD_SERVICE) || t.size() != 1)
                v.add("L2 links must override only service " + BundlePolicy.CMD_SERVICE);
            JsonNode cmd = services.path(BundlePolicy.CMD_SERVICE);
            if (!"opcua,demo".equals(cmd.path("environment").path("CMD_LINKS").asText(null)) || cmd.path("environment").size() != 1)
                v.add("L3 environment must be exactly CMD_LINKS=opcua,demo");
            List<String> want = List.of("/opt/iiot/cmdlinks/opcua/" + d1 + ":/opt/iiot/cmdlinks/opcua:ro",
                    "/opt/iiot/cmdlinks/demo/" + d2 + ":/opt/iiot/cmdlinks/demo:ro");
            if (!texts(cmd.path("volumes")).equals(want)) v.add("L4 volumes must be exactly " + want + " " + texts(cmd.path("volumes")));
            for (Iterator<String> it = cmd.fieldNames(); it.hasNext(); ) {
                String k = it.next();
                if (!k.equals("environment") && !k.equals("volumes")) v.add("L5 " + k + " not allowed in command link override");
            }
            v.addAll(BundlePolicy.checkCmdLinkMounts(BundlePolicy.CMD_SERVICE, cmd).stream().map(x -> "L6 " + x).toList());
        } catch (Exception e) {
            v.add("L0 rendered template is not valid YAML: " + e.getMessage());
        }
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
        String template = TestkitApplication.arg(a, "template", null);
        String cmdTemplate = TestkitApplication.arg(a, "cmd-template", null);
        String dir = TestkitApplication.arg(a, "dir", null);
        if (compose == null) {
            System.err.println("usage: policy-check --compose compose.yaml [--bundle bundle.yaml] [--template config/driver-service.tmpl.yaml]"
                    + " [--cmd-template config/cmd-links.tmpl.yaml] [--dir <bundle directory>] [--final]");
            return 2;
        }
        boolean fin = TestkitApplication.flag(a, "final");
        List<String> v = new ArrayList<>(checkCompose(Files.readString(Path.of(compose)), fin));
        if (bundle != null) v.addAll(checkBundleYaml(Files.readString(Path.of(bundle)), fin));
        if (template != null) v.addAll(checkDriverTemplate(Files.readString(Path.of(template))));
        if (cmdTemplate != null) v.addAll(checkCmdLinkTemplate(Files.readString(Path.of(cmdTemplate))));
        if (dir != null) v.addAll(checkBundleDir(Path.of(dir)));
        v.forEach(System.out::println);
        System.out.println(v.isEmpty() ? "policy check passed: 0 violations" : "policy check FAILED: " + v.size() + " violations");
        return v.isEmpty() ? 0 : 1;
    }
}
