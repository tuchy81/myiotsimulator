package com.myiot.site.testkit.edgestub;

import com.myiot.contracts.tls.TlsMaterial;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.Base64;
import javax.net.ssl.SSLContext;
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.ExtensionsGenerator;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.bouncycastle.pkcs.PKCS10CertificationRequest;
import org.bouncycastle.pkcs.jcajce.JcaPKCS10CertificationRequestBuilder;

/**
 * EST 최초 발급 (스펙 00 §7): POST /.well-known/est/simpleenroll, Authorization: Bearer {1회용 토큰},
 * 본문은 base64 DER PKCS#10, 응답은 base64 PKCS#7(certs-only). 서버 인증서는 개발 CA로 검증한다.
 */
public final class EstEnroller {
    private final String baseUrl;
    private final HttpClient http;

    public EstEnroller(String baseUrl, Path caCert) throws Exception {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        SSLContext ssl = SSLContext.getInstance("TLS");
        ssl.init(null, TlsMaterial.trustManagerFactory(caCert).getTrustManagers(), null);
        this.http = HttpClient.newBuilder().sslContext(ssl).connectTimeout(Duration.ofSeconds(10)).build();
    }

    /** CSR: Subject CN={E}, OU={G} + extensionRequest(SAN URI urn:iiot:{G}:{E}). */
    public static PKCS10CertificationRequest csr(String group, String edge, KeyPair kp) throws Exception {
        ExtensionsGenerator ext = new ExtensionsGenerator();
        ext.addExtension(Extension.subjectAlternativeName, false, DevCaIssuer.san(group, edge));
        return new JcaPKCS10CertificationRequestBuilder(DevCaIssuer.subject(group, edge), kp.getPublic())
                .addAttribute(PKCSObjectIdentifiers.pkcs_9_at_extensionRequest, ext.generate())
                .build(new JcaContentSignerBuilder("SHA256withECDSA").build(kp.getPrivate()));
    }

    public EdgeCredentials enroll(String group, String edge, String token) throws Exception {
        KeyPair kp = DevCaIssuer.newKeyPair();
        String body = Base64.getMimeEncoder(64, new byte[] {'\n'}).encodeToString(csr(group, edge, kp).getEncoded());
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/.well-known/est/simpleenroll"))
                .timeout(Duration.ofSeconds(20))
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/pkcs10")
                .header("Content-Transfer-Encoding", "base64")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
        if (res.statusCode() != 200) {
            String b = res.body() == null ? "" : res.body().strip();
            throw new IllegalStateException("EST simpleenroll " + res.statusCode() + (b.isEmpty() ? "" : ": " + (b.length() > 200 ? b.substring(0, 200) : b)));
        }
        return new EdgeCredentials(leaf(res.body(), kp), kp.getPrivate());
    }

    /** PKCS#7 안에서 우리 공개키의 인증서를 고른다 (CA 인증서가 함께 올 수 있다). */
    static X509Certificate leaf(String base64Pkcs7, KeyPair kp) throws Exception {
        byte[] der = Base64.getMimeDecoder().decode(base64Pkcs7);
        X509Certificate first = null;
        for (var c : CertificateFactory.getInstance("X.509").generateCertificates(new ByteArrayInputStream(der))) {
            X509Certificate x = (X509Certificate) c;
            if (first == null) first = x;
            if (x.getPublicKey().equals(kp.getPublic())) return x;
        }
        if (first == null) throw new IllegalStateException("EST response has no certificate");
        throw new IllegalStateException("EST response has no certificate for the requested key (got " + first.getSubjectX500Principal() + ")");
    }
}
