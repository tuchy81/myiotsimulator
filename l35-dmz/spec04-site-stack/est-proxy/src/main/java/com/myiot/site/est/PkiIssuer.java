package com.myiot.site.est;

import com.fasterxml.jackson.databind.JsonNode;
import com.myiot.contracts.Json;
import com.myiot.contracts.tls.CertIdentity;
import com.myiot.contracts.tls.Pem;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 운영 모드: 사내 PKI에 넘긴다 (스펙 04 §6). 사내 PKI의 실제 API가 정해지지 않아 아래 작은 REST 계약을 가정한다(이 환경에서는 검증 불가).
 * <pre>
 * POST {pkiUrl}/certificates
 *   { "profile":"iiot-edge-client", "csr":"<base64 DER PKCS#10>", "commonName":"WELD-EDGE-012",
 *     "organizationalUnit":"HHI-D01-P03", "sanUri":"urn:iiot:HHI-D01-P03:WELD-EDGE-012", "validityDays":365 }
 *   200 { "certificate":"-----BEGIN CERTIFICATE-----…" }
 *   4xx → 403 (PKI의 최종 대조에서 거부), 5xx·연결 실패·시간 초과 → 503
 * </pre>
 * CA 인증서(cacerts)는 EST_TRUST_CA 파일을 돌려준다.
 */
public class PkiIssuer implements Issuer {
    private final String pkiUrl;
    private final int validityDays;
    private final Path caFile;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    public PkiIssuer(String pkiUrl, int validityDays, Path caFile) {
        this.pkiUrl = pkiUrl.endsWith("/") ? pkiUrl.substring(0, pkiUrl.length() - 1) : pkiUrl;
        this.validityDays = validityDays;
        this.caFile = caFile;
    }

    @Override
    public X509Certificate issue(Csr csr, String edge, String group) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("profile", "iiot-edge-client");
        body.put("csr", Base64.getEncoder().encodeToString(csr.der()));
        body.put("commonName", edge);
        body.put("organizationalUnit", group);
        body.put("sanUri", CertIdentity.sanUri(group, edge));
        body.put("validityDays", validityDays);
        HttpResponse<byte[]> res;
        try {
            res = http.send(HttpRequest.newBuilder(URI.create(pkiUrl + "/certificates")).timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofByteArray(Json.write(body))).build(),
                    HttpResponse.BodyHandlers.ofByteArray());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EstException(503, "PKI request interrupted");
        } catch (Exception e) {
            throw new EstException(503, "PKI unreachable: " + e);
        }
        if (res.statusCode() >= 500) throw new EstException(503, "PKI error " + res.statusCode());
        if (res.statusCode() >= 400) throw new EstException(403, "PKI refused: " + new String(res.body(), StandardCharsets.UTF_8));
        try {
            JsonNode n = Json.MAPPER.readTree(res.body());
            return (X509Certificate) CertificateFactory.getInstance("X.509")
                    .generateCertificate(new ByteArrayInputStream(n.path("certificate").asText().getBytes(StandardCharsets.US_ASCII)));
        } catch (Exception e) {
            throw new EstException(503, "PKI response unreadable: " + e.getMessage());
        }
    }

    @Override
    public List<X509Certificate> caCertificates() {
        try {
            return Pem.certificates(caFile);
        } catch (Exception e) {
            throw new EstException(503, "CA certificate unavailable: " + e.getMessage());
        }
    }

    @Override
    public String mode() {
        return "pki";
    }
}
