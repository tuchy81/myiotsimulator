package com.myiot.site.console;

import com.fasterxml.jackson.databind.JsonNode;
import com.myiot.contracts.BundleSpec;
import com.myiot.contracts.Json;
import com.myiot.contracts.driver.DriverManifest;
import com.myiot.contracts.driver.DriverManifestValidator;
import com.myiot.contracts.cmdlink.CommandLinkManifest;
import com.myiot.contracts.cmdlink.CommandLinkManifestValidator;
import com.myiot.contracts.connector.ConnectorSchema;
import com.myiot.contracts.edgeconfig.PackCatalog;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.PublicKey;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.GZIPInputStream;

/**
 * 팩 카탈로그 D11 (B05 (1), B16-8, INTERFACES-v2.3 §3·§7): 미러의 {@code iiot/edge-driver/*}(수집 드라이버)와
 * {@code iiot/edge-cmdlink/*}(명령 링크) 저장소를 OCI Distribution API로 읽는다.
 * <ul>
 * <li>{@code GET /v2/_catalog} → 저장소, {@code /tags/list} → 버전 태그(semver)·ring 태그·서명 태그({@code sha256-<hex>.sig})</li>
 * <li>버전마다 manifest → layer → tar.gz 안의 {@code driver.yaml}/{@code cmdlink.yaml}과 {@code schema/connector.schema.json}</li>
 * <li>종류·저장소 일치 (INTERFACES-v2.3 §3): 드라이버 저장소에 명령 링크 layer·artifactType·{@code kind}가 있거나 그 반대면 무효</li>
 * <li>서명은 번들과 같은 형식({@link OciPublisher#verify})이고, 키는 드라이버 서명 키({@code driver-sign-*.pub})만 쓴다 (명령 링크도 같은 키, D-7).
 *     번들 키(cosign)로 서명한 팩은 서명 없음으로 본다 (S3-20과 같은 규칙)</li>
 * <li>스키마가 없거나 프로파일 v1 밖이면 {@link Version#schemaError()} (D-4). 게시 검사에서 그 팩은 스키마 없음 오류가 된다</li>
 * </ul>
 * 이 클래스는 조회·판정만 한다(스프링 없음, 시험은 가짜 레지스트리로). 캐시와 엣지 수는 {@link DriverService}.
 */
public class DriverCatalog {
    /** 팩 종류. 저장소 접두어·artifactType·layer 미디어 타입·매니페스트 파일·kind가 짝을 이룬다. */
    public enum Kind {
        DRIVER(BundleSpec.DRIVER_REPO_PREFIX, BundleSpec.DRIVER_ARTIFACT_TYPE, BundleSpec.DRIVER_LAYER_MEDIA_TYPE, BundleSpec.DRIVER_FILE, DriverManifest.KIND),
        CMDLINK(BundleSpec.CMDLINK_REPO_PREFIX, BundleSpec.CMDLINK_ARTIFACT_TYPE, BundleSpec.CMDLINK_LAYER_MEDIA_TYPE, BundleSpec.CMDLINK_FILE, CommandLinkManifest.KIND);

        public final String repoPrefix, artifactType, layerMediaType, file, kind;

        Kind(String repoPrefix, String artifactType, String layerMediaType, String file, String kind) {
            this.repoPrefix = repoPrefix;
            this.artifactType = artifactType;
            this.layerMediaType = layerMediaType;
            this.file = file;
            this.kind = kind;
        }

        public Kind other() { return this == DRIVER ? CMDLINK : DRIVER; }

        public String repo(String name) { return this == DRIVER ? BundleSpec.driverRepo(name) : BundleSpec.cmdlinkRepo(name); }

        public String label() { return this == DRIVER ? "수집 드라이버" : "명령 링크"; }
    }

    /** 읽기 전용 레지스트리 접근. {@link OciPublisher.HttpTransport}가 구현하고 시험은 가짜를 쓴다. */
    public interface Reader {
        List<String> catalog();

        List<String> tags(String repo);

        /** 없으면 null. */
        byte[] manifest(String repo, String reference);

