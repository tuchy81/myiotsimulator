package com.myiot.site.console;

import com.fasterxml.jackson.databind.JsonNode;
import com.myiot.contracts.BundleSpec;
import com.myiot.contracts.Yaml;
import com.myiot.contracts.cmdlink.CommandLinkManifest;
import com.myiot.contracts.driver.DriverManifest;
import com.myiot.contracts.edgeconfig.EdgeConfig;
import com.myiot.contracts.edgeconfig.PackCatalog;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.springframework.stereotype.Service;

/**
 * 팩 카탈로그 D11 (B05, B16-8, INTERFACES-v2.3 §3·§7): 미러 조회 결과 캐시 + 쓰는 엣지 + 게시 검사용 {@link PackCatalog}.
 * 수집 드라이버({@code iiot/edge-driver/*})와 명령 링크({@code iiot/edge-cmdlink/*})를 같이 읽는다.
 * 공개키는 {@code console.drivers.trust-dir}의 {@code driver-sign-*.pub} — 명령 링크도 같은 키 (D-7). 개발: shared/dev-pki/out/trust 마운트.
 */
@Service
public class DriverService {
    /** 마지막 조회 결과. reachable=false면 목록은 비어 있고 message에 사유. */
    public record Snapshot(long scannedAt, boolean reachable, String message, List<DriverCatalog.Driver> drivers,
                           List<DriverCatalog.Driver> cmdlinks, List<String> keys) {
        public List<DriverCatalog.Driver> of(DriverCatalog.Kind k) { return k == DriverCatalog.Kind.DRIVER ? drivers : cmdlinks; }
    }

    /** 설정 하나에 맞춰 푼 카탈로그와 팩을 풀지 못한 사유 (catalog가 null이면 미러를 못 읽어 팩 쪽 검사를 건너뛴 것). */
    public record Resolved(PackCatalog catalog, List<String> problems) {}

    private final ConsoleProperties props;
    private final Db db;
    private volatile Snapshot cache;

    public DriverService(ConsoleProperties props, Db db) {
        this.props = props;
        this.db = db;
    }

