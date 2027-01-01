package com.myiot.site.console;

import com.fasterxml.jackson.databind.JsonNode;
import com.myiot.contracts.Yaml;
import com.myiot.contracts.payload.EnrollPack;
import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 등록 꾸러미 조립 (B14 (2), INTERFACES §5, 계약 {@link EnrollPack}).
 * <ul>
 * <li>registry·ra: site.yaml의 {@code edgeEndpoints.registry}·{@code edgeEndpoints.ra} (엣지가 실제로 받는 주소, 개발은 포트 포함
 *     {@code harbor.p03.local:5000}, {@code https://est.p03.local:8443}). 없으면 콘솔 설정(REGISTRY_REF_HOST, EST_URL)</li>
 * <li>hosts: site.yaml의 {@code edgeEndpoints.hosts}(이름 → IP, 선택). 없으면 키를 넣지 않는다 (사이트 DNS가 있을 때)</li>
 * <li>raCaSha256: C20 서버 인증서를 발급한 CA 인증서 DER의 SHA-256 hex</li>
 * </ul>
 * site.yaml의 {@code site}는 문자열이라 그 아래에 키를 둘 수 없어서, 최상위 {@code edgeEndpoints}에 둔다.
 */
public final class EnrollPacks {
    private EnrollPacks() {}

    public record Endpoints(String registry, String ra, Map<String, String> hosts) {}

    /** site.yaml(없거나 못 읽으면 null) → 엣지용 주소. 빈 값은 기본값으로. */
    public static Endpoints endpoints(JsonNode site, String defaultRegistry, String defaultRa) {
        JsonNode ep = site == null ? null : site.path("edgeEndpoints");
        String registry = text(ep, "registry", defaultRegistry);
        String ra = text(ep, "ra", defaultRa);
        Map<String, String> hosts = null;
        JsonNode h = ep == null ? null : ep.path("hosts");
        if (h != null && h.isObject() && h.size() > 0) {
            hosts = new LinkedHashMap<>();
            for (var it = h.fields(); it.hasNext(); ) {
                var f = it.next();
                hosts.put(f.getKey(), f.getValue().asText());
            }
        }
        return new Endpoints(registry, ra, hosts);
    }

    public static Endpoints endpoints(Path siteFile, String defaultRegistry, String defaultRa) {
        JsonNode n = null;
        try {
            if (siteFile != null && Files.isReadable(siteFile)) n = Yaml.MAPPER.readTree(Files.readString(siteFile));
        } catch (Exception ignored) {
            // 기본값으로
        }
        return endpoints(n, defaultRegistry, defaultRa);
    }

    private static String text(JsonNode n, String f, String def) {
        if (n == null || !n.path(f).isValueNode()) return def;
        String v = n.path(f).asText().trim();
        return v.isEmpty() ? def : v;
    }

    /** PEM(여러 장이면 첫 장) 또는 DER 인증서 파일의 DER SHA-256 hex. */
    public static String caSha256(Path certFile) {
        try {
            X509Certificate c = (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(new ByteArrayInputStream(Files.readAllBytes(certFile)));
            return sha256Hex(c.getEncoded());
        } catch (Exception e) {
            throw new IllegalStateException("RA CA 인증서를 읽지 못했습니다 (" + certFile + "): " + e.getMessage());
        }
    }

    public static String sha256Hex(byte[] b) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** 토큰이 빠진 꾸러미 (등록 코드용, enroll_code.pack_json). C20이 교환할 때 token·expiresAt을 채운다. */
    public static Map<String, Object> base(String edge, String groupId, Endpoints ep, String raCaSha256) {
        Map<String, Object> m = build(edge, groupId, ep, raCaSha256, "-", 0);
        m.remove("token");
        m.remove("expiresAt");
        return m;
    }

    /**
     * 엣지에서 등록 코드와 같이 넣을 사이트 주소 (iiot-agent enroll --site). RA 이름이 hosts에 있으면(사이트 DNS가 없는 곳) 그 IP,
     * 아니면 RA 이름. 포트가 8443이 아니면 붙인다.
     */
    public static String siteAddress(Endpoints ep) {
        java.net.URI u = java.net.URI.create(ep.ra());
        String host = u.getHost();
        if (ep.hosts() != null && ep.hosts().get(host) != null) host = ep.hosts().get(host);
        int port = u.getPort();
        return port > 0 && port != 8443 ? host + ":" + port : host;
    }

    /** 응답 본문 (enroll-pack.schema.json 순서). hosts가 없으면 키를 뺀다. */
    public static Map<String, Object> build(String edge, String groupId, Endpoints ep, String raCaSha256, String token, long expiresAt) {
        if (ep.ra() == null || !ep.ra().startsWith("https://")) throw new IllegalStateException("RA 주소는 https:// 이어야 합니다: " + ep.ra());
        if (ep.registry() == null || ep.registry().isBlank()) throw new IllegalStateException("레지스트리 주소가 없습니다");
        if (raCaSha256 == null || !raCaSha256.matches("^[0-9a-f]{64}$")) throw new IllegalStateException("raCaSha256 형식 오류");
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("v", EnrollPack.VERSION);
        m.put("edgeNodeId", edge);
        m.put("groupId", groupId);
        m.put("registry", ep.registry());
        m.put("ra", ep.ra().endsWith("/") ? ep.ra().substring(0, ep.ra().length() - 1) : ep.ra());
        m.put("raCaSha256", raCaSha256);
        if (ep.hosts() != null) m.put("hosts", ep.hosts());
        m.put("token", token);
        m.put("expiresAt", expiresAt);
        return m;
    }
}