        /** 없으면 null. */
        byte[] blob(String repo, String digest);
    }

    /**
     * 한 버전. manifest는 수집 드라이버일 때 driver.yaml, linkManifest는 명령 링크일 때 cmdlink.yaml.
     * schemaJson: connector.schema.json 원문(없으면 null), schema: 프로파일을 통과한 스키마(아니면 null), schemaError: 없음·위반 사유.
     */
    public record Version(String version, String digest, boolean signed, String signedBy, List<String> rings,
                          DriverManifest manifest, String driverYaml, List<String> errors,
                          Kind kind, CommandLinkManifest linkManifest, String schemaJson, ConnectorSchema schema, String schemaError) {
        /** 엣지 설정 게시 검사에 쓸 수 있는가: 서명이 맞고 매니페스트·종류 검사를 통과했다. 스키마 문제는 따로(D-4, 게시 때 오류). */
        public boolean usable() { return signed && errors.isEmpty(); }
    }

    public record Driver(String name, String repo, List<Version> versions, Map<String, String> rings, List<String> problems) {
        /** 쓸 수 있는 버전 중 가장 높은 것. 없으면 null. */
        public Version latestUsable() {
            return versions.stream().filter(Version::usable).max(Comparator.comparing(Version::version, DriverCatalog::semverCompare)).orElse(null);
        }

        public Version version(String v) {
            return versions.stream().filter(x -> x.version().equals(v)).findFirst().orElse(null);
        }
    }

    private final Reader reader;
    private final Map<String, PublicKey> keys;

    /** keys: 키 이름(파일 이름) → 드라이버 서명 공개키. 현재 + 다음 키, 최대 2개 (INTERFACES §1.1). 명령 링크도 같은 키 (D-7). */
    public DriverCatalog(Reader reader, Map<String, PublicKey> keys) {
        this.reader = reader;
        this.keys = keys;
    }

    /** 수집 드라이버만 (이전 호출과 같음). */
    public List<Driver> scan() { return scan(Kind.DRIVER); }

    public List<Driver> scan(Kind kind) {
        return scan(kind, reader.catalog());
    }

    /** catalog: 미리 읽은 _catalog 결과 (두 종류를 한 번에 볼 때 다시 읽지 않게). */
    public List<Driver> scan(Kind kind, List<String> catalog) {
        List<Driver> out = new ArrayList<>();
        for (String repo : catalog.stream().filter(r -> r.startsWith(kind.repoPrefix)).sorted().toList())
            out.add(scanRepo(kind, repo.substring(kind.repoPrefix.length()), repo));
        return out;
    }

    Driver scanRepo(String name, String repo) { return scanRepo(Kind.DRIVER, name, repo); }

    Driver scanRepo(Kind kind, String name, String repo) {
        List<String> problems = new ArrayList<>();
        if (!BundleSpec.isDriverName(name)) problems.add("저장소 이름이 팩 이름 규칙에 맞지 않습니다: " + name);
        List<String> tags = reader.tags(repo);
        Map<String, List<String>> ringsByDigest = new LinkedHashMap<>();
        Map<String, String> ringDigest = new TreeMap<>();
        for (String t : tags) {
            if (!BundleSpec.RINGS.contains(t)) continue;
            byte[] m = reader.manifest(repo, t);
            if (m == null) continue;
            String d = OciPublisher.digest(m);
            ringDigest.put(t, d);
            ringsByDigest.computeIfAbsent(d, k -> new ArrayList<>()).add(t);
        }
        List<Version> versions = new ArrayList<>();
        for (String t : tags) {
            if (!isSemver(t)) continue;
            versions.add(scanVersion(kind, name, repo, t, ringsByDigest));
        }
        versions.sort(Comparator.comparing(Version::version, DriverCatalog::semverCompare).reversed());
        Map<String, String> rings = new TreeMap<>();
        for (Map.Entry<String, String> r : ringDigest.entrySet()) {
            String v = versions.stream().filter(x -> r.getValue().equals(x.digest())).map(Version::version).findFirst().orElse(null);
            if (v == null) problems.add(r.getKey() + " 태그가 버전 태그가 없는 다이제스트를 가리킵니다 (" + r.getValue() + ")");
            rings.put(r.getKey(), v);
        }
        if (versions.isEmpty()) problems.add("버전 태그가 없습니다");
        return new Driver(name, repo, versions, rings, problems);
    }

