package com.myiot.site.console;

import com.myiot.contracts.BundleSpec;
import com.myiot.contracts.driver.DriverManifest;
import com.myiot.contracts.edgeconfig.EdgeConfig;
import com.myiot.contracts.edgeconfig.EdgeConfigValidator;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.stereotype.Service;

/**
 * 드라이버 카탈로그 D11 (B05, INTERFACES §5): 미러 조회 결과 캐시 + 쓰는 엣지 수 + 게시 검사용 카탈로그.
 * 공개키는 {@code console.drivers.trust-dir}의 {@code driver-sign-*.pub} (개발: shared/dev-pki/out/trust 마운트).
 */
@Service
public class DriverService {
    /** 마지막 조회 결과. reachable=false면 drivers는 비어 있고 message에 사유. */
    public record Snapshot(long scannedAt, boolean reachable, String message, List<DriverCatalog.Driver> drivers, List<String> keys) {}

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
        Map<String, PublicKey> keys = keys();
        try {
            List<DriverCatalog.Driver> d = new DriverCatalog(new OciPublisher.HttpTransport(props.registry().url()), keys).scan();
            s = new Snapshot(System.currentTimeMillis(), true, keys.isEmpty() ? "드라이버 서명 공개키(driver-sign-*.pub)가 없어 모든 팩이 서명 없음으로 보입니다" : null,
                    d, List.copyOf(keys.keySet()));
        } catch (RuntimeException e) {
            s = new Snapshot(System.currentTimeMillis(), false, e.getMessage(), List.of(), List.copyOf(keys.keySet()));
        }
        cache = s;
        return s;
    }

    /** 게시 검사용 (S4-25). 미러를 못 읽으면 null — 검증·저장은 팩 쪽 검사 없이 하고, 게시는 {@link #catalogStrict()}로 막는다. */
    public Map<String, DriverManifest> catalogOrNull() {
        Snapshot s = snapshot(false);
        return s.reachable() ? DriverCatalog.manifests(s.drivers()) : null;
    }

    public Map<String, DriverManifest> catalogStrict() {
        Snapshot s = snapshot(true);
        if (!s.reachable()) throw new IllegalStateException("드라이버 카탈로그(미러)를 읽을 수 없어 게시할 수 없습니다: " + s.message());
        return DriverCatalog.manifests(s.drivers());
    }

    /** 이름 → 서명·검사를 통과한 버전 목록 (설정의 drivers[].version 고정값 확인용). */
    public Map<String, List<String>> usableVersions() {
        Snapshot s = snapshot(false);
        if (!s.reachable()) return null;
        Map<String, List<String>> m = new LinkedHashMap<>();
        for (DriverCatalog.Driver d : s.drivers())
            m.put(d.name(), d.versions().stream().filter(DriverCatalog.Version::usable).map(DriverCatalog.Version::version).toList());
        return m;
    }

    /** 드라이버 이름 → 그 드라이버를 쓰는 엣지 (저장된 설정 기준, effectiveDrivers: drivers[] + profiles conn-*). */
    public Map<String, List<Map<String, Object>>> usage() {
        Map<String, List<Map<String, Object>>> m = new TreeMap<>();
        for (Map<String, Object> e : db.rows("select edge_node_id, config_yaml, published_digest, published_at, config_updated_at from edge where config_yaml is not null order by edge_node_id")) {
            EdgeConfig c;
            try {
                c = EdgeConfigValidator.parse((String) e.get("configYaml"));
            } catch (RuntimeException ex) {
                continue;
            }
            if (c == null) continue;
            for (String name : c.effectiveDrivers()) {
                EdgeConfig.Driver d = c.driver(name);
                Map<String, Object> u = new LinkedHashMap<>();
                u.put("edgeNodeId", e.get("edgeNodeId"));
                u.put("version", d == null ? null : d.version());
                u.put("allowWrite", d != null && d.writeAllowed());
                u.put("published", e.get("publishedDigest") != null);
                m.computeIfAbsent(name, k -> new ArrayList<>()).add(u);
            }
        }
        return m;
    }

    public Map<String, Object> list(boolean refresh) {
        Snapshot s = snapshot(refresh);
        Map<String, List<Map<String, Object>>> usage = usage();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("registry", props.registry().url());
        out.put("reachable", s.reachable());
        out.put("message", s.message());
        out.put("scannedAt", s.scannedAt());
        out.put("keys", s.keys());
        out.put("builtin", BundleSpec.BUILTIN_DRIVERS);
        List<Map<String, Object>> rows = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (DriverCatalog.Driver d : s.drivers()) {
            seen.add(d.name());
            rows.add(summary(d, usage.getOrDefault(d.name(), List.of())));
        }
        // 미러에 팩은 없지만 엣지 설정이 쓰는 드라이버 (내장 3종 N-1, 또는 아직 게시되지 않은 팩)
        for (Map.Entry<String, List<Map<String, Object>>> u : usage.entrySet()) {
            if (seen.contains(u.getKey())) continue;
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("name", u.getKey());
            r.put("inMirror", false);
            r.put("builtin", BundleSpec.BUILTIN_DRIVERS.contains(u.getKey()));
            r.put("latest", null);
            r.put("versions", List.of());
            r.put("rings", Map.of());
            r.put("problems", List.of(BundleSpec.BUILTIN_DRIVERS.contains(u.getKey()) ? "미러에 팩이 없습니다 (내장 드라이버로 허용)" : "미러에 팩이 없습니다"));
            r.put("edgeCount", u.getValue().size());
            r.put("edges", u.getValue());
            rows.add(r);
        }
        out.put("drivers", rows);
        return out;
    }

    private Map<String, Object> summary(DriverCatalog.Driver d, List<Map<String, Object>> edges) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("name", d.name());
        r.put("repo", d.repo());
        r.put("inMirror", true);
        r.put("builtin", BundleSpec.BUILTIN_DRIVERS.contains(d.name()));
        DriverCatalog.Version latest = d.latestUsable();
        r.put("latest", latest == null ? null : latest.version());
        List<Map<String, Object>> vs = new ArrayList<>();
        for (DriverCatalog.Version v : d.versions()) vs.add(version(v, false));
        r.put("versions", vs);
        r.put("rings", d.rings());
        r.put("problems", d.problems());
        r.put("edgeCount", edges.size());
        r.put("edges", edges);
        return r;
    }

    private static Map<String, Object> version(DriverCatalog.Version v, boolean withYaml) {
        Map<String, Object> x = new LinkedHashMap<>();
        x.put("version", v.version());
        x.put("digest", v.digest());
        x.put("signed", v.signed());
        x.put("signedBy", v.signedBy());
        x.put("rings", v.rings());
        x.put("usable", v.usable());
        x.put("errors", v.errors());
        DriverManifest m = v.manifest();
        if (m != null) {
            x.put("maker", m.maker());
            x.put("mode", m.mode());
            x.put("capabilities", m.capabilities());
            x.put("spiVersion", m.spiVersion());
            x.put("minHostVer", m.minHostVer());
            x.put("resources", m.resources());
            x.put("egress", m.egress());
            x.put("review", m.review());
        }
        if (withYaml) x.put("driverYaml", v.driverYaml());
        return x;
    }

    public Map<String, Object> detail(String name, boolean refresh) {
        if (!BundleSpec.isDriverName(name)) throw new IllegalArgumentException("드라이버 이름 형식이 틀립니다: " + name);
        Snapshot s = snapshot(refresh);
        List<Map<String, Object>> edges = usage().getOrDefault(name, List.of());
        DriverCatalog.Driver d = s.drivers().stream().filter(x -> x.name().equals(name)).findFirst().orElse(null);
        if (d == null && edges.isEmpty()) throw new ApiErrors.NotFound("미러에 없는 드라이버입니다: " + name);
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("name", name);
        r.put("reachable", s.reachable());
        r.put("message", s.message());
        r.put("keys", s.keys());
        r.put("inMirror", d != null);
        r.put("builtin", BundleSpec.BUILTIN_DRIVERS.contains(name));
        r.put("repo", d == null ? BundleSpec.driverRepo(name) : d.repo());
        DriverCatalog.Version latest = d == null ? null : d.latestUsable();
        r.put("latest", latest == null ? null : latest.version());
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
