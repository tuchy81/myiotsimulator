package com.myiot.site.console;

import com.fasterxml.jackson.databind.JsonNode;
import com.myiot.contracts.BundleSpec;
import com.myiot.contracts.Json;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 엣지 설정 번들을 OCI 아티팩트로 올리고 서명한다 (스펙 00 §8.2, CONVENTIONS §8 — bundlectl push-config와 같은 형식).
 * <ul>
 * <li>아티팩트: {repo}:current — manifest(artifactType application/vnd.iiot.edge.config.v1), 빈 config, layer 1개(edge-config.yaml 원문)</li>
 * <li>서명: 같은 저장소의 태그 sha256-{hex}.sig — simple signing payload를 ECDSA P-256/SHA-256(ASN.1 DER)으로 서명해
 *     layer annotation dev.cosignproject.cosign/signature 에 base64로 둔다</li>
 * </ul>
 */
public class OciPublisher {
    public static final String MANIFEST_TYPE = "application/vnd.oci.image.manifest.v1+json";
    public static final String EMPTY_TYPE = "application/vnd.oci.empty.v1+json";
    public static final String CONFIG_LAYER_TYPE = "application/vnd.iiot.edge.config.layer.v1+yaml";
    public static final String IMAGE_CONFIG_TYPE = "application/vnd.oci.image.config.v1+json";
    public static final String SIMPLE_SIGNING_TYPE = "application/vnd.dev.cosign.simplesigning.v1+json";
    public static final String SIGNATURE_ANNOTATION = "dev.cosignproject.cosign/signature";
    public static final String TITLE_ANNOTATION = "org.opencontainers.image.title";

    /** 레지스트리 전송 (OCI Distribution API). 시험에서는 가짜로 바꾼다. */
    public interface Transport {
        void putBlob(String repo, String digest, byte[] content);

        void putManifest(String repo, String reference, String mediaType, byte[] manifest);
    }

    public record Result(String repo, String digest, String reference, String signatureTag) {}

    private final Transport transport;
    private final String refHost;

    public OciPublisher(Transport transport, String refHost) {
        this.transport = transport;
        this.refHost = refHost;
    }