    Version scanVersion(String name, String repo, String tag, Map<String, List<String>> ringsByDigest) {
        return scanVersion(Kind.DRIVER, name, repo, tag, ringsByDigest);
    }

    Version scanVersion(Kind kind, String name, String repo, String tag, Map<String, List<String>> ringsByDigest) {
        List<String> errors = new ArrayList<>();
        byte[] manifest = reader.manifest(repo, tag);
        if (manifest == null)
            return new Version(tag, null, false, null, List.of(), null, null, List.of("manifest를 읽지 못했습니다"), kind, null, null, null, null);
        String digest = OciPublisher.digest(manifest);
        DriverManifest dm = null;
        CommandLinkManifest lm = null;
        String yaml = null, schemaJson = null, schemaError = null;
        ConnectorSchema schema = null;
        try {
            JsonNode m = Json.MAPPER.readTree(manifest);
            String at = m.path("artifactType").asText(null);
            if (kind.other().artifactType.equals(at))
                errors.add("종류 불일치: " + kind.label() + " 저장소에 " + kind.other().label() + " 팩(artifactType " + at + ")이 올라 있습니다");
            else if (at != null && !kind.artifactType.equals(at)) errors.add("artifactType " + at + " (기대 " + kind.artifactType + ")");
            String layerDigest = null;
            int layers = 0;
            for (JsonNode l : m.path("layers")) {
                String mt = l.path("mediaType").asText();
                if (kind.layerMediaType.equals(mt)) { layerDigest = l.path("digest").asText(); layers++; }
                else if (kind.other().layerMediaType.equals(mt))
                    errors.add("종류 불일치: " + kind.label() + " 저장소에 " + kind.other().label() + " layer(" + mt + ")가 있습니다");
            }
            if (layerDigest == null) errors.add(kind.label() + " layer(" + kind.layerMediaType + ")가 없습니다");
            else {
                if (layers > 1) errors.add(kind.label() + " layer가 " + layers + "개입니다 (1개여야 함)");
                byte[] tgz = reader.blob(repo, layerDigest);
                if (tgz == null) errors.add("layer 블롭을 읽지 못했습니다");
                else if (!layerDigest.equals(OciPublisher.digest(tgz))) errors.add("layer 다이제스트 불일치");
                else {
                    byte[] y = tarEntry(tgz, kind.file);
                    if (y == null) {
                        if (tarEntry(tgz, kind.other().file) != null)
                            errors.add("종류 불일치: 팩에 " + kind.file + " 대신 " + kind.other().file + "이 있습니다");
                        else errors.add("팩 루트에 " + kind.file + "이 없습니다");
                    } else {
                        yaml = new String(y, StandardCharsets.UTF_8);
                        String declared = kindOf(yaml);
                        if (kind.other().kind.equals(declared))
                            errors.add("종류 불일치: " + kind.file + "의 kind가 " + declared + "입니다 (" + kind.label() + " 저장소)");
                        if (kind == Kind.DRIVER) {
                            dm = DriverManifestValidator.parse(yaml);
                            errors.addAll(DriverManifestValidator.validate(dm, name, null));
                            if (dm.version() != null && !tag.equals(dm.version())) errors.add("태그 " + tag + "와 driver.yaml version " + dm.version() + "이 다릅니다");
                        } else {
                            lm = CommandLinkManifestValidator.parse(yaml);
                            errors.addAll(CommandLinkManifestValidator.validate(lm, name, null));
                            if (lm.version() != null && !tag.equals(lm.version())) errors.add("태그 " + tag + "와 cmdlink.yaml version " + lm.version() + "이 다릅니다");
                        }
                    }
                    byte[] sj = tarEntry(tgz, BundleSpec.CONNECTOR_SCHEMA_FILE);
                    if (sj == null) schemaError = "팩에 " + BundleSpec.CONNECTOR_SCHEMA_FILE + "이 없습니다 (D-4)";
                    else {
                        schemaJson = new String(sj, StandardCharsets.UTF_8);
                        try {
                            schema = ConnectorSchema.parse(schemaJson);
                        } catch (IllegalArgumentException x) {
                            schemaError = x.getMessage();
                        }
                    }
                }
            }
        } catch (RuntimeException | IOException e) {
            errors.add("팩을 읽지 못했습니다: " + e.getMessage());
        }
        String signedBy = verify(repo, digest);
        return new Version(tag, digest, signedBy != null, signedBy, ringsByDigest.getOrDefault(digest, List.of()), dm, yaml, errors,
                kind, lm, schemaJson, schema, schemaError);
    }