    /** 드라이버 서명 공개키 (파일 이름 → 키). 읽지 못한 파일은 건너뛴다. */
    public Map<String, PublicKey> keys() {
        Map<String, PublicKey> m = new TreeMap<>();
        Path dir = Path.of(props.drivers().trustDir());
        if (!Files.isDirectory(dir)) return m;
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, "driver-sign-*.pub")) {
            for (Path p : ds) {
                try {
                    m.put(p.getFileName().toString().replaceAll("\\.pub$", ""), publicKey(Files.readString(p)));
                } catch (Exception ignored) {
                    // 형식이 틀린 키는 쓰지 않는다
                }
            }
        } catch (Exception ignored) {
            // 디렉터리를 못 읽으면 키 없음
        }
        return m;
    }

    static PublicKey publicKey(String pem) throws Exception {
        byte[] der = Base64.getMimeDecoder().decode(pem.replaceAll("-----(BEGIN|END) PUBLIC KEY-----", "").trim());
        return KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(der));
    }

    public Snapshot snapshot(boolean refresh) {
        Snapshot s = cache;
        if (!refresh && s != null && System.currentTimeMillis() - s.scannedAt() < props.drivers().cacheMs()) return s;
        s = scan(new OciPublisher.HttpTransport(props.registry().url()), keys());
        cache = s;
        return s;
    }

    /** 시험용으로 분리: 레지스트리 하나를 두 종류 모두 읽는다. */
    static Snapshot scan(DriverCatalog.Reader reader, Map<String, PublicKey> keys) {
        try {
            DriverCatalog cat = new DriverCatalog(reader, keys);
            List<String> repos = reader.catalog();
            return new Snapshot(System.currentTimeMillis(), true,
                    keys.isEmpty() ? "드라이버 서명 공개키(driver-sign-*.pub)가 없어 모든 팩이 서명 없음으로 보입니다" : null,
                    cat.scan(DriverCatalog.Kind.DRIVER, repos), cat.scan(DriverCatalog.Kind.CMDLINK, repos), List.copyOf(keys.keySet()));
        } catch (RuntimeException e) {
            return new Snapshot(System.currentTimeMillis(), false, e.getMessage(), List.of(), List.of(), List.copyOf(keys.keySet()));
        }
    }

    /**
     * 검증·저장용: 미러를 읽을 수 있으면 설정에 맞춰 푼 카탈로그, 못 읽으면 catalog null (팩 쪽 검사 없이; 게시는 {@link #resolveStrict}로 막는다).
     * fallbackRing: 설정에 ring이 없을 때 쓸 엣지 등록 ring.
     */
    public Resolved resolve(String yaml, String fallbackRing) {
        Snapshot s = snapshot(false);
        return s.reachable() ? resolve(s, yaml, fallbackRing) : new Resolved(null, List.of());
    }

    /** 게시용 (S4-25·S4-26): 미러를 새로 읽고, 못 읽으면 게시하지 않는다. */
    public Resolved resolveStrict(String yaml, String fallbackRing) {
        Snapshot s = snapshot(true);
        if (!s.reachable()) throw new IllegalStateException("팩 카탈로그(미러)를 읽을 수 없어 게시할 수 없습니다: " + s.message());
        return resolve(s, yaml, fallbackRing);
    }

    /**
     * 설정의 drivers·commandLinks를 미러 버전으로 푼다 (INTERFACES-v2.3 §7): version 고정이면 그 태그, 아니면 설정 ring 태그.
     * 설정에 없는 팩은 catalog에 넣지 않는다 (검증기는 참조한 것만 본다).
     */
    static Resolved resolve(Snapshot s, String yaml, String fallbackRing) {
        JsonNode root;
        try {
            root = Yaml.MAPPER.readTree(yaml == null ? "" : yaml);
        } catch (Exception e) {
            return new Resolved(PackCatalog.empty(), List.of());
        }
        if (root == null || !root.isObject()) return new Resolved(PackCatalog.empty(), List.of());
        String ring = root.path("ring").asText(null);
        if (ring == null || !BundleSpec.RINGS.contains(ring)) ring = fallbackRing;
        List<String> problems = new ArrayList<>();
        Map<String, PackCatalog.Pack> d = DriverCatalog.resolve("drivers", s.drivers(), refs(root.path("drivers")), ring, problems);
        Map<String, PackCatalog.Pack> l = DriverCatalog.resolve("commandLinks", s.cmdlinks(), refs(root.path("commandLinks")), ring, problems);
        return new Resolved(new PackCatalog(d, l), problems);
    }

    private static Map<String, String> refs(JsonNode arr) {
        Map<String, String> m = new LinkedHashMap<>();
        for (JsonNode r : arr) {
            String n = r.path("name").asText(null);
            if (n != null && BundleSpec.isDriverName(n)) m.put(n, r.hasNonNull("version") ? r.get("version").asText() : null);
        }
        return m;
    }

    /**
     * 팩 이름 → 그 팩을 쓰는 엣지 (저장된 설정 기준). 수집 드라이버는 drivers[], 명령 링크는 commandLinks[]와 그 링크를 쓰는 장치 수.
     * 아직 변환하지 않은 iiot/v1 설정은 needsMigration=true로 표시하고, 드라이버는 옛 drivers[]·conn-* 프로파일에서 읽는다 (안내용).
     */
    public Map<String, List<Map<String, Object>>> usage(DriverCatalog.Kind kind) {
        Map<String, List<Map<String, Object>>> m = new TreeMap<>();
        for (Map<String, Object> e : db.rows("select edge_node_id, config_yaml, published_digest from edge where config_yaml is not null order by edge_node_id")) {
            JsonNode root;
            try {
                root = Yaml.MAPPER.readTree((String) e.get("configYaml"));
            } catch (Exception ex) {
                continue;
            }
            if (root == null || !root.isObject()) continue;
            boolean v1 = EdgeConfig.API_VERSION_V1.equals(root.path("apiVersion").asText());
            Map<String, String> refs = refs(root.path(kind == DriverCatalog.Kind.DRIVER ? "drivers" : "commandLinks"));
            if (v1 && kind == DriverCatalog.Kind.DRIVER) for (JsonNode p : root.path("profiles"))
                if (p.asText().startsWith("conn-")) refs.putIfAbsent(p.asText().substring(5), null);
            for (Map.Entry<String, String> r : refs.entrySet()) {
                Map<String, Object> u = new LinkedHashMap<>();
                u.put("edgeNodeId", e.get("edgeNodeId"));
                u.put("version", r.getValue());
                u.put("ring", root.path("ring").asText(null));
                if (kind == DriverCatalog.Kind.CMDLINK) {
                    int n = 0;
                    for (JsonNode dv : root.path("devices")) if (r.getKey().equals(dv.path("command").path("link").asText(null))) n++;
                    u.put("devices", n);
                } else {
                    int n = 0;
                    for (JsonNode dv : root.path("devices")) if (r.getKey().equals(dv.path("connector").asText(null))) n++;
                    u.put("devices", n);
                }
                u.put("needsMigration", v1);
                u.put("published", e.get("publishedDigest") != null);
                m.computeIfAbsent(r.getKey(), k -> new ArrayList<>()).add(u);
            }
        }
        return m;
    }

    public Map<String, Object> list(boolean refresh) { return list(DriverCatalog.Kind.DRIVER, refresh); }

    public Map<String, Object> list(DriverCatalog.Kind kind, boolean refresh) {
        Snapshot s = snapshot(refresh);
        Map<String, List<Map<String, Object>>> usage = usage(kind);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("kind", kind.name());
        out.put("registry", props.registry().url());
        out.put("repoPrefix", kind.repoPrefix);
        out.put("reachable", s.reachable());
        out.put("message", s.message());
        out.put("scannedAt", s.scannedAt());
        out.put("keys", s.keys());
        List<Map<String, Object>> rows = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (DriverCatalog.Driver d : s.of(kind)) {
            seen.add(d.name());
            rows.add(summary(kind, d, usage.getOrDefault(d.name(), List.of())));
        }
        // 미러에 팩은 없지만 엣지 설정이 쓰는 이름 (아직 게시되지 않은 팩) — 그 설정은 게시되지 않는다
        for (Map.Entry<String, List<Map<String, Object>>> u : usage.entrySet()) {
            if (seen.contains(u.getKey())) continue;
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("name", u.getKey());
            r.put("repo", BundleSpec.isDriverName(u.getKey()) ? kind.repo(u.getKey()) : null);
            r.put("inMirror", false);
            r.put("valid", false);
            r.put("latest", null);
            r.put("versions", List.of());
            r.put("rings", Map.of());
            r.put("problems", List.of("미러에 팩이 없습니다 — 이 팩을 쓰는 설정은 게시할 수 없습니다"));
            r.put("edgeCount", u.getValue().size());
            r.put("edges", u.getValue());
            rows.add(r);
        }
        out.put(kind == DriverCatalog.Kind.DRIVER ? "drivers" : "cmdlinks", rows);
        return out;
    }

    private Map<String, Object> summary(DriverCatalog.Kind kind, DriverCatalog.Driver d, List<Map<String, Object>> edges) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("name", d.name());
        r.put("repo", d.repo());
        r.put("inMirror", true);
        DriverCatalog.Version latest = d.latestUsable();
        r.put("latest", latest == null ? null : latest.version());
        r.put("valid", latest != null && d.problems().isEmpty());
        List<Map<String, Object>> vs = new ArrayList<>();
        for (DriverCatalog.Version v : d.versions()) vs.add(version(v, false));
        r.put("versions", vs);
        r.put("rings", d.rings());
        r.put("problems", d.problems());
        r.put("edgeCount", edges.size());
        r.put("edges", edges);
        return r;
    }

    private static Map<String, Object> version(DriverCatalog.Version v, boolean withDetail) {
        Map<String, Object> x = new LinkedHashMap<>();
        x.put("version", v.version());
        x.put("digest", v.digest());
        x.put("signed", v.signed());
        x.put("signedBy", v.signedBy());
        x.put("rings", v.rings());
        x.put("usable", v.usable());
        x.put("errors", v.errors());
        x.put("hasSchema", v.schema() != null);
        x.put("schemaError", v.schemaError());
        DriverManifest m = v.manifest();
        if (m != null) {
            x.put("maker", m.maker());
            x.put("mode", m.mode());
            x.put("spiVersion", m.spiVersion());
            x.put("minHostVer", m.minHostVer());
            x.put("resources", m.resources());
            x.put("egress", m.egress());
            x.put("review", m.review());
        }
        CommandLinkManifest l = v.linkManifest();
        if (l != null) {
            x.put("maker", l.maker());
            x.put("spiVersion", l.spiVersion());
            x.put("minCmdVer", l.minCmdVer());
            x.put("egress", l.egress());
            x.put("review", l.review());
        }
        if (withDetail) {
            x.put("manifestYaml", v.driverYaml());
            x.put("schemaJson", v.schemaJson());
            x.put("schemaRows", SchemaTable.rows(v.schemaJson()));
        }
        return x;
    }

    public Map<String, Object> detail(String name, boolean refresh) { return detail(DriverCatalog.Kind.DRIVER, name, refresh); }

    public Map<String, Object> detail(DriverCatalog.Kind kind, String name, boolean refresh) {
        if (!BundleSpec.isDriverName(name)) throw new IllegalArgumentException("팩 이름 형식이 틀립니다: " + name);
        Snapshot s = snapshot(refresh);
        List<Map<String, Object>> edges = usage(kind).getOrDefault(name, List.of());
        DriverCatalog.Driver d = s.of(kind).stream().filter(x -> x.name().equals(name)).findFirst().orElse(null);
        if (d == null && edges.isEmpty()) throw new ApiErrors.NotFound("미러에 없는 " + kind.label() + "입니다: " + name);
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("kind", kind.name());
        r.put("name", name);
        r.put("reachable", s.reachable());
        r.put("message", s.message());
        r.put("keys", s.keys());
        r.put("inMirror", d != null);
        r.put("repo", d == null ? kind.repo(name) : d.repo());
        DriverCatalog.Version latest = d == null ? null : d.latestUsable();
        r.put("latest", latest == null ? null : latest.version());
        r.put("valid", latest != null && d.problems().isEmpty());
        List<Map<String, Object>> vs = new ArrayList<>();
        if (d != null) for (DriverCatalog.Version v : d.versions()) vs.add(version(v, true));
        r.put("versions", vs);
        r.put("rings", d == null ? Map.of() : d.rings());
        r.put("problems", d == null ? List.of("미러에 팩이 없습니다") : d.problems());
        r.put("edgeCount", edges.size());
        r.put("edges", edges);
        return r;
    }
}