    public static String digest(byte[] b) {
        try {
            return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public static String signatureTag(String manifestDigest) {
        return manifestDigest.replace(':', '-') + ".sig";
    }

    /** 엣지 설정을 올리고 서명한다. 저장소 이름은 BundleSpec.configRepo(소문자)다. */
    public Result publishConfig(String edgeNodeId, byte[] yaml, PrivateKey signingKey) {
        String repo = BundleSpec.configRepo(edgeNodeId);
        byte[] empty = "{}".getBytes(StandardCharsets.UTF_8);
        transport.putBlob(repo, digest(empty), empty);
        transport.putBlob(repo, digest(yaml), yaml);
        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("schemaVersion", 2);
        manifest.put("mediaType", MANIFEST_TYPE);
        manifest.put("artifactType", BundleSpec.CONFIG_ARTIFACT_TYPE);
        manifest.put("config", descriptor(EMPTY_TYPE, empty, null));
        manifest.put("layers", List.of(descriptor(CONFIG_LAYER_TYPE, yaml, Map.of(TITLE_ANNOTATION, BundleSpec.CONFIG_FILE))));
        byte[] manifestBytes = Json.write(manifest);
        transport.putManifest(repo, BundleSpec.CONFIG_TAG, MANIFEST_TYPE, manifestBytes);
        String manifestDigest = digest(manifestBytes);
        String sigTag = sign(repo, manifestDigest, signingKey);
        return new Result(repo, manifestDigest, refHost + "/" + repo + ":" + BundleSpec.CONFIG_TAG, sigTag);
    }

    /** 서명 manifest를 태그 sha256-{hex}.sig 로 올린다. */
    String sign(String repo, String manifestDigest, PrivateKey key) {
        byte[] payload = simpleSigningPayload(refHost + "/" + repo, manifestDigest);
        String sig;
        try {
            Signature s = Signature.getInstance("SHA256withECDSA"); // ASN.1 DER
            s.initSign(key);
            s.update(payload);
            sig = Base64.getEncoder().encodeToString(s.sign());
        } catch (Exception e) {
            throw new IllegalStateException("signing failed: " + e.getMessage(), e);
        }
        byte[] config = "{\"architecture\":\"\",\"os\":\"\",\"config\":{},\"rootfs\":{\"type\":\"layers\",\"diff_ids\":[]}}".getBytes(StandardCharsets.UTF_8);
        transport.putBlob(repo, digest(config), config);
        transport.putBlob(repo, digest(payload), payload);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("schemaVersion", 2);
        m.put("mediaType", MANIFEST_TYPE);
        m.put("config", descriptor(IMAGE_CONFIG_TYPE, config, null));
        m.put("layers", List.of(descriptor(SIMPLE_SIGNING_TYPE, payload, Map.of(SIGNATURE_ANNOTATION, sig))));
        String tag = signatureTag(manifestDigest);
        transport.putManifest(repo, tag, MANIFEST_TYPE, Json.write(m));
        return tag;
    }

    public static byte[] simpleSigningPayload(String dockerReference, String manifestDigest) {
        return ("{\"critical\":{\"identity\":{\"docker-reference\":\"" + dockerReference + "\"},\"image\":{\"docker-manifest-digest\":\""
                + manifestDigest + "\"},\"type\":\"cosign container image signature\"},\"optional\":null}").getBytes(StandardCharsets.UTF_8);
    }

    /** 서명 manifest 검증: payload의 다이제스트가 대상과 같고 서명이 공개키로 검증되는 layer가 하나라도 있으면 true. */
    public static boolean verify(byte[] signatureManifest, java.util.function.Function<String, byte[]> blobs, String manifestDigest, PublicKey pub) {
        try {
            for (JsonNode layer : Json.MAPPER.readTree(signatureManifest).path("layers")) {
                if (!SIMPLE_SIGNING_TYPE.equals(layer.path("mediaType").asText())) continue;
                byte[] payload = blobs.apply(layer.path("digest").asText());
                if (payload == null) continue;
                String d = Json.MAPPER.readTree(payload).path("critical").path("image").path("docker-manifest-digest").asText();
                if (!manifestDigest.equals(d)) continue;
                Signature s = Signature.getInstance("SHA256withECDSA");
                s.initVerify(pub);
                s.update(payload);
                if (s.verify(Base64.getDecoder().decode(layer.path("annotations").path(SIGNATURE_ANNOTATION).asText()))) return true;
            }
        } catch (Exception e) {
            return false;
        }
        return false;
    }

    private static Map<String, Object> descriptor(String mediaType, byte[] content, Map<String, String> annotations) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("mediaType", mediaType);
        d.put("digest", digest(content));
        d.put("size", content.length);
        if (annotations != null) d.put("annotations", annotations);
        return d;
    }

    /** registry:2 / Harbor용 HTTP 전송과 조회. */
    public static class HttpTransport implements Transport, DriverCatalog.Reader {
        private final String base;
        private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).followRedirects(HttpClient.Redirect.NORMAL).build();

        public HttpTransport(String baseUrl) {
            this.base = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        }

        private HttpResponse<byte[]> send(HttpRequest.Builder b) {
            try {
                return http.send(b.timeout(Duration.ofSeconds(15)).build(), HttpResponse.BodyHandlers.ofByteArray());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("registry request interrupted");
            } catch (Exception e) {
                throw new IllegalStateException("registry unreachable (" + base + "): " + e);
            }
        }

        @Override
        public void putBlob(String repo, String digest, byte[] content) {
            if (send(HttpRequest.newBuilder(URI.create(base + "/v2/" + repo + "/blobs/" + digest)).method("HEAD", HttpRequest.BodyPublishers.noBody())).statusCode() == 200) return;
            HttpResponse<byte[]> start = send(HttpRequest.newBuilder(URI.create(base + "/v2/" + repo + "/blobs/uploads/")).POST(HttpRequest.BodyPublishers.noBody()));
            if (start.statusCode() != 202) throw new IllegalStateException("blob upload start failed: HTTP " + start.statusCode() + " " + new String(start.body(), StandardCharsets.UTF_8));
            String loc = start.headers().firstValue("Location").orElseThrow(() -> new IllegalStateException("registry gave no upload location"));
            if (loc.startsWith("/")) loc = base + loc;
            loc += (loc.contains("?") ? "&" : "?") + "digest=" + digest;
            HttpResponse<byte[]> put = send(HttpRequest.newBuilder(URI.create(loc)).header("Content-Type", "application/octet-stream").PUT(HttpRequest.BodyPublishers.ofByteArray(content)));
            if (put.statusCode() != 201) throw new IllegalStateException("blob upload failed: HTTP " + put.statusCode());
        }

        @Override
        public void putManifest(String repo, String reference, String mediaType, byte[] manifest) {
            HttpResponse<byte[]> r = send(HttpRequest.newBuilder(URI.create(base + "/v2/" + repo + "/manifests/" + reference))
                    .header("Content-Type", mediaType).PUT(HttpRequest.BodyPublishers.ofByteArray(manifest)));
            if (r.statusCode() != 201) throw new IllegalStateException("manifest push failed: HTTP " + r.statusCode() + " " + new String(r.body(), StandardCharsets.UTF_8));
        }

        public boolean ping() {
            return send(HttpRequest.newBuilder(URI.create(base + "/v2/")).GET()).statusCode() == 200;
        }

        /** 태그가 가리키는 manifest 바이트. 없으면 null. */
        @Override
        public byte[] manifest(String repo, String reference) {
            HttpResponse<byte[]> r = send(HttpRequest.newBuilder(URI.create(base + "/v2/" + repo + "/manifests/" + reference))
                    .header("Accept", MANIFEST_TYPE + ", application/vnd.oci.image.index.v1+json, application/vnd.docker.distribution.manifest.v2+json").GET());
            return r.statusCode() == 200 ? r.body() : null;
        }

        @Override
        public byte[] blob(String repo, String digest) {
            HttpResponse<byte[]> r = send(HttpRequest.newBuilder(URI.create(base + "/v2/" + repo + "/blobs/" + digest)).GET());
            return r.statusCode() == 200 ? r.body() : null;
        }

        /** 저장소 목록 (GET /v2/_catalog, 페이지를 따라간다). Harbor 운영 미러는 프로젝트 권한이 있어야 다 보인다. */
        @Override
        public List<String> catalog() {
            List<String> out = new ArrayList<>();
            String next = "/v2/_catalog?n=1000";
            for (int page = 0; next != null && page < 50; page++) {
                HttpResponse<byte[]> r = send(HttpRequest.newBuilder(URI.create(base + next)).GET());
                if (r.statusCode() != 200) throw new IllegalStateException("registry catalog failed: HTTP " + r.statusCode());
                try {
                    for (JsonNode t : Json.MAPPER.readTree(r.body()).path("repositories")) out.add(t.asText());
                } catch (Exception e) {
                    throw new IllegalStateException("registry catalog unreadable: " + e.getMessage());
                }
                // Link: </v2/_catalog?last=…&n=1000>; rel="next"
                next = r.headers().firstValue("Link").map(l -> l.replaceAll("^<([^>]+)>.*$", "$1")).orElse(null);
                if (next != null && next.startsWith("http")) next = URI.create(next).getRawPath() + "?" + URI.create(next).getRawQuery();
            }
            return out;
        }

        @Override
        public List<String> tags(String repo) {
            HttpResponse<byte[]> r = send(HttpRequest.newBuilder(URI.create(base + "/v2/" + repo + "/tags/list")).GET());
            List<String> out = new ArrayList<>();
            if (r.statusCode() != 200) return out;
            try {
                for (JsonNode t : Json.MAPPER.readTree(r.body()).path("tags")) out.add(t.asText());
            } catch (Exception ignored) {
                // 빈 목록
            }
            return out;
        }
    }
}