    private static String kindOf(String yaml) {
        try {
            JsonNode n = com.myiot.contracts.Yaml.MAPPER.readTree(yaml);
            return n == null ? null : n.path("kind").asText(null);
        } catch (Exception e) {
            return null;
        }
    }

    /** 서명 태그를 받아 드라이버 서명 키 중 하나로 검증되면 그 키 이름. 아니면 null. */
    String verify(String repo, String digest) {
        byte[] sig = reader.manifest(repo, OciPublisher.signatureTag(digest));
        if (sig == null) return null;
        for (Map.Entry<String, PublicKey> k : keys.entrySet())
            if (OciPublisher.verify(sig, d -> reader.blob(repo, d), digest, k.getValue())) return k.getKey();
        return null;
    }

    /**
     * 설정 하나의 팩 참조를 미러의 버전으로 푼다 (INTERFACES-v2.3 §7): version이 있으면 그 태그, 없으면 엣지 ring 태그.
     * 풀린 버전이 서명·검사를 통과했을 때만 catalog에 넣고, 못 풀면 problems에 사유를 남긴다 (검증기는 "not in catalog"를 낸다).
     */
    public static Map<String, PackCatalog.Pack> resolve(String what, List<Driver> packs, Map<String, String> refs, String ring, List<String> problems) {
        Map<String, PackCatalog.Pack> m = new LinkedHashMap<>();
        for (Map.Entry<String, String> r : refs.entrySet()) {
            String name = r.getKey(), pinned = r.getValue();
            Driver d = packs.stream().filter(x -> x.name().equals(name)).findFirst().orElse(null);
            if (d == null) { problems.add(what + "[" + name + "]: 미러에 팩이 없습니다"); continue; }
            String v = pinned != null ? pinned : d.rings().get(ring);
            if (v == null) {
                problems.add(what + "[" + name + "]: 미러에 " + ring + " 태그가 없습니다 (version을 고정하거나 팩에 ring 태그를 다세요)");
                continue;
            }
            Version ver = d.version(v);
            if (ver == null) { problems.add(what + "[" + name + "]: 버전 " + v + "이 미러에 없습니다"); continue; }
            if (!ver.usable()) {
                problems.add(what + "[" + name + "]: 버전 " + v + "을 쓸 수 없습니다 (" + (ver.signed() ? String.join("; ", ver.errors()) : "드라이버 서명 키로 검증되지 않음") + ")");
                continue;
            }
            if (ver.schema() == null && ver.schemaJson() != null)
                problems.add(what + "[" + name + "]: " + v + "의 connector.schema.json이 프로파일 v1을 어깁니다: " + ver.schemaError());
            m.put(name, new PackCatalog.Pack(name, v, ver.schema()));
        }
        return m;
    }

    /** 게시 검사용 (하위 호환): 드라이버마다 쓸 수 있는 가장 높은 버전의 driver.yaml. */
    public static Map<String, DriverManifest> manifests(List<Driver> drivers) {
        Map<String, DriverManifest> m = new LinkedHashMap<>();
        for (Driver d : drivers) {
            Version v = d.latestUsable();
            if (v != null && v.manifest() != null) m.put(d.name(), v.manifest());
        }
        return m;
    }

    // ---- tar.gz ----

    /** gzip tar에서 이름이 name(앞의 "./" 무시)인 일반 파일 내용. 없으면 null. ustar prefix와 GNU 긴 이름(L)을 읽고 pax 머리는 건너뛴다. */
    public static byte[] tarEntry(byte[] tgz, String name) throws IOException {
        try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(tgz))) {
            byte[] h = new byte[512];
            String longName = null;
            while (readFully(in, h)) {
                if (allZero(h)) return null;
                String n = longName != null ? longName : str(h, 0, 100);
                longName = null;
                String prefix = str(h, 345, 155);
                if (!prefix.isEmpty() && "ustar".equals(str(h, 257, 5))) n = prefix + "/" + n;
                long size = Long.parseLong(str(h, 124, 12).trim().isEmpty() ? "0" : str(h, 124, 12).trim(), 8);
                char type = (char) h[156];
                byte[] body = readN(in, size);
                skip(in, (512 - size % 512) % 512);
                if (type == 'L') { longName = new String(body, StandardCharsets.UTF_8).replace("\0", ""); continue; }
                if (type != '0' && type != '\0') continue;
                if (n.startsWith("./")) n = n.substring(2);
                if (n.equals(name)) return body;
            }
            return null;
        }
    }

    private static boolean readFully(InputStream in, byte[] b) throws IOException {
        int off = 0;
        while (off < b.length) {
            int r = in.read(b, off, b.length - off);
            if (r < 0) return false;
            off += r;
        }
        return true;
    }

    private static byte[] readN(InputStream in, long n) throws IOException {
        if (n > 64L * 1024 * 1024) throw new IOException("tar entry too large");
        byte[] b = new byte[(int) n];
        if (!readFully(in, b)) throw new IOException("truncated tar");
        return b;
    }

    private static void skip(InputStream in, long n) throws IOException {
        byte[] b = new byte[(int) n];
        readFully(in, b);
    }

    private static boolean allZero(byte[] b) {
        for (byte x : b) if (x != 0) return false;
        return true;
    }

    private static String str(byte[] b, int off, int len) {
        int end = off;
        while (end < off + len && b[end] != 0) end++;
        return new String(b, off, end - off, StandardCharsets.UTF_8);
    }

    // ---- semver ----

    static boolean isSemver(String s) {
        return s != null && s.matches("^\\d+\\.\\d+\\.\\d+([-+][0-9A-Za-z.-]+)?$");
    }

    static int semverCompare(String a, String b) {
        return DriverManifestValidator.compareSemver(a, b);
    }

    /** 시험·도구용: 파일 하나(name → 내용)씩 담은 gzip tar를 만든다. */
    public static byte[] tarGz(Map<String, byte[]> files) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        try (java.util.zip.GZIPOutputStream gz = new java.util.zip.GZIPOutputStream(bo)) {
            for (Map.Entry<String, byte[]> f : files.entrySet()) {
                byte[] h = new byte[512];
                byte[] n = f.getKey().getBytes(StandardCharsets.UTF_8);
                System.arraycopy(n, 0, h, 0, Math.min(100, n.length));
                put(h, 100, "0000644");
                put(h, 108, "0001750");
                put(h, 116, "0001750");
                put(h, 124, String.format("%011o", f.getValue().length));
                put(h, 136, String.format("%011o", 0));
                h[156] = '0';
                put(h, 257, "ustar");
                h[262] = 0;
                put(h, 263, "00");
                for (int i = 148; i < 156; i++) h[i] = ' ';
                long sum = 0;
                for (byte x : h) sum += x & 0xff;
                put(h, 148, String.format("%06o", sum));
                h[154] = 0;
                h[155] = ' ';
                gz.write(h);
                gz.write(f.getValue());
                int pad = (int) ((512 - f.getValue().length % 512) % 512);
                gz.write(new byte[pad]);
            }
            gz.write(new byte[1024]);
        }
        return bo.toByteArray();
    }

    private static void put(byte[] h, int off, String s) {
        byte[] b = s.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(b, 0, h, off, b.length);
    }
}
